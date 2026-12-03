package com.prakash.pmeeting.ui.transcript

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.prakash.pmeeting.PMeetingApplication
import com.prakash.pmeeting.data.model.MediaType
import com.prakash.pmeeting.data.model.Recording
import com.prakash.pmeeting.data.model.Transcription
import com.prakash.pmeeting.data.model.TranscriptionSegment
import com.prakash.pmeeting.data.repository.RecordingRepository
import com.prakash.pmeeting.playback.MediaPlayback
import com.prakash.pmeeting.playback.PlayerState
import com.prakash.pmeeting.transcription.AutoTranscription
import com.prakash.pmeeting.transcription.TranscriptionProgress
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class TranscriptViewModel(
    application: Application,
    val recordingId: Long
) : AndroidViewModel(application) {

    private val repository = (application as PMeetingApplication).container.recordingRepository
    private val app = application as PMeetingApplication
    private val playback = MediaPlayback(application)

    val recording: StateFlow<Recording?> = repository.observeRecording(recordingId)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null
        )

    val transcription: StateFlow<Transcription?> = repository.observeTranscription(recordingId)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null
        )

    val segments: StateFlow<List<TranscriptionSegment>> = transcription
        .map { it?.segments ?: emptyList() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList()
        )

    val playerState: StateFlow<PlayerState> = playback.state

    private val _events = MutableSharedFlow<TranscriptEvent>(extraBufferCapacity = 8)
    val events = _events.asSharedFlow()

    /** True while the explicit "generate word timings" alignment run is active. */
    private val _isAligningWords = MutableStateFlow(false)
    val isAligningWords: StateFlow<Boolean> = _isAligningWords.asStateFlow()

    /** Last alignment outcome, shown as an inline message. */
    private val _alignmentMessage = MutableStateFlow<String?>(null)
    val alignmentMessage: StateFlow<String?> = _alignmentMessage.asStateFlow()

    /** Real native progress (0..100) while word alignment runs. */
    val wordAlignmentProgress: StateFlow<Int> = TranscriptionProgress.progress
        .map { it[recordingId] ?: 0 }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = 0
        )

    private var pollJob: Job? = null
    private var editSegmentIndex: Int = -1
    private var editedText: String = ""

    fun playPause() {
        val recording = recording.value ?: return
        playback.togglePlayPause(recording)
        startPolling()
    }

    fun seekTo(positionMs: Long) {
        playback.seekTo(positionMs)
    }

    fun attachVideoSurface(surface: android.view.Surface) {
        playback.setVideoSurface(surface)
    }

    fun detachVideoSurface(surface: android.view.Surface) {
        playback.clearVideoSurface(surface)
    }

    /** Jump playback to the start of a transcript segment. */
    fun jumpToSegment(segment: TranscriptionSegment) {
        playback.seekTo(segment.startMs)
    }

    /** Start editing a segment's text. */
    fun startEdit(index: Int, text: String) {
        editSegmentIndex = index
        editedText = text
    }

    /** Cancel editing. */
    fun cancelEdit() {
        editSegmentIndex = -1
        editedText = ""
    }

    /** Save the edited segment text. */
    fun saveEdit(index: Int, text: String) {
        if (index < 0 || text.isBlank()) {
            cancelEdit()
            return
        }
        val transcription = transcription.value ?: return
        if (index >= transcription.segments.size) {
            cancelEdit()
            return
        }
        // Update only this row. Replacing the whole segment list would delete
        // and recreate every segment, losing the word timings of sentences the
        // user did not edit.
        viewModelScope.launch {
            repository.updateTranscriptionSegmentText(recordingId, index, text)
        }
        cancelEdit()
    }

    /** Delete a segment (and its word rows) without touching the rest. */
    fun deleteSegment(index: Int) {
        viewModelScope.launch {
            repository.deleteTranscriptionSegment(recordingId, index)
        }
    }

    /**
     * Generates word-level timings for a transcript created before this
     * feature existed. The existing text, timestamps and edits are preserved.
     */
    fun generateWordTimings() {
        if (_isAligningWords.value) return
        // Word-level alignment is an audio-only feature.
        if (recording.value?.mediaType != MediaType.AUDIO) return
        _isAligningWords.value = true
        _alignmentMessage.value = null
        viewModelScope.launch {
            try {
                val result = app.container.transcriptionService.generateWordTimings(
                    recordingId,
                    app.container.languageStore.get()
                )
                _alignmentMessage.value = result.message
            } catch (e: Exception) {
                _alignmentMessage.value =
                    "Word alignment failed: ${e.message ?: "unknown error"}"
            } finally {
                _isAligningWords.value = false
            }
        }
    }

    /** Share the full transcript text. */
    fun shareTranscript() {
        val transcription = transcription.value ?: return
        val text = transcription.text ?: ""
        _events.tryEmit(TranscriptEvent.ShareTranscript(text))
    }

    /** Copy the full transcript text to clipboard. */
    fun copyTranscript() {
        val transcription = transcription.value ?: return
        val text = transcription.text ?: ""
        _events.tryEmit(TranscriptEvent.CopyTranscript(text))
    }

    /**
     * Explicit user retry/re-transcribe. Uses the same unique background job as
     * automatic transcription (force replaces a finished/failed run), so the
     * screen can be left immediately and the work continues in the background.
     */
    fun retryTranscription() {
        val status = transcription.value?.status
        if (status == com.prakash.pmeeting.data.model.TranscriptionStatus.PENDING ||
            status == com.prakash.pmeeting.data.model.TranscriptionStatus.PROCESSING
        ) {
            return
        }
        viewModelScope.launch {
            AutoTranscription.enqueue(
                context = app,
                repository = repository,
                recordingId = recordingId,
                force = true
            )
        }
    }

    private fun startPolling() {
        if (pollJob != null) return
        pollJob = viewModelScope.launch {
            while (isActive) {
                playback.refreshPosition()
                delay(100)
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    override fun onCleared() {
        playback.release()
        stopPolling()
        super.onCleared()
    }
}

sealed interface TranscriptEvent {
    data class ShareTranscript(val text: String) : TranscriptEvent
    data class CopyTranscript(val text: String) : TranscriptEvent
}
