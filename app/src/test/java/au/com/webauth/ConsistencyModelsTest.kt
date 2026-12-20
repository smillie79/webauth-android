package au.com.webauth

import au.com.webauth.consistency.DeletionState
import au.com.webauth.consistency.DeletionStateMachine
import au.com.webauth.consistency.DeliveryState
import au.com.webauth.consistency.DeliveryStateMachine
import au.com.webauth.consistency.DocumentRevisionPolicy
import au.com.webauth.consistency.ItemVersionDecision
import au.com.webauth.consistency.ItemVersionPolicy
import au.com.webauth.consistency.OperationIdempotency
import au.com.webauth.consistency.OperationPayload
import au.com.webauth.consistency.OperationRecoveryPolicy
import au.com.webauth.consistency.OperationScope
import au.com.webauth.consistency.OperationType
import au.com.webauth.consistency.PayloadBindingResult
import au.com.webauth.consistency.PublicationDecision
import au.com.webauth.consistency.RecoveryDecision
import au.com.webauth.consistency.RemoteOperationLookup
import au.com.webauth.consistency.SigningInputPolicy
import au.com.webauth.consistency.SigningState
import au.com.webauth.consistency.SigningStateMachine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ConsistencyModelsTest {
    private val scope = OperationScope("acct-1", "vault-1")

    @Test
    fun payloadBindingChangesWithDigestParametersOrBaseVersion() {
        val base = OperationPayload(
            scope = scope,
            type = OperationType.SIGN_DOCUMENT,
            objectId = "doc-1",
            contentDigests = mapOf("document" to "aaa", "photo" to "bbb"),
            parameters = mapOf("title" to "Lease", "location" to "Brisbane"),
            baseVersion = 3,
        )
        val sameDifferentOrder = base.copy(
            contentDigests = mapOf("photo" to "bbb", "document" to "aaa"),
            parameters = mapOf("location" to "Brisbane", "title" to "Lease"),
        )
        assertEquals(base.sha256Hex(), sameDifferentOrder.sha256Hex())

        assertNotEquals(base.sha256Hex(), base.copy(contentDigests = mapOf("document" to "changed", "photo" to "bbb")).sha256Hex())
        assertNotEquals(base.sha256Hex(), base.copy(parameters = mapOf("title" to "Other", "location" to "Brisbane")).sha256Hex())
        assertNotEquals(base.sha256Hex(), base.copy(baseVersion = 4).sha256Hex())
        assertNotEquals(base.sha256Hex(), base.copy(scope = OperationScope("acct-2", "vault-1")).sha256Hex())
        assertNotEquals(base.sha256Hex(), base.copy(type = OperationType.DELETE_ITEM).sha256Hex())
    }

    @Test
    fun sameOperationIdDifferentPayloadIsMismatch() {
        val first = OperationPayload(scope, OperationType.SIGN_DOCUMENT, "doc-1", mapOf("document" to "v1"), baseVersion = 1)
        val second = OperationPayload(scope, OperationType.SIGN_DOCUMENT, "doc-1", mapOf("document" to "v2"), baseVersion = 1)
        assertEquals(PayloadBindingResult.Match, OperationIdempotency.verify(first.sha256Hex(), first.sha256Hex()))
        assertEquals(PayloadBindingResult.Mismatch, OperationIdempotency.verify(first.sha256Hex(), second.sha256Hex()))
    }

    @Test
    fun deletionStateMachineHandlesRejectionRestorationAndQuarantine() {
        assertTrue(DeletionState.INTENT.requiresQuarantine)
        assertTrue(DeletionState.SUBMITTED.requiresQuarantine)
        assertTrue(DeletionState.RECONCILIATION_REQUIRED.requiresQuarantine)
        assertFalse(DeletionState.REJECTED.requiresQuarantine)
        assertFalse(DeletionState.CANCELLED.requiresQuarantine)
        assertTrue(DeletionStateMachine.canTransition(DeletionState.SUBMITTED, DeletionState.REJECTED))
        assertTrue(DeletionStateMachine.canTransition(DeletionState.SUBMITTED, DeletionState.RECONCILIATION_REQUIRED))
        assertTrue(DeletionStateMachine.canTransition(DeletionState.RECONCILIATION_REQUIRED, DeletionState.CONFIRMED))
        assertTrue(DeletionStateMachine.canTransition(DeletionState.CONFIRMED, DeletionState.RECONCILED))
        assertTrue(DeletionStateMachine.canTransition(DeletionState.REJECTED, DeletionState.RECONCILED))
        assertFalse(DeletionStateMachine.canTransition(DeletionState.RECONCILED, DeletionState.SUBMITTED))
        assertFalse(DeletionStateMachine.canTransition(DeletionState.REJECTED, DeletionState.CONFIRMED))
        assertTrue(DeletionStateMachine.canTransition(DeletionState.INTENT, DeletionState.CANCELLED))
        assertFalse(DeletionStateMachine.canTransition(DeletionState.SUBMITTED, DeletionState.CANCELLED))
        assertFalse(DeletionStateMachine.canTransition(DeletionState.RECONCILIATION_REQUIRED, DeletionState.CANCELLED))
        assertTrue(
            DeletionStateMachine.canTransition(
                DeletionState.SUBMITTED,
                DeletionState.CANCELLED,
                authoritativeCancellation = true,
            ),
        )
        assertTrue(
            DeletionStateMachine.canTransition(
                DeletionState.RECONCILIATION_REQUIRED,
                DeletionState.CANCELLED,
                authoritativeCancellation = true,
            ),
        )
    }

    @Test
    fun completedSigningAndDeliveryStatesNeverRegress() {
        assertFalse(SigningStateMachine.canTransition(SigningState.SIGNED, SigningState.PROCESSING))
        assertFalse(SigningStateMachine.canTransition(SigningState.SIGNED, SigningState.RECONCILIATION_REQUIRED))
        assertTrue(SigningStateMachine.canTransition(SigningState.PROCESSING, SigningState.SIGNED))
        assertTrue(SigningStateMachine.canTransition(SigningState.RECONCILIATION_REQUIRED, SigningState.SIGNED))
        assertTrue(SigningStateMachine.canTransition(SigningState.SIGNED, SigningState.SIGNED))
        assertTrue(SigningStateMachine.canTransition(SigningState.FAILED, SigningState.FAILED))
        assertTrue(SigningStateMachine.canTransition(SigningState.PREPARED, SigningState.PROCESSING))
        assertTrue(SigningStateMachine.canTransition(SigningState.PREPARED, SigningState.RECONCILIATION_REQUIRED))
        assertTrue(SigningStateMachine.canTransition(SigningState.PREPARED, SigningState.FAILED))
        assertFalse(SigningStateMachine.canTransition(SigningState.PREPARED, SigningState.SIGNED))
        assertTrue(SigningStateMachine.canTransition(SigningState.PROCESSING, SigningState.FAILED))
        assertTrue(SigningStateMachine.canTransition(SigningState.PROCESSING, SigningState.RECONCILIATION_REQUIRED))
        assertTrue(SigningStateMachine.canTransition(SigningState.RECONCILIATION_REQUIRED, SigningState.PROCESSING))
        assertTrue(SigningStateMachine.canTransition(SigningState.RECONCILIATION_REQUIRED, SigningState.FAILED))
        assertFalse(SigningStateMachine.canTransition(SigningState.FAILED, SigningState.RECONCILIATION_REQUIRED))

        assertFalse(DeliveryStateMachine.canTransition(DeliveryState.ACCEPTED, DeliveryState.SENDING))
        assertFalse(DeliveryStateMachine.canTransition(DeliveryState.ACCEPTED, DeliveryState.DELIVERY_UNKNOWN))
        assertTrue(DeliveryStateMachine.canTransition(DeliveryState.SENDING, DeliveryState.DELIVERY_UNKNOWN))
        assertTrue(DeliveryStateMachine.canTransition(DeliveryState.DELIVERY_UNKNOWN, DeliveryState.ACCEPTED))
        assertTrue(DeliveryStateMachine.canTransition(DeliveryState.DELIVERY_UNKNOWN, DeliveryState.FAILED))
    }

    @Test
    fun expiredOrUnknownOperationRequiresExplicitRecoveryAndNeverAutoResubmits() {
        for (lookup in listOf(
            RemoteOperationLookup.EXPIRED,
            RemoteOperationLookup.NOT_FOUND,
            RemoteOperationLookup.HISTORY_UNAVAILABLE,
        )) {
            val decision = OperationRecoveryPolicy.onLookup(lookup)
            assertTrue(decision is RecoveryDecision.ReconciliationRequired)
            assertFalse((decision as RecoveryDecision.ReconciliationRequired).autoResubmit)
        }
        assertEquals(RecoveryDecision.Known, OperationRecoveryPolicy.onLookup(RemoteOperationLookup.FOUND))
        assertTrue(OperationRecoveryPolicy.MIN_DEDUPE_RETENTION_DAYS >= 400)
    }

    @Test
    fun publicationRevisionPolicyKeepsNewestRevision() {
        assertEquals(PublicationDecision.Publish, DocumentRevisionPolicy.decide(null, 12, null, "d12"))
        assertEquals(PublicationDecision.Superseded, DocumentRevisionPolicy.decide(12, 11, "d12", "d11"))
        assertEquals(PublicationDecision.Publish, DocumentRevisionPolicy.decide(11, 12, "d11", "d12"))
        assertEquals(PublicationDecision.Idempotent, DocumentRevisionPolicy.decide(12, 12, "d12", "d12"))
        assertEquals(PublicationDecision.DigestConflict, DocumentRevisionPolicy.decide(12, 12, "d12", "other"))
    }

    @Test
    fun itemVersionPolicyOrdersVersionsAndDetectsContentConflicts() {
        assertEquals(ItemVersionDecision.APPLY_INCOMING, ItemVersionPolicy.decide(null, 1, false))
        assertEquals(ItemVersionDecision.APPLY_INCOMING, ItemVersionPolicy.decide(10, 12, false))
        assertEquals(ItemVersionDecision.PRESERVE_LOCAL_OLDER_INCOMING, ItemVersionPolicy.decide(12, 11, true))
        assertEquals(ItemVersionDecision.IDEMPOTENT, ItemVersionPolicy.decide(12, 12, true))
        assertEquals(ItemVersionDecision.CONFLICT_EQUAL_VERSION, ItemVersionPolicy.decide(12, 12, false))
    }

    @Test
    fun signingSelfieIsMandatoryAndNonEmpty() {
        val temp = Files.createTempFile("webauth-selfie-", ".jpg").toFile()
        try {
            temp.writeBytes(byteArrayOf(1, 2, 3))
            SigningInputPolicy.requireSelfie(temp)

            temp.writeBytes(ByteArray(0))
            val emptyError = runCatching { SigningInputPolicy.requireSelfie(temp) }.exceptionOrNull()
            assertEquals(SigningInputPolicy.MISSING_SELFIE_MESSAGE, emptyError?.message)

            val missing = File(temp.parentFile, "missing-${System.nanoTime()}.jpg")
            val missingError = runCatching { SigningInputPolicy.requireSelfie(missing) }.exceptionOrNull()
            assertEquals(SigningInputPolicy.MISSING_SELFIE_MESSAGE, missingError?.message)

            val nullError = runCatching { SigningInputPolicy.requireSelfie(null) }.exceptionOrNull()
            assertEquals(SigningInputPolicy.MISSING_SELFIE_MESSAGE, nullError?.message)
        } finally {
            temp.delete()
        }
    }
}
