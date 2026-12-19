package au.com.webauth

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class DocumentsActivityLifecycleTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun documentsActivityRecreatesWithoutCrash() {
        val key = ByteArray(32) { 7 }
        VaultSession.vaultKey = key
        VaultSession.vaultEpoch = 1
        try {
            val intent = Intent(context, DocumentsActivity::class.java)
                .putExtra(DocumentsActivity.EXTRA_TAB, DocumentsActivity.TAB_SHARING)
            ActivityScenario.launch<DocumentsActivity>(intent).use { scenario ->
                scenario.onActivity { activity ->
                    assertFalse(activity.isFinishing)
                    assertNotNull(activity.window.decorView)
                }
                scenario.recreate()
                scenario.onActivity { activity ->
                    assertFalse(activity.isFinishing)
                    assertNotNull(activity.window.decorView)
                }
            }
        } finally {
            VaultSession.lock()
        }
    }

    @Test
    fun pendingUploadSurvivesRecreationWithoutSavingDeviceToken() {
        val key = ByteArray(32) { 7 }
        VaultSession.vaultKey = key
        VaultSession.vaultEpoch = 1
        val store = DocumentFileStore(context)
        val staged = store.newPendingFile("restore-test-").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val secret = "WR_DEVICE_TOKEN_MUST_NOT_APPEAR_IN_SAVED_STATE"
        val prefs = VaultPrefs(context)
        val previousToken = prefs.deviceToken
        try {
            ActivityScenario.launch(DocumentsActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    setPendingUpload(activity, staged.absolutePath, "restore.pdf", "application/pdf")
                    setPendingStage(activity, "AWAITING_SELFIE")
                }

                // Even with a device token in prefs, saving state must not include it.
                prefs.deviceToken = secret
                scenario.onActivity { activity ->
                    val outState = Bundle()
                    val save = DocumentsActivity::class.java.getDeclaredMethod(
                        "onSaveInstanceState",
                        Bundle::class.java,
                    )
                    save.isAccessible = true
                    save.invoke(activity, outState)
                    assertNull(outState.getString("documents_state_upload_token"))
                    val values = collectBundleValues(outState)
                    assertFalse(
                        "Device token leaked into saved state",
                        values.any { it is String && it.contains(secret) },
                    )
                    assertEquals(staged.absolutePath, outState.getString("documents_state_upload_path"))
                }

                scenario.recreate()

                scenario.onActivity { activity ->
                    val pending = getPendingUpload(activity)
                    assertNotNull("Pending upload should survive recreation", pending)
                    assertEquals(staged.absolutePath, pending?.first)
                    assertEquals("restore.pdf", pending?.second)
                    assertEquals("application/pdf", pending?.third)
                    assertEquals("AWAITING_SELFIE", getPendingStageName(activity))
                }
            }
        } finally {
            prefs.deviceToken = previousToken
            staged.delete()
            VaultSession.lock()
        }
    }

    private fun setPendingUpload(activity: DocumentsActivity, path: String, name: String, mime: String) {
        val pendingClass = Class.forName("au.com.webauth.DocumentsActivity\$PendingUpload")
        val constructor = pendingClass.getDeclaredConstructor(
            String::class.java,
            String::class.java,
            String::class.java,
        ).apply { isAccessible = true }
        val pending = constructor.newInstance(path, name, mime)
        val field = DocumentsActivity::class.java.getDeclaredField("pendingUpload").apply {
            isAccessible = true
        }
        field.set(activity, pending)
    }

    private fun setPendingStage(activity: DocumentsActivity, stageName: String) {
        val stageClass = Class.forName("au.com.webauth.DocumentsActivity\$PendingStage")
        val stage = stageClass.enumConstants.first { (it as Enum<*>).name == stageName }
        val field = DocumentsActivity::class.java.getDeclaredField("pendingStage").apply {
            isAccessible = true
        }
        field.set(activity, stage)
    }

    private fun getPendingUpload(activity: DocumentsActivity): Triple<String, String, String>? {
        val field = DocumentsActivity::class.java.getDeclaredField("pendingUpload").apply {
            isAccessible = true
        }
        val pending = field.get(activity) ?: return null
        val cls = pending.javaClass
        val path = cls.getDeclaredMethod("getPath").invoke(pending) as String
        val name = cls.getDeclaredMethod("getName").invoke(pending) as String
        val mime = cls.getDeclaredMethod("getMime").invoke(pending) as String
        return Triple(path, name, mime)
    }

    private fun getPendingStageName(activity: DocumentsActivity): String? {
        val field = DocumentsActivity::class.java.getDeclaredField("pendingStage").apply {
            isAccessible = true
        }
        return (field.get(activity) as? Enum<*>)?.name
    }

    private fun collectBundleValues(bundle: Bundle): List<Any?> {
        val values = mutableListOf<Any?>()
        for (key in bundle.keySet()) {
            when (val value = bundle.get(key)) {
                is Bundle -> values.addAll(collectBundleValues(value))
                is Array<*> -> values.addAll(value.toList())
                else -> values.add(value)
            }
        }
        return values
    }
}
