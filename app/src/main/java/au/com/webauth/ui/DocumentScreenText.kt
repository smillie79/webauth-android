package au.com.webauth.ui

import au.com.webauth.DocumentShare
import au.com.webauth.DocumentSummary
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure text composition for the Documents screen. Kept out of the activity so
 * share/register wording and verification summaries are testable without
 * Android view setup.
 */
object DocumentScreenText {
    fun shareStateLabel(share: DocumentShare): String = when (share.state) {
        "active" -> "Active"
        "revoked" -> "Revoked"
        "expired" -> "Expired"
        "limit_reached" -> "Download limit reached"
        "unavailable" -> "File unavailable"
        else -> share.state.ifBlank { "Unavailable" }
    }

    fun eventLabel(action: String): String = when (action) {
        "share_created" -> "Shared"
        "share_scanned" -> "Scanned"
        "share_claimed" -> "Claimed"
        "share_download" -> "Downloaded"
        "share_denied" -> "Access denied"
        "share_revoked" -> "Revoked"
        "share_code_sent" -> "Email code sent"
        "share_code_failed" -> "Email code failed"
        else -> action.ifBlank { "Event" }.replace('_', ' ')
    }

    fun eventDevice(event: JSONObject): String {
        val note = event.optString("event_note")
        val device = Regex("device=([^;]+)").find(note)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        return if (device.isBlank() || device.equals("unknown", ignoreCase = true)) "" else device
    }

    private fun shareWho(share: DocumentShare): String = when (share.shareType) {
        "privileged" -> if (share.claimedBy.isNotBlank()) {
            "claimed by ${share.claimedBy}"
        } else {
            "waiting for recipient scan"
        }
        "anonymous" -> "anonymous access"
        else -> share.recipientEmail.ifBlank { "email link" }
    }

    fun shareSubtitle(share: DocumentShare): String = buildString {
        appendLine("${share.shareLabel} · ${shareWho(share)}")
        if (share.register == "legal" && share.senderNote.isNotBlank()) {
            val shortNote = if (share.senderNote.length > 140) {
                share.senderNote.take(140) + "…"
            } else {
                share.senderNote
            }
            appendLine("Description: $shortNote")
        }
        append("${shareStateLabel(share)} · ${share.downloadCount}/${share.maxDownloads} downloads · ${shortDate(share.createdAt)}")
    }

    fun buildShareRegisterText(
        share: DocumentShare,
        events: JSONArray,
        fallbackEmail: String,
    ): String {
        val lines = mutableListOf<String>()
        lines += share.documentTitle.ifBlank { "Document" }
        lines += ""
        lines += "Register: ${share.registerLabel}"
        lines += "Type: ${share.shareLabel}"
        lines += "Shared by: ${share.ownerEmail.ifBlank { fallbackEmail }}"
        lines += "Created: ${shortDate(share.createdAt)}"
        lines += "Expires: ${shortDate(share.expiresAt)}"
        lines += "Status: ${shareStateLabel(share)}"
        when (share.shareType) {
            "privileged" -> if (share.claimedBy.isNotBlank()) {
                val claim = buildString {
                    append("Recipient: ${share.claimedBy}")
                    if (share.claimedAt != null) append(" — claimed ${shortDate(share.claimedAt)}")
                    if (share.claimedDevice.isNotBlank()) append(" (${share.claimedDevice})")
                }
                lines += claim
            } else {
                lines += "Recipient: waiting for the first WebAuth account to claim"
            }
            "anonymous" -> lines += "Recipient: Anonymous (identity not recorded)"
            else -> if (share.recipientEmail.isNotBlank()) lines += "Recipient: ${share.recipientEmail}"
        }
        lines += "Downloads: ${share.downloadCount} of ${share.maxDownloads}"
        if (share.senderNote.isNotBlank()) {
            lines += if (share.register == "legal") {
                "Legal description: ${share.senderNote}"
            } else {
                "Note: ${share.senderNote}"
            }
        } else if (share.register == "legal") {
            lines += "Legal description: not provided"
        }
        lines += ""
        lines += "Activity register:"
        if (events.length() == 0) {
            lines += "• No activity recorded yet."
        }
        val limit = minOf(events.length(), 50)
        for (index in 0 until limit) {
            val event = events.optJSONObject(index) ?: continue
            val whenText = shortDate(event.optString("accessed_at").ifBlank { null })
            val who = event.optString("email").let { if (it.equals("anonymous", ignoreCase = true)) "Anonymous" else it }
            val device = eventDevice(event)
            val line = buildString {
                append("• $whenText — ${eventLabel(event.optString("action"))}")
                if (who.isNotBlank()) append(" — $who")
                if (device.isNotBlank()) append(" ($device)")
            }
            lines += line
        }
        return lines.joinToString("\n")
    }

