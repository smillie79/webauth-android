package au.com.webauth

/** Pure deduplication rule for push-token registration. */
object PushTokenPolicy {
    fun shouldRegister(candidate: String, lastRegistered: String?, inFlight: String?): Boolean =
        candidate.isNotBlank() && candidate != lastRegistered && candidate != inFlight
}
