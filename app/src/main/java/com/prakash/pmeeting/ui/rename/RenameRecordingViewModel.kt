package com.prakash.pmeeting.ui.rename

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.prakash.pmeeting.PMeetingApplication
import com.prakash.pmeeting.data.model.MediaType
import com.prakash.pmeeting.data.repository.RenameOutcome
import com.prakash.pmeeting.util.RecordingNames
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

data class RenameRecordingUiState(
    val loading: Boolean = true,
    val missing: Boolean = false,
    /** Filename stem shown in the text field (extension is kept separately). */
    val fileName: String = "",
    val extension: String = "",
    val error: String? = null,
    val saving: Boolean = false,
    /** Set after a successful rename or when the user keeps the current name. */
    val finished: Boolean = false
)

/**
 * Backs the post-recording rename screen.
 *
 * The recording is already saved before this screen opens, so nothing here can
 * lose it: "Keep As It Is", Back, dismissing or killing the app all leave the
 * timestamp-named entry in the library.
 */
class RenameRecordingViewModel(
    application: Application,
    private val recordingId: Long
) : AndroidViewModel(application) {

    private val app = application as PMeetingApplication
    private val repository = app.container.recordingRepository
    private val waveformCache = app.container.waveformCache

    private val _uiState = MutableStateFlow(RenameRecordingUiState())
    val uiState: StateFlow<RenameRecordingUiState> = _uiState.asStateFlow()

    private var initialised = false

    init {
        viewModelScope.launch {
            repository.observeRecording(recordingId).collect { recording ->
                if (recording == null) {
                    _uiState.update { it.copy(loading = false, missing = true) }
                    return@collect
                }
                val extension = File(recording.fileUri).extension.ifBlank {
                    if (recording.mediaType == MediaType.VIDEO) "mp4" else "m4a"
                }
                _uiState.update { state ->
                    if (!initialised) {
                        initialised = true
                        state.copy(
                            loading = false,
                            missing = false,
                            fileName = recording.title,
                            extension = extension
                        )
                    } else {
                        // Do not clobber what the user is typing on later emits.
                        state.copy(loading = false, missing = false, extension = extension)
                    }
                }
            }
        }
    }

    fun onFileNameChange(value: String) {
        _uiState.update { it.copy(fileName = value, error = null) }
    }

    /** Validates and renames the file, then updates the library row. */
    fun save() {
        val state = _uiState.value
        if (state.saving || state.loading || state.missing) return
        val validation = RecordingNames.validationError(state.fileName)
        if (validation != null) {
            _uiState.update { it.copy(error = validation) }
            return
        }
        _uiState.update { it.copy(saving = true, error = null) }
        // Application scope: leaving the screen must not cancel a file rename
        // halfway through.
        app.applicationScope.launch {
            when (val result = repository.renameRecording(recordingId, state.fileName)) {
                is RenameOutcome.Success -> {
                    // The waveform cache is keyed by id + path; drop it so the
                    // new path gets a fresh envelope on the next open.
                    waveformCache.delete(recordingId)
                    _uiState.update {
                        it.copy(saving = false, fileName = result.title, finished = true)
                    }
                }
                is RenameOutcome.Failure -> {
                    _uiState.update { it.copy(saving = false, error = result.message) }
                }
            }
        }
    }

    /** Leaves the automatically generated name untouched. */
    fun keepAsIs() {
        if (_uiState.value.saving) return
        _uiState.update { it.copy(finished = true) }
    }
}
