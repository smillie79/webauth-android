package au.com.webauth

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VaultCacheInstrumentedTest {
    private lateinit var context: Context
    private lateinit var prefs: android.content.SharedPreferences
    private val key = ByteArray(32) { (it + 1).toByte() }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        prefs = context.getSharedPreferences("webauth_vault_cache", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        prefs.edit().clear().commit()
        key.fill(0)
    }

    @Test
    fun emptyCacheReturnsEmptyList() {
        assertTrue(VaultCache(context).load(key).isEmpty())
    }

    @Test
    fun saveAndLoadRoundTripsVaultItems() {
        val items = listOf(
            VaultItem(
                id = "item-1",
                title = "Example login",
                username = "ian",
                password = "secret",
                url = "https://example.test",
                notes = "notes",
                version = 4,
                folder = "Firm",
            ),
        )
        VaultCache(context).save(items, key)
        assertEquals(items, VaultCache(context).load(key))
    }

    @Test
    fun corruptCacheThrowsInsteadOfLookingEmpty() {
        prefs.edit().putString("items", "definitely-not-a-valid-encrypted-cache").commit()
        val error = runCatching { VaultCache(context).load(key) }.exceptionOrNull()
        assertTrue("Expected VaultCacheException, got $error", error is VaultCacheException)
    }

    @Test
    fun wrongVaultKeyThrowsInsteadOfLookingEmpty() {
        val item = VaultItem(
            id = "item-2",
            title = "Second",
            username = "u",
            password = "p",
            url = "",
            notes = "",
            version = 1,
        )
        VaultCache(context).save(listOf(item), key)
        val wrongKey = ByteArray(32) { 99 }
        try {
            val error = runCatching { VaultCache(context).load(wrongKey) }.exceptionOrNull()
            assertTrue("Expected VaultCacheException, got $error", error is VaultCacheException)
        } finally {
            wrongKey.fill(0)
        }
    }
}
