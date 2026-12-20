package au.com.webauth

import org.json.JSONArray
import org.json.JSONObject
import au.com.webauth.consistency.SigningInputPolicy
import au.com.webauth.io.AtomicFiles
import au.com.webauth.io.DocumentValidation
import au.com.webauth.io.DocumentValidationException
import au.com.webauth.io.AtomicReplaceUnavailableException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.nio.charset.StandardCharsets
import java.util.Base64

class VaultApiException(val status: Int, message: String) : Exception(message)

class VaultNetworkException(
    message: String = "Can't reach the WebAuth server. Check your connection and try again.",
) : Exception(message)

data class LinkLookup(
    val deviceName: String,
    val purpose: String,
    val service: String,
    val serviceLabel: String,
    /** Address the browser asked from; blank when an older server did not say. */
    val requestedFrom: String = "",
    /** Seconds since the browser asked, or -1 when unknown. */
    val requestedSecondsAgo: Int = -1,
)

data class LinkRequestInfo(
    val status: String,
    val service: String,
    val serviceLabel: String,
    val host: String,
    val deviceName: String,
    val requestedFrom: String,
    val requestedSecondsAgo: Int,
    val expiresIn: Int,
)

data class EnrolledDevice(
    val deviceToken: String?,
    val deviceId: Int,
    val email: String,
    val accountExists: Boolean,
)

data class DeviceAuth(val deviceId: Int)

data class RemoteAccount(
    val exists: Boolean,
    val email: String,
    val kdfConfig: KdfConfig?,
    val hasRecovery: Boolean,
    val deviceId: Int = 0,
    val vaultEpoch: Int = 0,
    val wrappedVkSha256: String = "",
)

data class ItemRotation(
    val item: RemoteItem,
    val ciphertext: ByteArray,
    val nonce: ByteArray,
)

data class DocumentIdentity(
    val tier: String,
    val verified: Boolean,
    val name: String,
    val firm: String,
    val juris: String,
    val status: String,
)

data class DocumentList(
    val documents: List<DocumentSummary>,
    val identity: DocumentIdentity?,
)

data class DocumentSummary(
    val id: String,
    val title: String,
    val filename: String,
    val status: String,
    val signatureType: String,
    val signatureTime: String?,
    val verifyUrl: String,
    val emailSentAt: String?,
    val deliveryStatus: String,
    val identityTier: String,
    val verifiedName: String,
    val verifiedFirm: String,
    val signatureLevel: String,
    val selfieCaptured: Boolean,
    /** D-26: authoritative monotonic revision supplied by the server. */
    val revision: Int = 0,
)

data class DownloadedDocument(
    val file: File,
    val revision: Int?,
    val serverSha256: String?,
)

data class DocumentShare(
    val id: String,
    val documentId: String,
    val documentTitle: String,
    val ownerEmail: String,
    val recipientEmail: String,
    val shareType: String,
    val shareLabel: String,
    val register: String,
    val registerLabel: String,
    val claimedBy: String,
    val claimedAt: String?,
    val claimedDevice: String,
    val firstAccessAt: String?,
    val lastAccessAt: String?,
    val accessCount: Int,
    val state: String,
    val stateReason: String,
    val senderNote: String,
    val createdAt: String?,
    val expiresAt: String?,
    val maxDownloads: Int,
    val downloadCount: Int,
    val remainingDownloads: Int,
    val revokedAt: String?,
)

data class UnlockedAccount(
    val wrappedVaultKey: ByteArray,
    val wrappedVaultKeyNonce: ByteArray,
    val vaultEpoch: Int = 0,
)

data class RecoveryMaterial(
    val wrappedVaultKey: ByteArray,
    val wrappedVaultKeyNonce: ByteArray,
    val ticket: String,
    val vaultEpoch: Int = 0,
)

data class RemoteItem(
    val id: String,
    val type: String = "login",
    val format: Int = 1,
    val ciphertext: ByteArray,
    val nonce: ByteArray,
    val version: Int,
    val deleted: Boolean,
)

data class MailLinkStatus(val linked: Boolean, val mailbox: String)

data class PortInfo(
    val name: String,
    val port: Int,
    val mode: String,
    val alwaysOn: Boolean,
    val temporary: Boolean,
)

data class DeviceInfo(
    val id: Int,
    val name: String,
    val lastSeen: String,
    val disabled: Boolean,
    val isCurrent: Boolean,
    val pendingCommands: Int,
    val latitude: Double?,
    val longitude: Double?,
    val accuracy: Double?,
    val recordedAt: String?,
)

data class VaultItem(
    val id: String,
    val type: String = "login",
    val title: String,
    val username: String,
    val password: String,
    val url: String,
    val notes: String,
    val version: Int,
    val folder: String = "Firm",
) {
    fun toJson(): String = JSONObject()
        .put("type", type)
        .put("title", title)
        .put("username", username)
        .put("password", password)
        .put("url", url)
        .put("notes", notes)
        .put("folder", folder)
        .toString()

    companion object {
        fun fromJson(id: String, version: Int, json: String): VaultItem {
            val obj = JSONObject(json)
            return VaultItem(
                id = id,
                type = obj.optString("type", "login"),
                title = obj.optString("title"),
                username = obj.optString("username"),
                password = obj.optString("password"),
                url = obj.optString("url"),
                notes = obj.optString("notes"),
                version = version,
                folder = obj.optString("folder", "Firm"),
            )
        }
    }
}

object VaultApi {
    const val BASE_URL = "https://auth.webauth.com.au/vault-api"

    /**
     * Production endpoint by default. Instrumentation tests point this at a
     * local in-process HTTP server; debug builds permit cleartext so the test
     * server can run on 127.0.0.1 without weakening release transport security.
     */
    @Volatile
    var baseUrl: String = BASE_URL

    var deviceAuth: DeviceAuth? = null
        private set

    fun setDeviceId(deviceId: Int) {
        deviceAuth = if (deviceId > 0) DeviceAuth(deviceId) else null
    }

