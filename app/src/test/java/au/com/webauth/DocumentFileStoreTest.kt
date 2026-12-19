package au.com.webauth

import org.junit.After
import org.junit.Assert.assertEquals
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
    fun safeComponentStripsSeparatorsAndUsesFallback() {
        assertEquals("abc-123_Xpdf", DocumentFileStore.safeComponent("../abc-123_X.pdf", "document"))
        assertEquals("document", DocumentFileStore.safeComponent("../../", "document"))
        assertTrue(DocumentFileStore.safeComponent("a".repeat(200), "x").length == 80)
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
