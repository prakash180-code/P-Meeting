package com.prakash.pmeeting.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.audiofx.Visualizer
import android.net.Uri
import android.view.Surface
import androidx.core.net.toUri
import com.prakash.pmeeting.data.model.Recording
import com.prakash.pmeeting.data.model.StorageKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

data class PlayerState(
    val isPrepared: Boolean = false,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val error: String? = null,
    /**
     * Video width / height reported by the platform, or 0 for audio (and for
     * containers that do not expose it). Used to aspect-fit full-screen video
     * without stretching.
     */
    val videoAspectRatio: Float = 0f,
    /** Current audio level for visualization (0..32767). */
    val audioLevel: Int = 0,
    /** Per-band waveform levels (0..1) captured from the playing audio. */
    val audioWaveform: List<Float> = emptyList(),
    /** Current media volume (0..1). */
    val volume: Float = 1f
)

/**
 * Platform [MediaPlayer] controller used by the detail screen for both audio
 * and video playback. Keeps zero external playback dependencies; errors are
 * surfaced through [PlayerState.error] (this also covers imported files that
 * have become inaccessible).
 */
class MediaPlayback(private val context: Context) {

    private companion object {
        /** How long the requested seek position is held while MediaPlayer settles. */
        const val SEEK_GUARD_MS = 400L
    }

    private var player: MediaPlayer? = null
    private var loadedRecording: Recording? = null
    private var videoSurface: Surface? = null
    private var visualizer: Visualizer? = null

    /** Position requested by the latest seek, held briefly while it settles. */
    private var seekTargetMs = 0L
    private var seekGuardUntilMs = 0L
    private var visualizerJob: Job? = null
    private val visualizerScope = CoroutineScope(Dispatchers.Default)

    private val _state = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = _state.asStateFlow()

    /**
     * Attaches the surface used for video. The same MediaPlayer instance is
     * kept while switching between the normal preview and the full-screen
     * player, so playback never restarts and the position is preserved.
     */
    fun setVideoSurface(surface: Surface) {
        videoSurface = surface
        if (surface.isValid) {
            runCatching { player?.setSurface(surface) }
        }
    }

    /**
     * Detaches [surface] only if it is still the surface in use. When switching
     * between two SurfaceViews the new surface can be created before the old
     * one reports destruction; ignoring the stale callback keeps video visible.
     */
    fun clearVideoSurface(surface: Surface) {
        if (videoSurface !== surface) return
        videoSurface = null
        runCatching { player?.setSurface(null) }
    }

    /**
     * Prepares (first call) and toggles play/pause. Positions reported by the
     * platform are authoritative; the fallback [Recording.durationMs] is used
     * to drive the UI when the container does not expose a duration.
     */
    fun togglePlayPause(recording: Recording) {
        val current = player
        if (current != null && loadedRecording == recording) {
            if (_state.value.error != null) return
            // While prepareAsync() is in flight the player is in an invalid
            // state: start()/pause() throw IllegalStateException and
            // currentPosition throws too. Ignore the toggle until prepared;
            // onPrepared starts playback automatically, so no tap is lost.
            if (!_state.value.isPrepared) return
            val playing = runCatching {
                if (current.isPlaying) {
                    current.pause()
                    false
                } else {
                    current.start()
                    true
                }
            }.getOrElse { t ->
                _state.value = _state.value.copy(
                    error = "Playback failed: ${t.message ?: "invalid player state"}"
                )
                return
            }
            _state.update { it.copy(isPlaying = playing) }
            // Live capture runs only while audio is actually being played back, so
            // the visualization reflects the live sound rather than the
            // precomputed seekable timeline.
            if (playing) {
                startVisualizer(current)
            } else {
                stopVisualizer()
            }
            return
        }
        release()
        _state.value = PlayerState()
        try {
            val newPlayer = MediaPlayer()
            newPlayer.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            setDataSource(newPlayer, recording)
            if (recording.mediaType == com.prakash.pmeeting.data.model.MediaType.VIDEO) {
                videoSurface?.let { if (it.isValid) newPlayer.setSurface(it) }
            }
            newPlayer.setOnPreparedListener { prepared ->
                prepared.isLooping = false
                val duration = recording.durationMs.takeIf { it > 0L }
                    ?: prepared.duration.takeIf { it > 0L }?.toLong() ?: 0L
                val aspectRatio = if (prepared.videoWidth > 0 && prepared.videoHeight > 0) {
                    prepared.videoWidth.toFloat() / prepared.videoHeight.toFloat()
                } else {
                    0f
                }
                runCatching { prepared.start() }
                // Start live audio capture so the playback visualization
                // reflects the sound being played right now.
                startVisualizer(prepared)
                _state.update {
                    it.copy(
                        isPrepared = true,
                        isPlaying = true,
                        durationMs = duration,
                        videoAspectRatio = aspectRatio,
                        error = null
                    )
                }
            }
            newPlayer.setOnErrorListener { _, what, extra ->
                _state.value = PlayerState(
                    error = "Playback failed (code $what/$extra). The file may be missing or in an unsupported format."
                )
                stopVisualizer()
                true
            }
            newPlayer.setOnCompletionListener {
                _state.update { it.copy(isPlaying = false, positionMs = it.durationMs, audioLevel = 0) }
                stopVisualizer()
            }
            newPlayer.prepareAsync()
            player = newPlayer
            loadedRecording = recording
        } catch (t: Exception) {
            _state.value = PlayerState(
                error = "This recording could not be opened: ${t.message ?: "unknown error"}"
            )
            runCatching { player?.release() }
            player = null
            loadedRecording = null
        }
    }

