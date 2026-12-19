package au.com.webauth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultCachePolicyTest {
    private fun item(id: String) = VaultItem(
        id = id,
        title = "Title $id",
        username = "user@example.com",
        password = "secret",
        url = "https://example.com",
        notes = "",
        version = 2,
    )

    @Test
    fun confirmedDeleteRemovesOnlyTheDeletedItem() {
        val remaining = VaultCachePolicy.withoutItem(
            listOf(item("one"), item("two"), item("three")),
            "two",
        )
        assertEquals(listOf("one", "three"), remaining.map { it.id })
    }

    @Test
    fun removingAnAlreadyMissingItemIsIdempotent() {
        val original = listOf(item("one"), item("two"))
        val first = VaultCachePolicy.withoutItem(original, "missing")
        val second = VaultCachePolicy.withoutItem(first, "missing")
        assertEquals(listOf("one", "two"), second.map { it.id })
    }

    @Test
    fun deletingTheLastItemLeavesAnEmptyCacheList() {
        val remaining = VaultCachePolicy.withoutItem(listOf(item("only")), "only")
        assertTrue(remaining.isEmpty())
    }
}