    fun enroll(code: String, deviceName: String): EnrolledDevice {
        val body = JSONObject()
            .put("code", code)
            .put("device_name", deviceName)
            .put("public_key", DeviceSigner.publicKeyBase64())
        val response = request("POST", "/v1/devices/enroll", null, body)
        val deviceId = response.optInt("device_id", 0)
        if (deviceId > 0) setDeviceId(deviceId)
        return EnrolledDevice(
            deviceToken = if (response.has("device_token")) response.getString("device_token") else null,
            deviceId = deviceId,
            email = response.getString("email"),
            accountExists = response.getBoolean("account_exists"),
        )
    }

    /** Upgrade a legacy bearer-paired device to a Keystore-bound signed device. */
    fun registerDeviceKey(token: String): Int {
        val body = JSONObject().put("public_key", DeviceSigner.publicKeyBase64())
        val response = request("POST", "/v1/devices/register-key", token, body)
        val deviceId = response.getInt("device_id")
        setDeviceId(deviceId)
        return deviceId
    }

    fun getAccount(token: String): RemoteAccount {
        val response = request("GET", "/v1/account", token, null)
        val exists = response.optBoolean("exists", false)
        val config = if (exists) {
            val params = response.getJSONObject("kdf_params")
            KdfConfig(
                salt = Base64.getDecoder().decode(response.getString("kdf_salt")),
                memoryKib = params.optInt("memory_kib", 65_536),
                iterations = params.optInt("iterations", 3),
                parallelism = params.optInt("parallelism", 1),
                hashLen = params.optInt("hash_len", 32),
            )
        } else null
        config?.validate()
        val account = RemoteAccount(
            exists = exists,
            email = response.optString("email"),
            kdfConfig = config,
            hasRecovery = response.optBoolean("has_recovery", false),
            deviceId = response.optInt("device_id", 0),
            vaultEpoch = response.optInt("vault_epoch", 0),
            wrappedVkSha256 = response.optString("wrapped_vk_sha256", ""),
        )
        return account
    }

    fun createAccount(
        token: String,
        config: KdfConfig,
        authToken: ByteArray,
        wrappedVaultKey: ByteArray,
        wrappedVaultKeyNonce: ByteArray,
    ) {
        val body = JSONObject()
            .put("kdf_salt", VaultCrypto.b64(config.salt))
            .put("kdf_params", JSONObject(config.toJson()))
            .put("auth_token", VaultCrypto.b64(authToken))
            .put("wrapped_vk", VaultCrypto.b64(wrappedVaultKey))
            .put("wrapped_vk_nonce", VaultCrypto.b64(wrappedVaultKeyNonce))
        request("POST", "/v1/account", token, body)
    }

    fun setRecovery(
        token: String,
        authToken: ByteArray,
        recoveryProof: ByteArray,
        wrappedVaultKey: ByteArray,
        wrappedVaultKeyNonce: ByteArray,
        epoch: Int,
    ) {
        val body = JSONObject()
            .put("auth_token", VaultCrypto.b64(authToken))
            .put("recovery_proof", VaultCrypto.b64(recoveryProof))
            .put("recovery_wrapped_vk", VaultCrypto.b64(wrappedVaultKey))
            .put("recovery_wrapped_vk_nonce", VaultCrypto.b64(wrappedVaultKeyNonce))
        request("POST", "/v1/account/recovery", token, body)
    }

    fun recover(token: String, recoveryProof: ByteArray): RecoveryMaterial {
        val body = JSONObject().put("recovery_proof", VaultCrypto.b64(recoveryProof))
        val response = request("POST", "/v1/account/recover", token, body)
        return RecoveryMaterial(
            wrappedVaultKey = VaultCrypto.unb64(response.getString("wrapped_vk")),
            wrappedVaultKeyNonce = VaultCrypto.unb64(response.getString("wrapped_vk_nonce")),
            ticket = response.getString("recovery_ticket"),
            vaultEpoch = response.optInt("vault_epoch", 0),
        )
    }

    fun rewrap(
        token: String,
        recoveryTicket: String,
        newRecoveryProof: ByteArray,
        newRecoveryWrappedVaultKey: ByteArray,
        newRecoveryWrappedVaultKeyNonce: ByteArray,
        config: KdfConfig,
        authToken: ByteArray,
        wrappedVaultKey: ByteArray,
        wrappedVaultKeyNonce: ByteArray,
    ): Int {
        val body = JSONObject()
            .put("recovery_ticket", recoveryTicket)
            .put("new_recovery_proof", VaultCrypto.b64(newRecoveryProof))
            .put("new_recovery_wrapped_vk", VaultCrypto.b64(newRecoveryWrappedVaultKey))
            .put("new_recovery_wrapped_vk_nonce", VaultCrypto.b64(newRecoveryWrappedVaultKeyNonce))
            .put("kdf_salt", VaultCrypto.b64(config.salt))
            .put("kdf_params", JSONObject(config.toJson()))
            .put("auth_token", VaultCrypto.b64(authToken))
            .put("wrapped_vk", VaultCrypto.b64(wrappedVaultKey))
            .put("wrapped_vk_nonce", VaultCrypto.b64(wrappedVaultKeyNonce))
        val response = request("POST", "/v1/account/rewrap", token, body)
        return response.optInt("vault_epoch", VaultSession.vaultEpoch)
    }

    fun unlock(token: String, authToken: ByteArray): UnlockedAccount {
        val body = JSONObject().put("auth_token", VaultCrypto.b64(authToken))
        val response = request("POST", "/v1/account/unlock", token, body)
        return UnlockedAccount(
            wrappedVaultKey = VaultCrypto.unb64(response.getString("wrapped_vk")),
            wrappedVaultKeyNonce = VaultCrypto.unb64(response.getString("wrapped_vk_nonce")),
            vaultEpoch = response.optInt("vault_epoch", 0),
        )
    }

