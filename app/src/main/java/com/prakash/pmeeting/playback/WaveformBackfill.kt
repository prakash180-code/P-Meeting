package com.prakash.pmeeting.playback

import android.content.Context
import androidx.core.net.toUri
import com.prakash.pmeeting.data.model.MediaType
import com.prakash.pmeeting.data.model.Recording
import com.prakash.pmeeting.data.model.StorageKind
import com.prakash.pmeeting.data.repository.RecordingRepository
import kotlinx.coroutines.flow.first
import java.io.File

/**
 * Precomputes and caches playback waveforms for every audio recording in the
 * library that does not have a cached waveform yet.
 *
 * This is what makes waveforms appear for files imported *before* the waveform
 * feature existed: instead of waiting for each detail screen to decode the file,
 * the app scans the library once per process and fills the [WaveformCache].
 * Already-cached entries are skipped (signature match), so nothing is
 * regenerated on later opens. Audio is decoded with [WaveformExtractor], which
 * streams and keeps only a small peaks array (no full-file load).
 */
object WaveformBackfill {

    /** Cache signature for a recording; changes invalidate stale peaks. */
    fun signature(rec: Recording, path: String?): String {
        val internalSig = if (path != null) {
            val f = File(path)
            "${f.length()}|${f.lastModified()}"
        } else {
            ""
        }
        return "${rec.fileUri}|${rec.durationMs}|$internalSig"
    }

    /** Scans the library and fills the cache for any audio lacking a waveform. */
    suspend fun run(
        context: Context,
        repository: RecordingRepository,
        cache: WaveformCache
    ) {
        val all = repository.recordings.first() + repository.archivedRecordings.first()
        for (rec in all) {
            if (rec.mediaType != MediaType.AUDIO) continue
            val path = if (rec.storageKind == StorageKind.INTERNAL_FILE) rec.fileUri else null
            val sig = signature(rec, path)
            if (cache.load(rec.id, sig, WaveformExtractor.DEFAULT_BUCKETS) != null) continue
            val peaks = WaveformExtractor.extract(
                context = context,
                uri = rec.fileUri.toUri(),
                fileUriPath = path,
                bucketCount = WaveformExtractor.DEFAULT_BUCKETS
            )
            if (peaks.isNotEmpty()) {
                cache.save(rec.id, sig, peaks)
            }
        }
    }
}