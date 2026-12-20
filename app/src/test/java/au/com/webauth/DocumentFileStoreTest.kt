package au.com.webauth

import au.com.webauth.consistency.OperationScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class DocumentFileStoreTest {
    private val directory = File(
        System.getProperty("java.io.tmpdir"),
        "webauth-docstore-test-${UUID.randomUUID()}",
    )

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    @Test
    fun publishedPathsSeparateCollidingIdentifiersAccountsAndRevisions() {
        val accountA = OperationScope("a@example.test", "signing:v1")
        val accountB = OperationScope("b@example.test", "signing:v1")
        val dotted = DocumentFileStore.publishedDocumentRelativePath(accountA, "abc.123", 12)
        val plain = DocumentFileStore.publishedDocumentRelativePath(accountA, "abc123", 12)
        assertNotEquals("abc.123 and abc123 must not collide", dotted, plain)
        assertNotEquals(
            "the same document id in another account must resolve elsewhere",
            dotted,
            DocumentFileStore.publishedDocumentRelativePath(accountB, "abc.123", 12),
        )
        assertNotEquals(
            "each revision has an immutable path",
            dotted,
            DocumentFileStore.publishedDocumentRelativePath(accountA, "abc.123", 13),
        )
        assertEquals(dotted, DocumentFileStore.publishedDocumentRelativePath(accountA, "abc.123", 12))
        assertTrue(dotted.startsWith("accounts/account-"))
        assertTrue(dotted.endsWith("/revision-12.pdf"))
        assertFalse("raw identifier must not become a path component", dotted.contains("abc.123"))

        assertTrue(
            "path traversal identifiers are rejected by contract",
            runCatching {
                DocumentFileStore.publishedDocumentRelativePath(accountA, "../etc/passwd", 1)
            }.isFailure,
        )
        assertTrue(
            runCatching {
                DocumentFileStore.publishedDocumentRelativePath(accountA, "  ", 1)
            }.isFailure,
        )
        assertTrue(
            runCatching {
                DocumentFileStore.publishedDocumentRelativePath(accountA, "a".repeat(129), 1)
            }.isFailure,
        )
    }

    @Test
    fun sharedPathsAreAccountIsolatedAndDeterministic() {
        val a = DocumentFileStore.sharedDocumentRelativePath("a@example.test", "share-1")
        val b = DocumentFileStore.sharedDocumentRelativePath("b@example.test", "share-1")
        assertNotEquals(a, b)
        assertEquals(a, DocumentFileStore.sharedDocumentRelativePath("A@example.test", "share-1"))
        assertTrue(a.endsWith(".pdf"))
        assertFalse(a.contains("share-1"))
    }

    @Test
    fun targetInsideReturnsFileWithinDirectory() {
        val target = DocumentFileStore.targetInside(directory, "doc-123.pdf")
        assertEquals(directory.canonicalFile, target.parentFile)
        assertEquals("doc-123.pdf", target.name)
    }

    @Test
    fun targetInsideRejectsTraversalAndNestedPaths() {
        val traversal = runCatching {
            DocumentFileStore.targetInside(directory, "../escape.pdf")
        }.exceptionOrNull()
        assertTrue(traversal is IllegalStateException)
        val nested = runCatching {
            DocumentFileStore.targetInside(directory, "sub/doc.pdf")
        }.exceptionOrNull()
        assertTrue(nested is IllegalStateException)
    }
}
