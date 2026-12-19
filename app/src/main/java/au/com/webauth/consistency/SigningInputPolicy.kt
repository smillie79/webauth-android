package au.com.webauth.consistency

import java.io.File

object SigningInputPolicy {
    const val MISSING_SELFIE_MESSAGE = "Signing photograph unavailable. Please capture it again."

    fun requireSelfie(selfieFile: File?) {
        if (selfieFile == null || !selfieFile.isFile || selfieFile.length() <= 0L) {
            throw IllegalStateException(MISSING_SELFIE_MESSAGE)
        }
    }
}