    fun incomingShareBody(
        share: DocumentShare,
        owner: String,
        canClaim: Boolean,
        claimedByYou: Boolean,
        title: String,
        fallbackEmail: String,
    ): String = buildString {
        appendLine(title)
        appendLine()
        appendLine("From: ${owner.ifBlank { "WebAuth user" }}")
        appendLine("Type: ${share.shareLabel}")
        appendLine("Expires: ${shortDate(share.expiresAt)}")
        appendLine("Downloads remaining: ${share.remainingDownloads} of ${share.maxDownloads}")
        if (share.senderNote.isNotBlank()) {
            appendLine(
                if (share.shareType == "privileged") "Legal description: ${share.senderNote}"
                else "Note: ${share.senderNote}"
            )
        }
        appendLine()
        when (share.shareType) {
            "privileged" -> when {
                canClaim -> append(
                    "Accepting this privileged legal share binds it to $fallbackEmail " +
                        "and records the claim time and device. Only this account can then download it."
                )
                claimedByYou -> append("This privileged legal share is already claimed by your account.")
                else -> append(
                    "This privileged legal share is claimed by ${share.claimedBy.ifBlank { "another account" }}."
                )
            }
            "anonymous" -> append(
                "This anonymous share can be opened by anyone holding the QR until it expires or reaches the limit. Access is recorded as Anonymous."
            )
            else -> append("This QR is not a WebAuth share.")
        }
    }

    fun documentVerificationBody(
        doc: DocumentSummary,
        result: JSONObject,
        events: JSONArray,
    ): String {
        val checks = result.optJSONObject("checks")
        return buildString {
            appendLine(doc.title)
            appendLine()
            appendLine(if (checks?.optBoolean("pades_valid") == true) "PAdES signature: valid" else "PAdES signature: invalid")
            appendLine(if (checks?.optBoolean("hash_match") == true) "Document hash: unchanged" else "Document hash: mismatch")
            appendLine(doc.signatureLevel)
            if (doc.selfieCaptured) appendLine("Signing photo: captured")
            checks?.optString("signature_time")?.takeIf { it.isNotBlank() }?.let { appendLine("Signed: $it") }
            appendLine()
            appendLine("Recent activity:")
            val shown = minOf(events.length(), 5)
            for (index in 0 until shown) {
                val event = events.optJSONObject(index) ?: continue
                val action = event.optString("action").ifBlank { "event" }
                val whenText = event.optString("accessed_at").replace('T', ' ').take(16)
                appendLine("• $action — $whenText")
            }
            appendLine()
            append("QR/link: ${doc.verifyUrl}")
        }
    }

    fun shareCreatedMessage(result: JSONObject): String {
        val share = result.optJSONObject("share")
        val url = result.optString("url")
        val recipient = share?.optString("recipient_email").orEmpty()
        val expires = share?.optString("expires_at").orEmpty()
        val maxDownloads = share?.optInt("max_downloads", 0) ?: 0
        val sent = result.optBoolean("email_sent", false)
        val emailError = result.optString("email_error").orEmpty()
        return buildString {
            if (sent) {
                appendLine("The link and one-time code were emailed to $recipient.")
            } else {
                appendLine("The link was created, but the email could not be sent.")
                if (emailError.isNotBlank()) appendLine(emailError)
            }
            appendLine()
            appendLine(url)
            appendLine()
            append("Expires $expires · $maxDownloads download(s).")
        }
    }
}
