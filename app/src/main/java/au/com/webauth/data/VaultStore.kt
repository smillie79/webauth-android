package au.com.webauth.data

import android.content.Context
import android.content.SharedPreferences
import au.com.webauth.BuildConfig
import au.com.webauth.LegacyVaultSource
import au.com.webauth.VaultCache
import au.com.webauth.VaultPrefs
import au.com.webauth.consistency.OperationScope
import au.com.webauth.consistency.StorageAuthorityState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Which store the screens must read and write for the unlocked vault (D-22). */
sealed interface StorageMode {
    /** Legacy cache is authoritative. [scope] is null before an account identity exists. */
    data class Legacy(val scope: OperationScope?) : StorageMode

    /** Room is authoritative; all reads and writes go through [VaultRepository]. */
    data class Room(val scope: OperationScope) : StorageMode
}

/**
 * D-56: result of a durable cleanup request. [SchedulingFailed] means the
 * cleanup obligation itself could not be persisted and must be reported, not
 * silently described as retrying.
 */
sealed interface CleanupOutcome {
    data object Completed : CleanupOutcome
    data object PendingRetry : CleanupOutcome
    data object SchedulingFailed : CleanupOutcome

    val isCompleted: Boolean get() = this is Completed
}

/**
 * D-22: the single place screens ask "where does vault data live right now?"
 * and the home of the storage lifecycle (cutover, retirement, rotation,
 * account deletion). Screens never decide routing themselves.
 */
