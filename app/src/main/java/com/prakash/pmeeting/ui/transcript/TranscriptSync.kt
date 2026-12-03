package com.prakash.pmeeting.ui.transcript

import com.prakash.pmeeting.data.model.TranscriptionSegment
import com.prakash.pmeeting.data.model.TranscriptionWord

/** Playback state of a word relative to the current player position. */
enum class WordPlaybackStatus {
    SPOKEN,
    CURRENT,
    UPCOMING
}

/**
 * Pure, allocation-light synchronization helpers for karaoke playback.
 *
 * The playback position reported by the platform player is the single source
 * of truth. These functions only map that position onto the stored timings, so
 * pausing, resuming, seeking and dragging the waveform all stay in sync.
 */
object TranscriptSync {

    /**
     * Index of the segment that contains (or most recently preceded)
     * [positionMs]. Returns -1 when there are no segments. Before the first
     * segment the first index is returned so the panel can show the upcoming
     * sentence.
     */
    fun activeSegmentIndex(
        segments: List<TranscriptionSegment>,
        positionMs: Long
    ): Int {
        if (segments.isEmpty()) return -1

        var low = 0
        var high = segments.lastIndex
        var candidate = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (segments[mid].startMs <= positionMs) {
                candidate = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return if (candidate >= 0) candidate else 0
    }

    /** True when [positionMs] lies inside the segment's time range. */
    fun isSegmentActive(segment: TranscriptionSegment, positionMs: Long): Boolean =
        positionMs >= segment.startMs && positionMs < segment.endMs

    /**
     * Index of the word containing [positionMs], or -1 during a pause/gap.
     * Uses a binary search so long transcripts stay cheap to render.
     */
    fun activeWordIndex(words: List<TranscriptionWord>, positionMs: Long): Int {
        if (words.isEmpty()) return -1

        var low = 0
        var high = words.lastIndex
        var candidate = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (words[mid].startMs <= positionMs) {
                candidate = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        if (candidate < 0) return -1

        val word = words[candidate]
        val end = if (word.endMs > word.startMs) word.endMs else word.startMs + 1
        return if (positionMs < end) candidate else -1
    }

    fun wordStatus(word: TranscriptionWord, positionMs: Long): WordPlaybackStatus {
        val end = if (word.endMs > word.startMs) word.endMs else word.startMs + 1
        return when {
            positionMs < word.startMs -> WordPlaybackStatus.UPCOMING
            positionMs < end -> WordPlaybackStatus.CURRENT
            else -> WordPlaybackStatus.SPOKEN
        }
    }

    /** True when at least one segment has real word-level timings. */
    fun hasWordTimings(segments: List<TranscriptionSegment>): Boolean =
        segments.any { it.words.isNotEmpty() }
}