    fun listItems(token: String): List<RemoteItem> {
        val byId = linkedMapOf<String, RemoteItem>()
        var afterUpdatedAt = ""
        var afterId = ""
        var pages = 0
        val pageSize = 500
        while (true) {
            // Keyset pagination: a row written by another device mid-sync cannot
            // shift an offset and make this client skip an item.
            val cursor = if (afterUpdatedAt.isNotEmpty()) {
                "&after_updated_at=${URLEncoder.encode(afterUpdatedAt, "UTF-8")}" +
                    "&after_id=${URLEncoder.encode(afterId, "UTF-8")}"
            } else {
                ""
            }
            val response = request(
                "GET",
                "/v1/items?limit=$pageSize$cursor",
                token,
                null,
            )
            val items = response.optJSONArray("items") ?: JSONArray()
            for (index in 0 until items.length()) {
                val item = items.getJSONObject(index)
                val remote = RemoteItem(
                    id = item.getString("id"),
                    type = item.optString("type", "login"),
                    format = item.optInt("format", 1),
                    ciphertext = VaultCrypto.unb64(item.getString("ciphertext")),
                    nonce = VaultCrypto.unb64(item.getString("nonce")),
                    version = item.getInt("version"),
                    deleted = item.optBoolean("deleted", false),
                )
                // A row updated mid-sync can reappear on a later page. Keep the
                // highest version for each id instead of syncing it twice.
                val previous = byId[remote.id]
                if (previous == null || remote.version >= previous.version) {
                    byId[remote.id] = remote
                }
            }
            if (items.length() < pageSize) break
            val nextUpdated = response.optString("next_after_updated_at", "")
            val nextId = response.optString("next_after_id", "")
            if (nextUpdated.isEmpty() || nextId.isEmpty()) {
                throw IllegalStateException("Vault pagination did not return a cursor; no cache was written.")
            }
            afterUpdatedAt = nextUpdated
            afterId = nextId
            pages++
            if (pages > 200) {
                throw IllegalStateException("Vault has more items than this client can safely sync; no cache was written.")
            }
        }
        return byId.values.toList()
    }

    fun putItem(
        token: String,
        itemId: String,
        itemType: String,
        ciphertext: ByteArray,
        nonce: ByteArray,
        baseVersion: Int,
        epoch: Int,
    ): Int {
        val item = JSONObject()
            .put("id", itemId)
            .put("type", itemType)
            .put("format", 2)
            .put("ciphertext", VaultCrypto.b64(ciphertext))
            .put("nonce", VaultCrypto.b64(nonce))
            .put("base_version", baseVersion)
        val body = JSONObject().put("items", JSONArray().put(item))
        val response = request("POST", "/v1/items", token, body, epoch)
        return response.getJSONArray("items").getJSONObject(0).getInt("version")
    }

    fun rotateVaultKey(
        token: String,
        authToken: ByteArray,
        baseEpoch: Int,
        wrappedVaultKey: ByteArray,
        wrappedVaultKeyNonce: ByteArray,
        newRecoveryProof: ByteArray?,
        newRecoveryWrappedVaultKey: ByteArray?,
        newRecoveryWrappedVaultKeyNonce: ByteArray?,
        items: List<ItemRotation>,
        epoch: Int,
    ): Int {
        val array = JSONArray()
        items.forEach { rotation ->
            array.put(
                JSONObject()
                    .put("id", rotation.item.id)
                    .put("type", rotation.item.type)
                    .put("format", 2)
                    .put("deleted", rotation.item.deleted)
                    .put("ciphertext", VaultCrypto.b64(rotation.ciphertext))
                    .put("nonce", VaultCrypto.b64(rotation.nonce))
                    .put("version", rotation.item.version),
            )
        }
        val body = JSONObject()
            .put("auth_token", VaultCrypto.b64(authToken))
            .put("base_epoch", baseEpoch)
            .put("new_wrapped_vk", VaultCrypto.b64(wrappedVaultKey))
            .put("new_wrapped_vk_nonce", VaultCrypto.b64(wrappedVaultKeyNonce))
        if (newRecoveryProof != null && newRecoveryWrappedVaultKey != null && newRecoveryWrappedVaultKeyNonce != null) {
            body.put("new_recovery_proof", VaultCrypto.b64(newRecoveryProof))
                .put("new_recovery_wrapped_vk", VaultCrypto.b64(newRecoveryWrappedVaultKey))
                .put("new_recovery_wrapped_vk_nonce", VaultCrypto.b64(newRecoveryWrappedVaultKeyNonce))
        }
        body.put("items", array)
        val response = request("POST", "/v1/account/rotate-vk", token, body, epoch)
        return response.getInt("vault_epoch")
    }

    fun deleteAccount(token: String, authToken: ByteArray, epoch: Int) {
        request(
            "DELETE",
            "/v1/account",
            token,
            JSONObject().put("auth_token", VaultCrypto.b64(authToken)),
            epoch,
        )
    }

    fun listDocuments(token: String): DocumentList {
        val response = requestRaw("GET", "/v1/documents", token, null, null)
        val root = JSONObject(String(response.body, StandardCharsets.UTF_8))
        val array = root.optJSONArray("documents") ?: JSONArray()
        val identityJson = root.optJSONObject("identity")
        val identity = if (identityJson == null) null else DocumentIdentity(
            tier = identityJson.optString("tier", "personal"),
            verified = identityJson.optBoolean("verified", false),
            name = identityJson.optString("name"),
            firm = identityJson.optString("firm"),
            juris = identityJson.optString("juris"),
            status = identityJson.optString("status"),
        )
        val docs = (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            DocumentSummary(
                id = item.optString("id"),
                title = item.optString("title"),
                filename = item.optString("filename"),
                status = item.optString("status"),
                signatureType = item.optString("signature_type"),
                signatureTime = item.optString("signature_time").ifBlank { null },
                verifyUrl = item.optString("verify_url"),
                emailSentAt = item.optString("email_sent_at").ifBlank { null },
                deliveryStatus = item.optString("delivery_status"),
                identityTier = item.optString("identity_tier", "personal"),
                verifiedName = item.optString("verified_name"),
                verifiedFirm = item.optString("verified_firm"),
                signatureLevel = item.optString("signature_level", "WebAuth Personal signature"),
                selfieCaptured = item.optBoolean("selfie_captured", false),
                revision = item.optInt("revision", 0),
            )
        }
        return DocumentList(docs, identity)
    }