class VaultStore(
    context: Context,
    val repository: VaultRepository = VaultRepository.getInstance(context.applicationContext),
    private val cleanupStoreProvider: (Context) -> PendingCleanupStore = { PendingCleanupStore(it) },
) {
    private val appContext = context.applicationContext

    private fun prefs() = VaultPrefs(appContext)

    fun scopeFor(vaultKey: ByteArray): OperationScope? = VaultScopeIdentity.forVault(prefs().email, vaultKey)

    /** Q-7: account-level scope for the signing journal (independent of the vault key). */
    fun signingScope(): OperationScope? = VaultScopeIdentity.forSigning(prefs().email)

    /**
     * Decide the storage mode from durable state. If Room is authoritative,
     * legacy writes are switched off before returning (P1-38), so a screen can
     * never write the retired store by accident.
     *
     * D-50/D-51: the authority lookup is exhaustive. Corrupt authority or any
     * database failure fails closed (throws; callers use [resolveModeOrNull]
     * and show recovery) and NEVER selects legacy. The Room cutover kill switch
     * only gates *initiating* migration in [maybeCutover]; it can never turn a
     * database failure into a legacy write after a device may already have
     * cut over.
     */
    suspend fun resolveMode(vaultKey: ByteArray): StorageMode = try {
        withContext(Dispatchers.IO) {
            // D-44: finish any cleanup a previous process could not complete before
            // picking a store or writing anything.
            retryPendingCleanups()
            // R-1: without an account identity there is no scope; once legacy is
            // retired, "legacy" is never a safe answer either.
            val scope = scopeFor(vaultKey)
                ?: if (LegacyVaultSource.isRetired()) {
                    throw IllegalStateException("No account identity while legacy storage is retired; refusing to choose a store.")
                } else {
                    return@withContext StorageMode.Legacy(null)
                }
            when (val authority = repository.authorityState(scope)) {
                is AuthorityStateResult.Corrupt -> throw IllegalStateException(
                    "Vault storage authority is corrupt ('${authority.raw}'); refusing to choose a store.",
                )
                is AuthorityStateResult.Known -> when {
                    authority.state.roomAuthoritative -> {
                        LegacyVaultSource.markRetired()
                        StorageMode.Room(scope)
                    }
                    LegacyVaultSource.isRetired() -> throw IllegalStateException(
                        "Legacy storage is retired but Room authority is ${authority.state}; refusing to write.",
                    )
                    else -> StorageMode.Legacy(scope)
                }
                AuthorityStateResult.NotStarted -> {
                    if (LegacyVaultSource.isRetired()) {
                        if (repository.initializeRoomNativeScope(scope)) {
                            StorageMode.Room(scope)
                        } else {
                            throw IllegalStateException(
                                "New vault scope could not start on Room while legacy storage is retired.",
                            )
                        }
                    } else {
                        StorageMode.Legacy(scope)
                    }
                }
            }
        }
    } catch (exc: CancellationException) {
        // Room's own scope is cancelled when its database is closed, which
        // surfaces as JobCancellationException while the caller is still active.
        // That is a database-unavailable failure, not caller cancellation.
        if (!currentCoroutineContext().isActive) throw exc
        throw IllegalStateException("Local vault database is unavailable.", exc)
    }

    /**
     * [resolveMode] with a failure policy: any database or authority error
     * returns null. Callers must show an unavailable/recovery state and stop;
     * there is no exception-driven fallback to legacy (D-50/D-51).
     */
    suspend fun resolveModeOrNull(vaultKey: ByteArray): StorageMode? = try {
        resolveMode(vaultKey)
    } catch (exc: CancellationException) {
        if (!currentCoroutineContext().isActive) throw exc
        null
    } catch (_: Exception) {
        null
    }

    fun coordinator(): LegacyVaultMigrationCoordinator =
        LegacyVaultMigrationCoordinator(repository, VaultCache(appContext), prefs())

    /** Bookkeeping for the given mode. Room bookkeeping is loaded from the database. */
    suspend fun bookkeeping(mode: StorageMode): SyncBookkeeping = when (mode) {
        is StorageMode.Legacy -> LegacyBookkeeping(prefs())
        is StorageMode.Room -> repository.loadBookkeeping(mode.scope)
    }

    /**
     * Final cutover, run after a successful legacy sync has saved the latest
     * cache. Does nothing unless [BuildConfig.ROOM_CUTOVER_ENABLED] is on and
     * the scope has a verified snapshot. Legacy data is NOT deleted here; see
     * [retireLegacyAfterRoomSync].
     */
    suspend fun maybeCutover(vaultKey: ByteArray): VaultRepository.CutoverResult? {
        if (!BuildConfig.ROOM_CUTOVER_ENABLED) return null
        val scope = scopeFor(vaultKey) ?: return null
        val state = (repository.authorityState(scope) as? AuthorityStateResult.Known)?.state ?: return null
        if (state != StorageAuthorityState.SNAPSHOT_VERIFIED && state != StorageAuthorityState.CUTOVER_PENDING) {
            return null
        }
        return coordinator().performFinalCutover(vaultKey)
    }

    /**
     * Delete the legacy cache only after Room has completed a real server sync
     * on its own, so a problem on the Room path still has the old copy to
     * fall back on until then.
     */
    suspend fun retireLegacyAfterRoomSync(scope: OperationScope): VaultRepository.LegacyCleanupResult? {
        val state = (repository.authorityState(scope) as? AuthorityStateResult.Known)?.state
        if (state != StorageAuthorityState.ROOM_AUTHORITATIVE) return null
        val cache = VaultCache(appContext)
        return repository.retireLegacyCache(
            scope,
            isLegacyPresent = { cache.hasStoredCache() },
            clearLegacy = { cache.clearDurably() },
        )
    }

    private fun cleanupStore(): PendingCleanupStore = cleanupStoreProvider(appContext)

    /**
     * D-44/D-56: after account deletion, drop every local vault record for
     * [email]. The obligation is committed before cleanup is attempted; every
     * persistence result is checked. A true cleanup failure leaves the queued
     * obligation for the next launch/unlock, while a failed queue write is
     * reported explicitly as [CleanupOutcome.SchedulingFailed].
     */
    suspend fun forgetAccountDurably(email: String?): CleanupOutcome = withContext(Dispatchers.IO) {
        val account = email?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            ?: return@withContext CleanupOutcome.Completed
        val store = cleanupStore()
        if (!store.enqueueAccount(account)) {
            return@withContext CleanupOutcome.SchedulingFailed
        }
        try {
            repository.forgetAccount(account)
            if (store.clearAccount(account)) CleanupOutcome.Completed else CleanupOutcome.PendingRetry
        } catch (exc: CancellationException) {
            throw exc
        } catch (_: Exception) {
            CleanupOutcome.PendingRetry
        }
    }

    /**
     * D-44/D-56: after key rotation, drop Room rows for the old vault scope.
     * The obligation is committed before cleanup is attempted.
     */
    suspend fun forgetScopeDurably(scope: OperationScope?): CleanupOutcome = withContext(Dispatchers.IO) {
        if (scope == null) return@withContext CleanupOutcome.Completed
        val store = cleanupStore()
        if (!store.enqueueScope(scope)) {
            return@withContext CleanupOutcome.SchedulingFailed
        }
        try {
            repository.forgetScope(scope)
            if (store.clearScope(scope)) CleanupOutcome.Completed else CleanupOutcome.PendingRetry
        } catch (exc: CancellationException) {
            throw exc
        } catch (_: Exception) {
            CleanupOutcome.PendingRetry
        }
    }

    /** Retry all durably queued account/scope cleanups. Failures stay queued. */
    suspend fun retryPendingCleanups() = withContext(Dispatchers.IO) {
        val store = cleanupStore()
        for (account in store.accounts().toList()) {
            try {
                repository.forgetAccount(account)
                store.clearAccount(account)
            } catch (exc: CancellationException) {
                throw exc
            } catch (_: Exception) {
                // Still unavailable; remain queued for the next launch/unlock.
            }
        }
        for (scope in store.scopes().toList()) {
            try {
                repository.forgetScope(scope)
                store.clearScope(scope)
            } catch (exc: CancellationException) {
                throw exc
            } catch (_: Exception) {
                // Still unavailable; remain queued for the next launch/unlock.
            }
        }
    }
}

