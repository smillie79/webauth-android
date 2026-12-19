package au.com.webauth.debug

import au.com.webauth.VaultItem
import au.com.webauth.consistency.OperationScope
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.VaultScopeIdentity

/**
 * D-23 (debug builds only): the operations a test kills a process in the
 * middle of. Shared by the victim service and the instrumentation test so
 * both sides agree on keys, ids and the commit point to stop at.
 */
object CrashScenarios {
    const val SYNC_COMMIT = "sync_commit"
    const val DELETE_CONFIRM = "delete_confirm"
    const val SIGNING_COMPLETE = "signing_complete"

    const val EXTRA_DB = "db"
    const val EXTRA_SCENARIO = "scenario"
    const val EXTRA_MARKER = "marker"
    const val PROCESS_SUFFIX = ":crashvictim"

    const val DELETE_OPERATION_ID = "crash-delete-op"
    const val DELETE_ITEM_ID = "a"
    const val DELETE_BASE_VERSION = 4
    const val DELETE_SERVER_VERSION = 5
    const val SIGN_OPERATION_ID = "crash-sign-op"

    val vaultKey: ByteArray = ByteArray(32) { (it * 7 + 3).toByte() }
    val scope: OperationScope = VaultScopeIdentity.forVault("crash@example.test", vaultKey)!!

    fun item(id: String, version: Int) = VaultItem(
        id = id, type = "login", title = "Crash $id", username = "u-$id", password = "p-$id",
        url = "https://$id.example", notes = "", version = version, folder = "Firm",
    )

    /** The repository commit point (fault hook kind) each scenario stops at. */
    fun commitPoint(scenario: String): String = when (scenario) {
        SYNC_COMMIT -> "server_sync_commit"
        DELETE_CONFIRM -> "deletion_confirm"
        SIGNING_COMPLETE -> "signing_complete"
        else -> throw IllegalArgumentException("Unknown crash scenario $scenario")
    }

    /** Runs inside the victim process; never returns normally once the hook blocks. */
    suspend fun run(scenario: String, repo: VaultRepository) {
        when (scenario) {
            SYNC_COMMIT -> {
                val books = repo.loadBookkeeping(scope)
                books.noteItemVersion("c", 1)
                books.noteItemLiveVersion("c", 1)
                books.noteKnownItemIds(listOf("a", "b", "c"))
                repo.commitServerSync(
                    scope = scope,
                    vaultKey = vaultKey,
                    verifiedItems = listOf(item("a", DELETE_BASE_VERSION), item("b", 1), item("c", 1)),
                    authenticatedTombstones = emptyMap(),
                    serverItemIds = setOf("a", "b", "c"),
                    books = books,
                    confirmedEpoch = 1,
                )
            }
            DELETE_CONFIRM -> repo.applyDeletionConfirmation(DELETE_OPERATION_ID, DELETE_SERVER_VERSION)
            SIGNING_COMPLETE -> repo.completeSigning(SIGN_OPERATION_ID, "crash-doc", "crash-hash", "https://verify/crash")
            else -> throw IllegalArgumentException("Unknown crash scenario $scenario")
        }
    }
}
