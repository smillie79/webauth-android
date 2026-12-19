package au.com.webauth

import au.com.webauth.data.DeletionFailurePolicy
import au.com.webauth.data.LegacyMigrationMetadata
import au.com.webauth.data.RoomBookkeeping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** D-22: pure logic behind routing screens through Room. */
class D22StorageRoutingTest {

    // ---- DeletionFailurePolicy: only a definite refusal may un-hide an item ----

    @Test
    fun clientErrorsAreDefinitiveRefusals() {
        for (status in listOf(400, 401, 403, 409, 410, 422)) {
            assertTrue("HTTP $status", DeletionFailurePolicy.isDefinitiveRefusal(status))
        }
    }

    @Test
    fun ambiguousOutcomesAreNeverTreatedAsRefusals() {
        // 404 can mean "already deleted"; 408/425/429 and 5xx say nothing about the outcome.
        for (status in listOf(404, 408, 425, 429, 500, 502, 503, 504, 0, 200, 302)) {
            assertFalse("HTTP $status", DeletionFailurePolicy.isDefinitiveRefusal(status))
        }
    }

    // ---- RoomBookkeeping: same semantics as the legacy note* methods ----

    private fun decode(rows: Map<String, String?>) = RoomBookkeeping.decode { rows[it] }

    @Test
    fun freshScopeStartsEmptyAndClean() {
        val books = decode(emptyMap())
        assertEquals(emptySet<String>(), books.knownItemIds())
        assertEquals(0, books.itemVersionHighWater("x"))
        assertEquals(0, books.itemLiveVersion("x"))
        assertFalse(books.itemFormatIsV2("x"))
        assertFalse(books.isDirty())
    }

    @Test
    fun versionsOnlyRiseLikeTheLegacyStore() {
        val books = decode(emptyMap())
        books.noteItemVersion("a", 5)
        books.noteItemVersion("a", 3)
        books.noteItemLiveVersion("a", 4)
        books.noteItemLiveVersion("a", 2)
        assertEquals(5, books.itemVersionHighWater("a"))
        assertEquals(4, books.itemLiveVersion("a"))
        assertTrue(books.isDirty())
    }

    @Test
    fun rowsRoundTripThroughTheMigrationEncoding() {
        val books = decode(emptyMap())
        books.noteItemVersion("a", 7)
        books.noteItemLiveVersion("a", 6)
        books.noteItemFormatV2("a")
        books.noteKnownItemIds(listOf("a", "b"))
        val reloaded = decode(books.encodedRows())
        assertEquals(setOf("a", "b"), reloaded.knownItemIds())
        assertEquals(7, reloaded.itemVersionHighWater("a"))
        assertEquals(6, reloaded.itemLiveVersion("a"))
        assertTrue(reloaded.itemFormatIsV2("a"))
        assertFalse(reloaded.isDirty())
    }

    @Test
    fun d49AcceptedVersionAndTombstoneAreExplicitAndRoundTrip() {
        val books = decode(emptyMap())
        books.noteItemAcceptedVersion("a", 11, formatV2 = true)
        assertEquals(11, books.itemVersionHighWater("a"))
        assertEquals(11, books.itemLiveVersion("a"))
        assertTrue(books.itemFormatIsV2("a"))
        assertEquals(0, books.itemDeletedVersion("a"))
        books.noteItemTombstone("b", 5)
        assertEquals(5, books.itemVersionHighWater("b"))
        assertEquals(5, books.itemDeletedVersion("b"))
        assertEquals(0, books.itemLiveVersion("b"))
        val reloaded = decode(books.encodedRows())
        assertEquals(11, reloaded.itemLiveVersion("a"))
        assertEquals(5, reloaded.itemDeletedVersion("b"))
    }

    @Test
    fun noChangeLeavesBookkeepingClean() {
        val books = decode(
            mapOf(
                LegacyMigrationMetadata.ITEM_VERSIONS to "{\"a\":5}",
                LegacyMigrationMetadata.KNOWN_ITEM_IDS to "[\"a\"]",
            ),
        )
        books.noteItemVersion("a", 5)
        books.noteKnownItemIds(listOf("a"))
        assertFalse(books.isDirty())
    }

    @Test
    fun corruptRowFailsClosedInsteadOfDroppingRollbackProtection() {
        assertThrows(IllegalStateException::class.java) {
            decode(mapOf(LegacyMigrationMetadata.ITEM_VERSIONS to "{\"a\":\"not a number\"}"))
        }
        assertThrows(IllegalStateException::class.java) {
            decode(mapOf(LegacyMigrationMetadata.KNOWN_ITEM_IDS to "not json"))
        }
    }
}
