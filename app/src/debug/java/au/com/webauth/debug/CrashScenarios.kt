package au.com.webauth.debug

import android.content.Context
import au.com.webauth.DocumentFileStore
import au.com.webauth.VaultCache
import au.com.webauth.VaultItem
import au.com.webauth.VaultPrefs
import au.com.webauth.consistency.OperationScope
import au.com.webauth.data.FileDigest
import au.com.webauth.data.LegacyVaultMigrationCoordinator
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.VaultScopeIdentity
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * D-23 (debug builds only): the operations a test kills a process in the
 * middle of. Shared by the victim service and the instrumentation test so
 * both sides agree on keys, ids and the commit point to stop at.
 */
object CrashScenarios {
    const val SYNC_COMMIT = "sync_commit"
    const val DELETE_CONFIRM = "delete_confirm"
    const val SIGNING_COMPLETE = "signing_complete"
    const val DOCUMENT_PUBLISH = "document_publish"
    const val LEGACY_IMPORT = "legacy_import"
    const val LEGACY_CUTOVER = "legacy_cutover"
    const val EMAIL = "crash@example.test"

    const val EXTRA_DB = "db"
    const val EXTRA_SCENARIO = "scenario"
    const val EXTRA_MARKER = "marker"
    const val PROCESS_SUFFIX = ":crashvictim"

    const val DELETE_OPERATION_ID = "crash-delete-op"
    const val DELETE_ITEM_ID = "a"
    const val DELETE_BASE_VERSION = 4
    const val DELETE_SERVER_VERSION = 5
    const val SIGN_OPERATION_ID = "crash-sign-op"
    const val DOCUMENT_ID = "crash-document-1"

    val vaultKey: ByteArray = ByteArray(32) { (it * 7 + 3).toByte() }
    val scope: OperationScope = VaultScopeIdentity.forVault(EMAIL, vaultKey)!!
    val publicationScope: OperationScope = VaultScopeIdentity.forSigning(EMAIL)!!

    fun publicationContent(revision: Int): String = "revision-$revision"

    fun publicationFile(context: Context, revision: Int): File =
        DocumentFileStore(context).publishedDocumentFile(publicationScope, DOCUMENT_ID, revision)

    fun item(id: String, version: Int) = VaultItem(
        id = id, type = "login", title = "Crash $id", username = "u-$id", password = "p-$id",
        url = "https://$id.example", notes = "", version = version, folder = "Firm",
    )

    /** The repository commit point (fault hook kind) each scenario stops at. */
    fun commitPoint(scenario: String): String = when (scenario) {
        SYNC_COMMIT -> "server_sync_commit"
        DELETE_CONFIRM -> "deletion_confirm"
        SIGNING_COMPLETE -> "signing_complete"
        DOCUMENT_PUBLISH -> "document_publish"
        LEGACY_IMPORT -> "legacy_migration"
        LEGACY_CUTOVER -> "legacy_cutover"
        else -> throw IllegalArgumentException("Unknown crash scenario $scenario")
    }

    /** The legacy migration coordinator over this process's own view of the legacy stores. */
    fun coordinator(context: Context, repo: VaultRepository) =
        LegacyVaultMigrationCoordinator(repo, VaultCache(context), VaultPrefs(context))

    /** Runs inside the victim process; never returns normally once the hook blocks. */
    suspend fun run(scenario: String, repo: VaultRepository, context: Context) {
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
            DOCUMENT_PUBLISH -> {
                val target = publicationFile(context, 2)
                val staged = File(target.parentFile, ".stage-${UUID.randomUUID()}.part")
                staged.parentFile?.mkdirs()
                staged.writeText(publicationContent(2))
                val digest = FileDigest.sha256Hex(staged)
                try {
                    repo.publishDownloadedDocument(
                        scope = publicationScope,
                        documentId = DOCUMENT_ID,
                        revision = 2,
                        authoritativeRevision = 2,
                        digest = digest,
                        localPath = target.path,
                    ) {
                        try {
                            Files.move(
                                staged.toPath(),
                                target.toPath(),
                                StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING,
                            )
                        } catch (_: AtomicMoveNotSupportedException) {
                            Files.move(
                                staged.toPath(),
                                target.toPath(),
                                StandardCopyOption.REPLACE_EXISTING,
                            )
                        }
                    }
                } finally {
                    if (staged.exists()) staged.delete()
                }
            }
            // Legacy stores (SharedPreferences) are read from disk by this fresh process.
            LEGACY_IMPORT -> coordinator(context, repo).ensureMigrated(vaultKey)
            LEGACY_CUTOVER -> coordinator(context, repo).performFinalCutover(vaultKey)
            else -> throw IllegalArgumentException("Unknown crash scenario $scenario")
        }
    }
}
