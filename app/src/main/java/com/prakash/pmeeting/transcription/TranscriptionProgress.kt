package com.prakash.pmeeting.transcription

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-wide, in-memory transcription progress (recordingId -> 0..100).
 *
 * Updated from the real whisper.cpp progress callback during inference, so the
 * value is genuine native progress, never a timer. Kept in memory (not the DB)
 * so it can change many times per second without disk writes; it survives
 * navigation while the process is alive. After a process restart an in-flight
 * job simply shows an indeterminate indicator until it finishes.
 */
object TranscriptionProgress {

    private val _progress = MutableStateFlow<Map<Long, Int>>(emptyMap())

    /** Current percent per actively-transcribing recording id. */
    val progress: StateFlow<Map<Long, Int>> = _progress.asStateFlow()

    fun set(recordingId: Long, percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        _progress.update { if (it[recordingId] == clamped) it else it + (recordingId to clamped) }
    }

    fun clear(recordingId: Long) {
        _progress.update { it - recordingId }
    }
}