package com.prakash.pmeeting

import com.prakash.pmeeting.util.RecordingNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale

class RecordingNamesTest {

    @Test
    fun defaultFileName_usesRecordingPrefixAndTimestamp() {
        val date = GregorianCalendar(2026, Calendar.DECEMBER, 2, 11, 52, 0).time
        assertEquals(
            "Recording_20261202_115200.m4a",
            RecordingNames.defaultFileName("m4a", date)
        )
    }

    @Test
    fun defaultStem_hasNoExtension() {
        val date = GregorianCalendar(2026, Calendar.DECEMBER, 2, 11, 52, 0).time
        assertEquals("Recording_20261202_115200", RecordingNames.defaultStem(date))
    }

    @Test
    fun validation_acceptsNormalNames() {
        assertNull(RecordingNames.validationError("Team standup"))
        assertNull(RecordingNames.validationError("Q4 review 2026-12-02"))
        assertNull(RecordingNames.validationError("Planning (draft) v2"))
    }

    @Test
    fun validation_rejectsBlank() {
        assertNotNull(RecordingNames.validationError("   "))
    }

    @Test
    fun validation_rejectsIllegalFilesystemCharacters() {
        for (name in listOf("a/b", "a\\b", "a:b", "a*b", "a?b", "a\"b", "a<b", "a>b", "a|b")) {
            assertNotNull("$name should be rejected", RecordingNames.validationError(name))
        }
    }

    @Test
    fun validation_rejectsDotNames() {
        assertNotNull(RecordingNames.validationError("."))
        assertNotNull(RecordingNames.validationError(".."))
        assertNotNull(RecordingNames.validationError(".hidden"))
        assertNotNull(RecordingNames.validationError("trailing."))
    }

    @Test
    fun validation_rejectsOverlongNames() {
        assertNotNull(RecordingNames.validationError("a".repeat(101)))
        assertNull(RecordingNames.validationError("a".repeat(100)))
    }

    @Test
    fun stemOf_stripsMatchingExtensionCaseInsensitively() {
        assertEquals("Team sync", RecordingNames.stemOf("Team sync.M4A", "m4a"))
        assertEquals("Team sync", RecordingNames.stemOf("Team sync", "m4a"))
    }

    @Test
    fun stemOf_keepsOtherDots() {
        assertEquals("v1.2 planning", RecordingNames.stemOf("v1.2 planning.m4a", "m4a"))
        // A typed foreign media extension is dropped too: the real extension is
        // always re-appended by the rename, so "planning.mp3" must not become
        // "planning.mp3.m4a".
        assertEquals("planning", RecordingNames.stemOf("planning.mp3", "m4a"))
        // A non-media dot stays part of the name.
        assertEquals("v1.2 planning", RecordingNames.stemOf("v1.2 planning", "m4a"))
    }

    @Test
    fun uniqueStem_returnsBaseWhenFree() {
        assertEquals("Team sync", RecordingNames.uniqueStem("Team sync") { false })
    }

    @Test
    fun uniqueStem_appendsCounterUntilFree() {
        val taken = setOf("Team sync", "Team sync (1)")
        assertEquals("Team sync (2)", RecordingNames.uniqueStem("Team sync") { it in taken })
    }

    @Test
    fun normalizeExtension_removesDotAndLowercases() {
        assertEquals("m4a", RecordingNames.normalizeExtension(".M4A"))
        assertEquals("mp4", RecordingNames.normalizeExtension("mp4"))
        assertEquals("", RecordingNames.normalizeExtension("   "))
    }

    @Test
    fun defaultFileName_localeIndependent() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val date = GregorianCalendar(2026, Calendar.DECEMBER, 2, 9, 5, 0).time
            assertEquals(
                "Recording_20261202_090500.m4a",
                RecordingNames.defaultFileName("m4a", date)
            )
        } finally {
            Locale.setDefault(previous)
        }
    }
}