    fun signDocument(
        token: String,
        filename: String,
        mimeType: String,
        documentFile: File,
        title: String,
        location: String,
        selfieFile: File,
        operationId: String,
        payloadHash: String,
        tempDirectory: File,
    ): JSONObject {
        require(operationId.isNotBlank()) { "Signing operation id is required." }
        require(payloadHash.isNotBlank()) { "Signing payload hash is required." }
        require(documentFile.isFile) { "The selected document is no longer available." }
        if (documentFile.length() > BoundedIo.MAX_DOCUMENT_BYTES) {
            throw BoundedIo.TooLargeException(BoundedIo.MAX_DOCUMENT_BYTES)
        }
        SigningInputPolicy.requireSelfie(selfieFile)
        if (selfieFile.length() > BoundedIo.MAX_PHOTO_BYTES) {
            throw BoundedIo.TooLargeException(BoundedIo.MAX_PHOTO_BYTES)
        }
        val boundary = "----WebAuth" + VaultCrypto.b64(VaultCrypto.randomBytes(12)).replace("=", "")
        // Stream the multipart body through a temporary file in fixed-size
        // buffers. The document and selfie are never held in byte arrays.
        val body = MultipartBody.write(tempDirectory, "sign-") { out ->
            MultipartBody.writeField(out, boundary, "operation_id", operationId)
            MultipartBody.writeField(out, boundary, "payload_hash", payloadHash)
            MultipartBody.writeField(out, boundary, "title", title)
            MultipartBody.writeField(out, boundary, "location_label", location)
            MultipartBody.writeFilePart(
                out, boundary, "file", filename, mimeType,
                documentFile, BoundedIo.MAX_DOCUMENT_BYTES,
            )
            MultipartBody.writeFilePart(
                out, boundary, "selfie", "signing-photo.jpg", "image/jpeg",
                selfieFile, BoundedIo.MAX_PHOTO_BYTES,
            )
            MultipartBody.writeClosing(out, boundary)
        }
        try {
            val response = requestRawFile(
                "POST",
                "/v1/documents/sign",
                token,
                body,
                "multipart/form-data; boundary=$boundary",
                maxResponseBytes = BoundedIo.MAX_JSON_BYTES,
            )
            return JSONObject(String(response.body, StandardCharsets.UTF_8))
        } finally {
            body.delete()
        }
    }

    private fun optText(obj: JSONObject, key: String): String {
        if (obj.isNull(key)) return ""
        return obj.optString(key, "")
    }

    internal fun parseShare(item: JSONObject, fallbackTitle: String = ""): DocumentShare {
        val shareType = optText(item, "share_type").ifBlank { "email" }
        val defaultRegister = when (shareType) {
            "privileged" -> "legal"
            "anonymous" -> "anonymous"
            else -> "email"
        }
        val defaultRegisterLabel = when (defaultRegister) {
            "legal" -> "Legal share register"
            "anonymous" -> "Anonymous share register"
            else -> "Email link register"
        }
        return DocumentShare(
            id = optText(item, "id"),
            documentId = optText(item, "document_id"),
            documentTitle = optText(item, "document_title").ifBlank { fallbackTitle },
            ownerEmail = optText(item, "owner_email"),
            recipientEmail = optText(item, "recipient_email"),
            shareType = shareType,
            shareLabel = optText(item, "share_label").ifBlank { "Secure share" },
            register = optText(item, "register").ifBlank { defaultRegister },
            registerLabel = optText(item, "register_label").ifBlank { defaultRegisterLabel },
            claimedBy = optText(item, "claimed_by"),
            claimedAt = optText(item, "claimed_at").ifBlank { null },
            claimedDevice = optText(item, "claimed_device"),
            firstAccessAt = optText(item, "first_access_at").ifBlank { null },
            lastAccessAt = optText(item, "last_access_at").ifBlank { null },
            accessCount = item.optInt("access_count", 0),
            state = optText(item, "state").ifBlank { "active" },
            stateReason = optText(item, "state_reason"),
            senderNote = optText(item, "sender_note"),
            createdAt = optText(item, "created_at").ifBlank { null },
            expiresAt = optText(item, "expires_at").ifBlank { null },
            maxDownloads = item.optInt("max_downloads", 0),
            downloadCount = item.optInt("download_count", 0),
            remainingDownloads = item.optInt("remaining_downloads", 0),
            revokedAt = optText(item, "revoked_at").ifBlank { null },
        )
    }

    fun shareDocument(
        token: String,
        docId: String,
        recipientEmail: String,
        days: Int,
        maxDownloads: Int,
        note: String = "",
        shareType: String = "email",
    ): JSONObject {
        val body = JSONObject()
            .put("share_type", shareType)
            .put("days", days)
            .put("max_downloads", maxDownloads)
            .put("note", note)
        if (shareType == "email") body.put("recipient_email", recipientEmail)
        val response = requestRaw(
            "POST", "/v1/documents/$docId/share", token,
            body.toString().toByteArray(StandardCharsets.UTF_8), "application/json",
        )
        return JSONObject(String(response.body, StandardCharsets.UTF_8))
    }

