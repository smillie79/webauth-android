package au.com.webauth

import au.com.webauth.data.AbsentItemClassifier
import au.com.webauth.data.AbsentItemEvidence
import au.com.webauth.data.ItemEquivalence
import au.com.webauth.data.VaultItemCodec
import au.com.webauth.data.VaultItemEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** JVM tests for review round 4: D-38, D-40, D-41 (P1-34, P1-36, P1-37, P2-23). */
class RemediationV4Test {
    private val key = ByteArray(32) { (it + 3).toByte() }

    @Before
    fun setUp() = LegacyVaultSource.resetForTest()

    @After
    fun tearDown() = LegacyVaultSource.resetForTest()

    // ---------------- D-38 / P1-34: absence is not deletion ----------------

    @Test
    fun reviewerScenario_liveItemMissingFromSnapshotIsNotDeleted() {
        // Last known live 10, highest observed 10, not in cache, never deleted.
        val evidence = AbsentItemClassifier.classify(
            itemId = "pw",
            legacyDeletedVersions = emptyMap(),
            legacyLiveVersions = mapOf("pw" to 10),
            confirmedJournalDeletedVersion = null,
        )
        assertEquals(AbsentItemEvidence.ReconciliationRequired(lastKnownLiveVersion = 10), evidence)
    }

    @Test
    fun legacyAuthenticatedTombstoneAboveLiveVersionIsDeletion() {
        val evidence = AbsentItemClassifier.classify(
            itemId = "pw",
            legacyDeletedVersions = mapOf("pw" to 11),
            legacyLiveVersions = mapOf("pw" to 10),
            confirmedJournalDeletedVersion = null,
        )
        assertEquals(
            AbsentItemEvidence.ConfirmedDeletion(11, 10, AbsentItemEvidence.Source.LEGACY_AUTHENTICATED_TOMBSTONE),
            evidence,
        )
    }

    @Test
    fun d49InterruptedEditHighWaterAboveLiveIsNeverDeletionEvidence() {
        // The reviewer's exact case: a successful edit interrupted between the
        // old separate item_versions and item_live_versions writes leaves
        // versions=11, live=10. With no explicit deletion record this must be
        // reconciliation-required so a legitimate v11 can return from the server.
        val evidence = AbsentItemClassifier.classify(
            itemId = "pw",
            legacyDeletedVersions = emptyMap(),
            legacyLiveVersions = mapOf("pw" to 10),
            confirmedJournalDeletedVersion = null,
            roomLiveVersion = 10,
        )
        assertEquals(AbsentItemEvidence.ReconciliationRequired(lastKnownLiveVersion = 10), evidence)
    }

    @Test
    fun installWithoutLiveTrackingNeverProducesDeletion() {
        val evidence = AbsentItemClassifier.classify(
            itemId = "pw",
            legacyDeletedVersions = emptyMap(),
            legacyLiveVersions = emptyMap(),
            confirmedJournalDeletedVersion = null,
            roomLiveVersion = 7,
        )
        assertTrue(evidence is AbsentItemEvidence.ReconciliationRequired)
    }

    @Test
    fun confirmedJournalDeletionIsDeletion() {
        val evidence = AbsentItemClassifier.classify(
            itemId = "pw",
            legacyDeletedVersions = emptyMap(),
            legacyLiveVersions = mapOf("pw" to 10),
            confirmedJournalDeletedVersion = 12,
        )
        assertEquals(
            AbsentItemEvidence.ConfirmedDeletion(12, 10, AbsentItemEvidence.Source.DELETION_JOURNAL),
            evidence,
        )
    }

    @Test
    fun journalVersionNotAboveLiveIsNotTrusted() {
        val evidence = AbsentItemClassifier.classify(
            itemId = "pw",
            legacyDeletedVersions = emptyMap(),
            legacyLiveVersions = mapOf("pw" to 10),
            confirmedJournalDeletedVersion = 10,
        )
        assertTrue(evidence is AbsentItemEvidence.ReconciliationRequired)
    }

    // ---------------- D-41 / P2-23: re-encryption is not a conflict ----------------

    private fun entityFor(item: VaultItem): VaultItemEntity {
        val (ciphertext, nonce) = VaultItemCodec.encrypt(item, key)
        return VaultItemEntity(
            accountId = "acct",
            vaultId = "vault",
            itemId = item.id,
            type = item.type,
            ciphertext = ciphertext,
            nonce = nonce,
            format = VaultItemCodec.LOCAL_FORMAT,
            version = item.version,
            folder = item.folder,
            updatedAt = 1L,
        )
    }

