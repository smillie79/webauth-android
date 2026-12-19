package au.com.webauth

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import au.com.webauth.ui.Palette
import au.com.webauth.ui.dp
import java.io.File
import java.util.UUID

/**
 * Front-camera signing photo. The image is private evidence attached to the signing event;
 * it is never placed in the signed PDF or the public verification page.
 */
class SelfieCaptureActivity : AppCompatActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var captureButton: Button
    private lateinit var status: TextView
    private var imageCapture: ImageCapture? = null
    private var outputFile: File? = null
    private var delivered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        val root = FrameLayout(this).apply { setBackgroundColor(Palette.NAVY) }
        previewView = PreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        root.addView(previewView)

        val panel = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(32))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            )
        }
        val title = TextView(this).apply {
            text = "Signing photo"
            textSize = 22f
            setTextColor(Palette.PARCHMENT)
            gravity = Gravity.CENTER
            setShadowLayer(6f, 0f, 1f, android.graphics.Color.BLACK)
        }
        status = TextView(this).apply {
            text = "Look at the front camera. The photo is stored privately with the signing evidence."
            textSize = 13f
            setTextColor(Palette.PARCHMENT)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(14))
            setShadowLayer(6f, 0f, 1f, android.graphics.Color.BLACK)
        }
        captureButton = Button(this).apply {
            text = "Take signing photo"
            isAllCaps = false
            textSize = 16f
            setTextColor(Palette.NAVY)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Palette.GOLD)
            setOnClickListener { capture() }
        }
        val cancel = Button(this).apply {
            text = "Cancel"
            isAllCaps = false
            setTextColor(Palette.GOLD_LIGHT)
            backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
            setOnClickListener { finish() }
        }
        panel.addView(title)
        panel.addView(status)
        panel.addView(captureButton, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)))
        panel.addView(cancel, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))
        root.addView(panel)
        setContentView(root)
        startCamera()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!delivered) outputFile?.delete()
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                provider.unbindAll()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_FRONT_CAMERA,
                    preview,
                    imageCapture,
                )
            } catch (exc: Exception) {
                captureButton.isEnabled = false
                status.text = "Front camera unavailable: ${exc.message ?: "camera error"}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun capture() {
        val capture = imageCapture ?: return
        captureButton.isEnabled = false
        status.text = "Capturing…"
        val file = File(cacheDir, "signing-${UUID.randomUUID()}.jpg")
        outputFile = file
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(
            options,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    delivered = true
                    setResult(
                        RESULT_OK,
                        Intent().putExtra(EXTRA_PATH, file.absolutePath),
                    )
                    finish()
                }

                override fun onError(exception: ImageCaptureException) {
                    captureButton.isEnabled = true
                    status.text = "Photo failed: ${exception.message ?: "camera error"}"
                }
            },
        )
    }

    companion object {
        const val EXTRA_PATH = "selfie_path"
    }
}
