package com.prakash.pmeeting.ui.detail

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.prakash.pmeeting.PMeetingApplication
import com.prakash.pmeeting.data.model.ActionItem
import com.prakash.pmeeting.data.model.ActionItemStatus
import com.prakash.pmeeting.data.model.MediaType
import com.prakash.pmeeting.data.model.Minutes
import com.prakash.pmeeting.data.model.MinutesStatus
import com.prakash.pmeeting.data.model.Recording
import com.prakash.pmeeting.data.model.StorageKind
import com.prakash.pmeeting.data.model.Transcription
import com.prakash.pmeeting.data.model.TranscriptionStatus
import com.prakash.pmeeting.minutes.MinutesService
import com.prakash.pmeeting.playback.MediaPlayback
import com.prakash.pmeeting.playback.PlayerState
import com.prakash.pmeeting.playback.WaveformBackfill
import com.prakash.pmeeting.playback.WaveformExtractor
import com.prakash.pmeeting.transcription.AutoTranscription
import com.prakash.pmeeting.transcription.TranscriptionLanguage
import com.prakash.pmeeting.transcription.TranscriptionProgress
import com.prakash.pmeeting.transcription.worker.TranscriptionWorker
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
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
import kotlinx.coroutines.withContext

class DetailViewModel(
    application: Application,
    val recordingId: Long
) : AndroidViewModel(application) {

    private val repository = (application as PMeetingApplication).container.recordingRepository
    private val playback = MediaPlayback(application)
    private val languageStore = (application as PMeetingApplication).container.languageStore
    private val minutesService = (application as PMeetingApplication).container.minutesService
    private val actionItemService = (application as PMeetingApplication).container.actionItemService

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

    val minutes: StateFlow<Minutes?> = repository.observeMinutes(recordingId)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null
        )

    val actionItems: StateFlow<List<ActionItem>> = repository.observeActionItems(recordingId)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList()
        )

    val playerState: StateFlow<PlayerState> = playback.state

    /** Precomputed amplitude peaks (0..1) for the audio file's waveform. */
    private val _waveform = MutableStateFlow(FloatArray(0))
    val waveform: StateFlow<FloatArray> = _waveform.asStateFlow()

    private var waveformJob: Job? = null
    private var waveformLoadedFor: Long? = null

    init {
        // Build the seekable waveform once per audio recording, off the main
        // thread. Video recordings do not show a waveform.
        viewModelScope.launch {
            recording.collect { rec ->
                if (rec != null && rec.mediaType == MediaType.AUDIO &&
                    waveformLoadedFor != rec.id
                ) {
                    waveformLoadedFor = rec.id
                    loadWaveform(rec)
                }
            }
        }
    }

    private fun loadWaveform(rec: Recording) {
        waveformJob?.cancel()
        _waveform.value = FloatArray(0)
        waveformJob = viewModelScope.launch {
            val cache = (getApplication() as PMeetingApplication).container.waveformCache
            val path = if (rec.storageKind == StorageKind.INTERNAL_FILE) rec.fileUri else null
            val signature = WaveformBackfill.signature(rec, path)
            val buckets = WaveformExtractor.DEFAULT_BUCKETS

            val cached = withContext(Dispatchers.IO) {
                cache.load(rec.id, signature, buckets)
            }
            if (cached != null && cached.isNotEmpty()) {
                _waveform.value = cached
                return@launch
            }

            val peaks = withContext(Dispatchers.IO) {
                val extracted = WaveformExtractor.extract(
                    context = getApplication(),
                    uri = rec.fileUri.toUri(),
                    fileUriPath = path,
                    bucketCount = buckets
                )
                if (extracted.isNotEmpty()) {
                    cache.save(rec.id, signature, extracted)
                }
                extracted
            }
            _waveform.value = peaks
        }
    }

    /** Currently selected transcription language (persisted app-wide). */
    private val _transcriptionLanguage = MutableStateFlow(languageStore.get())
    val transcriptionLanguage: StateFlow<TranscriptionLanguage> = _transcriptionLanguage.asStateFlow()

    /** The language code passed to Whisper (null = auto-detect). */
    val transcriptionLanguageCode: String?
        get() = _transcriptionLanguage.value.langCode

    private val _events = MutableSharedFlow<DetailEvent>(extraBufferCapacity = 8)
    val events = _events.asSharedFlow()

    /** True while a minutes generation request is running. */
    private val _isGeneratingMinutes = MutableStateFlow(false)
    val isGeneratingMinutes: StateFlow<Boolean> = _isGeneratingMinutes.asStateFlow()

    /** True while explicit word-level alignment is running for this recording. */
    private val _isAligningWords = MutableStateFlow(false)
    val isAligningWords: StateFlow<Boolean> = _isAligningWords.asStateFlow()

    /** Real native progress (0..100) while word alignment runs. */
    val wordAlignmentProgress: StateFlow<Int> = TranscriptionProgress.progress
        .map { it[recordingId] ?: 0 }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = 0
        )

    private var pollJob: Job? = null

    fun playPause() {
        val recording = recording.value ?: return
        playback.togglePlayPause(recording)
        startPolling()
    }

    fun seekTo(positionMs: Long) {
        playback.seekTo(positionMs)
    }

    /** Sets playback media volume (0..1). */
    fun setVolume(volume: Float) {
        playback.setVolume(volume)
    }

    /** Jumps [deltaMs] forwards (positive) or backwards (negative), clamped. */
    fun seekBy(deltaMs: Long) {
        val state = playback.state.value
        val duration = state.durationMs.coerceAtLeast(recording.value?.durationMs ?: 0L)
        val target = (state.positionMs + deltaMs).coerceAtLeast(0L)
        playback.seekTo(if (duration > 0L) target.coerceAtMost(duration) else target)
    }

    fun attachVideoSurface(surface: android.view.Surface) {
        playback.setVideoSurface(surface)
    }

    fun detachVideoSurface(surface: android.view.Surface) {
        playback.clearVideoSurface(surface)
    }

    fun rename(newTitle: String) {
        viewModelScope.launch {
            when (val result = repository.renameRecording(recordingId, newTitle)) {
                is com.prakash.pmeeting.data.repository.RenameOutcome.Failure ->
                    _events.tryEmit(DetailEvent.RenameFailed(result.message))
                is com.prakash.pmeeting.data.repository.RenameOutcome.Success -> Unit
            }
        }
    }

    fun delete() {
        viewModelScope.launch {
            val recording = recording.value ?: return@launch
            playback.release()
            stopPolling()
            TranscriptionWorker.cancel(getApplication(), recordingId)
            val fileDeleted = repository.delete(recording)
            // Drop the cached waveform so a deleted recording does not leave a
            // stale cache file behind.
            (getApplication() as PMeetingApplication).container.waveformCache.delete(recordingId)
            _events.tryEmit(
                if (fileDeleted) DetailEvent.Deleted
                else DetailEvent.DeleteFileCleanupFailed
            )
        }
    }

    /** True while a transcription is queued or running for this recording. */
    val isTranscribing: StateFlow<Boolean> = transcription
        .map {
            it?.status == TranscriptionStatus.PENDING ||
                it?.status == TranscriptionStatus.PROCESSING
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = false
        )

    /**
     * Queues transcription through [AutoTranscription], which persists the
     * PENDING status and uses unique work so a manual request never duplicates
     * an automatic background job. When [force] is true a completed
     * transcription is replaced (the user explicitly chose to re-transcribe);
     * a previous successful transcript is preserved if the new run fails.
     */
    fun transcribe(language: TranscriptionLanguage, force: Boolean = false) {
        val current = transcription.value
        if (!force) {
            if (current?.status == TranscriptionStatus.PENDING ||
                current?.status == TranscriptionStatus.PROCESSING
            ) {
                return
            }
            if (current?.status == TranscriptionStatus.COMPLETED) return
        }
        // Persist the choice so the worker uses the same language.
        languageStore.set(language)
        _transcriptionLanguage.value = language
        viewModelScope.launch {
            AutoTranscription.enqueue(
                context = getApplication<Application>(),
                repository = repository,
                recordingId = recordingId,
                force = force
            )
        }
    }

    /** Re-transcribes with the currently selected language, replacing a previous transcript. */
    fun reTranscribe() {
        transcribe(languageStore.get(), force = true)
    }

    /** Persists a new transcription language choice app-wide. */
    fun setTranscriptionLanguage(language: TranscriptionLanguage) {
        languageStore.set(language)
        _transcriptionLanguage.value = language
    }

    /**
     * Generates word-level timings for an existing transcript. The transcript
     * text, timestamps and edits are preserved; if alignment fails, the
     * sentence-level transcript and playback remain untouched.
     */
    fun generateWordTimings() {
        if (_isAligningWords.value) return
        // Word-level alignment is an audio-only feature.
        if (recording.value?.mediaType != MediaType.AUDIO) return
        val status = transcription.value?.status
        if (status == TranscriptionStatus.PENDING || status == TranscriptionStatus.PROCESSING) {
            return
        }
        _isAligningWords.value = true
        viewModelScope.launch {
            try {
                val result = (getApplication() as PMeetingApplication)
                    .container.transcriptionService
                    .generateWordTimings(recordingId, languageStore.get())
                _events.tryEmit(
                    if (result.success) {
                        DetailEvent.WordTimingsGenerated(result.message)
                    } else {
                        DetailEvent.WordTimingsFailed(result.message)
                    }
                )
            } catch (e: Exception) {
                _events.tryEmit(
                    DetailEvent.WordTimingsFailed(
                        "Word alignment failed: ${e.message ?: "unknown error"}"
                    )
                )
            } finally {
                _isAligningWords.value = false
            }
        }
    }

    fun generateMinutes() {
        val m = minutes.value
        if (m?.status == MinutesStatus.PENDING) return
        if (_isGeneratingMinutes.value) return
        _isGeneratingMinutes.value = true
        viewModelScope.launch {
            try {
                minutesService.generateMinutes(recordingId)
            } catch (e: Exception) {
                _events.tryEmit(DetailEvent.MinutesFailed(e.message ?: "unknown error"))
            } finally {
                _isGeneratingMinutes.value = false
            }
        }
    }

    fun addActionItem(text: String) {
        val itemText = text.trim()
        if (itemText.isBlank()) return
        viewModelScope.launch {
            try {
                repository.upsertActionItem(recordingId, itemText, ActionItemStatus.OPEN)
            } catch (e: Exception) {
                _events.tryEmit(DetailEvent.ActionItemFailed(e.message ?: "unknown error"))
            }
        }
    }

    fun toggleActionItem(id: Long) {
        viewModelScope.launch {
            try {
                actionItemService.toggleActionItem(id)
            } catch (e: Exception) {
                _events.tryEmit(DetailEvent.ActionItemFailed(e.message ?: "unknown error"))
            }
        }
    }

    fun deleteActionItem(id: Long) {
        viewModelScope.launch {
            try {
                repository.deleteActionItem(id)
            } catch (e: Exception) {
                _events.tryEmit(DetailEvent.ActionItemFailed(e.message ?: "unknown error"))
            }
        }
    }

    private fun startPolling() {
        if (pollJob != null) return
        pollJob = viewModelScope.launch {
            while (isActive) {
                playback.refreshPosition()
                // 100 ms keeps karaoke highlighting close to the real audio
                // position without running an independent timer.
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
        super.onCleared()
    }
}

sealed interface DetailEvent {
    data object Deleted : DetailEvent
    /** The DB row was removed but the media file could not be deleted. */
    data object DeleteFileCleanupFailed : DetailEvent
    data class RenameFailed(val message: String) : DetailEvent
    data class TranscriptionFailed(val message: String) : DetailEvent
    data class MinutesFailed(val message: String) : DetailEvent
    data class ActionItemFailed(val message: String) : DetailEvent
    data class WordTimingsGenerated(val message: String) : DetailEvent
    data class WordTimingsFailed(val message: String) : DetailEvent
}
