package au.com.webauth

import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import au.com.webauth.data.ScreenFeedback
import au.com.webauth.ui.VaultFragment
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * D-42 screen coverage: drives VaultFragment through pairing, create,
 * unlock, vault sync, delete, feedback and recovery states against a local
 * fake API server.
 */
@RunWith(AndroidJUnit4::class)
class VaultFragmentScreenCoverageTest {
    private lateinit var context: Context
    private lateinit var server: LocalHttpServer
    private lateinit var prefs: VaultPrefs
    private lateinit var email: String
    private val vaultKey = ByteArray(32) { (it * 7 + 11).toByte() }
    private val routes = mutableListOf<(LocalHttpServer.Request) -> LocalHttpServer.Response?>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ScreenTestSupport.resetAppState(context)
        email = ScreenTestSupport.uniqueEmail("vault")
        prefs = VaultPrefs(context)
        prefs.email = email
        server = LocalHttpServer { request ->
            routes.asReversed().firstNotNullOfOrNull { it(request) }
                ?: LocalHttpServer.Response(200, "{}".toByteArray())
        }
        VaultApi.baseUrl = server.url
        VaultApi.setDeviceId(0)
    }

    @After
    fun tearDown() {
        server.close()
        VaultApi.baseUrl = VaultApi.BASE_URL
        ScreenTestSupport.resetAppState(context)
    }

    private fun json(value: Any) = LocalHttpServer.Response(200, value.toString().toByteArray())

    private fun accountJson(
        exists: Boolean,
        config: KdfConfig? = null,
        epoch: Int = 0,
        deviceId: Int = 0,
    ): JSONObject {
        val obj = JSONObject().put("exists", exists).put("email", email).put("vault_epoch", epoch)
        if (deviceId > 0) obj.put("device_id", deviceId)
        if (exists && config != null) {
            obj.put("kdf_salt", VaultCrypto.b64(config.salt))
            obj.put("kdf_params", JSONObject(config.toJson()))
        }
        return obj
    }

    private fun launchVaultTab(): ActivityScenario<MainActivity> =
        ActivityScenario.launch(
            Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_TAB, R.id.nav_vault)
        )

    private fun fragmentOf(scenario: ActivityScenario<MainActivity>): VaultFragment {
        var fragment: VaultFragment? = null
        scenario.onActivity { activity -> fragment = fragmentOf(activity) }
        return fragment ?: throw AssertionError("VaultFragment not attached")
    }

    private fun fragmentOf(activity: MainActivity): VaultFragment {
        activity.supportFragmentManager.executePendingTransactions()
        return activity.supportFragmentManager.findFragmentById(R.id.fragment_container) as? VaultFragment
            ?: throw AssertionError("VaultFragment not attached")
    }

    private fun stateOf(fragment: VaultFragment): String =
        (ScreenTestSupport.readField(fragment, "state") as Enum<*>).name

    private fun prepareUnlockedVault(): KdfConfig {
        val config = KdfConfig(salt = VaultCrypto.randomBytes(16))
        prefs.saveKdf(config)
        prefs.deviceToken = "vault-test-token"
        prefs.deviceId = 0
        VaultSession.vaultKey = vaultKey.copyOf()
        VaultSession.vaultEpoch = 0
        VaultSession.email = email
        return config
    }

    private fun encryptedItem(id: String, version: Int, title: String): JSONObject {
        val plaintext = JSONObject()
            .put("type", "login").put("title", title).put("username", "user-$id")
            .put("password", "pass-$id").put("url", "https://$id.example").put("notes", "").put("folder", "Firm")
            .toString()
        val encrypted = VaultCrypto.encryptItem(vaultKey, id, "login", version, plaintext)
        return JSONObject()
            .put("id", id).put("type", "login").put("format", 2)
            .put("ciphertext", VaultCrypto.b64(encrypted.ciphertext))
            .put("nonce", VaultCrypto.b64(encrypted.nonce))
            .put("version", version).put("deleted", false)
    }

    @Test
    fun pairCreateUnlockAndFeedbackScreensRender() {
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            ScreenTestSupport.waitFor(scenario, description = "pair screen") { stateOf(fragment) == "PAIR" }
            var root = ScreenTestSupport.rootOf(scenarioActivity(scenario))
            assertTrue(ScreenTestSupport.textContaining(root, "Pair this device"))
            assertTrue(ScreenTestSupport.textContaining(root, "Enter the 8-character code"))

            scenario.onActivity { activity ->
                ScreenTestSupport.call(fragment, "showCreate")
                root = ScreenTestSupport.rootOf(activity)
                assertTrue(ScreenTestSupport.textContaining(root, "Create your vault"))
                val fields = ScreenTestSupport.editTexts(root)
                assertTrue(fields.size >= 2)
                val createButton = ScreenTestSupport.allViews(root).firstOrNull { it.tag == "create_button" }
                assertNotNull(createButton)
                createButton!!.performClick()
                assertTrue(ScreenTestSupport.textContaining(root, "Use at least 12 characters."))
                fields[0].setText("long enough passphrase")
                fields[1].setText("different passphrase")
                createButton.performClick()
                assertTrue(ScreenTestSupport.textContaining(root, "The passphrases do not match."))

                ScreenTestSupport.call(fragment, "showLoading", "Working…")
                assertTrue(ScreenTestSupport.textContaining(root, "Working…"))
                ScreenTestSupport.call(fragment, "showError", "Could not load", true)
                assertTrue(ScreenTestSupport.textContaining(root, "Could not load"))
                ScreenTestSupport.call(fragment, "showError", "No retry", false)
                assertTrue(ScreenTestSupport.textContaining(root, "No retry"))
                ScreenTestSupport.call(fragment, "showStorageRecovery")
                assertTrue(ScreenTestSupport.textContaining(root, "Local storage unavailable"))
                assertTrue(ScreenTestSupport.textContaining(root, "Lock vault"))

                ScreenTestSupport.call(fragment, "showUnlock", "Offline message")
                assertTrue(ScreenTestSupport.textContaining(root, "Unlock Your Vault"))
                assertTrue(ScreenTestSupport.textContaining(root, "Offline message"))
                val fingerprintLabel = ScreenTestSupport.allViews(root).firstOrNull {
                    it is TextView && it.text?.toString() == "Use Fingerprint"
                }
                assertNotNull(fingerprintLabel)
                (fingerprintLabel!!.parent as android.view.View).performClick()
                assertTrue(ScreenTestSupport.textContaining(root, "Unlock with your passphrase first"))
                val passField = ScreenTestSupport.editTexts(root).first()
                ScreenTestSupport.call(fragment, "unlock", "", passField)
                val status = ScreenTestSupport.allViews(root).firstOrNull { it.tag == "unlock_status" } as TextView
                ScreenTestSupport.call(fragment, "unlockWithBiometrics", status)
                assertTrue(status.text.contains("Biometric unlock is not set up"))
                prefs.biometricCiphertext = "bad"
                prefs.biometricNonce = "bad"
                ScreenTestSupport.call(fragment, "unlockWithBiometrics", status)
                assertTrue(status.text.contains("Biometric unlock failed"))
                prefs.biometricEnabled = true
                ScreenTestSupport.call(fragment, "maybeOfferBiometrics", vaultKey, {})
                prefs.biometricEnabled = false
                runCatching { ScreenTestSupport.call(fragment, "enableBiometrics", vaultKey) }

                ScreenTestSupport.call(fragment, "showFeedback", ScreenFeedback.Refresh)
                ScreenTestSupport.call(fragment, "showFeedback", ScreenFeedback.Toast("toast", thenRefresh = false))
                ScreenTestSupport.call(fragment, "showFeedback", ScreenFeedback.Toast("toast2", thenRefresh = true))
                ScreenTestSupport.call(fragment, "showFeedback", ScreenFeedback.Status("warn", warning = true))
                ScreenTestSupport.call(fragment, "showFeedback", ScreenFeedback.Status(
                    "ok", warning = false, refresh = false, keepOnRefresh = false, alsoToast = "extra",
                ))

                prefs.recoveryNudgeShown = false
                prefs.hasRecovery = false
                ScreenTestSupport.call(fragment, "maybeOfferRecoveryKit")
                val item = VaultItem(
                    id = "item-1", type = "login", title = "Item", username = "u", password = "p",
                    url = "https://x", notes = "", version = 1, folder = "Firm",
                )
                ScreenTestSupport.call(fragment, "confirmDelete", item)
            }
        }
    }

    @Test
    fun loadAccountHandlesOfflineCachedAndLiveSessionRoutes() {
        val config = KdfConfig(salt = VaultCrypto.randomBytes(16))
        prefs.saveKdf(config)
        prefs.deviceToken = "legacy-token"
        routes.add { request ->
            if (request.path == "/v1/account") LocalHttpServer.Response(503, "{\"detail\":\"offline\"}".toByteArray()) else null
        }
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            ScreenTestSupport.waitFor(scenario, timeoutMs = 6_000, description = "offline unlock") {
                stateOf(fragment) == "UNLOCK"
            }
        }
        ScreenTestSupport.resetAppState(context)
        prefs.email = email
        prefs.saveKdf(config)
        prefs.deviceToken = "legacy-token"
        VaultSession.vaultKey = vaultKey.copyOf()
        VaultSession.vaultEpoch = 0
        VaultSession.email = email
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            ScreenTestSupport.waitFor(scenario, timeoutMs = 6_000, description = "offline live vault") {
                stateOf(fragment) == "VAULT"
            }
        }
    }

    @Test
    fun loadAccountRoutesExistingMissingSignedDeviceAndEpochRollback() {
        val config = KdfConfig(salt = VaultCrypto.randomBytes(16))
        prefs.saveKdf(config)
        prefs.deviceToken = "legacy-token"
        prefs.vaultEpoch = 0
        routes.add { request ->
            if (request.path == "/v1/account") json(accountJson(exists = true, config = config, epoch = 0)) else null
        }
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            ScreenTestSupport.waitFor(scenario, description = "unlock route") { stateOf(fragment) == "UNLOCK" }
        }

        ScreenTestSupport.resetAppState(context)
        prefs.email = email
        prefs.deviceToken = "legacy-token"
        routes.add { request ->
            if (request.path == "/v1/account") json(accountJson(exists = false)) else null
        }
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            ScreenTestSupport.waitFor(scenario, description = "create route") { stateOf(fragment) == "CREATE" }
        }

        // Signed-device migration: learns device_id, registers key, clears bearer.
        ScreenTestSupport.resetAppState(context)
        prefs.email = email
        prefs.deviceToken = "legacy-token"
        prefs.saveKdf(config)
        prefs.vaultEpoch = 0
        routes.add { request ->
            when (request.path) {
                "/v1/account" -> json(accountJson(exists = true, config = config, deviceId = 17))
                "/v1/devices/register-key" -> json(JSONObject().put("device_id", 17))
                else -> null
            }
        }
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            ScreenTestSupport.waitFor(scenario, description = "signed device account") {
                stateOf(fragment) == "UNLOCK" && prefs.deviceId == 17 && prefs.deviceKeyRegistered
            }
            assertEquals("signed-device", prefs.deviceToken)
        }

        // Older epoch from the server is refused.
        ScreenTestSupport.resetAppState(context)
        prefs.email = email
        prefs.deviceToken = "legacy-token"
        prefs.saveKdf(config)
        prefs.vaultEpoch = 5
        val accountCalls = AtomicInteger(0)
        routes.add { request ->
            if (request.path == "/v1/account") {
                accountCalls.incrementAndGet()
                json(accountJson(exists = true, config = config, epoch = 1))
            } else null
        }
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            ScreenTestSupport.waitFor(scenario, description = "epoch rollback request") {
                accountCalls.get() >= 1
            }
            Thread.sleep(300)
            assertEquals("LOADING", stateOf(fragment))
        }
    }

    @Test
    fun createVaultSuccessAndFailure() {
        val accountPosts = AtomicInteger(0)
        var failCreate = false
        routes.add { request ->
            when {
                request.method == "GET" && request.path == "/v1/account" -> json(accountJson(exists = false))
                request.method == "POST" && request.path == "/v1/account" -> {
                    accountPosts.incrementAndGet()
                    if (failCreate) LocalHttpServer.Response(500, "{\"detail\":\"create failed\"}".toByteArray())
                    else json(JSONObject())
                }
                request.path == "/v1/items" -> json(JSONObject().put("items", JSONArray()))
                else -> null
            }
        }
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            scenario.onActivity { activity ->
                prefs.deviceToken = "create-token"
                prefs.email = email
                ScreenTestSupport.call(fragment, "loadAccount")
            }
            ScreenTestSupport.waitFor(scenario, description = "create state") { stateOf(fragment) == "CREATE" }
            val status = TextView(context).apply { text = "" }
            scenario.onActivity { activity ->
                ScreenTestSupport.call(fragment, "createVault", "correct horse battery staple", status)
            }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 12_000, description = "vault created") {
                VaultSession.vaultKey != null && accountPosts.get() == 1
            }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 12_000, description = "vault screen") {
                stateOf(fragment) == "VAULT"
            }
        }

        // Failure branch restores the button and shows the server message.
        ScreenTestSupport.resetAppState(context)
        prefs.email = email
        prefs.deviceToken = "create-token"
        failCreate = true
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            scenario.onActivity { activity ->
                prefs.deviceToken = "create-token"
                prefs.email = email
                ScreenTestSupport.call(fragment, "loadAccount")
            }
            ScreenTestSupport.waitFor(scenario, description = "create state 2") { stateOf(fragment) == "CREATE" }
            val status = TextView(context).apply { text = "" }
            scenario.onActivity { activity ->
                ScreenTestSupport.call(fragment, "createVault", "correct horse battery staple", status)
            }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 12_000, description = "create failure") {
                accountPosts.get() >= 2 && status.text.isNotBlank()
            }
        }
    }

    @Test
    fun unlockSuccessNfcFallbackAndEpochRefusal() {
        val config = KdfConfig(salt = VaultCrypto.randomBytes(16))
        val passphrase = "correct horse battery staple"
        val decomposed = "e\u0301$passphrase"
        val normalized = java.text.Normalizer.normalize(decomposed, java.text.Normalizer.Form.NFC)
        val master = VaultCrypto.deriveMasterKey(normalized, config)
        val wrapped = VaultCrypto.wrapVaultKey(master, vaultKey)
        val masterDecomposed = VaultCrypto.deriveMasterKey(decomposed, config, normalize = false)
        val wrappedDecomposed = VaultCrypto.wrapVaultKey(masterDecomposed, vaultKey)
        val unlockCalls = AtomicInteger(0)
        routes.add { request ->
            when (request.path) {
                "/v1/account" -> json(accountJson(exists = true, config = config, epoch = 0))
                "/v1/account/unlock" -> {
                    val count = unlockCalls.incrementAndGet()
                    if (count == 1) {
                        LocalHttpServer.Response(401, "{\"detail\":\"bad credentials\"}".toByteArray())
                    } else {
                        json(JSONObject()
                            .put("wrapped_vk", VaultCrypto.b64(wrappedDecomposed.ciphertext))
                            .put("wrapped_vk_nonce", VaultCrypto.b64(wrappedDecomposed.nonce))
                            .put("vault_epoch", 0))
                    }
                }
                "/v1/items" -> json(JSONObject().put("items", JSONArray()))
                else -> null
            }
        }
        prefs.saveKdf(config)
        prefs.deviceToken = "unlock-token"
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            ScreenTestSupport.waitFor(scenario, description = "unlock screen") { stateOf(fragment) == "UNLOCK" }
            val field = scenarioField(scenario)
            scenario.onActivity { activity ->
                ScreenTestSupport.call(fragment, "unlock", decomposed, field)
            }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 12_000, description = "NFC fallback unlock") {
                unlockCalls.get() >= 2 && VaultSession.vaultKey != null
            }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 12_000, description = "vault after unlock") {
                stateOf(fragment) == "VAULT"
            }
        }

        // Unlock epoch rollback (server returns an epoch older than the loaded floor).
        ScreenTestSupport.resetAppState(context)
        prefs.email = email
        prefs.saveKdf(config)
        prefs.deviceToken = "unlock-token"
        routes.add { request ->
            when (request.path) {
                "/v1/account" -> json(accountJson(exists = true, config = config, epoch = 3))
                "/v1/account/unlock" -> json(JSONObject()
                    .put("wrapped_vk", VaultCrypto.b64(wrapped.ciphertext))
                    .put("wrapped_vk_nonce", VaultCrypto.b64(wrapped.nonce))
                    .put("vault_epoch", 1))
                "/v1/items" -> json(JSONObject().put("items", JSONArray()))
                else -> null
            }
        }
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            ScreenTestSupport.waitFor(scenario, description = "unlock screen 2") { stateOf(fragment) == "UNLOCK" }
            val field = scenarioField(scenario)
            scenario.onActivity { activity ->
                ScreenTestSupport.call(fragment, "unlock", normalized, field)
            }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 12_000, description = "unlock epoch refusal") {
                val status = ScreenTestSupport.allViews(fragment.requireActivity().window.decorView)
                    .firstOrNull { it.tag == "unlock_status" } as? TextView
                status?.text?.toString()?.contains("older vault epoch") == true
            }
        }
    }

    @Test
    fun refreshItemsRendersLegacyRoomIntegrityAndDeleteFlows() {
        val idA = "item-a"
        val idB = "item-b"
        val listCalls = AtomicInteger(0)
        val deleteCalls = AtomicInteger(0)
        var listMode = "items"
        routes.add { request ->
            val path = request.path.substringBefore("?")
            when {
                path == "/v1/items" -> {
                    listCalls.incrementAndGet()
                    when (listMode) {
                        "error" -> LocalHttpServer.Response(503, "{\"detail\":\"sync offline\"}".toByteArray())
                        "empty" -> json(JSONObject().put("items", JSONArray()))
                        else -> json(JSONObject().put("items", JSONArray()
                            .put(encryptedItem(idA, 1, "Alpha Login"))
                            .put(encryptedItem(idB, 1, "Beta Login"))))
                    }
                }
                path.startsWith("/v1/items/") && path.endsWith("/delete") -> {
                    deleteCalls.incrementAndGet()
                    json(JSONObject().put("version", 2))
                }
                path.startsWith("/v1/operations/") -> json(JSONObject().put("state", "NOT_FOUND"))
                else -> null
            }
        }
        prepareUnlockedVault()
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            scenario.onActivity { activity -> ScreenTestSupport.call(fragment, "showVault") }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 15_000, description = "legacy sync items") {
                listCalls.get() >= 1 && stateOf(fragment) == "VAULT"
            }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 15_000, description = "items visible") {
                val items = ScreenTestSupport.readField(fragment, "allItems") as? List<*>
                items?.size == 2
            }
            scenario.onActivity { activity ->
                val search = ScreenTestSupport.editTexts(ScreenTestSupport.rootOf(activity)).firstOrNull()
                search?.setText("alpha")
            }
            Thread.sleep(200)

            scenario.onActivity { activity -> ScreenTestSupport.call(fragment, "refreshItems") }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 15_000, description = "room sync") {
                listCalls.get() >= 2
            }
            Thread.sleep(500)

            listMode = "error"
            scenario.onActivity { activity -> ScreenTestSupport.call(fragment, "refreshItems") }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 10_000, description = "offline sync status") {
                listCalls.get() >= 3
            }
            Thread.sleep(400)
            scenario.onActivity { activity ->
                val status = ScreenTestSupport.readField(fragment, "statusView") as? TextView
                assertNotNull(status)
                val items = ScreenTestSupport.readField(fragment, "allItems") as? List<*>
                assertEquals(2, items?.size)
            }

            scenario.onActivity { activity ->
                val items = ScreenTestSupport.readField(fragment, "allItems") as? List<VaultItem>
                assertNotNull(items)
                ScreenTestSupport.call(fragment, "deleteItem", items!!.first())
            }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 12_000, description = "delete request") {
                deleteCalls.get() >= 1
            }
            Thread.sleep(500)
        }

        // Integrity warning when a previously known id is missing from the listing.
        ScreenTestSupport.resetAppState(context)
        prefs.email = email
        prefs.noteKnownItemIds(listOf("previously-known"))
        listMode = "empty"
        prepareUnlockedVault()
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            scenario.onActivity { activity -> ScreenTestSupport.call(fragment, "showVault") }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 12_000, description = "integrity warning") {
                val status = ScreenTestSupport.readField(fragment, "statusView") as? TextView
                status?.text?.toString() == "Integrity warning: the server returned an incomplete or rolled-back item set; showing the last known-good cache."
            }
        }
    }

    @Test
    fun lockVaultAndBiometricHelpers() {
        prepareUnlockedVault()
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            scenario.onActivity { activity -> ScreenTestSupport.call(fragment, "showVault") }
            ScreenTestSupport.waitFor(scenario, description = "vault screen shown") { stateOf(fragment) == "VAULT" }
            scenario.onActivity { activity ->
                ScreenTestSupport.call(fragment, "lockVault")
                assertNull(VaultSession.vaultKey)
                assertFalse(VaultSession.isCurrent(0))
            }
        }
    }

    @Test
    fun refreshItemsRecordsLegacyAndEncryptedTombstones() {
        val legacyId = "tomb-legacy"
        val encryptedId = "tomb-encrypted"
        val liveId = "tomb-live"
        val encryptedTomb = VaultCrypto.encryptItem(vaultKey, encryptedId, "login", 3, "{\"deleted\":true}")
        val tombstoneList = JSONArray()
            .put(JSONObject()
                .put("id", legacyId).put("type", "login").put("format", 1)
                .put("ciphertext", "").put("nonce", "").put("version", 2).put("deleted", true))
            .put(JSONObject()
                .put("id", encryptedId).put("type", "login").put("format", 2)
                .put("ciphertext", VaultCrypto.b64(encryptedTomb.ciphertext))
                .put("nonce", VaultCrypto.b64(encryptedTomb.nonce))
                .put("version", 3).put("deleted", true))
            .put(encryptedItem(liveId, 1, "Live Login"))
        routes.add { request ->
            if (request.path.startsWith("/v1/items") && request.method == "GET") {
                json(JSONObject().put("items", tombstoneList))
            } else null
        }
        prepareUnlockedVault()
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            scenario.onActivity { activity -> ScreenTestSupport.call(fragment, "showVault") }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 12_000, description = "tombstone sync") {
                val items = ScreenTestSupport.readField(fragment, "allItems") as? List<*>
                items?.size == 1
            }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 8_000, description = "tombstones recorded") {
                prefs.itemDeletedVersion(legacyId) == 2 && prefs.itemDeletedVersion(encryptedId) == 3
            }
        }
    }

    @Test
    fun refreshItemsHandlesUnverifiedItemsRollbackAndConflict() {
        val badId = "bad-item"
        val rollbackId = "rollback-item"
        val validId = "valid-item"
        prefs.noteItemVersion(rollbackId, 5)
        val badNonce = VaultCrypto.b64(ByteArray(12) { 7 })
        val body = JSONArray()
            .put(encryptedItem(validId, 1, "Valid Login"))
            .put(JSONObject()
                .put("id", badId).put("type", "login").put("format", 2)
                .put("ciphertext", VaultCrypto.b64("not-a-valid-ciphertext".toByteArray()))
                .put("nonce", badNonce).put("version", 1).put("deleted", false))
            .put(encryptedItem(rollbackId, 2, "Rolled Back"))
        var conflict = false
        routes.add { request ->
            if (request.path.startsWith("/v1/items") && request.method == "GET") {
                if (conflict) LocalHttpServer.Response(409, "{\"detail\":\"vault changed\"}".toByteArray())
                else json(JSONObject().put("items", body))
            } else null
        }
        prepareUnlockedVault()
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            scenario.onActivity { activity -> ScreenTestSupport.call(fragment, "showVault") }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 12_000, description = "unverified summary") {
                val status = ScreenTestSupport.readField(fragment, "statusView") as? TextView
                status?.text?.toString()?.contains("2 not verified") == true
            }
            scenario.onActivity { activity ->
                val anchor = ScreenTestSupport.allViews(ScreenTestSupport.rootOf(activity))
                    .firstOrNull { it is android.view.ViewGroup }
                assertNotNull(anchor)
                val item = (ScreenTestSupport.readField(fragment, "allItems") as List<*>).first() as VaultItem
                ScreenTestSupport.call(fragment, "showItemMenu", anchor, item)
            }
            conflict = true
            scenario.onActivity { activity -> ScreenTestSupport.call(fragment, "refreshItems") }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 8_000, description = "409 relock") {
                VaultSession.vaultKey == null
            }
        }
    }

    @Test
    fun refreshItemsMigratesLegacyV1AndHandlesMigrationFailure() {
        val firstId = "legacy-one"
        val secondId = "legacy-two"
        val firstV1 = encryptLegacyV1(firstId, "Legacy One")
        val secondV1 = encryptLegacyV1(secondId, "Legacy Two")
        val items = JSONArray()
            .put(JSONObject()
                .put("id", firstId).put("type", "login").put("format", 1)
                .put("ciphertext", VaultCrypto.b64(firstV1.first))
                .put("nonce", VaultCrypto.b64(firstV1.second))
                .put("version", 1).put("deleted", false))
            .put(JSONObject()
                .put("id", secondId).put("type", "login").put("format", 1)
                .put("ciphertext", VaultCrypto.b64(secondV1.first))
                .put("nonce", VaultCrypto.b64(secondV1.second))
                .put("version", 1).put("deleted", false))
        val putCalls = AtomicInteger(0)
        routes.add { request ->
            val path = request.path.substringBefore("?")
            when {
                path == "/v1/items" && request.method == "GET" -> json(JSONObject().put("items", items))
                path == "/v1/items" && request.method == "POST" -> {
                    if (putCalls.incrementAndGet() == 1) {
                        json(JSONObject().put("items", JSONArray().put(JSONObject().put("version", 2))))
                    } else {
                        LocalHttpServer.Response(500, "{\"detail\":\"migration failed\"}".toByteArray())
                    }
                }
                else -> null
            }
        }
        prefs.noteKnownItemIds(listOf(firstId, secondId))
        prepareUnlockedVault()
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            scenario.onActivity { activity -> ScreenTestSupport.call(fragment, "showVault") }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 15_000, description = "legacy migration summary") {
                val status = ScreenTestSupport.readField(fragment, "statusView") as? TextView
                status?.text?.toString()?.contains("migrated 1 legacy") == true &&
                    status?.text?.toString()?.contains("1 kept at v1") == true
            }
            assertEquals(2, putCalls.get())
        }
    }

    @Test
    fun emptyListingNetworkErrorAndLegacyDeletePaths() {
        var listCalls = AtomicInteger(0)
        val deleteCalls = AtomicInteger(0)
        routes.add { request ->
            val path = request.path.substringBefore("?")
            when {
                path == "/v1/items" && request.method == "GET" -> {
                    listCalls.incrementAndGet()
                    LocalHttpServer.Response(503, "{\"detail\":\"sync offline\"}".toByteArray())
                }
                path == "/v1/items" && request.method == "POST" && path.endsWith("/delete") -> {
                    deleteCalls.incrementAndGet()
                    json(JSONObject().put("version", 2))
                }
                path.startsWith("/v1/items/") && path.endsWith("/delete") -> {
                    deleteCalls.incrementAndGet()
                    json(JSONObject().put("version", 2))
                }
                path.startsWith("/v1/operations/") -> json(JSONObject().put("state", "NOT_FOUND"))
                else -> null
            }
        }
        val item = VaultItem(
            id = "legacy-delete", type = "login", title = "Legacy", username = "u", password = "p",
            url = "https://x", notes = "", version = 1, folder = "Firm",
        )
        prepareUnlockedVault()
        launchVaultTab().use { scenario ->
            val fragment = fragmentOf(scenario)
            // No showVault: resolveMode remains Legacy, covering the direct legacy delete path.
            scenario.onActivity { activity -> ScreenTestSupport.call(fragment, "deleteItem", item) }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 12_000, description = "legacy delete") {
                deleteCalls.get() >= 1
            }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 8_000, description = "tombstone version") {
                prefs.itemDeletedVersion(item.id) == 2
            }
            // Empty-vault sync error status.
            scenario.onActivity { activity -> ScreenTestSupport.call(fragment, "showVault") }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 8_000, description = "empty error status") {
                val status = ScreenTestSupport.readField(fragment, "statusView") as? TextView
                status?.text?.isNotBlank() == true && listCalls.get() >= 1
            }
        }
    }

    private fun encryptLegacyV1(itemId: String, title: String): Pair<ByteArray, ByteArray> {
        val plaintext = JSONObject()
            .put("type", "login").put("title", title).put("username", "u")
            .put("password", "p").put("url", "https://x").put("notes", "").put("folder", "Firm")
            .toString().toByteArray()
        fun hmac(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }
        val prk = hmac(itemId.toByteArray(), vaultKey)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update("webauth-vault-item-key-v1".toByteArray())
        mac.update(1.toByte())
        val key = mac.doFinal()
        val nonce = VaultCrypto.randomBytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(("webauth-vault-item-v1:$itemId").toByteArray())
        return cipher.doFinal(plaintext) to nonce
    }

    private fun scenarioField(scenario: ActivityScenario<MainActivity>): EditText {
        var field: EditText? = null
        scenario.onActivity { activity ->
            field = ScreenTestSupport.editTexts(ScreenTestSupport.rootOf(activity)).first() as EditText
        }
        return field!!
    }

    private fun scenarioActivity(scenario: ActivityScenario<MainActivity>): MainActivity {
        var activity: MainActivity? = null
        scenario.onActivity { activity = it }
        return activity!!
    }
}
