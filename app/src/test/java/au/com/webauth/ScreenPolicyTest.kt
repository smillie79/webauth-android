package au.com.webauth

import au.com.webauth.consistency.DownloadRevisionPolicy
import au.com.webauth.consistency.SyncScreenPolicy
import au.com.webauth.consistency.SyncScreenPolicy.TombstoneVerdict
import au.com.webauth.data.ScreenFeedback
import au.com.webauth.data.ScreenFeedbackPolicy
import au.com.webauth.data.SignResponse
import au.com.webauth.data.SigningOutcomeMessages
import au.com.webauth.data.VaultRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Screen refactor: decisions moved out of VaultFragment and DocumentsActivity. */
class ScreenPolicyTest {

    // ---------------- SyncScreenPolicy: tombstones ----------------

    @Test
    fun legacyTombstonesNeedNoDecryptionButFormatTwoDoes() {
        assertFalse(SyncScreenPolicy.tombstoneNeedsDecryption(1, true))
        assertFalse(SyncScreenPolicy.tombstoneNeedsDecryption(2, false))
        assertTrue(SyncScreenPolicy.tombstoneNeedsDecryption(2, true))
    }

    @Test
    fun onlyAFormatTwoTombstoneThatSaysDeletedAuthenticates() {
        assertTrue(SyncScreenPolicy.decryptedTombstoneAuthenticates(2, true))
        assertFalse(SyncScreenPolicy.decryptedTombstoneAuthenticates(2, false))
        assertFalse(SyncScreenPolicy.decryptedTombstoneAuthenticates(1, true))
    }

    @Test
    fun tombstoneIsRecordedOnlyWhenAuthenticatedAndAboveLastLive() {
        assertEquals(TombstoneVerdict.RECORD, SyncScreenPolicy.classifyTombstone(true, 4, 5))
        assertEquals(TombstoneVerdict.RECORD, SyncScreenPolicy.classifyTombstone(true, 0, 1))
        assertEquals(TombstoneVerdict.INTEGRITY_ISSUE, SyncScreenPolicy.classifyTombstone(false, 4, 5))
        // Injection: a tombstone at or below the last live version.
        assertEquals(TombstoneVerdict.INTEGRITY_ISSUE, SyncScreenPolicy.classifyTombstone(true, 5, 5))
        assertEquals(TombstoneVerdict.INTEGRITY_ISSUE, SyncScreenPolicy.classifyTombstone(true, 5, 3))
    }

    // ---------------- SyncScreenPolicy: rollback, migration, merge ----------------

    @Test
    fun servedVersionBelowHighWaterIsRollback() {
        assertTrue(SyncScreenPolicy.isRollback(3, 4))
        assertFalse(SyncScreenPolicy.isRollback(4, 4))
        assertFalse(SyncScreenPolicy.isRollback(5, 4))
    }

    @Test
    fun migrateOnlyUnknownV1ItemsOnADeviceWithAFloor() {
        assertTrue(SyncScreenPolicy.needsFormatMigration(knownV2 = false, decodedFormat = 1, canAutoMigrate = true))
        assertFalse(SyncScreenPolicy.needsFormatMigration(knownV2 = true, decodedFormat = 1, canAutoMigrate = true))
        assertFalse(SyncScreenPolicy.needsFormatMigration(knownV2 = false, decodedFormat = 2, canAutoMigrate = true))
        assertFalse(SyncScreenPolicy.needsFormatMigration(knownV2 = false, decodedFormat = 1, canAutoMigrate = false))
        assertTrue(SyncScreenPolicy.needsFormatMigration(knownV2 = false, decodedFormat = null, canAutoMigrate = true))
    }

    @Test
    fun unverifiedItemsKeepTheirLastGoodCopyAndVerifiedItemsWin() {
        val verified = listOf("a" to 2, "b" to 1)
        val lastGood = listOf("a" to 1, "c" to 1, "d" to 1)
        val merged = SyncScreenPolicy.mergeWithLastGood(verified, lastGood, setOf("a", "c", "x")) { it.first }
        assertEquals(listOf("a" to 2, "b" to 1, "c" to 1), merged)
        assertEquals(verified, SyncScreenPolicy.mergeWithLastGood(verified, lastGood, emptySet()) { it.first })
    }

