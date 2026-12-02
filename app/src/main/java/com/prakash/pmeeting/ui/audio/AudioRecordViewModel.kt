package com.prakash.pmeeting.ui.audio

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.prakash.pmeeting.PMeetingApplication
import com.prakash.pmeeting.data.model.MediaType
import com.prakash.pmeeting.recording.AudioRecorder
import com.prakash.pmeeting.recording.RecorderStatus
import com.prakash.pmeeting.recording.RecordingFinalizer
import com.prakash.pmeeting.recording.RecordingForegroundService
import com.prakash.pmeeting.transcription.AutoTranscription
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.log10

data class AudioRecordUiState(
    val status: RecorderStatus = RecorderStatus.IDLE,
    val elapsedMs: Long = 0L,
    val micPermissionGranted: Boolean = false,
    val error: String? = null,
    /** True while a finalized take is being written to the library. */
    val saving: Boolean = false,
    /** True when saving failed but the finalized file is still on disk. */
    val canRetrySave: Boolean = false,
    /** Current microphone amplitude (0..32767) for visualization. */
    val audioLevel: Int = 0,
    /**
     * Recent microphone levels (normalized 0..1), oldest first, newest last.
     * Drives the scrolling recording waveform so each bar reflects the sound a
     * moment ago rather than a fixed per-bar pattern.
     */
    val audioBars: List<Float> = emptyList()
)

sealed interface AudioRecordEvent {
    /**
     * A finalized take is safely in the library. [openRename] is false when the
     * user left the screen (back/dispose); then the screen should simply close.
     */
    data class RecordingSaved(val recordingId: Long, val openRename: Boolean) : AudioRecordEvent
    data object SaveFailed : AudioRecordEvent
}

class AudioRecordViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = (application as PMeetingApplication).container.recordingRepository
    private val transcriptionService = (application as PMeetingApplication).container.transcriptionService
    private val recorder = AudioRecorder(application)
    private val app = application
    private val appScope = (application as PMeetingApplication).applicationScope
    private val audioManager =
        application.getSystemService(Application.AUDIO_SERVICE) as AudioManager

    private val clock = AccrualClock()

    private val _uiState = MutableStateFlow(AudioRecordUiState())
    val uiState: StateFlow<AudioRecordUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<AudioRecordEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<AudioRecordEvent> = _events.asSharedFlow()

    private var tickerJob: Job? = null
    private var levelJob: Job? = null
    /** Rolling window of normalized mic levels backing the recording waveform. */
    private val levelHistory = ArrayDeque<Float>()
    /** Smoothed value drawn for the newest sample (fast attack, slow release). */
    private var smoothedLevel = 0f
    private var focusRequest: AudioFocusRequest? = null
    private var pausedByInterruption = false

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                pausedByInterruption = false
                stopAndSave(openRename = true)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (_uiState.value.status == RecorderStatus.RECORDING) {
                    pausedByInterruption = true
                    pauseRecording()
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> if (pausedByInterruption) resumeRecording()
        }
    }

    fun onMicPermissionResult(granted: Boolean) {
        _uiState.update {
            it.copy(
                micPermissionGranted = granted,
                error = if (granted) {
                    null
                } else {
                    "Microphone permission is required to record audio. " +
                        "It was denied; please enable it to continue."
                }
            )
        }
    }

    fun startRecording() {
        val current = _uiState.value
        if (current.status != RecorderStatus.IDLE || current.saving) return
        // A failed save still owns the finalized file until it is retried;
        // starting a new take now would orphan it.
        if (pendingTake != null) return
        if (!current.micPermissionGranted) {
            _uiState.update {
                it.copy(error = "Microphone permission is required to record audio.")
            }
            return
        }
        _uiState.update { it.copy(error = null) }
        clock.start()
        recorder.start(repository.mediaDir(MediaType.AUDIO)).fold(
            onSuccess = {
                lastStoppedFile = null
                requestAudioFocus()
                // Keeps the microphone session valid and the CPU awake while
                // the screen is locked, so a meeting is not cut off by the
                // display timeout.
                RecordingForegroundService.start(app, video = false)
                _uiState.update { it.copy(status = RecorderStatus.RECORDING, elapsedMs = 0L) }
                startTicker()
                startLevelMeter()
            },
            onFailure = { error ->
                clock.reset()
                _uiState.update {
                    it.copy(
                        error = "Could not start recording: ${error.message ?: "unknown error"}"
                    )
                }
            }
        )
    }

    fun pauseRecording() {
        if (_uiState.value.status != RecorderStatus.RECORDING) return
        recorder.pause()
        clock.pause()
        _uiState.update { it.copy(status = RecorderStatus.PAUSED, elapsedMs = clock.elapsedMs(), audioLevel = 0) }
    }

    fun resumeRecording() {
        if (_uiState.value.status != RecorderStatus.PAUSED) return
        if (recorder.resume()) {
            pausedByInterruption = false
            clock.resume()
            _uiState.update { it.copy(status = RecorderStatus.RECORDING) }
        } else {
            _uiState.update { it.copy(error = "Could not resume recording. Stopping instead.") }
            stopAndSave(openRename = true)
        }
    }

    /** User pressed Stop: finalize, save permanently, then open the rename screen. */
    fun stopAndShowSave() {
        stopAndSave(openRename = true)
    }

    /** Retries a save that failed; the finalized file is still on disk. */
    fun retrySave() {
        if (_uiState.value.saving || pendingTake == null) return
        _uiState.update { it.copy(saving = true, canRetrySave = false, error = null) }
        persistPendingTake()
    }

    /**
     * Finalizes the take and writes it to the library immediately. [openRename]
     * is true for the Stop button and false when the user is leaving the screen.
     * The recording is never held back by a filename decision.
     */
    private fun stopAndSave(openRename: Boolean) {
        val state = _uiState.value
        if (state.status == RecorderStatus.IDLE || state.saving) return
        val elapsed = clock.elapsedMs()
        if (!stopRecordingInternal()) return
        val file = lastStoppedFile ?: return
        clock.reset()
        pendingTake = PendingTake(file, elapsed, openRename)
        _uiState.update {
            it.copy(
                status = RecorderStatus.IDLE,
                elapsedMs = 0L,
                saving = true,
                canRetrySave = false,
                error = null
            )
        }
        persistPendingTake()
    }

    /**
     * Persists [pendingTake] on the application scope. The file is already in
     * permanent storage; this creates the library row. A failed insert keeps the
     * file and exposes a retry, and startup recovery will pick it up later.
     */
    private fun persistPendingTake() {
        val take = pendingTake ?: return
        appScope.launch {
            val id = runCatching {
                repository.saveFinalizedRecording(take.file, take.durationMs, MediaType.AUDIO)
            }.getOrNull()
            if (id == null) {
                _uiState.update {
                    it.copy(
                        saving = false,
                        canRetrySave = true,
                        error = "Could not save the recording to the library. " +
                            "The audio file was kept; tap Retry save."
                    )
                }
                _events.tryEmit(AudioRecordEvent.SaveFailed)
                return@launch
            }
            pendingTake = null
            _uiState.update { it.copy(saving = false, canRetrySave = false, error = null) }
            // Automatic background transcription starts only now, after the
            // finalized file has a durable library row. A queueing failure must
            // never block the rename screen.
            runCatching { AutoTranscription.enqueue(app, repository, id) }
            _events.tryEmit(AudioRecordEvent.RecordingSaved(id, take.openRename))
        }
    }

    /**
     * Back navigation while recording: stop, save with the default timestamp
     * name and let the screen close. No rename screen is opened because the user
     * is explicitly leaving.
     */
    fun stopAndSaveAndExit() {
        if (_uiState.value.status == RecorderStatus.IDLE) return
        stopAndSave(openRename = false)
    }

    /**
     * Called when the screen leaves composition: save silently. The save runs on
     * the application scope so ViewModel teardown cannot cancel it.
     */
    fun finishAndAutoSave() {
        val state = _uiState.value
        if (state.saving) return
        if (state.status != RecorderStatus.IDLE) {
            stopAndSave(openRename = false)
            return
        }
        if (pendingTake != null) {
            _uiState.update { it.copy(saving = true, canRetrySave = false) }
            persistPendingTake()
        }
    }

    /**
     * Safety net for teardown that skips [onDispose] (for example the task being
     * removed while a take runs): never leave an unfinalized file behind.
     */
    override fun onCleared() {
        if (_uiState.value.status != RecorderStatus.IDLE) finishAndAutoSave()
        stopLevelMeter()
        RecordingForegroundService.stop(app)
        super.onCleared()
    }

    // ----------------------------------------------------------- internals

    /** A finalized take waiting to be written to the library. */
    private data class PendingTake(
        val file: java.io.File,
        val durationMs: Long,
        val openRename: Boolean
    )

    private var lastStoppedFile: java.io.File? = null
    private var pendingTake: PendingTake? = null

    /** Stops the recorder once; returns false if there was nothing to stop. */
    private fun stopRecordingInternal(): Boolean {
        val current = _uiState.value
        if (current.status == RecorderStatus.IDLE) return false
        stopTicker()
        stopLevelMeter()
        abandonAudioFocus()
        pausedByInterruption = false
        RecordingForegroundService.stop(app)
        return recorder.stop().fold(
            onSuccess = { file ->
                if (RecordingFinalizer.isUsableTake(
                        fileExists = file.exists(),
                        lengthBytes = file.length(),
                        errorMessage = null
                    )
                ) {
                    lastStoppedFile = file
                    true
                } else {
                    // Defensive: the recorder normally rejects empty files, but
                    // never let a zero-length take become a saveable draft.
                    runCatching { file.delete() }
                    lastStoppedFile = null
                    _uiState.update {
                        it.copy(
                            status = RecorderStatus.IDLE,
                            elapsedMs = 0L,
                            error = "Recording failed: the audio file was empty."
                        )
                    }
                    false
                }
            },
            onFailure = { t ->
                lastStoppedFile = null
                _uiState.update {
                    it.copy(
                        status = RecorderStatus.IDLE,
                        elapsedMs = 0L,
                        error = "Recording failed: ${t.message ?: "unknown error"}"
                    )
                }
                false
            }
        )
    }

    private fun startTicker() {
        tickerJob = viewModelScope.launch {
            while (isActive) {
                if (_uiState.value.status == RecorderStatus.RECORDING) {
                    _uiState.update { it.copy(elapsedMs = clock.elapsedMs()) }
                }
                delay(250)
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun startLevelMeter() {
        stopLevelMeter()
        levelHistory.clear()
        smoothedLevel = 0f
        levelJob = viewModelScope.launch {
            while (isActive) {
                if (_uiState.value.status == RecorderStatus.RECORDING) {
                    val amplitude = recorder.getCurrentAmplitude()
                    val target = normalizeAmplitude(amplitude)
                    // Fast attack, gentle release: the wave jumps with a clap
                    // but does not flicker to zero between syllables.
                    smoothedLevel = if (target >= smoothedLevel) {
                        target
                    } else {
                        smoothedLevel + (target - smoothedLevel) * LEVEL_RELEASE
                    }
                    pushLevel(smoothedLevel)
                    _uiState.update {
                        it.copy(audioLevel = amplitude, audioBars = levelHistory.toList())
                    }
                } else {
                    // Paused: keep the last wave visible so the user can see
                    // where the take stopped instead of scrolling it away.
                    _uiState.update { it.copy(audioLevel = 0) }
                }
                delay(50) // 20 samples per second
            }
        }
    }

    /**
     * Maps a raw MediaRecorder amplitude (0..32767) to a display height using
     * decibels. A linear mapping makes normal speech tiny while a loud room
     * pins every bar at the top; the dB scale keeps quiet and loud passages
     * both readable. The -60 dB floor matches the useful range of phone mics.
     */
    private fun normalizeAmplitude(amplitude: Int): Float {
        if (amplitude <= 0) return 0f
        val clamped = amplitude.coerceAtMost(32767)
        val db = 20.0 * log10(clamped.toDouble() / 32767.0)
        return ((db - LEVEL_FLOOR_DB) / -LEVEL_FLOOR_DB)
            .toFloat()
            .coerceIn(0f, 1f)
    }

    private fun pushLevel(normalized: Float) {
        if (levelHistory.size >= LEVEL_BAR_COUNT) levelHistory.removeFirst()
        levelHistory.addLast(normalized)
    }

    private fun stopLevelMeter() {
        levelJob?.cancel()
        levelJob = null
        levelHistory.clear()
        _uiState.update { it.copy(audioLevel = 0, audioBars = emptyList()) }
    }

    private companion object {
        /**
         * Number of 50 ms samples kept for the live waveform: 100 samples make
         * a five-second window that scrolls once the take is longer.
         */
        const val LEVEL_BAR_COUNT = 100

        /** Below this level the waveform is treated as silence. */
        const val LEVEL_FLOOR_DB = -60.0

        /** Share of the gap left on each sample; lower = faster fall-off. */
        const val LEVEL_RELEASE = 0.28f
    }

    private fun requestAudioFocus() {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        focusRequest = request
        audioManager.requestAudioFocus(request)
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    /**
     * Elapsed-time clock that keeps counting through pauses by accrual, so the
     * displayed duration survives pause/resume and interruption.
     */
    private class AccrualClock {
        private var anchor = 0L
        private var accrued = 0L
        private var running = false

        fun start() {
            accrued = 0L
            anchor = SystemClock.elapsedRealtime()
            running = true
        }

        fun pause() {
            if (running) {
                accrued += SystemClock.elapsedRealtime() - anchor
                running = false
            }
        }

        fun resume() {
            if (!running) {
                anchor = SystemClock.elapsedRealtime()
                running = true
            }
        }

        fun reset() {
            accrued = 0L
            anchor = 0L
            running = false
        }

        fun elapsedMs(): Long =
            if (running) accrued + (SystemClock.elapsedRealtime() - anchor) else accrued
    }
}