package au.com.webauth.ui

import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import au.com.webauth.R

/** View construction for the loading, error and storage-recovery states. */
object VaultStatusScreens {
    fun showLoading(context: Context, host: ViewGroup, message: String) {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(context.dp(24), context.dp(24), context.dp(24), context.dp(24))
        }
        column.addView(ProgressBar(context))
        column.addView(context.text(message, 14f, Palette.SLATE, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14) }
        })
        host.removeAllViews()
        host.addView(column, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
    }

    fun showError(context: Context, host: ViewGroup, message: String, retry: Boolean, onRetry: () -> Unit) {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(context.dp(28), context.dp(28), context.dp(28), context.dp(28))
        }
        column.addView(context.icon(R.drawable.ic_info, 44, Palette.GOLD))
        column.addView(context.text(message, 14f, Palette.SLATE, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14) }
        })
        if (retry) {
            column.addView(context.primaryButton("Retry", R.drawable.ic_refresh, onRetry))
        }
        host.removeAllViews()
        host.addView(column, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
    }

    fun showStorageRecovery(
        context: Context,
        host: ViewGroup,
        onRetry: () -> Unit,
        onLock: () -> Unit,
    ) {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(context.dp(28), context.dp(28), context.dp(28), context.dp(28))
        }
        column.addView(context.icon(R.drawable.ic_info, 44, Palette.GOLD))
        column.addView(context.text("Local storage unavailable", 20f, Palette.PARCHMENT, bold = true, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14) }
        })
        column.addView(context.text(
            "WebAuth could not read its local vault database, so it has stopped rather than " +
                "write to an old local store. Your server vault has not been changed. Retry after " +
                "unlocking, or lock and unlock again.",
            14f,
            Palette.SLATE,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(10) }
        })
        column.addView(context.primaryButton("Retry", R.drawable.ic_refresh, onRetry).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(22) }
        })
        column.addView(context.textLink("Lock vault", Palette.SLATE, onLock).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14) }
        })
        host.removeAllViews()
        host.addView(column, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
    }
}
