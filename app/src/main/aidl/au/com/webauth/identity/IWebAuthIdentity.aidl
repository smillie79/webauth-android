package au.com.webauth.identity;

/**
 * Local, package-checked bridge from WebAuth to a companion app.
 *
 * Transaction 1 is the original CPD Points contract and must remain first.
 * Transactions 2 and 3 are additive; callers must tolerate an older WebAuth
 * that does not implement them.
 *
 * WebAuth validates the calling package and signing certificate on every call.
 * No method returns a session token, vault key, password, TOTP seed or raw
 * phone number.
 */
interface IWebAuthIdentity {
    String getServiceClaim(String service, String nonce);
    String getServiceIdentity(String service, String nonce);
    String syncServiceState(String service, String stateJson, String nonce);
}
