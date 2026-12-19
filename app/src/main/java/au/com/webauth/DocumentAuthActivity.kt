package au.com.webauth

import au.com.webauth.ui.icon
import au.com.webauth.ui.dp
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import au.com.webauth.ui.Palette
import au.com.webauth.ui.contentColumn
import au.com.webauth.ui.dialogRoot
import au.com.webauth.ui.outlineButton
import au.com.webauth.ui.primaryButton
import au.com.webauth.ui.screenHeader
import au.com.webauth.ui.screenRoot
import au.com.webauth.ui.text

class DocumentAuthActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val context = this
        window?.setTitle("")
        supportActionBar?.hide()
        window?.setGravity(Gravity.BOTTOM)
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        window?.setDimAmount(0.65f)
        val root = context.dialogRoot()
        val scroll = android.widget.ScrollView(context).apply { isFillViewport = true; clipToPadding = false }
        val column = context.contentColumn()
        scroll.addView(column)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        column.addView(context.screenHeader("Document Authentication"))
        column.addView(context.icon(R.drawable.ic_document, 90, Palette.PARCHMENT).apply {
            layoutParams = LinearLayout.LayoutParams(context.dp(90), context.dp(90)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = context.dp(28)
            }
        })
        column.addView(context.text(
            "Secure Document Service",
            22f,
            Palette.PARCHMENT,
            bold = true,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(20) }
        })
        column.addView(context.text(
            "Open the firm's document authentication and signing service in your browser.",
            14f,
            Palette.SLATE,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(10) }
        })
        column.addView(context.primaryButton("Open Document Service", R.drawable.ic_check) {
            open(AppLinks.DOCUMENTS)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(28) }
        })
        column.addView(context.outlineButton("Open Portal") {
            open(AppLinks.WEBAUTH)
        })

        setContentView(root)
    }

    private fun open(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            android.widget.Toast.makeText(this, "No browser is available.", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}
