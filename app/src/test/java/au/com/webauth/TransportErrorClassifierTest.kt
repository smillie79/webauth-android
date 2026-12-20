package au.com.webauth

import au.com.webauth.consistency.TransportErrorClassifier
import au.com.webauth.consistency.TransportFailure
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class TransportErrorClassifierTest {
    @Test
    fun statusesMapToDistinctFailureClasses() {
        assertEquals(TransportFailure.AuthenticationExpired, TransportErrorClassifier.fromStatus(401))
        assertEquals(TransportFailure.AccessDenied, TransportErrorClassifier.fromStatus(403))
        assertEquals(TransportFailure.NotFound, TransportErrorClassifier.fromStatus(404))
        assertEquals(TransportFailure.Conflict("operation_payload_mismatch"), TransportErrorClassifier.fromStatus(409, "operation_payload_mismatch"))
        assertEquals(TransportFailure.Validation("missing_selfie"), TransportErrorClassifier.fromStatus(422, "missing_selfie"))
        assertEquals(TransportFailure.RateLimited, TransportErrorClassifier.fromStatus(429))
        assertEquals(TransportFailure.ServerError(503), TransportErrorClassifier.fromStatus(503))
    }

    @Test
    fun oversizedResponseIsNeverClassifiedAsNetworkFailure() {
        val tooLarge = BoundedIo.TooLargeException(BoundedIo.MAX_JSON_BYTES)
        assertEquals(TransportFailure.ResponseTooLarge, TransportErrorClassifier.fromThrowable(tooLarge))
        assertTrue(TransportErrorClassifier.fromThrowable(tooLarge) !is TransportFailure.NetworkUnavailable)
    }

    @Test
    fun ioAndApiExceptionsAreClassifiedCorrectly() {
        assertEquals(TransportFailure.NetworkUnavailable, TransportErrorClassifier.fromThrowable(IOException("network")))
        assertEquals(TransportFailure.NetworkUnavailable, TransportErrorClassifier.fromThrowable(SocketTimeoutException("timeout")))
        assertEquals(TransportFailure.AuthenticationExpired, TransportErrorClassifier.fromThrowable(VaultApiException(401, "expired")))
        assertEquals(TransportFailure.Validation(null), TransportErrorClassifier.fromThrowable(VaultApiException(422, "bad")))
        assertEquals(TransportFailure.Cancelled, TransportErrorClassifier.fromThrowable(CancellationException("cancelled")))
        assertEquals(TransportFailure.NetworkUnavailable, TransportErrorClassifier.fromThrowable(VaultNetworkException("offline")))
        assertEquals(TransportFailure.InvalidResponse, TransportErrorClassifier.fromThrowable(org.json.JSONException("bad json")))
        assertEquals(TransportFailure.Unknown("boom"), TransportErrorClassifier.fromThrowable(RuntimeException("boom")))
        assertEquals(TransportFailure.Unknown("HTTP 418"), TransportErrorClassifier.fromStatus(418))
    }
}