    private val sample = VaultItem(
        id = "pw", title = "Bank", username = "ian", password = "s3cret",
        url = "https://bank.example", notes = "", version = 4,
    )

    @Test
    fun independentlyReEncryptedIdenticalItemIsEquivalent() {
        val first = entityFor(sample)
        val second = entityFor(sample)
        assertNotEquals(first.nonce, second.nonce)
        assertTrue(ItemEquivalence.sameStoredContent(first, second, key))
        // Without the key only byte-identical copies are equivalent.
        assertFalse(ItemEquivalence.sameStoredContent(first, second, null))
        assertTrue(ItemEquivalence.sameStoredContent(first, first.copy(), null))
    }

    @Test
    fun genuineSameVersionDifferenceIsStillAConflict() {
        val first = entityFor(sample)
        val changed = entityFor(sample.copy(password = "different"))
        assertFalse(ItemEquivalence.sameStoredContent(first, changed, key))
    }

    @Test
    fun tamperedCiphertextIsNeverEquivalent() {
        val first = entityFor(sample)
        val tampered = entityFor(sample).let {
            val flipped = if (it.ciphertext.first() == 'A') 'B' else 'A'
            it.copy(ciphertext = flipped + it.ciphertext.drop(1))
        }
        assertFalse(ItemEquivalence.sameStoredContent(first, tampered, key))
    }

    // ---------------- D-40 / P1-36, P1-37: exclusive cutover ----------------

    private fun startWriter(ran: AtomicBoolean, error: AtomicReference<Throwable?>, done: CountDownLatch) =
        Thread {
            try {
                LegacyVaultSource.mutate { ran.set(true) }
            } catch (t: Throwable) {
                error.set(t)
            } finally {
                done.countDown()
            }
        }.apply { start() }

    @Test
    fun legacyWriteDuringCutoverIsRedirectedWhenRoomBecomesAuthoritative() {
        val ticket = LegacyVaultSource.beginCutover()
        val ran = AtomicBoolean(false)
        val error = AtomicReference<Throwable?>(null)
        val done = CountDownLatch(1)
        startWriter(ran, error, done)

        // The writer must be held back while the cutover runs.
        assertFalse(done.await(200, TimeUnit.MILLISECONDS))
        assertTrue(LegacyVaultSource.isHeldBy(ticket))

        LegacyVaultSource.endCutover(ticket, roomNowAuthoritative = true)
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertFalse("Write must not land in retired legacy storage", ran.get())
        assertTrue(error.get() is LegacyStoreRetiredException)
    }

    @Test
    fun legacyWriteDuringFailedCutoverIsIncludedAfterRelease() {
        val ticket = LegacyVaultSource.beginCutover()
        val before = LegacyVaultSource.currentRevision()
        val ran = AtomicBoolean(false)
        val error = AtomicReference<Throwable?>(null)
        val done = CountDownLatch(1)
        startWriter(ran, error, done)
        assertFalse(done.await(200, TimeUnit.MILLISECONDS))

        LegacyVaultSource.endCutover(ticket, roomNowAuthoritative = false)
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertTrue(ran.get())
        assertEquals(null, error.get())
        assertEquals(before + 1, LegacyVaultSource.currentRevision())
    }

    @Test
    fun staleOrReleasedTicketIsRejected() {
        val ticket = LegacyVaultSource.beginCutover()
        LegacyVaultSource.endCutover(ticket, roomNowAuthoritative = false)
        assertFalse(LegacyVaultSource.isHeldBy(ticket))
    }

    @Test
    fun onlyOneCutoverAtATime() {
        LegacyVaultSource.beginCutover()
        val second = runCatching { LegacyVaultSource.beginCutover() }
        assertTrue(second.isFailure)
    }

    @Test
    fun writerGivesUpAfterTimeoutInsteadOfHangingForever() {
        LegacyVaultSource.writeWaitMillis = 50
        LegacyVaultSource.beginCutover()
        val result = runCatching { LegacyVaultSource.mutate { Unit } }
        assertTrue(result.exceptionOrNull() is LegacyWriteTimeoutException)
    }

    @Test
    fun clearStillWorksAfterRetirementSoCleanupCanFinish() {
        LegacyVaultSource.markRetired()
        assertTrue(runCatching { LegacyVaultSource.mutate { Unit } }.exceptionOrNull() is LegacyStoreRetiredException)
        assertEquals("cleared", LegacyVaultSource.clear { "cleared" })
    }
}
