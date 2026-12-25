package com.armsx2.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileFilesTest {
    private fun file(name: String) = ProfileFiles.nameFor(name, ".pad.json")

    @Test fun namesInOtherAlphabetsKeepAFileEach() {
        assertNotEquals(file("レース"), file("ゲーム"))
        assertNotEquals(file("سباق"), file("قتال"))
    }

    @Test fun namesThatDifferOnlyInCaseKeepAFileEachOnAPhonesStorage() {
        assertNotEquals(file("GT").lowercase(), file("gt").lowercase())
    }

    @Test fun aNameAlwaysGivesTheSameSafeFile() {
        assertEquals(file("a/b:c"), file("a/b:c"))
        assertTrue(file("../x/レ").matches(Regex("[A-Za-z0-9 _.-]+")))
        assertTrue(file("x".repeat(500)).length < 100)
        assertTrue(file("Default").startsWith("Default-"))
    }
}
