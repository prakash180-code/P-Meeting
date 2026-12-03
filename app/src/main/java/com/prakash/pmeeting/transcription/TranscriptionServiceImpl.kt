package com.prakash.pmeeting.transcription

import android.content.Context
import androidx.core.net.toUri
import com.prakash.pmeeting.data.model.Transcription
import com.prakash.pmeeting.data.model.TranscriptionSegment
import com.prakash.pmeeting.data.model.TranscriptionStatus
import com.prakash.pmeeting.data.model.TranscriptionWord
import com.prakash.pmeeting.data.repository.RecordingRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * File-based transcription service using whisper.cpp via JNI.
 *
 * Workflow:
 * 1. Verify the recording file exists and is finalized (not being recorded).
 * 2. Decode the audio file to 16kHz mono float PCM.
 * 3. Run whisper.cpp transcription via JNI.
 * 4. Save the transcript with timestamped segments to the database.
 *
 * Runs are serialized app-wide because the native whisper context is shared.
 * Each run carries a token so a cancelled/replaced run can never write its
 * (stale) result over a newer run or erase a previous successful transcript.
 */
class TranscriptionServiceImpl(
    private val repository: RecordingRepository,
    private val context: Context,
    private val whisperEngine: WhisperEngine
) : TranscriptionService {

    private val audioDecoder = AudioDecoder(context)

    /**
     * The native whisper context is shared app-wide. Transcriptions started
     * from different screens (or from the worker) must not overlap: they would
     * race on the same ggml context and abort the process. Each transcription
     * runs to completion before the next one starts.
     */
    private val transcriptionMutex = Mutex()

    /** Global monotonic run counter: every run gets a unique token. */
    private val tokenCounter = AtomicLong(0L)

    /** Token of the latest started run per recording. */
    private val latestTokens = ConcurrentHashMap<Long, Long>()

    /** Token of the run currently executing per recording. */
    private val activeTokens = ConcurrentHashMap<Long, Long>()

    override suspend fun transcribe(recordingId: Long, language: TranscriptionLanguage): Long =
        transcriptionMutex.withLock { transcribeInternal(recordingId, language) }

    private suspend fun transcribeInternal(recordingId: Long, language: TranscriptionLanguage): Long {
        val token = tokenCounter.incrementAndGet()
        latestTokens[recordingId] = token
        activeTokens[recordingId] = token
        try {
            return runWithToken(recordingId, token, language)
        } finally {
            activeTokens.remove(recordingId, token)
        }
    }

    private suspend fun runWithToken(
        recordingId: Long,
        token: Long,
        language: TranscriptionLanguage
    ): Long {
        val recording = repository.getRecording(recordingId)
            ?: return writeIfCurrent(recordingId, token) {
                repository.upsertTranscription(
                    recordingId = recordingId,
                    status = TranscriptionStatus.FAILED,
                    errorMessage = "Recording not found."
                )
            }

        val prepared = prepareAudioFile(recording.fileUri)
        if (prepared == null) {
            return writeIfCurrent(recordingId, token) {
                repository.upsertTranscription(
                    recordingId = recordingId,
                    status = TranscriptionStatus.FAILED,
                    errorMessage = "Recording file not found on device."
                )
            }
        }

        try {
            // Reload when no model is loaded, or when the loaded context was
            // created without DTW word timestamps (for example by model
            // validation). Models without known alignment heads stay loaded.
            if (!whisperEngine.isModelLoaded() || needsWordTimestampReload()) {
                val modelFile = findLoadableModelFile()
                if (modelFile == null) {
                    // Not an error the user can retry immediately: it needs a
                    // model download. Keep it distinct from a failed run.
                    return writeIfCurrent(recordingId, token) {
                        repository.upsertTranscriptionWithSegments(
                            recordingId = recordingId,
                            status = TranscriptionStatus.WAITING_FOR_MODEL,
                            errorMessage = "No Whisper model available. Download and validate a " +
                                "model in Settings; transcription resumes automatically afterwards."
                        )
                    }
                }

                if (!whisperEngine.loadModel(modelFile, enableWordTimestamps = true)) {
                    return writeIfCurrent(recordingId, token) {
                        repository.upsertTranscriptionWithSegments(
                            recordingId = recordingId,
                            status = TranscriptionStatus.FAILED,
                            errorMessage = "Failed to load Whisper model: ${modelFile.name}"
                        )
                    }
                }
            }

            // Decode audio to 16kHz mono float samples (off the main thread)
            val samples = withContext(Dispatchers.IO) {
                audioDecoder.decodeToFloatMono(prepared.file, targetSampleRate = 16000)
            }
            if (samples.isEmpty()) {
                whisperEngine.release()
                return writeIfCurrent(recordingId, token) {
                    repository.upsertTranscriptionWithSegments(
                        recordingId = recordingId,
                        status = TranscriptionStatus.FAILED,
                        errorMessage = "Could not decode audio from recording file."
                    )
                }
            }

            // Run transcription (off the main thread). The native call cannot
            // be interrupted; if the run was replaced meanwhile, the result is
            // discarded by writeIfCurrent below. Real native progress (0..100)
            // is published to TranscriptionProgress for the library UI.
            TranscriptionProgress.clear(recordingId)
            val rawSegments = withContext(Dispatchers.IO) {
                whisperEngine.transcribeFloat(
                    samples,
                    language = language.langCode,
                    progress = object : WhisperEngine.WhisperProgress {
                        override fun onProgress(percent: Int) {
                            TranscriptionProgress.set(recordingId, percent)
                        }
                    }
                )
            }
            whisperEngine.release()

            if (rawSegments == null) {
                return writeIfCurrent(recordingId, token) {
                    repository.upsertTranscriptionWithSegments(
                        recordingId = recordingId,
                        status = TranscriptionStatus.FAILED,
                        errorMessage = "Transcription engine returned no results."
                    )
                }
            }

            // Post-process segments to remove artificial duplicates from chunk overlap
            val segments = deduplicateSegments(rawSegments)

            val fullText = segments.joinToString(" ") { it.text.trim() }.trim()

            return writeIfCurrent(recordingId, token) {
                repository.upsertTranscriptionWithSegments(
                    recordingId = recordingId,
                    status = TranscriptionStatus.COMPLETED,
                    text = fullText,
                    segments = segments,
                    errorMessage = null
                )
            }
        } finally {
            if (prepared.temporary) prepared.file.delete()
            TranscriptionProgress.clear(recordingId)
        }
    }

    override suspend fun generateWordTimings(
        recordingId: Long,
        language: TranscriptionLanguage
    ): WordAlignmentResult = transcriptionMutex.withLock {
        generateWordTimingsInternal(recordingId, language)
    }

    /**
     * Re-runs whisper.cpp with DTW only to obtain word timings, then attaches
     * them to the existing segments. The stored text, timestamps and edits are
     * never replaced; segments whose text no longer matches the audio are left
     * without word rows and fall back to sentence-level highlighting.
     */
    private suspend fun generateWordTimingsInternal(
        recordingId: Long,
        language: TranscriptionLanguage
    ): WordAlignmentResult {
        val existing = repository.getTranscription(recordingId)
            ?: return WordAlignmentResult(false, "There is no transcript to align.")
        if (existing.segments.isEmpty()) {
            return WordAlignmentResult(false, "This transcript has no segments to align.")
        }
        val recording = repository.getRecording(recordingId)
            ?: return WordAlignmentResult(false, "Recording not found.")

        val prepared = prepareAudioFile(recording.fileUri)
            ?: return WordAlignmentResult(false, "Recording file not found on device.")

        try {
            val modelFile = findLoadableModelFile()
                ?: return WordAlignmentResult(
                    false,
                    "No Whisper model is installed. Download one in Settings first."
                )
            if (!whisperEngine.supportsWordTimestamps(modelFile)) {
                return WordAlignmentResult(
                    false,
                    "The installed Whisper model does not provide word-level alignment."
                )
            }
            if (!whisperEngine.loadModel(modelFile, enableWordTimestamps = true)) {
                return WordAlignmentResult(
                    false,
                    "Failed to load Whisper model: ${modelFile.name}"
                )
            }

            val generated = withContext(Dispatchers.IO) {
                transcribeForAlignment(
                    file = prepared.file,
                    durationMs = recording.durationMs,
                    language = language.langCode,
                    recordingId = recordingId
                )
            }
            whisperEngine.release()

            if (generated == null) {
                return WordAlignmentResult(
                    false,
                    "The transcription engine returned no results."
                )
            }
            val generatedSegments = deduplicateSegments(generated)
            if (generatedSegments.none { it.words.isNotEmpty() }) {
                return WordAlignmentResult(
                    false,
                    "Whisper did not produce word-level timings for this audio."
                )
            }

            val aligned = alignWordsToExistingSegments(existing.segments, generatedSegments)
            if (aligned.isEmpty()) {
                return WordAlignmentResult(
                    false,
                    "The transcript text could not be matched to the audio. " +
                        "The existing transcript was left unchanged.",
                    alignedSegments = 0,
                    totalSegments = existing.segments.size
                )
            }

            repository.replaceTranscriptionWords(recordingId, aligned)
            return WordAlignmentResult(
                success = true,
                message = "Word timings generated for ${aligned.size} of " +
                    "${existing.segments.size} sentences.",
                alignedSegments = aligned.size,
                totalSegments = existing.segments.size
            )
        } finally {
            if (prepared.temporary) prepared.file.delete()
            TranscriptionProgress.clear(recordingId)
        }
    }

    /**
     * Transcribes the audio in bounded, overlapping slices for alignment.
     *
     * A one-hour 16 kHz mono recording is roughly 230 MB as floats. Alignment
     * only needs the words, so each slice is decoded, transcribed and released
     * before the next one starts. The overlap keeps sentences that straddle a
     * slice boundary intact; duplicate words from the overlap are removed when
     * the words are matched to the existing segments.
     */
    private suspend fun transcribeForAlignment(
        file: File,
        durationMs: Long,
        language: String?,
        recordingId: Long
    ): List<TranscriptionSegment>? {
        val chunkMs = 60_000L
        val overlapMs = 5_000L
        val stride = chunkMs - overlapMs
        val totalMs = durationMs.takeIf { it > 0L }
        val collected = mutableListOf<TranscriptionSegment>()
        var offset = 0L
        var decodedAny = false

        while (true) {
            if (totalMs != null && offset >= totalMs) break
            val endMs = if (totalMs != null) {
                minOf(offset + chunkMs, totalMs)
            } else {
                offset + chunkMs
            }

            val chunk = audioDecoder.decodeToFloatMonoRange(
                audioFile = file,
                targetSampleRate = 16000,
                startMs = offset,
                endMs = endMs
            )
            if (chunk.samples.isEmpty()) break
            decodedAny = true

            val baseMs = chunk.startMs
            val basePercent = if (totalMs != null) ((offset * 100) / totalMs).toInt() else 0
            val spanPercent = if (totalMs != null) {
                (((endMs - offset) * 100) / totalMs).toInt().coerceAtLeast(1)
            } else {
                1
            }

            val segments = whisperEngine.transcribeFloat(
                chunk.samples,
                language = language,
                progress = object : WhisperEngine.WhisperProgress {
                    override fun onProgress(percent: Int) {
                        TranscriptionProgress.set(
                            recordingId,
                            (basePercent + percent * spanPercent / 100).coerceIn(0, 99)
                        )
                    }
                }
            ) ?: return null

            segments.forEach { segment ->
                collected.add(
                    segment.copy(
                        startMs = segment.startMs + baseMs,
                        endMs = segment.endMs + baseMs,
                        words = segment.words.map { word ->
                            word.copy(
                                startMs = word.startMs + baseMs,
                                endMs = word.endMs + baseMs
                            )
                        }
                    )
                )
            }

            if (totalMs != null) {
                if (endMs >= totalMs) break
            } else if (chunk.samples.size < 16000 * 2) {
                // No duration metadata: stop after a short final slice.
                break
            }
            offset += stride
        }

        TranscriptionProgress.set(recordingId, 100)
        return if (decodedAny) collected else null
    }

    /**
     * Attaches generated word timings to the existing segments.
     *
     * Words are selected by real time overlap rather than by comparing whole
     * generated sentences, so a sentence split across two alignment slices is
     * still covered. A segment only receives words when the resulting text
     * matches the stored text (ignoring case and punctuation), which keeps
     * user edits from being replaced by fresh whisper output.
     */
    private fun alignWordsToExistingSegments(
        existing: List<TranscriptionSegment>,
        generated: List<TranscriptionSegment>
    ): Map<Int, List<TranscriptionWord>> {
        val generatedWords = deduplicateWords(generated.flatMap { it.words })
        if (generatedWords.isEmpty()) return emptyMap()

        val result = mutableMapOf<Int, List<TranscriptionWord>>()

        existing.forEachIndexed { index, segment ->
            val words = generatedWords.filter { word ->
                val overlap = minOf(word.endMs, segment.endMs) -
                    maxOf(word.startMs, segment.startMs)
                val duration = (word.endMs - word.startMs).coerceAtLeast(1L)
                overlap > 0L && overlap * 2 >= duration
            }
            if (words.isEmpty()) return@forEachIndexed

            val existingNorm = normalizeForMatch(segment.text)
            val generatedNorm = normalizeForMatch(words.joinToString(" ") { it.text })
            if (existingNorm.isEmpty() || existingNorm != generatedNorm) {
                return@forEachIndexed
            }

            // Keep the user's original spelling and punctuation when the word
            // counts line up; otherwise keep whisper's word texts.
            val displayTokens = segment.text.trim()
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
            val alignedWords = if (displayTokens.size == words.size) {
                words.mapIndexed { wordIndex, word ->
                    word.copy(text = displayTokens[wordIndex])
                }
            } else {
                words
            }
            result[index] = alignedWords
        }

        return result
    }

    /**
     * Removes words repeated by the overlap between two alignment slices.
     * Slices are transcribed independently, so the same word can appear twice
     * with slightly different timestamps at a boundary.
     */
    private fun deduplicateWords(words: List<TranscriptionWord>): List<TranscriptionWord> {
        if (words.isEmpty()) return emptyList()
        val sorted = words.sortedBy { it.startMs }
        val result = mutableListOf<TranscriptionWord>()
        for (word in sorted) {
            val normalized = normalizeForMatch(word.text)
            val duplicate = result.takeLast(6).any { previous ->
                kotlin.math.abs(previous.startMs - word.startMs) <= 200L &&
                    normalizeForMatch(previous.text) == normalized
            }
            if (!duplicate) result.add(word)
        }
        return result
    }

    /** Lowercase alphanumeric comparison, ignoring punctuation and spacing. */
    private fun normalizeForMatch(text: String): String =
        text.lowercase().filter { it.isLetterOrDigit() }

    override fun observeTranscription(recordingId: Long): Flow<Transcription?> =
        repository.observeTranscription(recordingId)

    /**
     * Cancels the in-flight transcription for a recording.
     *
     * Native inference cannot be aborted mid-call, so cancellation invalidates
     * the token of the run that is executing right now: the run finishes but
     * its result is discarded. A newer run that replaced this job has its own
     * token and is never affected. No database write happens here, so a queued
     * replacement keeps its PENDING status.
     */
    override fun cancel(recordingId: Long) {
        val active = activeTokens[recordingId] ?: return
        latestTokens.remove(recordingId, active)
        activeTokens.remove(recordingId, active)
    }

    private suspend fun writeIfCurrent(
        recordingId: Long,
        token: Long,
        write: suspend () -> Long
    ): Long = if (latestTokens[recordingId] == token) write() else -1L

    /**
     * Resolves the stored recording location into a file the decoder can read.
     * Imported "linked" recordings are content:// URIs; those are streamed into
     * a cache file for the duration of transcription (the original is untouched).
     */
    private fun prepareAudioFile(fileUri: String): PreparedAudio? {
        if (fileUri.startsWith("content://")) {
            return runCatching {
                val temp = File.createTempFile("pmeeting-audio-", ".tmp", context.cacheDir)
                val input = context.contentResolver.openInputStream(fileUri.toUri())
                if (input == null) {
                    temp.delete()
                    null
                } else {
                    input.use { source -> temp.outputStream().use { source.copyTo(it) } }
                    PreparedAudio(temp, temporary = true)
                }
            }.getOrNull()
        }

        val path = if (fileUri.startsWith("file://")) {
            runCatching { fileUri.toUri().path }.getOrNull()
        } else {
            fileUri
        } ?: return null

        val file = File(path)
        return if (file.exists()) PreparedAudio(file, temporary = false) else null
    }

    private data class PreparedAudio(val file: File, val temporary: Boolean)

    /**
     * True when the model on disk supports DTW alignment but the currently
     * loaded context was created without it. Reloading is cheap compared with
     * losing word-level timings for the whole transcript.
     */
    private fun needsWordTimestampReload(): Boolean {
        val modelFile = findLoadableModelFile() ?: return false
        return whisperEngine.supportsWordTimestamps(modelFile) &&
            !whisperEngine.isWordTimestampsEnabled()
    }

    private fun findLoadableModelFile(): File? {
        val modelDir = File(context.filesDir, WhisperEngine.MODEL_DIR_NAME)
        val candidates = buildList {
            add(File(modelDir, "${WhisperModels.defaultModel().id}.bin"))
            add(File(modelDir, WhisperEngine.DEFAULT_MODEL_NAME))
            WhisperModels.ALL.forEach { add(File(modelDir, "${it.id}.bin")) }
        }
        return candidates.firstOrNull { it.exists() && it.isFile && it.length() > 0L }
    }

    /**
     * Removes artificial duplicate segments that can appear due to whisper.cpp
     * chunk-boundary overlap.
     *
     * Whisper processes long audio in overlapping chunks (typically 30s with
     * overlap). At chunk boundaries, the same speech can appear in two adjacent
     * segments with nearly identical timestamps and text. This function detects
     * and removes such duplicates while preserving legitimate repetitions.
     *
     * Criteria for duplicate detection (all must be true):
     * 1. The texts are identical or nearly identical (normalized comparison)
     * 2. The time ranges overlap significantly (start of later segment is before
     *    end of earlier segment, or the gap is very small)
     * 3. The later segment is not substantially longer (which would indicate
     *    genuine continuation rather than repetition)
     *
     * Legitimate repetitions (speaker repeats a phrase) are preserved because
     * they typically have a clear time gap between occurrences.
     */
    private fun deduplicateSegments(segments: List<TranscriptionSegment>): List<TranscriptionSegment> {
        if (segments.size <= 1) return segments

        val result = mutableListOf<TranscriptionSegment>()
        result.add(segments[0])

        for (i in 1 until segments.size) {
            val current = segments[i]
            val previous = result.last()

            if (!isDuplicateSegment(previous, current)) {
                result.add(current)
            }
            // If it's a duplicate, skip it (don't add to result)
        }

        return result
    }

    /**
     * Determines if [current] is an artificial duplicate of [previous].
     *
     * Returns true only when there's strong evidence of chunk-boundary overlap:
     * - Texts are very similar (after normalization)
     * - The time ranges actually overlap (the later segment starts before the
     *   earlier one ends)
     *
     * A small gap alone is NOT treated as a duplicate: whisper.cpp emits
     * contiguous segments, so requiring real overlap preserves legitimate
     * repeated speech (a phrase said twice) that happens to sit close together.
     */
    private fun isDuplicateSegment(previous: TranscriptionSegment, current: TranscriptionSegment): Boolean {
        // Normalize texts for comparison: lowercase, trim, collapse whitespace
        val prevText = normalizeText(previous.text)
        val currText = normalizeText(current.text)

        // Quick check: if texts are very different, not a duplicate
        if (prevText != currText) {
            // Also check for containment (one text fully contains the other)
            // which can happen at chunk boundaries
            if (!prevText.contains(currText) && !currText.contains(prevText)) {
                return false
            }
            // If one contains the other, check if it's a substantial difference
            val lengthDiff = Math.abs(previous.text.length - current.text.length)
            if (lengthDiff > previous.text.length * 0.3) {
                // Substantially different lengths -> likely not a duplicate
                return false
            }
        }

        // Only treat as a duplicate when the time ranges genuinely overlap.
        // A near-contiguous segment (small gap, no overlap) is kept so repeated
        // speech is never silently removed.
        return current.startMs < previous.endMs
    }

    /**
     * Normalizes text for comparison: lowercase, trim, collapse multiple spaces.
     */
    private fun normalizeText(text: String): String {
        return text
            .trim()
            .lowercase()
            .replace("\\s+".toRegex(), " ")
    }
}
