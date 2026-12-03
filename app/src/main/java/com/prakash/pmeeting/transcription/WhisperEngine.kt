package com.prakash.pmeeting.transcription

import android.content.Context
import com.prakash.pmeeting.data.model.TranscriptionSegment
import java.io.File

/**
 * On-device transcription engine backed by whisper.cpp via JNI.
 *
 * The native library (whisper-jni.so) must be built from the whisper.cpp
 * source (see app/src/main/cpp/CMakeLists.txt). Until the real whisper.cpp
 * source is linked, [transcribe] returns an error indicating the backend
 * is not available.
 */
class WhisperEngine(private val context: Context) {

    private var nativeCtx: Long = 0L
    private var modelPath: String? = null

    /** whisper.cpp DTW alignment-head preset used by the loaded context (0 = off). */
    private var dtwPreset: Int = 0

    /**
     * Guards the native context. The unit test runner and the UI can trigger
     * overlapping operations (load, transcribe, release), and whisper.cpp's
     * context is not thread-safe: concurrent use corrupts ggml state and can
     * abort the process inside the native backend. All native calls are
     * serialized through this lock.
     */
    private val nativeLock = Any()

    companion object {
        /** Model directory within app-private external files dir. */
        const val MODEL_DIR_NAME = "whisper_models"

        /** Default model: tiny.en (fast, ~39 MB, English only). Suitable for Moto G32. */
        const val DEFAULT_MODEL_NAME = "ggml-tiny.en.bin"

        /** Model download URL (must be obtained by the user; not bundled). */
        const val MODEL_DOWNLOAD_URL =
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.en.bin"

        // Values mirror whisper_alignment_heads_preset in whisper.h.
        private const val AHEADS_TINY_EN = 3
        private const val AHEADS_TINY = 4
        private const val AHEADS_BASE_EN = 5
        private const val AHEADS_BASE = 6
        private const val AHEADS_SMALL_EN = 7
        private const val AHEADS_SMALL = 8
        private const val AHEADS_MEDIUM_EN = 9
        private const val AHEADS_MEDIUM = 10
        private const val AHEADS_LARGE_V1 = 11
        private const val AHEADS_LARGE_V2 = 12
        private const val AHEADS_LARGE_V3 = 13
        private const val AHEADS_LARGE_V3_TURBO = 14
    }

    init {
        try {
            System.loadLibrary("whisper-jni")
        } catch (e: UnsatisfiedLinkError) {
            // Native library not available; transcription will fail gracefully.
        }
    }

    /** Returns true if the native whisper library is loaded. */
    fun isAvailable(): Boolean = synchronized(nativeLock) {
        nativeCtx != 0L || isLibraryLoaded()
    }

    /** Returns true if a model has been successfully loaded into the native engine. */
    fun isModelLoaded(): Boolean = synchronized(nativeLock) { nativeCtx != 0L }

    /** True when the loaded context can produce DTW word-level timestamps. */
    fun isWordTimestampsEnabled(): Boolean = synchronized(nativeLock) {
        nativeCtx != 0L && dtwPreset > 0
    }

    /** True when [modelFile] is a model whose DTW alignment heads are known. */
    fun supportsWordTimestamps(modelFile: File): Boolean =
        dtwPresetForModel(modelFile) > 0

    private fun isLibraryLoaded(): Boolean {
        return try {
            System.loadLibrary("whisper-jni")
            true
        } catch (e: UnsatisfiedLinkError) {
            false
        }
    }

    /**
     * Loads a whisper model from [modelFile]. Returns true on success.
     *
     * @param enableWordTimestamps enables whisper.cpp's DTW alignment heads so
     *   transcription also produces per-word timings. Model validation can pass
     *   false to keep loading lean; a later transcription call reloads the model
     *   with word timestamps when the model supports them.
     */
    fun loadModel(modelFile: File, enableWordTimestamps: Boolean = false): Boolean =
        synchronized(nativeLock) {
            if (!modelFile.exists()) return false
            val requestedPreset =
                if (enableWordTimestamps) dtwPresetForModel(modelFile) else 0

            // Reuse the loaded context only when it is the same file and the
            // word-timestamp capability matches the request.
            if (nativeCtx != 0L &&
                modelPath == modelFile.absolutePath &&
                dtwPreset == requestedPreset
            ) {
                return true
            }

            if (nativeCtx != 0L) {
                nativeFree(nativeCtx)
                nativeCtx = 0L
            }
            val ctx = nativeInit(modelFile.absolutePath, requestedPreset)
            if (ctx == 0L) return false
            nativeCtx = ctx
            modelPath = modelFile.absolutePath
            dtwPreset = requestedPreset
            true
        }

    /**
     * Transcribes audio samples (16kHz mono, 16-bit PCM) and returns timestamped
     * segments. Returns null if the engine is not available or transcription fails.
     */
    fun transcribe(
        samples: FloatArray,
        nThreads: Int = 4,
        language: String? = null
    ): List<TranscriptionSegment>? = synchronized(nativeLock) {
        if (nativeCtx == 0L) return null
        transcribeFloat(samples, nThreads, language)
    }