    fun listShares(token: String, register: String? = null): List<DocumentShare> {
        val path = if (register.isNullOrBlank()) {
            "/v1/documents/shares"
        } else {
            "/v1/documents/shares?register=${URLEncoder.encode(register, "UTF-8")}"
        }
        val response = request("GET", path, token, null)
        val array = response.optJSONArray("shares") ?: JSONArray()
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            parseShare(item)
        }
    }

    fun shareEvents(token: String, shareId: String): JSONArray {
        val response = request("GET", "/v1/documents/shares/$shareId/events", token, null)
        return response.optJSONArray("events") ?: JSONArray()
    }

    fun revokeShare(token: String, docId: String, shareId: String): Boolean {
        val response = request(
            "POST", "/v1/documents/$docId/shares/$shareId/revoke", token, JSONObject(),
        )
        return response.optBoolean("revoked", false)
    }

    fun scanShare(token: String, shareToken: String): JSONObject {
        val body = JSONObject().put("token", shareToken)
        return request("POST", "/v1/documents/shares/scan", token, body)
    }

    fun downloadSharedDocumentToFile(
        token: String,
        shareToken: String,
        target: File,
        maxBytes: Long = BoundedIo.MAX_RESPONSE_BYTES,
        validator: (File) -> Unit = {},
    ): File {
        val body = JSONObject().put("token", shareToken)
        return downloadToFile(
            "POST",
            "/v1/documents/shares/download",
            token,
            body.toString().toByteArray(StandardCharsets.UTF_8),
            "application/json",
            target,
            maxBytes,
            validator,
        ).file
    }

    fun downloadDocumentToFile(
        token: String,
        docId: String,
        target: File,
        maxBytes: Long = BoundedIo.MAX_RESPONSE_BYTES,
        validator: (File) -> Unit = {},
    ): File = downloadDocumentForPublication(token, docId, target, maxBytes, validator).file

    /** D-26: download a signed document and return its authoritative revision header. */
    fun downloadDocumentForPublication(
        token: String,
        docId: String,
        target: File,
        maxBytes: Long = BoundedIo.MAX_RESPONSE_BYTES,
        validator: (File) -> Unit = {},
    ): DownloadedDocument = downloadToFile(
        "GET",
        "/v1/documents/$docId/download",
        token,
        null,
        null,
        target,
        maxBytes,
        validator,
    )

    fun verifyDocument(token: String, docId: String): JSONObject {
        val response = requestRaw(
            "GET", "/v1/documents/verify/$docId", token, null, null,
            maxResponseBytes = BoundedIo.MAX_JSON_BYTES,
        )
        return JSONObject(String(response.body, StandardCharsets.UTF_8))
    }

    fun documentEvents(token: String, docId: String): JSONArray {
        val response = requestRaw(
            "GET", "/v1/documents/$docId/events", token, null, null,
            maxResponseBytes = BoundedIo.MAX_JSON_BYTES,
        )
        return JSONObject(String(response.body, StandardCharsets.UTF_8)).optJSONArray("events") ?: JSONArray()
    }

    fun compareDocument(
        token: String,
        docId: String,
        filename: String,
        mimeType: String,
        photoFile: File,
        tempDirectory: File,
    ): JSONObject {
        require(photoFile.isFile) { "The selected photo is no longer available." }
        if (photoFile.length() > BoundedIo.MAX_PHOTO_BYTES) {
            throw BoundedIo.TooLargeException(BoundedIo.MAX_PHOTO_BYTES)
        }
        val boundary = "----WebAuth" + VaultCrypto.b64(VaultCrypto.randomBytes(12)).replace("=", "")
        val body = MultipartBody.write(tempDirectory, "compare-") { out ->
            MultipartBody.writeFilePart(
                out, boundary, "photos", filename, mimeType,
                photoFile, BoundedIo.MAX_PHOTO_BYTES,
            )
            MultipartBody.writeClosing(out, boundary)
        }
        try {
            val response = requestRawFile(
                "POST",
                "/v1/documents/verify/$docId/compare",
                token,
                body,
                "multipart/form-data; boundary=$boundary",
                maxResponseBytes = BoundedIo.MAX_JSON_BYTES,
            )
            return JSONObject(String(response.body, StandardCharsets.UTF_8))
        } finally {
            body.delete()
        }
    }

    fun deleteItem(
        token: String,
        itemId: String,
        itemType: String,
        baseVersion: Int,
        operationId: String,
        payloadHash: String,
        vaultKey: ByteArray,
        epoch: Int,
    ): Int {
        require(operationId.isNotBlank()) { "Deletion operation id is required." }
        require(payloadHash.isNotBlank()) { "Deletion payload hash is required." }
        val targetVersion = baseVersion + 1
        // An authenticated tombstone: encrypted at the new version so the next
        // sync can verify that the deletion came from a holder of the vault key.
        val tombstone = VaultCrypto.encryptItem(
            vaultKey, itemId, itemType, targetVersion, "{\"deleted\":true}"
        )
        val body = JSONObject()
            .put("operation_id", operationId)
            .put("payload_hash", payloadHash)
            .put("item_type", itemType)
            .put("ciphertext", VaultCrypto.b64(tombstone.ciphertext))
            .put("nonce", VaultCrypto.b64(tombstone.nonce))
            .put("base_version", baseVersion)
            .put("format", 2)
        val response = request("POST", "/v1/items/$itemId/delete", token, body, epoch)
        return response.optInt("version", targetVersion)
    }

    /** D-47: authoritative operation/signing status by client-generated operation ID. */
    fun signingStatus(token: String, operationId: String): JSONObject {
        require(operationId.isNotBlank()) { "Operation id is required." }
        val encoded = URLEncoder.encode(operationId, "UTF-8")
        return request("GET", "/v1/operations/$encoded", token, null)
    }

    fun listDevices(token: String): List<DeviceInfo> {
        val response = request("GET", "/v1/devices", token, null)
        val devices = response.optJSONArray("devices") ?: JSONArray()
        return (0 until devices.length()).map { index ->
            val item = devices.getJSONObject(index)
            val location = item.optJSONObject("location")
            DeviceInfo(
                id = item.getInt("id"),
                name = item.optString("name"),
                lastSeen = item.optString("last_seen"),
                disabled = item.optBoolean("disabled", false),
                isCurrent = item.optBoolean("is_current", false),
                pendingCommands = item.optInt("pending_commands", 0),
                latitude = location?.optDouble("latitude"),
                longitude = location?.optDouble("longitude"),
                accuracy = location?.optDouble("accuracy"),
                recordedAt = location?.optString("recorded_at"),
            )
        }
    }

    fun lookupLinkCode(token: String, code: String): LinkLookup {
        val response = request("POST", "/v1/link/lookup", token, JSONObject().put("code", code))
        return LinkLookup(
            deviceName = response.optString("device_name", "Browser sign-in"),
            purpose = response.optString("purpose", "web"),
            service = response.optString("service", "webauth"),
            serviceLabel = response.optString("service_label", "WebAuth"),
            requestedFrom = response.optString("requested_from", ""),
            requestedSecondsAgo = response.optInt("requested_seconds_ago", -1),
        )
    }

    fun approveLinkCode(token: String, code: String): String {
        val body = JSONObject().put("code", code)
        val response = request("POST", "/v1/link/approve", token, body)
        return response.optString("name")
    }

    fun getLinkRequest(token: String, requestId: Int): LinkRequestInfo {
        val response = request("GET", "/v1/link/request/$requestId", token, null)
        return LinkRequestInfo(
            status = response.optString("status", "pending"),
            service = response.optString("service", "webauth"),
            serviceLabel = response.optString("service_label", "WebAuth"),
            host = response.optString("host", ""),
            deviceName = response.optString("device_name", "Browser sign-in"),
            requestedFrom = response.optString("requested_from", ""),
            requestedSecondsAgo = response.optInt("requested_seconds_ago", -1),
            expiresIn = response.optInt("expires_in", 0),
        )
    }

    fun approveLinkRequest(token: String, requestId: Int): String {
        val body = JSONObject().put("request_id", requestId)
        val response = request("POST", "/v1/link/approve-request", token, body)
        return response.optString("service_label", "WebAuth")
    }

    fun registerPushToken(token: String, fcmToken: String) {
        val body = JSONObject().put("token", fcmToken)
        request("POST", "/v1/devices/me/push-token", token, body)
    }

    fun createLinkCode(token: String): Pair<String, Int> {
        val response = request("POST", "/v1/devices/link-code", token, JSONObject())
        return response.getString("code") to response.optInt("expires_in", 1800)
    }

    fun deactivateOtherDevices(token: String): Int {
        val response = request("POST", "/v1/devices/deactivate-others", token, JSONObject())
        return response.optInt("deactivated", 0)
    }

    fun getPortStatus(token: String): List<PortInfo> {
        val response = request("GET", "/v1/ports/status", token, null)
        val services = response.optJSONObject("services") ?: return emptyList()
        return services.keys().asSequence().map { key ->
            val item = services.optJSONObject(key) ?: JSONObject()
            PortInfo(
                name = key,
                port = item.optInt("port"),
                mode = item.optString("mode"),
                alwaysOn = item.optBoolean("always_on", false),
                temporary = item.optBoolean("temporary", false),
            )
        }.sortedBy { it.port }.toList()
    }

    fun getMailLink(token: String): MailLinkStatus {
        val response = request("GET", "/v1/mail/link", token, null)
        return MailLinkStatus(
            linked = response.optBoolean("linked", false),
            mailbox = response.optString("mailbox"),
        )
    }

    fun linkMail(token: String, mailbox: String, password: String): String {
        val body = JSONObject().put("mailbox", mailbox).put("password", password)
        return request("POST", "/v1/mail/link", token, body).optString("mailbox")
    }

    fun unlinkMail(token: String) {
        request("POST", "/v1/mail/unlink", token, JSONObject())
    }

    fun renameDevice(token: String, id: Int, name: String) {
        request("POST", "/v1/devices/$id/rename", token, JSONObject().put("name", name))
    }

    fun deleteDevice(token: String, id: Int) {
        request("POST", "/v1/devices/$id/delete", token, JSONObject())
    }

    fun disableDevice(token: String, id: Int) {
        request("POST", "/v1/devices/$id/disable", token, JSONObject())
    }

    fun enableDevice(token: String, id: Int) {
        request("POST", "/v1/devices/$id/enable", token, JSONObject())
    }

    fun locateDevice(token: String, id: Int) {
        request("POST", "/v1/devices/$id/locate", token, JSONObject())
    }

    fun deviceCommands(token: String): List<String> {
        val response = request("GET", "/v1/devices/me/commands", token, null)
        val commands = response.optJSONArray("commands") ?: JSONArray()
        return (0 until commands.length()).map { commands.getString(it) }
    }

    fun reportLocation(token: String, latitude: Double, longitude: Double, accuracy: Float?) {
        val body = JSONObject()
            .put("latitude", latitude)
            .put("longitude", longitude)
        if (accuracy != null) body.put("accuracy", accuracy.toDouble())
        request("POST", "/v1/devices/me/location", token, body)
    }

    /**
     * Turn an HTTP failure into a sentence a person can act on. The server's own
     * reason is used when it is plain text; known reasons are reworded, and raw
     * HTML or JSON from a proxy is never shown.
     */
    internal fun httpErrorMessage(code: Int, detail: Any?): String {
        val text = (detail as? String)?.trim()
            ?.takeIf { it.isNotEmpty() && !it.startsWith("<") && !it.startsWith("{") }
        val lower = text?.lowercase().orEmpty()
        when {
            code == 409 -> return when {
                text == null -> "That changed on another device. Refresh and try again."
                lower == "operation_payload_mismatch" ->
                    "This operation was already sent with different content. Nothing was resent."
                lower == "operation_scope_mismatch" ->
                    "That operation belongs to a different account or vault."
                lower == "operation_expired" ->
                    "The server expired this operation's history. WebAuth cannot confirm it and will not retry it automatically."
                lower.startsWith("stale item") || lower.startsWith("item changed") ||
                    lower.startsWith("conflict") || lower.startsWith("item set changed") ||
                    lower.startsWith("item deletion state") || lower.startsWith("item type") ->
                    "Another device changed this item. Refresh and try again."
                lower.startsWith("vault epoch changed") ->
                    "The vault key was changed on another device. Unlock again to continue."
                lower == "code already used" -> "That code has already been used. Ask for a new one."
                lower == "account already exists" -> "A vault already exists for this account. Pair this device instead."
                lower == "replayed request" || lower.startsWith("device key changed") ->
                    "That request didn't go through. Please try again."
                lower == "account not set up" -> "This account has no vault yet. Create one first."
                else -> text.replaceFirstChar { it.uppercase() }
            }
            code == 410 -> return "The server expired this operation's history. WebAuth cannot confirm the outcome and will not retry it automatically."
            code == 413 -> return "That file is too large."
            code == 429 -> return text?.replaceFirstChar { it.uppercase() }
                ?: "Too many attempts. Wait a minute and try again."
            code == 401 -> return when {
                lower == "wrong master passphrase" -> "Wrong passphrase. Try again."
                lower == "wrong recovery code" -> "That recovery code isn't right. Check it and try again."
                lower.startsWith("invalid or expired") -> "That code is invalid or has expired."
                lower == "unknown device" || lower == "invalid token" || lower.startsWith("missing bearer") ||
                    lower.startsWith("signed device requires") || lower == "signed authentication required" ->
                    "This device is no longer linked to the vault. Pair it again."
                lower == "signed request expired" || lower == "invalid nonce" ->
                    "Your phone's clock looks wrong. Set the date and time to automatic and try again."
                lower.startsWith("legacy") -> "Update WebAuth to continue."
                text != null -> text.replaceFirstChar { it.uppercase() }
                else -> "Your session has expired. Unlock the vault and try again."
            }
            code in 502..504 && text != null -> return text.replaceFirstChar { it.uppercase() }
            code in 500..599 -> return "The WebAuth server had a problem. Try again shortly."
            text != null -> return text.replaceFirstChar { it.uppercase() }
        }
        return when (code) {
            400 -> "The request was not valid. Check the details and try again."
            403 -> "This device is not allowed to do that. Check with your administrator."
            404 -> "That item or record no longer exists."
            else -> "The request could not be completed ($code)."
        }
    }

    private fun request(
        method: String,
        path: String,
        token: String?,
        body: JSONObject?,
        epochOverride: Int? = null,
    ): JSONObject {
        val bodyBytes = body?.toString()?.toByteArray(StandardCharsets.UTF_8)
        val auth = deviceAuth
        val connection = (URL(baseUrl + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 30_000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("X-WebAuth-Client", BuildConfig.VERSION_NAME)
            val sessionEpoch = if (VaultSession.vaultKey != null) {
                (epochOverride ?: VaultSession.vaultEpoch).takeIf { it > 0 }
            } else {
                null
            }
            if (sessionEpoch != null) {
                setRequestProperty("X-WebAuth-Vault-Epoch", sessionEpoch.toString())
            }
            if (auth != null) {
                val timestamp = (System.currentTimeMillis() / 1000).toString()
                val nonce = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(VaultCrypto.randomBytes(16))
                val bodyHash = sha256Hex(bodyBytes ?: ByteArray(0))
                val canonical = buildString {
                    append("$method\n$path\n$bodyHash\n$timestamp\n$nonce")
                    if (sessionEpoch != null) append("\n$sessionEpoch")
                }
                val signature = Base64.getEncoder().encodeToString(
                    DeviceSigner.sign(canonical.toByteArray(StandardCharsets.UTF_8))
                )
                setRequestProperty("X-WebAuth-Device", auth.deviceId.toString())
                setRequestProperty("X-WebAuth-Timestamp", timestamp)
                setRequestProperty("X-WebAuth-Nonce", nonce)
                setRequestProperty("X-WebAuth-Signature", signature)
            } else if (token != null) {
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (bodyBytes != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        try {
            if (bodyBytes != null) {
                connection.outputStream.use { it.write(bodyBytes) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { input ->
                try {
                    String(BoundedIo.readBytes(input, BoundedIo.MAX_JSON_BYTES), StandardCharsets.UTF_8)
                } catch (_: BoundedIo.TooLargeException) {
                    throw VaultApiException(code, "The server response was larger than the allowed limit.")
                }
            }.orEmpty()
            val json = if (text.isBlank()) JSONObject() else runCatching { JSONObject(text) }.getOrNull()
            if (json == null) {
                val message = if (code in 200..299) {
                    "The WebAuth server returned an unexpected response. Try again."
                } else {
                    httpErrorMessage(code, null)
                }
                throw VaultApiException(code, message)
            }
            if (code !in 200..299) {
                throw VaultApiException(code, httpErrorMessage(code, json.opt("detail")))
            }
            return json
        } catch (exc: VaultApiException) {
            throw exc
        } catch (exc: BoundedIo.TooLargeException) {
            throw VaultApiException(413, "The server response was larger than the allowed limit.")
        } catch (exc: IOException) {
            throw VaultNetworkException()
        } finally {
            connection.disconnect()
        }
    }
    private data class RawResponse(val code: Int, val body: ByteArray)

    private fun requestRaw(
        method: String,
        path: String,
        token: String?,
        bodyBytes: ByteArray?,
        contentType: String?,
        maxResponseBytes: Long = BoundedIo.MAX_RESPONSE_BYTES,
    ): RawResponse = performRawRequest(
        method = method,
        path = path,
        token = token,
        bodyHash = sha256Hex(bodyBytes ?: ByteArray(0)),
        bodyLength = bodyBytes?.size?.toLong(),
        contentType = contentType,
        maxResponseBytes = maxResponseBytes,
        writeBody = { out -> if (bodyBytes != null) out.write(bodyBytes) },
    )

    private fun requestRawFile(
        method: String,
        path: String,
        token: String?,
        body: MultipartBody,
        contentType: String,
        maxResponseBytes: Long = BoundedIo.MAX_RESPONSE_BYTES,
    ): RawResponse = performRawRequest(
        method = method,
        path = path,
        token = token,
        bodyHash = body.sha256Hex,
        bodyLength = body.file.length(),
        contentType = contentType,
        maxResponseBytes = maxResponseBytes,
        writeBody = { out ->
            body.file.inputStream().use { input ->
                BoundedIo.copy(input, out, body.file.length())
            }
        },
    )

    private fun performRawRequest(
        method: String,
        path: String,
        token: String?,
        bodyHash: String,
        bodyLength: Long?,
        contentType: String?,
        maxResponseBytes: Long,
        writeBody: (OutputStream) -> Unit,
    ): RawResponse {
        val connection = openAuthedConnection(
            method, path, token, bodyHash, bodyLength, contentType,
        )
        try {
            if (bodyLength != null) {
                connection.outputStream.use { out -> writeBody(out) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val data = stream?.use { input ->
                try {
                    BoundedIo.readBytes(input, maxResponseBytes)
                } catch (_: BoundedIo.TooLargeException) {
                    throw VaultApiException(code, "The server response was larger than the allowed limit.")
                }
            } ?: ByteArray(0)
            if (code !in 200..299) {
                val detail = runCatching {
                    JSONObject(String(data, StandardCharsets.UTF_8)).opt("detail")
                }.getOrNull()
                throw VaultApiException(code, httpErrorMessage(code, detail))
            }
            return RawResponse(code, data)
        } catch (exc: VaultApiException) {
            throw exc
        } catch (exc: BoundedIo.TooLargeException) {
            throw VaultApiException(413, exc.message ?: "The upload was larger than the allowed limit.")
        } catch (exc: IOException) {
            throw VaultNetworkException()
        } finally {
            connection.disconnect()
        }
    }

    private fun downloadToFile(
        method: String,
        path: String,
        token: String,
        bodyBytes: ByteArray?,
        contentType: String?,
        target: File,
        maxBytes: Long,
        validator: (File) -> Unit = {},
    ): DownloadedDocument {
        val connection = openAuthedConnection(
            method,
            path,
            token,
            sha256Hex(bodyBytes ?: ByteArray(0)),
            bodyBytes?.size?.toLong(),
            contentType,
        )
        try {
            if (bodyBytes != null) {
                connection.outputStream.use { it.write(bodyBytes) }
            }
            val code = connection.responseCode
            if (code in 200..299) {
                val file = receiveDocument(code, { name -> connection.getHeaderField(name) }, connection.inputStream, target, maxBytes, validator)
                val revision = connection.getHeaderField("X-WebAuth-Document-Revision")
                    ?.trim()?.toIntOrNull()?.takeIf { it > 0 }
                val serverSha = sequenceOf(
                    "X-WebAuth-Document-SHA256",
                    "X-Document-SHA256",
                    "X-Content-SHA256",
                ).mapNotNull { name -> connection.getHeaderField(name)?.trim() }
                    .firstOrNull { it.isNotEmpty() }
                return DownloadedDocument(file, revision, serverSha)
            }
            val error = connection.errorStream?.use {
                try {
                    BoundedIo.readBytes(it, BoundedIo.MAX_JSON_BYTES)
                } catch (_: BoundedIo.TooLargeException) {
                    throw VaultApiException(code, "The server error response was larger than the allowed limit.")
                }
            } ?: ByteArray(0)
            val detail = runCatching {
                JSONObject(String(error, StandardCharsets.UTF_8)).opt("detail")
            }.getOrNull()
            throw VaultApiException(code, httpErrorMessage(code, detail))
        } catch (exc: VaultApiException) {
            throw exc
        } catch (exc: BoundedIo.TooLargeException) {
            throw VaultApiException(413, "The server response was larger than the allowed limit.")
        } catch (exc: IOException) {
            throw VaultNetworkException()
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Receive a successful document download body and publish it atomically:
     * the previous file is replaced only after the complete body passes
     * length, digest, PDF-structure and [validator] checks. An interrupted
     * transfer (connection dropped, short body) leaves the previous file and
     * no temporary file behind. IOExceptions propagate to the caller.
     * Separated from the HTTP plumbing so it can be tested over a real socket.
     */
    internal fun receiveDocument(
        code: Int,
        header: (String) -> String?,
        input: java.io.InputStream,
        target: File,
        maxBytes: Long,
        validator: (File) -> Unit = {},
    ): File {
        val expectedLength = header("Content-Length")?.trim()?.toLongOrNull()
        val expectedDigest = sequenceOf(
            "X-WebAuth-Document-SHA256",
            "X-Document-SHA256",
            "X-Content-SHA256",
        ).mapNotNull { header(it)?.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: header("Digest")
                ?.substringAfter("sha-256=", "")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        input.use {
            try {
                AtomicFiles.replaceFromInput(it, target, maxBytes) { temp ->
                    DocumentValidation.requireNonEmpty(temp)
                    DocumentValidation.requireExpectedLength(temp, expectedLength)
                    if (expectedDigest != null) {
                        DocumentValidation.requireSha256(temp, expectedDigest)
                    }
                    DocumentValidation.requirePdf(temp)
                    validator(temp)
                }
            } catch (_: BoundedIo.TooLargeException) {
                throw VaultApiException(code, "The download was larger than the allowed limit.")
            } catch (exc: DocumentValidationException) {
                throw VaultApiException(code, exc.message ?: "Downloaded document failed validation; the previous copy was preserved.")
            } catch (exc: AtomicReplaceUnavailableException) {
                throw VaultApiException(code, exc.message ?: "Could not safely replace the existing document; the previous copy was preserved.")
            }
        }
        return target
    }

    private fun openAuthedConnection(
        method: String,
        path: String,
        token: String?,
        bodyHash: String,
        bodyLength: Long?,
        contentType: String?,
    ): HttpURLConnection {
        val auth = deviceAuth
        return (URL(baseUrl + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 120_000
            setRequestProperty("Accept", "application/json, application/pdf")
            setRequestProperty("X-WebAuth-Client", BuildConfig.VERSION_NAME)
            val sessionEpoch = if (VaultSession.vaultKey != null) {
                VaultSession.vaultEpoch.takeIf { it > 0 }
            } else {
                null
            }
            if (sessionEpoch != null) {
                setRequestProperty("X-WebAuth-Vault-Epoch", sessionEpoch.toString())
            }
            if (auth != null) {
                val timestamp = (System.currentTimeMillis() / 1000).toString()
                val nonce = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(VaultCrypto.randomBytes(16))
                val canonical = buildString {
                    append("$method\n$path\n$bodyHash\n$timestamp\n$nonce")
                    if (sessionEpoch != null) append("\n$sessionEpoch")
                }
                val signature = Base64.getEncoder().encodeToString(
                    DeviceSigner.sign(canonical.toByteArray(StandardCharsets.UTF_8))
                )
                setRequestProperty("X-WebAuth-Device", auth.deviceId.toString())
                setRequestProperty("X-WebAuth-Timestamp", timestamp)
                setRequestProperty("X-WebAuth-Nonce", nonce)
                setRequestProperty("X-WebAuth-Signature", signature)
            } else if (token != null) {
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (bodyLength != null) {
                doOutput = true
                setFixedLengthStreamingMode(bodyLength)
                if (contentType != null) setRequestProperty("Content-Type", contentType)
            }
        }
    }

    private fun sha256Hex(value: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(value)
            .joinToString("") { "%02x".format(it) }

}
