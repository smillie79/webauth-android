package au.com.webauth

import au.com.webauth.ui.secureScreen
import au.com.webauth.ui.dpF
import au.com.webauth.ui.dp
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import au.com.webauth.ui.Palette
import au.com.webauth.ui.contentColumn
import au.com.webauth.ui.field
import au.com.webauth.ui.outlineButton
import au.com.webauth.ui.primaryButton
import au.com.webauth.ui.screenHeader
import au.com.webauth.ui.screenRoot
import au.com.webauth.ui.text
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import au.com.webauth.data.StorageMode
import au.com.webauth.data.VaultStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.util.UUID

class EditItemActivity : AppCompatActivity() {

    private lateinit var titleField: TextInputEditText
    private lateinit var usernameField: TextInputEditText
    private lateinit var passwordField: TextInputEditText
    private lateinit var websiteField: TextInputEditText
    private lateinit var folderField: MaterialAutoCompleteTextView
    private lateinit var notesField: TextInputEditText
    private var itemId: String? = null
    private var itemVersion: Int = 0
    private var itemType: String = "login"
    private var saving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        secureScreen()
        itemId = intent.getStringExtra(EXTRA_ID)
        itemVersion = intent.getIntExtra(EXTRA_VERSION, 0)
        itemType = intent.getStringExtra(EXTRA_TYPE) ?: "login"
        setContentView(buildView())
    }

    private fun buildView(): LinearLayout {
        val context = this
        val root = context.screenRoot()
        val scroll = android.widget.ScrollView(context).apply { isFillViewport = true; clipToPadding = false }
        val column = context.contentColumn()
        scroll.addView(column)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        column.addView(context.screenHeader(if (itemId == null) "Add Login" else "Edit Login") { finish() })

        val (titleContainer, titleInput) = context.field("Title", "Firm Portal")
        titleField = titleInput
        column.addView(titleContainer)

        val (usernameContainer, usernameInput) = context.field("Username / Email", "lawyer@firm.com.au")
        usernameField = usernameInput
        column.addView(usernameContainer)

        val passwordRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val (passwordContainer, passwordInput) = context.field("Password", "Password", password = true)
        passwordContainer.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        passwordField = passwordInput
        passwordRow.addView(passwordContainer)
        val dice = ImageButton(context).apply {
            setImageResource(R.drawable.ic_dice)
            imageTintList = ColorStateList.valueOf(Palette.GOLD_LIGHT)
            background = ContextCompat.getDrawable(context, R.drawable.bg_input)
            contentDescription = "Generate password"
            setPadding(context.dp(13), context.dp(13), context.dp(13), context.dp(13))
            layoutParams = LinearLayout.LayoutParams(context.dp(50), context.dp(50)).apply {
                marginStart = context.dp(10)
            }
            setOnClickListener {
                passwordField.setText(generatePassword())
            }
        }
        passwordRow.addView(dice)
        column.addView(passwordRow)

        val (websiteContainer, websiteInput) = context.field("Website (optional)", "https://example.com")
        websiteField = websiteInput
        column.addView(websiteContainer)

        column.addView(context.text("Folder", 12f, Palette.SLATE, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14); bottomMargin = context.dp(6) }
        })
        val folderLayout = TextInputLayout(context).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            boxBackgroundColor = Palette.INPUT
            setBoxStrokeColorStateList(ColorStateList.valueOf(Palette.GOLD))
            setBoxStrokeWidth(context.dp(1))
            setBoxCornerRadii(context.dpF(12f), context.dpF(12f), context.dpF(12f), context.dpF(12f))
            setHintEnabled(false)
            endIconMode = TextInputLayout.END_ICON_DROPDOWN_MENU
            setEndIconTintList(ColorStateList.valueOf(Palette.SLATE))
            setStartIconDrawable(R.drawable.ic_folder)
            setStartIconTintList(ColorStateList.valueOf(Palette.GOLD))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val folderInput = MaterialAutoCompleteTextView(context).apply {
            setTextColor(Palette.PARCHMENT)
            textSize = 16f
            setPadding(context.dp(14), context.dp(14), context.dp(14), context.dp(14))
            background = null
            inputType = InputType.TYPE_NULL
            setSimpleItems(arrayOf("Firm", "Personal", "Finance", "Other"))
            setText(intent.getStringExtra(EXTRA_FOLDER) ?: "Firm", false)
        }
        folderField = folderInput
        folderLayout.addView(folderInput)
        column.addView(folderLayout)

        column.addView(context.text("Notes", 12f, Palette.SLATE, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14); bottomMargin = context.dp(6) }
        })
        val notesLayout = TextInputLayout(context).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            boxBackgroundColor = Palette.INPUT
            setBoxStrokeColorStateList(ColorStateList.valueOf(Palette.GOLD))
            setBoxStrokeWidth(context.dp(1))
            setBoxCornerRadii(context.dpF(12f), context.dpF(12f), context.dpF(12f), context.dpF(12f))
            setHintEnabled(false)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val notesInput = TextInputEditText(context).apply {
            hint = "Optional notes"
            setHintTextColor(Palette.MUTED)
            setTextColor(Palette.PARCHMENT)
            textSize = 16f
            minLines = 2
            gravity = Gravity.TOP
            setPadding(context.dp(14), context.dp(14), context.dp(14), context.dp(14))
            background = null
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setText(intent.getStringExtra(EXTRA_NOTES).orEmpty())
        }
        notesField = notesInput
        notesLayout.addView(notesInput)
        column.addView(notesLayout)

        titleField.setText(intent.getStringExtra(EXTRA_TITLE).orEmpty())
        usernameField.setText(intent.getStringExtra(EXTRA_USERNAME).orEmpty())
        passwordField.setText(intent.getStringExtra(EXTRA_PASSWORD).orEmpty())
        websiteField.setText(intent.getStringExtra(EXTRA_URL).orEmpty())

        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(22) }
        }
        val cancel = context.outlineButton("Cancel") { finish() }
        cancel.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = context.dp(6)
        }
        buttons.addView(cancel)
        val save = context.primaryButton("Save") { save() }
        save.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = context.dp(6)
        }
        buttons.addView(save)
        column.addView(buttons)

        return root
    }

    private fun save() {
        if (saving) return
        val title = titleField.text?.toString()?.trim().orEmpty()
        if (title.isEmpty()) {
            titleField.error = "A title is required."
            return
        }
        val token = VaultPrefs(this).deviceToken
        val context = VaultSession.currentContext()
        if (token == null || context == null) {
            android.widget.Toast.makeText(this, "Unlock the vault first.", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        saving = true
        val key = context.vaultKey
        val generation = context.generation
        val id = itemId ?: UUID.randomUUID().toString()
        val targetVersion = if (itemId == null) 1 else itemVersion + 1
        val item = VaultItem(
            id = id,
            type = itemType,
            title = title,
            username = usernameField.text?.toString()?.trim().orEmpty(),
            password = passwordField.text?.toString().orEmpty(),
            url = websiteField.text?.toString()?.trim().orEmpty(),
            notes = notesField.text?.toString()?.trim().orEmpty(),
            version = targetVersion,
            folder = folderField.text?.toString()?.trim().orEmpty().ifBlank { "Firm" },
        )
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    check(VaultSession.isCurrent(generation)) { "Vault locked." }
                    val encrypted = VaultCrypto.encryptItem(key, id, itemType, targetVersion, item.toJson())
                    check(VaultSession.isCurrent(generation)) { "Vault locked." }
                    val newVersion = VaultApi.putItem(
                        token,
                        id,
                        itemType,
                        encrypted.ciphertext,
                        encrypted.nonce,
                        itemVersion,
                        epoch = context.epoch,
                    )
                    // D-22: record the accepted version in whichever store is authoritative.
                    // The server already has the change, so a local failure here must not
                    // be reported as a failed save; the next sync repairs the local copy.
                    val store = VaultStore(this@EditItemActivity)
                    when (val mode = store.resolveModeOrNull(key)) {
                        is StorageMode.Room -> try {
                            store.repository.recordServerAcceptedItem(
                                mode.scope,
                                key,
                                item.copy(version = newVersion),
                                context.epoch,
                            )
                        } catch (exc: CancellationException) {
                            throw exc
                        } catch (_: Exception) {
                            // Next sync re-applies the server copy.
                        }
                        is StorageMode.Legacy -> {
                            // D-49: one gate + one editor commit; an interruption can
                            // never leave high-water > live for a successful edit.
                            VaultPrefs(this@EditItemActivity).noteItemAcceptedVersion(
                                id,
                                newVersion,
                                formatV2 = true,
                            )
                        }
                        null -> Unit
                    }
                }
                finish()
            } catch (exc: Exception) {
                saving = false
                if (exc is VaultApiException && exc.status == 409) {
                    androidx.appcompat.app.AlertDialog.Builder(this@EditItemActivity)
                        .setTitle("Item changed elsewhere")
                        .setMessage(
                            "Another device changed this login. Close the editor and reopen it " +
                                "to see the latest version, or copy your changes before retrying."
                        )
                        .setPositiveButton("Close editor") { _, _ -> finish() }
                        .setNegativeButton("Keep editing", null)
                        .show()
                } else {
                    android.widget.Toast.makeText(
                        this@EditItemActivity,
                        exc.message ?: "Could not save the login.",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    private fun generatePassword(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#$%^&*"
        val random = SecureRandom()
        return buildString {
            repeat(20) { append(alphabet[random.nextInt(alphabet.length)]) }
        }
    }

    companion object {
        private const val EXTRA_ID = "id"
        private const val EXTRA_VERSION = "version"
        private const val EXTRA_TYPE = "type"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_USERNAME = "username"
        private const val EXTRA_PASSWORD = "password"
        private const val EXTRA_URL = "url"
        private const val EXTRA_NOTES = "notes"
        private const val EXTRA_FOLDER = "folder"

        fun intent(context: Context, item: VaultItem): Intent = Intent(context, EditItemActivity::class.java).apply {
            putExtra(EXTRA_ID, item.id)
            putExtra(EXTRA_VERSION, item.version)
            putExtra(EXTRA_TYPE, item.type)
            putExtra(EXTRA_TITLE, item.title)
            putExtra(EXTRA_USERNAME, item.username)
            putExtra(EXTRA_PASSWORD, item.password)
            putExtra(EXTRA_URL, item.url)
            putExtra(EXTRA_NOTES, item.notes)
            putExtra(EXTRA_FOLDER, item.folder)
        }
    }
}
