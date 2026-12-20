package au.com.webauth

import android.app.Activity
import android.content.Context
import android.graphics.pdf.PdfDocument
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/** Shared helpers for the instrumented screen-flow tests. */
object ScreenTestSupport {
    private val PREF_FILES = listOf(
        "webauth_vault",
        "webauth_vault_cache",
        "webauth_pending_cleanup",
        "webauth_ui",
    )

    fun resetAppState(context: Context) {
        runCatching { VaultSession.lock() }
        runCatching { VaultApi.setDeviceId(0) }
        LegacyVaultSource.resetForTest()
        for (name in PREF_FILES) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        // Suppress the Android 13 notification permission prompt during tests.
        context.getSharedPreferences("webauth_ui", Context.MODE_PRIVATE).edit()
            .putBoolean("notification_prompted", true)
            .commit()
    }

    fun uniqueEmail(prefix: String = "screen"): String =
        "$prefix-${UUID.randomUUID()}@example.test"

    fun waitFor(
        scenario: ActivityScenario<out Activity>,
        timeoutMs: Long = 8_000,
        description: String = "condition",
        condition: () -> Boolean,
    ) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var lastError: Throwable? = null
        while (SystemClock.uptimeMillis() < deadline) {
            var ok = false
            try {
                scenario.onActivity { ok = condition() }
            } catch (exc: Throwable) {
                lastError = exc
            }
            if (ok) return
            Thread.sleep(30)
        }
        throw AssertionError("Timed out waiting for $description", lastError)
    }

    fun onMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }

    fun allViews(root: View): List<View> {
        val out = mutableListOf<View>()
        fun visit(view: View) {
            out.add(view)
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }
        visit(root)
        return out
    }

    fun textViews(root: View): List<TextView> = allViews(root).filterIsInstance<TextView>()

    fun editTexts(root: View): List<EditText> = allViews(root).filterIsInstance<EditText>()

    fun clickText(root: View, text: String, contains: Boolean = true): Boolean {
        val target = allViews(root).firstOrNull { view ->
            (view is TextView) && (
                if (contains) view.text?.toString()?.contains(text) == true
                else view.text?.toString() == text
                )
        } ?: return false
        return target.performClick()
    }

    fun textContaining(root: View, text: String): Boolean =
        textViews(root).any { it.text?.toString()?.contains(text) == true }

    fun rootOf(activity: Activity): View = activity.window.decorView

    fun readField(target: Any, name: String): Any? {
        val field = findField(target.javaClass, name)
            ?: throw NoSuchFieldException("${target.javaClass.name}.$name")
        field.isAccessible = true
        return field.get(target)
    }

    fun writeField(target: Any, name: String, value: Any?) {
        val field = findField(target.javaClass, name)
            ?: throw NoSuchFieldException("${target.javaClass.name}.$name")
        field.isAccessible = true
        field.set(target, value)
    }

    private fun findField(type: Class<*>, name: String): java.lang.reflect.Field? {
        var current: Class<*>? = type
        while (current != null) {
            try {
                return current.getDeclaredField(name)
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        return null
    }

    fun call(target: Any, name: String, vararg args: Any?): Any? {
        val methods = target.javaClass.declaredMethods.filter { it.name == name }
        val method = methods.firstOrNull { candidate ->
            candidate.parameterCount == args.size &&
                candidate.parameterTypes.indices.all { index ->
                    accepts(candidate.parameterTypes[index], args[index])
                }
        } ?: throw NoSuchMethodException(
            "${target.javaClass.name}.$name(${args.joinToString { it?.javaClass?.simpleName ?: "null" }})"
        )
        method.isAccessible = true
        return try {
            method.invoke(target, *args)
        } catch (exc: java.lang.reflect.InvocationTargetException) {
            throw exc.targetException
        }
    }

    private fun accepts(type: Class<*>, value: Any?): Boolean {
        if (value == null) return !type.isPrimitive
        if (type.isPrimitive) {
            return when (type) {
                Boolean::class.javaPrimitiveType -> value is Boolean
                Int::class.javaPrimitiveType -> value is Int
                Long::class.javaPrimitiveType -> value is Long
                Float::class.javaPrimitiveType -> value is Float
                Double::class.javaPrimitiveType -> value is Double
                else -> false
            }
        }
        return type.isAssignableFrom(value.javaClass)
    }

    fun validPdfBytes(): ByteArray {
        val document = PdfDocument()
        val page = document.startPage(PdfDocument.PageInfo.Builder(200, 200, 1).create())
        page.canvas.drawColor(android.graphics.Color.WHITE)
        document.finishPage(page)
        val out = ByteArrayOutputStream()
        document.writeTo(out)
        document.close()
        return out.toByteArray()
    }

    fun writeTempFile(context: Context, name: String, bytes: ByteArray): File {
        val file = File(context.cacheDir, name)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        return file
    }
}