    /**
     * Transcribes and reports genuine native progress (0..100) to [progress].
     * The callback is invoked from the native whisper progress callback while
     * inference runs; it is not a timer or an estimate.
     */
    fun transcribe(
        samples: FloatArray,
        nThreads: Int = 4,
        language: String? = null,
        progress: WhisperProgress?
    ): List<TranscriptionSegment>? = synchronized(nativeLock) {
        if (nativeCtx == 0L) return null
        transcribeFloat(samples, nThreads, language, progress)
    }

    /** Receives real whisper.cpp inference progress (0..100). */
    interface WhisperProgress {
        fun onProgress(percent: Int)
    }

    fun release() {
        synchronized(nativeLock) {
            if (nativeCtx != 0L) {
                nativeFree(nativeCtx)
                nativeCtx = 0L
            }
            modelPath = null
            dtwPreset = 0
        }
    }

    /**
     * Maps a model file name to whisper.cpp's DTW alignment-head preset.
     * Returns 0 (DTW off) for models whose alignment heads are not known, so
     * the engine never produces fabricated word timings.
     */
    private fun dtwPresetForModel(modelFile: File): Int {
        val name = modelFile.name.lowercase()
        return when {
            name.contains("tiny.en") -> AHEADS_TINY_EN
            name.contains("tiny") -> AHEADS_TINY
            name.contains("base.en") -> AHEADS_BASE_EN
            name.contains("base") -> AHEADS_BASE
            name.contains("small.en") -> AHEADS_SMALL_EN
            name.contains("small") -> AHEADS_SMALL
            name.contains("medium.en") -> AHEADS_MEDIUM_EN
            name.contains("medium") -> AHEADS_MEDIUM
            name.contains("large-v3-turbo") || name.contains("large_v3_turbo") ->
                AHEADS_LARGE_V3_TURBO
            name.contains("large-v3") || name.contains("large_v3") -> AHEADS_LARGE_V3
            name.contains("large-v2") || name.contains("large_v2") -> AHEADS_LARGE_V2
            name.contains("large") -> AHEADS_LARGE_V1
            else -> 0
        }
    }

    // ---------------------------------------------------------------------------
    // JNI declarations
    // ---------------------------------------------------------------------------

    private external fun nativeInit(modelPath: String, dtwPreset: Int): Long
    private external fun nativeFree(ctxPtr: Long)

    /**
     * Native transcription returns a raw array of segments. The JNI layer fills
     * whisper's segment timestamps, which are expressed in centiseconds
     * (10 ms units); [transcribeFloat] converts them to milliseconds.
     */
    private external fun nativeTranscribe(
        ctxPtr: Long,
        pcm16: ByteArray,
        sampleRate: Int,
        nThreads: Int,
        language: String?,
        wordTimestamps: Boolean
    ): Array<TranscriptionSegment>?

    /** Like [nativeTranscribe] but reports 0..100 progress to [listener]. */
    private external fun nativeTranscribeProgress(
        ctxPtr: Long,
        pcm16: ByteArray,
        sampleRate: Int,
        nThreads: Int,
        language: String?,
        wordTimestamps: Boolean,
        listener: Any?
    ): Array<TranscriptionSegment>?

    /**
     * Convenience: converts FloatArray (already in -1.0..1.0 range) to int16 PCM
     * bytes for the JNI layer.
     */
    private fun floatToPcm16(samples: FloatArray): ByteArray {
        val bytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = (samples[i] * 32767.0f).coerceIn(-32768f, 32767f).toInt()
            bytes[2 * i] = (s and 0xFF).toByte()
            bytes[2 * i + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    // Overload that accepts FloatArray directly
    internal fun transcribeFloat(
        samples: FloatArray,
        nThreads: Int = 4,
        language: String? = null,
        progress: WhisperProgress? = null
    ): List<TranscriptionSegment>? = synchronized(nativeLock) {
        if (nativeCtx == 0L) return null
        val pcm = floatToPcm16(samples)
        val wordTimestamps = dtwPreset > 0
        val segments = if (progress != null) {
            nativeTranscribeProgress(
                nativeCtx, pcm, 16000, nThreads, language, wordTimestamps, progress
            )
        } else {
            nativeTranscribe(nativeCtx, pcm, 16000, nThreads, language, wordTimestamps)
        } ?: return null
        // whisper.cpp timestamps are centiseconds; expose milliseconds.
        segments.map { segment ->
            segment.copy(
                startMs = segment.startMs * 10L,
                endMs = segment.endMs * 10L,
                words = segment.words.map { word ->
                    word.copy(
                        startMs = word.startMs * 10L,
                        endMs = word.endMs * 10L
                    )
                }
            )
        }
    }
}
