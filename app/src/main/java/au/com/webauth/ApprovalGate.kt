package au.com.webauth

import android.content.Context
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * Requires the person holding the phone to prove it with a fingerprint/face or the
 * screen-lock PIN, pattern or password before a sign-in or a new device is approved.
 * It fails closed: with no screen lock set, nothing can be approved.
 *
 * This confirms presence in the app. The approval request itself is still signed by
 * the device key, which is not tied to this prompt.
 */
object ApprovalGate {
    const val NO_SCREEN_LOCK =
        "Set a screen lock (PIN, pattern or fingerprint) on this phone to approve sign-ins."

    /**
     * Strong biometrics or the device credential. Android 9 and 10 cannot combine
     * "strong" with the device credential, so they accept any enrolled biometric.
     */
    private fun authenticators(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        } else {
            BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        }

    fun available(context: Context): Boolean =
        BiometricManager.from(context).canAuthenticate(authenticators()) ==
            BiometricManager.BIOMETRIC_SUCCESS

    /**
     * Shows the system prompt. [onApproved] runs only after a successful check.
     * [onDenied] gets a message to show, or an empty string when the person simply backed out.
     */
    fun confirm(
        activity: FragmentActivity,
        title: String,
        subtitle: String,
        onApproved: () -> Unit,
        onDenied: (String) -> Unit,
    ) {
        if (!available(activity)) {
            onDenied(NO_SCREEN_LOCK)
            return
        }
        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onApproved()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    val backedOut = errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                        errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                        errorCode == BiometricPrompt.ERROR_CANCELED
                    onDenied(if (backedOut) "" else errString.toString())
                }
            },
        )
        // No negative button: it is not allowed together with the device credential.
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(authenticators())
            .build()
        prompt.authenticate(info)
    }
}
