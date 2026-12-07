package com.sanden.data.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Tests for the path-traversal fixes (A-C3). */
class PathSafetyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `sanitizeFileName keeps only the last safe segment`() {
        assertEquals("passwd", SafeFileOperations.sanitizeFileName("../../etc/passwd", "x"))
        assertEquals("evil.txt", SafeFileOperations.sanitizeFileName("..\\..\\evil.txt", "x"))
        assertEquals("a_b_.txt", SafeFileOperations.sanitizeFileName("a<b>.txt", "x"))
        assertEquals("x", SafeFileOperations.sanitizeFileName("..", "x"))
        assertEquals("x", SafeFileOperations.sanitizeFileName("", "x"))
        assertEquals("x", SafeFileOperations.sanitizeFileName(null, "x"))
        assertEquals("name", SafeFileOperations.sanitizeFileName("name. . ", "x"))
        assertEquals("line_break", SafeFileOperations.sanitizeFileName("line\nbreak", "x"))
    }

    @Test
    fun `sanitizeFileName limits length and keeps extension`() {
        val long = "a".repeat(500) + ".jpg"
        val out = SafeFileOperations.sanitizeFileName(long, "x")
        assertTrue(out.length <= 200)
        assertTrue(out.endsWith(".jpg"))
    }

    @Test
    fun `resolveDestDirInside refuses escapes`() {
        val base = tempFolder.newFolder("vault")
        val inside = SafeFileOperations.resolveDestDirInside(base, "Photos")
        assertTrue(SafeFileOperations.isInsideDirectory(inside, base))
        assertEquals(base, SafeFileOperations.resolveDestDirInside(base, ""))

        assertThrows { SafeFileOperations.resolveDestDirInside(base, "../outside") }
        assertThrows { SafeFileOperations.resolveDestDirInside(base, tempFolder.root.absolutePath) }
        assertFalse(SafeFileOperations.isInsideDirectory(File(base, "../vault2"), base))
    }

    private fun assertThrows(block: () -> Unit) {
        val threw = runCatching { block() }.isFailure
        assertTrue("expected an exception", threw)
    }
}
