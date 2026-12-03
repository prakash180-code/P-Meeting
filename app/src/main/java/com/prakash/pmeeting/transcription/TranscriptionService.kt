package com.prakash.pmeeting.transcription

import com.prakash.pmeeting.data.model.Transcription
import com.prakash.pmeeting.data.model.TranscriptionStatus
import com.prakash.pmeeting.data.repository.RecordingRepository
import kotlinx.coroutines.flow.Flow

/** Result of generating word-level timings for an existing transcript. */
data class WordAlignmentResult(
    val success: Boolean,
    val message: String,
    val alignedSegments: Int = 0,
    val totalSegments: Int = 0
)

interface TranscriptionService {

    suspend fun transcribe(recordingId: Long, language: TranscriptionLanguage): Long

    /**
     * Runs whisper.cpp's DTW alignment and attaches word timings to an existing
     * transcript without replacing its text, segment timestamps or edits.
     * Returns a failure result (leaving the transcript untouched) when the
     * model or the existing text cannot be aligned.
     */
    suspend fun generateWordTimings(
        recordingId: Long,
        language: TranscriptionLanguage
    ): WordAlignmentResult

    fun observeTranscription(recordingId: Long): Flow<Transcription?>

    /**
     * Invalidates an in-flight run for this recording. Non-suspending because
     * it only flips in-memory state; native inference cannot be aborted, so the
     * run's eventual result is discarded instead.
     */
    fun cancel(recordingId: Long)
}

/**
 * Phase 1 stub: no real transcription backend is wired in yet. Instead of
 * throwing, it persists a FAILED transcription row so the UI shows a clear
 * message instead of crashing.
 */
class TranscriptionServiceStub(
    private val repository: RecordingRepository
) : TranscriptionService {

    override suspend fun transcribe(recordingId: Long, language: TranscriptionLanguage): Long {
        return repository.upsertTranscription(
            recordingId = recordingId,
            status = TranscriptionStatus.FAILED,
            errorMessage = "Transcription backend not implemented in Phase 1."
        )
    }

    override suspend fun generateWordTimings(
        recordingId: Long,
        language: TranscriptionLanguage
    ): WordAlignmentResult = WordAlignmentResult(
        success = false,
        message = "Word alignment is not available without the native transcription backend."
    )

    override fun observeTranscription(recordingId: Long): Flow<Transcription?> =
        repository.observeTranscription(recordingId)

    override fun cancel(recordingId: Long) = Unit
}
