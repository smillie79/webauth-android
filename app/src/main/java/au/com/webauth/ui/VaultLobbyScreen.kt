package au.com.webauth.ui

import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import au.com.webauth.R
import au.com.webauth.VaultItem

class VaultLobbyRefs(
    val root: View,
    val searchField: EditText,
    val adapter: VaultItemAdapter,
    val emptyView: TextView,
    val statusView: TextView,
)

/** View construction for the unlocked vault lobby. */
object VaultLobbyScreen {
    fun build(
        context: Context,
        onLock: () -> Unit,
        onAdd: () -> Unit,
        onItemClick: (VaultItem) -> Unit,
        onItemMenu: (View, VaultItem) -> Unit,
        onSearchChanged: () -> Unit,
    ): VaultLobbyRefs {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(8), context.dp(20), 0)
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(56)
        }
        header.addView(context.text("Password Vault", 22f, Palette.PARCHMENT, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(context.textLink("Lock", Palette.SLATE, onLock))
        root.addView(header)

        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(4); bottomMargin = context.dp(10) }
        }
        val search = EditText(context).apply {
            hint = "Search logins..."
            setHintTextColor(Palette.MUTED)
            setTextColor(Palette.PARCHMENT)
            textSize = 15f
            setSingleLine(true)
            background = ContextCompat.getDrawable(context, R.drawable.bg_input)
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
            compoundDrawablePadding = context.dp(10)
            setCompoundDrawableTintList(ColorStateList.valueOf(Palette.SLATE))
            layoutParams = LinearLayout.LayoutParams(0, context.dp(50), 1f)
        }
        searchRow.addView(search)
        val add = ImageButton(context).apply {
            setImageResource(R.drawable.ic_add)
            imageTintList = ColorStateList.valueOf(Palette.NAVY)
            background = ContextCompat.getDrawable(context, R.drawable.bg_gold_button)
            contentDescription = "Add login"
            setPadding(context.dp(13), context.dp(13), context.dp(13), context.dp(13))
            layoutParams = LinearLayout.LayoutParams(context.dp(50), context.dp(50)).apply {
                marginStart = context.dp(10)
            }
            setOnClickListener { onAdd() }
        }
        searchRow.addView(add)
        root.addView(searchRow)

        val listFrame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        val recycler = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(0, 0, 0, context.dp(20))
        }
        val itemAdapter = VaultItemAdapter(onClick = onItemClick, onMenu = onItemMenu)
        recycler.adapter = itemAdapter
        listFrame.addView(recycler, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        val empty = context.text(
            "No passwords yet.\nTap + to add your first login.",
            14f,
            Palette.SLATE,
            gravity = Gravity.CENTER,
        ).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
        listFrame.addView(empty)
        root.addView(listFrame)

        val status = context.text("", 12f, Palette.MUTED, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = context.dp(4) }
        }
        root.addView(status)
        search.doAfterTextChanged { onSearchChanged() }
        return VaultLobbyRefs(root, search, itemAdapter, empty, status)
    }
}
