package au.com.webauth.data

import android.content.Context
import au.com.webauth.BuildConfig
import au.com.webauth.LegacyVaultSource
import au.com.webauth.VaultCache
import au.com.webauth.VaultPrefs
import au.com.webauth.consistency.OperationScope
import au.com.webauth.consistency.StorageAuthorityState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Which store the screens must read and write for the unlocked vault (D-22). */
sealed interface StorageMode {
    /** Legacy cache is authoritative. [scope] is null before an account identity exists. */
    data class Legacy(val scope: OperationScope?) : StorageMode

    /** Room is authoritative; all reads and writes go through [VaultRepository]. */
    data class Room(val scope: OperationScope) : StorageMode
}

/**
 * D-22: the single place screens ask "where does vault data live right now?"
 * and the home of the storage lifecycle (cutover, retirement, rotation,
 * account deletion). Screens never decide routing themselves.
 */
class VaultStore(
    context: Context,
    val repository: VaultRepository = VaultRepository.getInstance(context.applicationContext),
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
     */
    suspend fun resolveMode(vaultKey: ByteArray): StorageMode = withContext(Dispatchers.IO) {
        val scope = scopeFor(vaultKey) ?: return@withContext StorageMode.Legacy(null)
        val authority = repository.authorityState(scope)
        if (authority is AuthorityStateResult.Known && authority.state.roomAuthoritative) {
            LegacyVaultSource.markRetired()
            return@withContext StorageMode.Room(scope)
        }
        if (LegacyVaultSource.isRetired() && repository.initializeRoomNativeScope(scope)) {
            return@withContext StorageMode.Room(scope)
        }
        StorageMode.Legacy(scope)
    }

    /**
     * [resolveMode] with a failure policy. If the database cannot be read and
     * the Room cutover is switched on, returns null: the caller must stop
     * rather than guess, because guessing "legacy" after a cutover would write
     * the retired store. With the cutover off, no cutover can have happened,
     * so legacy is the correct answer.
     */
    suspend fun resolveModeOrNull(vaultKey: ByteArray): StorageMode? = try {
        resolveMode(vaultKey)
    } catch (exc: CancellationException) {
        throw exc
    } catch (_: Exception) {
        if (BuildConfig.ROOM_CUTOVER_ENABLED || LegacyVaultSource.isRetired()) null else StorageMode.Legacy(null)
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

    /** After account deletion: drop every local vault record for [email]. Failures are swallowed. */
    suspend fun forgetAccountQuietly(email: String?) {
        val account = email?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return
        try {
            repository.forgetAccount(account)
        } catch (exc: CancellationException) {
            throw exc
        } catch (_: Exception) {
            // The server account is gone; leftover encrypted rows are unreadable without its keys.
        }
    }

    /**
     * After key rotation the old key's Room rows can never be decrypted again
     * and its scope is dead. Pass the scope computed from the OLD key before
     * that key is wiped. Failures are swallowed: rotation is already committed.
     */
    suspend fun forgetScopeQuietly(scope: OperationScope?) {
        if (scope == null) return
        try {
            repository.forgetScope(scope)
        } catch (exc: CancellationException) {
            throw exc
        } catch (_: Exception) {
            // Orphaned rows are unreadable without the old key; cleanup can be retried later.
        }
    }
}
