package com.prakash.pmeeting.ui.video

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.prakash.pmeeting.PMeetingApplication
import com.prakash.pmeeting.data.model.MediaType
import com.prakash.pmeeting.recording.FinalizedVideo
import com.prakash.pmeeting.recording.RecorderStatus
import com.prakash.pmeeting.recording.RecordingFinalizer
import com.prakash.pmeeting.recording.RecordingForegroundService
import com.prakash.pmeeting.recording.VideoEvent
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
import java.io.File

private const val CAMERA_PERMISSION_ERROR = "Camera permission is required to record video."

data class VideoRecordUiState(
    val status: RecorderStatus = RecorderStatus.IDLE,
    val elapsedMs: Long = 0L,
    val cameraGranted: Boolean = false,
    val micGranted: Boolean = false,
    val error: String? = null,
    /** True while a finalized take is being written to the library. */
    val saving: Boolean = false,
    /** True when saving failed but the finalized file is still on disk. */
    val canRetrySave: Boolean = false
)

sealed interface VideoRecordEvent {
    /**
     * A finalized take is safely in the library. [openRename] is false when the
     * user left the screen; then it should simply close.
     */
    data class RecordingSaved(val recordingId: Long, val openRename: Boolean) : VideoRecordEvent
    data object SaveFailed : VideoRecordEvent
}

class VideoRecordViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = (application as PMeetingApplication).container.recordingRepository
    private val app = application
    private val appScope = (application as PMeetingApplication).applicationScope

    private val _uiState = MutableStateFlow(VideoRecordUiState())
    val uiState: StateFlow<VideoRecordUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<VideoRecordEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<VideoRecordEvent> = _events.asSharedFlow()

    /** When set, the next finalize is saved automatically (app backgrounded). */
    private var autoSaveOnFinalize = false

    /** A finalized take waiting to be written to the library. */
    private data class PendingTake(
        val file: File,
        val durationMs: Long,
        val openRename: Boolean
    )

    private var pendingTake: PendingTake? = null

    private var tickerJob: Job? = null

    /** Media directory for video files, resolved by the repository. */
    fun mediaDir() = repository.mediaDir(MediaType.VIDEO)

    fun onPermissionsResult(cameraGranted: Boolean, micGranted: Boolean) {
        _uiState.update {
            it.copy(
                cameraGranted = cameraGranted,
                micGranted = micGranted,
                error = when {
                    !cameraGranted && it.error == null -> CAMERA_PERMISSION_ERROR
                    // Clear the permission hint once the camera is available so
                    // it does not linger over a working preview.
                    cameraGranted && it.error == CAMERA_PERMISSION_ERROR -> null
                    else -> it.error
                }
            )
        }
    }

    fun bindFailed(message: String) {
        _uiState.update { it.copy(error = message) }
    }

    /**
     * Bridges CameraX recorder events into the UI state. The finalize path is
     * idempotent: the recorder guarantees exactly one finalize, but a duplicate
     * from a late callback must not overwrite a draft already awaiting save.
     */
    fun onVideoEvent(event: VideoEvent) {
        when (event) {
            is VideoEvent.RecordingStarted -> {
                _uiState.update {
                    it.copy(status = RecorderStatus.RECORDING, elapsedMs = 0L, error = null)
                }
                startTicker()
            }
            is VideoEvent.RecordingPaused -> {
                _uiState.update { it.copy(status = RecorderStatus.PAUSED) }
            }
            is VideoEvent.RecordingResumed -> {
                _uiState.update { it.copy(status = RecorderStatus.RECORDING) }
            }
            is VideoEvent.RecordingFinalized -> {
                stopTicker()
                handleFinalized(event.result)
            }
        }
    }

    /** Called by the recorder even when the event flow has no collector. */
    fun onFinalized(result: FinalizedVideo) {
        stopTicker()
        handleFinalized(result)
    }

    /** Retries a save that failed; the finalized file is still on disk. */
    fun retrySave() {
        if (_uiState.value.saving || pendingTake == null) return
        _uiState.update { it.copy(saving = true, canRetrySave = false, error = null) }
        persistPendingTake()
    }

    /**
     * Saves a finalized take immediately. The rename screen opens afterwards;
     * it is never a precondition for keeping the video.
     */
    private fun persistTake(file: File, durationMs: Long, openRename: Boolean) {
        pendingTake = PendingTake(file, durationMs, openRename)
        _uiState.update {
            it.copy(
                status = RecorderStatus.IDLE,
                saving = true,
                canRetrySave = false
            )
        }
        persistPendingTake()
    }

    private fun persistPendingTake() {
        val take = pendingTake ?: return
        // Application scope: navigation can clear the ViewModel before the
        // Room insert finishes, which previously lost the take.
        appScope.launch {
            val id = runCatching {
                repository.saveFinalizedRecording(take.file, take.durationMs, MediaType.VIDEO)
            }.getOrNull()
            if (id == null) {
                _uiState.update {
                    it.copy(
                        saving = false,
                        canRetrySave = true,
                        error = "Could not save the video to the library. " +
                            "The file was kept; tap Retry save."
                    )
                }
                _events.tryEmit(VideoRecordEvent.SaveFailed)
                return@launch
            }
            pendingTake = null
            _uiState.update { it.copy(saving = false, canRetrySave = false, error = null) }
            // Transcription starts only after the video is durably saved; a
            // queueing failure must not block the rename screen.
            runCatching { AutoTranscription.enqueue(app, repository, id) }
            _events.tryEmit(VideoRecordEvent.RecordingSaved(id, take.openRename))
        }
    }

    /**
     * Called when the app is backgrounded or the screen leaves composition.
     * A finalized-but-unsaved take is persisted now; an active recording is
     * marked so its finalize saves without opening the rename screen.
     */
    fun markAutoSavePending() {
        val state = _uiState.value
        if (state.saving) return
        if (state.status != RecorderStatus.IDLE) {
            autoSaveOnFinalize = true
            return
        }
        if (pendingTake != null) {
            _uiState.update { it.copy(saving = true, canRetrySave = false) }
            persistPendingTake()
        }
    }

    fun clearAutoSavePending() {
        autoSaveOnFinalize = false
    }

    private fun handleFinalized(result: FinalizedVideo) {
        RecordingForegroundService.stop(app)
        // A duplicate finalize (late callback, retry) must never overwrite a
        // take that is already saved or being saved. The extra file, if any,
        // is left on disk for startup recovery.
        if (_uiState.value.saving || pendingTake != null) return
        val autoSave = autoSaveOnFinalize
        autoSaveOnFinalize = false
        val file = result.file
        val fileIsUsable = file != null && RecordingFinalizer.isUsableTake(
            fileExists = file.exists(),
            lengthBytes = file.length(),
            errorMessage = null
        )
        // A CameraX error can still leave a non-empty file. Keep it and save it
        // instead of dropping a take the user can play.
        val recoveredFromError = result.errorMessage != null && fileIsUsable
        if (result.errorMessage != null && !recoveredFromError) {
            _uiState.update {
                it.copy(
                    status = RecorderStatus.IDLE,
                    saving = false,
                    error = result.errorMessage
                )
            }
            return
        }
        if (!fileIsUsable || file == null) {
            _uiState.update {
                it.copy(
                    status = RecorderStatus.IDLE,
                    saving = false,
                    error = result.errorMessage
                        ?: "Recording failed: the video file was not produced."
                )
            }
            return
        }
        if (recoveredFromError) {
            _uiState.update {
                it.copy(
                    error = "The recorder reported an error but produced a usable file. " +
                        "It was saved; review it in the library."
                )
            }
        }
        // A second finalize must never create a second library entry; the
        // pending take (if any) is reused and the repository insert is keyed by
        // the file path.
        persistTake(
            file = file,
            durationMs = result.durationMs,
            openRename = !autoSave
        )
    }

    /**
     * Safety net: the screen's dispose already stops and auto-saves an active
     * take, but the foreground session must never outlive the ViewModel.
     */
    override fun onCleared() {
        RecordingForegroundService.stop(app)
        super.onCleared()
    }

    private fun startTicker() {
        tickerJob = viewModelScope.launch {
            while (isActive) {
                if (_uiState.value.status == RecorderStatus.RECORDING) {
                    if (_uiState.value.elapsedMs >= 0L) {
                        _uiState.update { it.copy(elapsedMs = it.elapsedMs + 250L) }
                    }
                }
                delay(250)
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }
}