    // ---------------- SyncScreenPolicy: status text ----------------

    @Test
    fun plainSyncSummary() {
        val s = SyncScreenPolicy.SyncSummary(visibleCount = 3)
        assertEquals("Synced · 3 items", SyncScreenPolicy.summaryText(s))
        assertFalse(SyncScreenPolicy.summaryIsWarning(s))
    }

    @Test
    fun fullSyncSummaryKeepsTheOriginalOrderAndWording() {
        val s = SyncScreenPolicy.SyncSummary(
            visibleCount = 9, migrated = 2, migrationFailed = 1, unverified = 1,
            migrationNote = "snapshot verified", storageNote = "local store upgraded",
            conflicts = 1, awaitingServerCheck = 2, pendingDeletions = 1,
            cacheRebuilt = true, saveFailed = true, saveFailureDetail = "disk full",
        )
        assertEquals(
            "Synced · 9 items · migrated 2 legacy · 1 kept at v1 · 1 not verified · snapshot verified · " +
                "local store upgraded · 1 in conflict · 2 awaiting server check · 1 deletion(s) awaiting confirmation · " +
                "local cache rebuilt · local cache not saved: disk full",
            SyncScreenPolicy.summaryText(s),
        )
        assertTrue(SyncScreenPolicy.summaryIsWarning(s))
    }

    @Test
    fun blankSaveFailureDetailIsOmitted() {
        val s = SyncScreenPolicy.SyncSummary(visibleCount = 1, saveFailed = true, saveFailureDetail = " ")
        assertEquals("Synced · 1 items · local cache not saved", SyncScreenPolicy.summaryText(s))
    }

    @Test
    fun offlineText() {
        assertEquals("Offline · showing cached items", SyncScreenPolicy.offlineText(null))
        assertEquals("note · offline · showing cached items", SyncScreenPolicy.offlineText("note"))
    }

    // ---------------- DownloadRevisionPolicy (D-26) ----------------

    @Test
    fun downloadRevisionChecks() {
        assertEquals(DownloadRevisionPolicy.Verdict.Missing, DownloadRevisionPolicy.check(3, null))
        assertEquals(DownloadRevisionPolicy.Verdict.Invalid, DownloadRevisionPolicy.check(3, 0))
        assertEquals(DownloadRevisionPolicy.Verdict.OlderThanList, DownloadRevisionPolicy.check(3, 2))
        assertEquals(DownloadRevisionPolicy.Verdict.Publish(3), DownloadRevisionPolicy.check(3, 3))
        assertEquals(DownloadRevisionPolicy.Verdict.Publish(4), DownloadRevisionPolicy.check(3, 4))
        // A list without revisions (older server) imposes no lower bound.
        assertEquals(DownloadRevisionPolicy.Verdict.Publish(1), DownloadRevisionPolicy.check(0, 1))
        assertNull(DownloadRevisionPolicy.message(DownloadRevisionPolicy.Verdict.Publish(1)))
        assertTrue(DownloadRevisionPolicy.message(DownloadRevisionPolicy.Verdict.OlderThanList)!!.contains("Refresh"))
    }

    // ---------------- ScreenFeedbackPolicy: deletes ----------------

    @Test
    fun deleteOutcomesNeverClaimCompletionUnlessDeleted() {
        assertEquals(ScreenFeedback.Refresh, ScreenFeedbackPolicy.forDelete(VaultRepository.DurableDeleteResult.Deleted(5)))
        val pending = ScreenFeedbackPolicy.forDelete(VaultRepository.DurableDeleteResult.Pending("timeout")) as ScreenFeedback.Status
        assertTrue(pending.warning)
        assertTrue(pending.text.contains("stays hidden"))
        val accepted = ScreenFeedbackPolicy.forDelete(
            VaultRepository.DurableDeleteResult.ServerAcceptedPersistencePending(5, "Server accepted."),
        ) as ScreenFeedback.Status
        assertTrue(accepted.warning)
        assertTrue(accepted.text.endsWith("It will retry on the next sync."))
        assertTrue((ScreenFeedbackPolicy.forDelete(VaultRepository.DurableDeleteResult.LocalPersistencePending("x")) as ScreenFeedback.Status).warning)
        assertEquals(
            ScreenFeedback.Toast("Not deleted: changed elsewhere"),
            ScreenFeedbackPolicy.forDelete(VaultRepository.DurableDeleteResult.Rejected(409, "changed elsewhere")),
        )
        assertEquals(ScreenFeedback.Toast("busy"), ScreenFeedbackPolicy.forDelete(VaultRepository.DurableDeleteResult.NotStarted("busy")))
    }

