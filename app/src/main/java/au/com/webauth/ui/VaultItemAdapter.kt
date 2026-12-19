package au.com.webauth.ui

import android.content.res.ColorStateList
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import au.com.webauth.R
import au.com.webauth.VaultItem

class VaultItemAdapter(
    private val onClick: (VaultItem) -> Unit,
    private val onMenu: (View, VaultItem) -> Unit,
) : RecyclerView.Adapter<VaultItemAdapter.Holder>() {

    private val items = mutableListOf<VaultItem>()

    fun submit(newItems: List<VaultItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val context = parent.context
        val row = LinearLayout(context).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(2), context.dp(11), context.dp(2), context.dp(11))
            isClickable = true
            isFocusable = true
            background = ContextCompat.getDrawable(context, android.R.drawable.list_selector_background)
        }
        val iconBg = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = ContextCompat.getDrawable(context, R.drawable.bg_icon_circle)
            layoutParams = LinearLayout.LayoutParams(context.dp(42), context.dp(42))
        }
        val icon = ImageView(context).apply {
            imageTintList = ColorStateList.valueOf(Palette.GOLD)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(context.dp(22), context.dp(22))
        }
        iconBg.addView(icon)
        row.addView(iconBg)

        val copy = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(12)
            }
        }
        val title = TextView(context).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            textSize = 16f
            setTextColor(Palette.PARCHMENT)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            includeFontPadding = false
        }
        val subtitle = TextView(context).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            textSize = 12f
            setTextColor(Palette.SLATE)
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(2) }
        }
        copy.addView(title)
        copy.addView(subtitle)
        row.addView(copy)

        val menu = ImageButton(context).apply {
            setImageResource(R.drawable.ic_more_vert)
            imageTintList = ColorStateList.valueOf(Palette.SLATE)
            background = null
            contentDescription = "Login actions"
            setPadding(context.dp(8), context.dp(8), context.dp(8), context.dp(8))
        }
        row.addView(menu, LinearLayout.LayoutParams(context.dp(40), context.dp(40)))

        return Holder(row, icon, title, subtitle, menu)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.title.text = item.title
        holder.subtitle.text = item.username.ifBlank { item.url }.ifBlank { "No username" }
        holder.icon.setImageResource(iconFor(item))
        holder.row.setOnClickListener { onClick(item) }
        holder.menu.setOnClickListener { onMenu(it, item) }
    }

    override fun getItemCount(): Int = items.size

    private fun iconFor(item: VaultItem): Int {
        val haystack = "${item.title} ${item.url}".lowercase()
        return when {
            "mail" in haystack || "sogo" in haystack -> R.drawable.ic_mail
            "doc" in haystack || "sign" in haystack -> R.drawable.ic_document
            "portal" in haystack || "court" in haystack -> R.drawable.ic_devices
            else -> R.drawable.ic_key
        }
    }

    class Holder(
        val row: LinearLayout,
        val icon: ImageView,
        val title: TextView,
        val subtitle: TextView,
        val menu: ImageButton,
    ) : RecyclerView.ViewHolder(row)
}
