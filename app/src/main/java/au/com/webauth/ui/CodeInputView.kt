package au.com.webauth.ui

import android.content.Context
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import au.com.webauth.R

/**
 * Row of code boxes backed by one invisible EditText, so paste, backspace and
 * the soft keyboard behave normally while the UI keeps the showcase look.
 */
class CodeInputView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private val row = LinearLayout(context)
    private val hidden = EditText(context)
    private val boxes = mutableListOf<TextView>()
    private var codeLength = 6
    private var grouped = false

    var onComplete: ((String) -> Unit)? = null

    var text: String
        get() = hidden.text?.toString().orEmpty()
        set(value) {
            hidden.setText(value)
            hidden.setSelection(hidden.text?.length ?: 0)
            render()
        }

    init {
        orientation = VERTICAL
        layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        build()
    }

    fun configure(length: Int, grouped: Boolean = false) {
        if (length == codeLength && grouped == this.grouped && boxes.isNotEmpty()) return
        codeLength = length
        this.grouped = grouped
        build()
    }

    fun clear() {
        text = ""
    }

    fun focusAndShowKeyboard() {
        post {
            hidden.requestFocus()
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(hidden, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun build() {
        removeAllViews()
        row.removeAllViews()
        (row.parent as? ViewGroup)?.removeView(row)
        (hidden.parent as? ViewGroup)?.removeView(hidden)
        boxes.clear()

        val frame = FrameLayout(context)
        addView(frame, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER
        frame.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        for (index in 0 until codeLength) {
            if (grouped && index == codeLength / 2) {
                val dash = TextView(context).apply {
                    text = "–"
                    setTextColor(Palette.SLATE)
                    textSize = 18f
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(context.dp(12), context.dp(54))
                }
                row.addView(dash)
            }
            val box = TextView(context).apply {
                gravity = Gravity.CENTER
                setTextColor(Palette.PARCHMENT)
                textSize = 20f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                background = ContextCompat.getDrawable(context, R.drawable.bg_code_box)
                layoutParams = LinearLayout.LayoutParams(0, context.dp(54), 1f).apply {
                    marginStart = context.dp(3)
                    marginEnd = context.dp(3)
                }
            }
            boxes.add(box)
            row.addView(box)
        }

        hidden.apply {
            background = null
            setTextColor(android.graphics.Color.TRANSPARENT)
            isCursorVisible = false
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
            imeOptions = EditorInfo.IME_ACTION_DONE
            filters = arrayOf(InputFilter.LengthFilter(codeLength))
            alpha = 0.02f
            setPadding(0, 0, 0, 0)
        }
        frame.addView(hidden, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        frame.setOnClickListener { focusAndShowKeyboard() }
        row.setOnClickListener { focusAndShowKeyboard() }
        hidden.setOnFocusChangeListener { _, _ -> render() }
        hidden.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.hideSoftInputFromWindow(hidden.windowToken, 0)
                true
            } else false
        }
        hidden.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val value = s?.toString().orEmpty()
                if (value.length > codeLength) {
                    hidden.setText(value.take(codeLength))
                    hidden.setSelection(hidden.text?.length ?: 0)
                    return
                }
                render()
                if (value.length == codeLength) onComplete?.invoke(value)
            }
        })
        render()
    }

    private fun render() {
        val value = hidden.text?.toString().orEmpty()
        boxes.forEachIndexed { index, box ->
            box.text = if (index < value.length) value[index].toString() else ""
            val active = hidden.hasFocus() && index == value.length
            box.background = ContextCompat.getDrawable(
                context,
                if (active) R.drawable.bg_code_box_active else R.drawable.bg_code_box,
            )
        }
    }
}