    // ---------------- ScreenFeedbackPolicy: signing (D-46, D-48, Q-3) ----------------

    private fun response(emailed: Boolean?, state: String? = null) = SignResponse("d", "h", "u", emailed, state)

    @Test
    fun signedWordingFollowsServerDeliveryEvidence() {
        val queued = ScreenFeedbackPolicy.forSigning(VaultRepository.DurableSignResult.Signed(response(null, "QUEUED"))) as ScreenFeedback.Toast
        assertEquals(SigningOutcomeMessages.signed(null, "QUEUED"), queued.text)
        assertTrue(queued.thenRefresh)
    }

    @Test
    fun acceptedButUnconfirmedIsNeverCalledSigned() {
        val noResult = ScreenFeedbackPolicy.forSigning(VaultRepository.DurableSignResult.AcceptedWithoutResult(response(true))) as ScreenFeedback.Toast
        assertFalse(noResult.text.startsWith("Signed"))
        val pending = ScreenFeedbackPolicy.forSigning(
            VaultRepository.DurableSignResult.ServerAcceptedPersistencePending(response(true), "x"),
        ) as ScreenFeedback.Status
        assertFalse(pending.text.startsWith("Signed"))
        assertTrue(pending.keepOnRefresh)
        assertEquals(SigningOutcomeMessages.ACCEPTED_AWAITING_CONFIRMATION, pending.alsoToast)
    }

    @Test
    fun unknownOutcomeWarningSurvivesTheListRefresh() {
        val unknown = ScreenFeedbackPolicy.forSigning(VaultRepository.DurableSignResult.Unknown("reset")) as ScreenFeedback.Status
        assertTrue(unknown.warning)
        assertTrue(unknown.refresh)
        assertTrue("Q-3: the refresh must not replace the warning", unknown.keepOnRefresh)
        assertTrue(unknown.text.contains("not be retried automatically"))
    }

    @Test
    fun refusedAndNotStartedDoNotRefresh() {
        val refused = ScreenFeedbackPolicy.forSigning(VaultRepository.DurableSignResult.Refused(422, "photo missing")) as ScreenFeedback.Status
        assertTrue(refused.warning)
        assertFalse(refused.refresh)
        val notStarted = ScreenFeedbackPolicy.forSigning(VaultRepository.DurableSignResult.NotStarted("No record.")) as ScreenFeedback.Status
        assertEquals("No record. Nothing was sent.", notStarted.text)
        val local = ScreenFeedbackPolicy.forSigning(VaultRepository.DurableSignResult.LocalPersistencePending("x")) as ScreenFeedback.Status
        assertTrue(local.keepOnRefresh)
    }

    // ---------------- ScreenFeedbackPolicy: publication ----------------

    @Test
    fun publicationOutcomes() {
        assertNull(ScreenFeedbackPolicy.forPublication(VaultRepository.PublicationResult.Published))
        assertNull(ScreenFeedbackPolicy.forPublication(VaultRepository.PublicationResult.Idempotent))
        assertTrue(ScreenFeedbackPolicy.forPublication(VaultRepository.PublicationResult.Superseded) is ScreenFeedback.Toast)
        assertTrue(ScreenFeedbackPolicy.forPublication(VaultRepository.PublicationResult.DigestConflict) is ScreenFeedback.Toast)
        val failed = ScreenFeedbackPolicy.forPublication(
            VaultRepository.PublicationResult.PersistenceFailed(IllegalStateException("db closed")),
        ) as ScreenFeedback.Status
        assertTrue(failed.warning)
        assertEquals("db closed", failed.text)
    }
}