    fun seekTo(positionMs: Long) {
        val current = player ?: return
        // seekTo is only valid once prepared; guard the invalid state.
        if (!_state.value.isPrepared) return
        runCatching { current.seekTo(positionMs.toInt()) }
        // MediaPlayer seeks asynchronously. Keep the UI at the requested
        // position for a short window so the next position poll cannot briefly
        // snap karaoke highlighting back to the old spot.
        seekTargetMs = positionMs
        seekGuardUntilMs = android.os.SystemClock.elapsedRealtime() + SEEK_GUARD_MS
        _state.update { it.copy(positionMs = positionMs) }
    }

    /** Sets media volume (0..1) for the current player, if any. */
    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        runCatching { player?.setVolume(clamped, clamped) }
        _state.update { it.copy(volume = clamped) }
    }

    /** Poll current position; called periodically from the UI layer. */
    fun refreshPosition() {
        val current = player ?: return
        if (!_state.value.isPrepared) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < seekGuardUntilMs) {
            // The seek is still settling; keep the requested position so the
            // karaoke highlight stays exactly where the user dropped it.
            _state.update {
                it.copy(positionMs = seekTargetMs, isPlaying = current.isPlaying)
            }
            return
        }
        runCatching {
            _state.update {
                it.copy(
                    positionMs = current.currentPosition.toLong().coerceAtLeast(0L),
                    isPlaying = current.isPlaying
                )
            }
        }
    }

    fun release() {
        stopVisualizer()
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        loadedRecording = null
        seekGuardUntilMs = 0L
        seekTargetMs = 0L
        _state.value = PlayerState()
    }

    private fun setDataSource(player: MediaPlayer, recording: Recording) {
        if (recording.storageKind == StorageKind.INTERNAL_FILE) {
            player.setDataSource(recording.fileUri)
        } else {
            player.setDataSource(context, recording.fileUri.toUri())
        }
    }

    private fun startVisualizer(mediaPlayer: MediaPlayer) {
        stopVisualizer()
        visualizerJob = visualizerScope.launch {
            try {
                val viz = Visualizer(mediaPlayer.audioSessionId)
                viz.setEnabled(false)
                // Capture waveform data (not FFT) for level visualization
                viz.captureSize = Visualizer.getCaptureSizeRange()[1]
                // Per-band smoothing state, shared across capture callbacks so
                // bar movement is fluid without lagging far behind the sound.
                val bandCount = 20
                val bandGain = 2.5 // expand quiet audio; loud audio clamps at 1
                val smooth = 0.5f // 0..1; higher = smoother/slower
                val smoothed = FloatArray(bandCount)
                viz.setDataCaptureListener(
                    object : Visualizer.OnDataCaptureListener {
                        override fun onWaveFormDataCapture(visualizer: Visualizer, waveform: ByteArray, samplingRate: Int) {
                            // Visualizer samples are unsigned bytes centered at 128.
                            // Subtract the 128 DC offset first so silence is zero;
                            // otherwise silence reads as a loud constant signal.
                            val sampleCount = waveform.size
                            if (sampleCount == 0) return
                            val bands = FloatArray(bandCount)
                            var totalSquares = 0.0
                            for (band in 0 until bandCount) {
                                val start = band * sampleCount / bandCount
                                val end = ((band + 1) * sampleCount / bandCount)
                                    .coerceAtLeast(start + 1)
                                var sumSquares = 0.0
                                for (index in start until end) {
                                    val sample = (waveform[index].toInt() and 0xFF) - 128
                                    sumSquares += sample * sample.toDouble()
                                }
                                totalSquares += sumSquares
                                val rms = kotlin.math.sqrt(sumSquares / (end - start))
                                // Each bar is computed from its own samples, with gain
                                // so quiet passages stay visible and loud ones stay in range.
                                bands[band] = (rms / 128.0 * bandGain).coerceIn(0.0, 1.0).toFloat()
                            }
                            for (band in 0 until bandCount) {
                                smoothed[band] = (smoothed[band] * smooth + bands[band] * (1f - smooth))
                                    .coerceIn(0f, 1f)
                            }
                            val overallRms = kotlin.math.sqrt(totalSquares / sampleCount)
                            val level = (overallRms / 128.0 * bandGain * 32767.0)
                                .toInt().coerceIn(0, 32767)
                            _state.update { it.copy(audioLevel = level, audioWaveform = smoothed.toList()) }
                        }

                        override fun onFftDataCapture(visualizer: Visualizer, fft: ByteArray, samplingRate: Int) {
                            // Not used
                        }
                    },
                    Visualizer.getMaxCaptureRate() / 2,
                    true, // waveform
                    false // fft
                )
                viz.setEnabled(true)
                visualizer = viz
            } catch (e: Exception) {
                // Visualizer not available (e.g., no audio session, permissions)
                // Audio level will remain at 0
            }
        }
    }

    private fun stopVisualizer() {
        visualizerJob?.cancel()
        visualizerJob = null
        runCatching { visualizer?.setEnabled(false) }
        runCatching { visualizer?.release() }
        visualizer = null
        _state.update { it.copy(audioLevel = 0, audioWaveform = emptyList()) }
    }
}
