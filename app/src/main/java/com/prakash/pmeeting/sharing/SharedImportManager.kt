package com.prakash.pmeeting.sharing

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.webkit.MimeTypeMap
import com.prakash.pmeeting.data.repository.RecordingRepository
import com.prakash.pmeeting.transcription.AutoTranscription
import com.prakash.pmeeting.util.FileNaming
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicLong

enum class SharedImportStatus { WAITING, IMPORTING, IMPORTED, FAILED }

/** One file received from the Android Sharesheet. */
data class SharedImportItem(
    val id: Long,
    val uri: Uri,
    val fileName: String,
    val declaredMimeType: String?,
    val sizeBytes: Long? = null,
    val isVideo: Boolean? = null,
    val status: SharedImportStatus = SharedImportStatus.WAITING,
    val recordingId: Long? = null,
    val message: String? = null
)

/**
 * Files received in one Sharesheet delivery. Every item is imported
 * independently, so one unsupported file never cancels the others.
 */
data class SharedImportSession(
    val id: Long,
    val items: List<SharedImportItem>
) {
    val finished: Boolean
        get() = items.isNotEmpty() &&
            items.all { it.status == SharedImportStatus.IMPORTED || it.status == SharedImportStatus.FAILED }
}

/**
 * Imports files shared into P-Meeting.
 *
 * The manager lives in the application container, so imports keep running if
 * the share screen is recreated or dismissed. Each successful import is saved
 * to Room first and only then queued for background transcription through the
 * existing [AutoTranscription] path (unique work per recording, current
 * language at worker time, video audio extraction unchanged).
 */
