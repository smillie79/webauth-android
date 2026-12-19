package au.com.webauth.consistency

import au.com.webauth.BoundedIo
import au.com.webauth.VaultApiException
import au.com.webauth.VaultNetworkException
import org.json.JSONException
import java.io.IOException
import java.net.SocketTimeoutException

sealed class TransportFailure {
    data object NetworkUnavailable : TransportFailure()
    data object AuthenticationExpired : TransportFailure()
    data object AccessDenied : TransportFailure()
    data object NotFound : TransportFailure()
    data class Conflict(val code: String? = null) : TransportFailure()
    data class Validation(val code: String? = null) : TransportFailure()
    data object RateLimited : TransportFailure()
    data class ServerError(val status: Int) : TransportFailure()
    data object InvalidResponse : TransportFailure()
    data object ResponseTooLarge : TransportFailure()
    data object Cancelled : TransportFailure()
    data class Unknown(val detail: String? = null) : TransportFailure()
}

object TransportErrorClassifier {
    fun fromStatus(status: Int, errorCode: String? = null): TransportFailure = when (status) {
        401 -> TransportFailure.AuthenticationExpired
        403 -> TransportFailure.AccessDenied
        404 -> TransportFailure.NotFound
        409 -> TransportFailure.Conflict(errorCode)
        422 -> TransportFailure.Validation(errorCode)
        429 -> TransportFailure.RateLimited
        in 500..599 -> TransportFailure.ServerError(status)
        else -> TransportFailure.Unknown("HTTP $status")
    }

    fun fromThrowable(exc: Throwable): TransportFailure = when (exc) {
        is kotlinx.coroutines.CancellationException -> TransportFailure.Cancelled
        is VaultApiException -> fromStatus(exc.status)
        is BoundedIo.TooLargeException -> TransportFailure.ResponseTooLarge
        is VaultNetworkException -> TransportFailure.NetworkUnavailable
        is SocketTimeoutException -> TransportFailure.NetworkUnavailable
        is JSONException -> TransportFailure.InvalidResponse
        is IOException -> TransportFailure.NetworkUnavailable
        else -> TransportFailure.Unknown(exc.message)
    }
}
