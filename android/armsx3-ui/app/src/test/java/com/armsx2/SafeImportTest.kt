package com.armsx2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream

class SafeImportTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var dest: File

    @Before fun setUp() {
        dest = File(tmp.root, "track").apply { writeText("old") }
    }

    private fun onlyDestLeft() = assertEquals(listOf("track"), tmp.root.list()!!.toList())

    @Test fun replacesOnceComplete() {
        assertTrue(SafeImport.copy(dest) { "new".byteInputStream() })
        assertEquals("new", dest.readText())
        onlyDestLeft()
    }

    @Test fun aCopyThatBreaksOffKeepsTheOldFile() {
        var replaced = false
        val broken = object : InputStream() {
            private var left = 10
            override fun read(): Int = if (left-- > 0) 1 else throw IOException("gone")
        }
        assertFalse(SafeImport.copy(dest, { replaced = true }) { broken })
        assertEquals("old", dest.readText())
        assertFalse(replaced)
        onlyDestLeft()
    }

    @Test fun anEmptyOrMissingSourceKeepsTheOldFile() {
        assertFalse(SafeImport.copy(dest) { ByteArray(0).inputStream() })
        assertFalse(SafeImport.copy(dest) { null })
        assertFalse(SafeImport.copy(dest) { throw SecurityException("no access") })
        assertEquals("old", dest.readText())
        onlyDestLeft()
    }

    @Test fun worksWithNothingToReplace() {
        dest.delete()
        assertTrue(SafeImport.copy(dest) { "new".byteInputStream() })
        assertEquals("new", dest.readText())
    }
}
