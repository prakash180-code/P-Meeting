package com.prakash.pmeeting

import com.prakash.pmeeting.data.model.TranscriptionSegment
import com.prakash.pmeeting.data.model.TranscriptionWord
import com.prakash.pmeeting.ui.transcript.TranscriptSync
import com.prakash.pmeeting.ui.transcript.WordPlaybackStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptSyncTest {

    private val segments = listOf(
        TranscriptionSegment(0L, 1000L, "Hello there."),
        TranscriptionSegment(1200L, 2500L, "How are you?"),
        TranscriptionSegment(3000L, 4000L, "Goodbye.")
    )

    private val words = listOf(
        TranscriptionWord("Hello", 0L, 400L),
        TranscriptionWord("there.", 450L, 900L),
        TranscriptionWord("How", 1200L, 1400L),
        TranscriptionWord("are", 1450L, 1650L),
        TranscriptionWord("you?", 1700L, 2000L)
    )

    @Test
    fun activeSegmentIndex_empty() {
        assertEquals(-1, TranscriptSync.activeSegmentIndex(emptyList(), 500L))
    }

    @Test
    fun activeSegmentIndex_beforeFirstReturnsFirst() {
        assertEquals(0, TranscriptSync.activeSegmentIndex(segments, 0L))
    }

    @Test
    fun activeSegmentIndex_insideEachSegment() {
        assertEquals(0, TranscriptSync.activeSegmentIndex(segments, 500L))
        assertEquals(1, TranscriptSync.activeSegmentIndex(segments, 1500L))
        assertEquals(2, TranscriptSync.activeSegmentIndex(segments, 3500L))
    }

    @Test
    fun activeSegmentIndex_duringGapKeepsPreviousSentence() {
        // 1100 ms is after segment 0 and before segment 1.
        assertEquals(0, TranscriptSync.activeSegmentIndex(segments, 1100L))
    }

    @Test
    fun activeSegmentIndex_afterEndReturnsLast() {
        assertEquals(2, TranscriptSync.activeSegmentIndex(segments, 9999L))
    }

    @Test
    fun isSegmentActive_onlyInsideRange() {
        assertTrue(TranscriptSync.isSegmentActive(segments[0], 0L))
        assertTrue(TranscriptSync.isSegmentActive(segments[0], 999L))
        assertFalse(TranscriptSync.isSegmentActive(segments[0], 1000L))
        assertFalse(TranscriptSync.isSegmentActive(segments[0], 1100L))
    }

    @Test
    fun activeWordIndex_beforeFirst() {
        assertEquals(-1, TranscriptSync.activeWordIndex(words, -1L))
    }

    @Test
    fun activeWordIndex_insideWord() {
        assertEquals(0, TranscriptSync.activeWordIndex(words, 200L))
        assertEquals(1, TranscriptSync.activeWordIndex(words, 500L))
        assertEquals(4, TranscriptSync.activeWordIndex(words, 1800L))
    }

    @Test
    fun activeWordIndex_inPauseReturnsNoCurrentWord() {
        // 420 ms is between "Hello" (ends 400) and "there." (starts 450).
        assertEquals(-1, TranscriptSync.activeWordIndex(words, 420L))
        // 2100 ms is after the last word.
        assertEquals(-1, TranscriptSync.activeWordIndex(words, 2100L))
    }

    @Test
    fun wordStatus_spokenCurrentUpcoming() {
        val word = words[1]
        assertEquals(WordPlaybackStatus.UPCOMING, TranscriptSync.wordStatus(word, 400L))
        assertEquals(WordPlaybackStatus.CURRENT, TranscriptSync.wordStatus(word, 450L))
        assertEquals(WordPlaybackStatus.CURRENT, TranscriptSync.wordStatus(word, 899L))
        assertEquals(WordPlaybackStatus.SPOKEN, TranscriptSync.wordStatus(word, 900L))
    }

    @Test
    fun wordStatus_zeroLengthWordStillHasCurrentInstant() {
        val word = TranscriptionWord("a", 100L, 100L)
        assertEquals(WordPlaybackStatus.CURRENT, TranscriptSync.wordStatus(word, 100L))
        assertEquals(WordPlaybackStatus.SPOKEN, TranscriptSync.wordStatus(word, 101L))
    }

    @Test
    fun hasWordTimings_detectsAtLeastOneSegment() {
        assertFalse(TranscriptSync.hasWordTimings(segments))
        val withWords = segments.mapIndexed { index, segment ->
            if (index == 1) segment.copy(words = words.take(3)) else segment
        }
        assertTrue(TranscriptSync.hasWordTimings(withWords))
    }
}