class SharedImportManager(
    context: Context,
    private val repository: RecordingRepository,
    private val scope: CoroutineScope
) {

    private val appContext = context.applicationContext
    private val ids = AtomicLong(0L)

    private val _session = MutableStateFlow<SharedImportSession?>(null)
    val session: StateFlow<SharedImportSession?> = _session.asStateFlow()

    /**
     * Starts a new share session. Returns the session id, or null when the
     * intent contained no usable entries; the caller then leaves the current
     * screen alone.
     */
    fun submit(files: List<SharedFileInput>): Long? {
        val unique = files
            .distinctBy { it.uri.toString() }
            .filter { it.uri.toString().isNotBlank() }
        if (unique.isEmpty()) return null

        val sessionId = ids.incrementAndGet()
        val items = unique.map { input ->
            SharedImportItem(
                id = ids.incrementAndGet(),
                uri = input.uri,
                fileName = FileNaming.displayName(null, input.uri.lastPathSegment),
                declaredMimeType = input.declaredMimeType
            )
        }
        _session.value = SharedImportSession(sessionId, items)
        // A new share never cancels an older batch: those files still complete,
        // are saved and transcribed, even though the screen shows the new one.
        scope.launch { importBatch(sessionId, items) }
        return sessionId
    }

    private suspend fun importBatch(sessionId: Long, items: List<SharedImportItem>) {
        for (item in items) {
            update(sessionId, item.id) { it.copy(status = SharedImportStatus.IMPORTING) }
            importOne(sessionId, item)
        }
    }

    private suspend fun importOne(sessionId: Long, item: SharedImportItem) {
        try {
            if (item.uri.scheme !in SUPPORTED_SCHEMES) {
                throw UnsupportedShareException(
                    "This shared item is not a local file, so it cannot be imported."
                )
            }

            val meta = repository.queryPickedFileMeta(item.uri)
            val displayName = FileNaming.displayName(meta?.displayName, item.uri.lastPathSegment)
            val contentMime = repository.queryMimeType(item.uri)
            val extensionMime = mimeFromName(displayName)
            val probe = try {
                withContext(Dispatchers.IO) { probeMedia(item.uri) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                throw UnsupportedShareException(
                    "P-Meeting could not read this file. It may use an unsupported " +
                        "audio/video format or the provider may not expose its contents."
                )
            }

            if (!probe.hasAudio && !probe.hasVideo) {
                throw UnsupportedShareException(
                    "This file has no audio or video track that P-Meeting can read."
                )
            }

            val mime = resolveMime(
                isVideo = probe.hasVideo,
                candidates = listOf(contentMime, item.declaredMimeType, extensionMime)
            )
            // Show the real filename/size as soon as the provider reports them.
            update(sessionId, item.id) {
                it.copy(
                    fileName = displayName,
                    sizeBytes = meta?.sizeBytes,
                    isVideo = probe.hasVideo
                )
            }

            // Imported shares are always copied: the grant on a Sharesheet URI
            // is temporary and the source may disappear. The original file is
            // untouched; duplicate URIs were removed in submit().
            val recording = repository.importRecording(
                uri = item.uri,
                title = FileNaming.title(displayName, probe.hasVideo),
                copyIntoAppStorage = true,
                originalDisplayName = displayName,
                originalSizeBytes = meta?.sizeBytes,
                originalMimeType = mime,
                originalDurationMs = probe.durationMs
            )

            // The file is fully copied and its Room row exists at this point.
            val queued = runCatching {
                AutoTranscription.enqueue(appContext, repository, recording.id)
            }.isSuccess

            update(sessionId, item.id) {
                it.copy(
                    status = SharedImportStatus.IMPORTED,
                    recordingId = recording.id,
                    message = if (queued) {
                        "Imported · transcription queued"
                    } else {
                        "Imported · transcription could not be queued"
                    }
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            update(sessionId, item.id) {
                it.copy(status = SharedImportStatus.FAILED, message = friendlyError(t))
            }
        }
    }

    private fun update(
        sessionId: Long,
        itemId: Long,
        transform: (SharedImportItem) -> SharedImportItem
    ) {
        _session.update { current ->
            if (current == null || current.id != sessionId) {
                current
            } else {
                current.copy(
                    items = current.items.map { item ->
                        if (item.id == itemId) transform(item) else item
                    }
                )
            }
        }
    }

    /** Reads track metadata through the platform extractor, never a path. */
    private fun probeMedia(uri: Uri): MediaProbe {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(appContext, uri, null)
            var hasAudio = false
            var hasVideo = false
            var durationMs = -1L
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = runCatching { format.getString(MediaFormat.KEY_MIME) }
                    .getOrNull()
                    ?: continue
                if (mime.startsWith("audio/")) hasAudio = true
                if (mime.startsWith("video/")) hasVideo = true
                val durationUs = runCatching { format.getLong(MediaFormat.KEY_DURATION) }
                    .getOrDefault(0L)
                if (durationUs > 0L && durationUs / 1000L > durationMs) {
                    durationMs = durationUs / 1000L
                }
            }
            return MediaProbe(
                hasAudio = hasAudio,
                hasVideo = hasVideo,
                durationMs = durationMs.takeIf { it > 0L }
            )
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * Chooses a container MIME consistent with the detected tracks. Providers
     * often send `application/octet-stream` or no type at all, so the filename
     * extension is a fallback.
     */
    private fun resolveMime(isVideo: Boolean, candidates: List<String?>): String {
        val prefix = if (isVideo) "video/" else "audio/"
        return candidates
            .asSequence()
            .mapNotNull { it?.trim()?.lowercase()?.takeIf(String::isNotBlank) }
            .firstOrNull { it.startsWith(prefix) }
            ?: "$prefix*"
    }

    private fun mimeFromName(fileName: String): String? {
        val extension = fileName.substringAfterLast('.', "").lowercase()
        if (extension.isBlank()) return null
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
    }

    private fun friendlyError(t: Throwable): String = when (t) {
        is UnsupportedShareException -> t.message ?: "Unsupported file."
        is SecurityException ->
            "P-Meeting is not allowed to read this file. Try sharing it again."
        is FileNotFoundException -> "The shared file is no longer available."
        else -> "Import failed: ${t.message ?: "unknown error"}"
    }

    private data class MediaProbe(
        val hasAudio: Boolean,
        val hasVideo: Boolean,
        val durationMs: Long?
    )

    private class UnsupportedShareException(message: String) : Exception(message)

    private companion object {
        val SUPPORTED_SCHEMES = setOf("content", "file", "android.resource")
    }
}