/**
 * D-44/D-56: durable queue of local cleanups whose first attempt failed. Kept
 * in a separate preferences file so clearing the pairing (webauth_vault)
 * cannot erase the retry obligation. Every write uses a synchronous commit,
 * returns its result, and is serialized so concurrent forget/retry operations
 * cannot overwrite each other's obligations.
 */
class PendingCleanupStore(
    context: Context,
    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences("webauth_pending_cleanup", Context.MODE_PRIVATE),
) {
    fun accounts(): Set<String> = locked { accountsUnlocked() }

    fun enqueueAccount(accountId: String): Boolean = locked {
        val normalized = accountId.trim().lowercase()
        if (normalized.isBlank()) return@locked true
        val current = accountsUnlocked()
        if (normalized in current) return@locked true
        prefs.edit().putStringSet(KEY_ACCOUNTS, HashSet(current + normalized)).commit()
    }

    fun clearAccount(accountId: String): Boolean = locked {
        val normalized = accountId.trim().lowercase()
        val current = accountsUnlocked()
        if (normalized !in current) return@locked true
        prefs.edit().putStringSet(KEY_ACCOUNTS, HashSet(current - normalized)).commit()
    }

    fun scopes(): List<OperationScope> = locked { scopesUnlocked() }

    fun enqueueScope(scope: OperationScope): Boolean = locked {
        val encoded = "${scope.accountId}\u0000${scope.vaultId}"
        val current = scopesUnlocked().map { "${it.accountId}\u0000${it.vaultId}" }.toSet()
        if (encoded in current) return@locked true
        prefs.edit().putStringSet(KEY_SCOPES, HashSet(current + encoded)).commit()
    }

    fun clearScope(scope: OperationScope): Boolean = locked {
        val encoded = "${scope.accountId}\u0000${scope.vaultId}"
        val current = scopesUnlocked().map { "${it.accountId}\u0000${it.vaultId}" }.toSet()
        if (encoded !in current) return@locked true
        prefs.edit().putStringSet(KEY_SCOPES, HashSet(current - encoded)).commit()
    }

    private fun accountsUnlocked(): Set<String> =
        prefs.getStringSet(KEY_ACCOUNTS, emptySet())?.toSet() ?: emptySet()

    private fun scopesUnlocked(): List<OperationScope> =
        (prefs.getStringSet(KEY_SCOPES, emptySet()).orEmpty())
            .mapNotNull { raw ->
                val parts = raw.split('\u0000', limit = 2)
                if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) null
                else OperationScope(parts[0], parts[1])
            }

    private inline fun <T> locked(block: () -> T): T = synchronized(LOCK) { block() }

    companion object {
        private val LOCK = Any()
        private const val KEY_ACCOUNTS = "accounts"
        private const val KEY_SCOPES = "scopes"
    }
}
