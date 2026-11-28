package com.prakash.pmeeting.playback

import android.content.Context
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * Persistent on-disk cache for precomputed waveform peaks, keyed by recording
 * id. Lets the detail screen reuse a waveform across screen opens and process
 * restarts instead of decoding the whole file again.
 *
 * Each entry stores a [signature] (file uri + duration + size/mtime) so a
 * changed or replaced file invalidates the cached peaks automatically. Only a
 * small float array is stored — never the audio itself.
 */
class WaveformCache(context: Context) {

    private val dir = File(context.filesDir, "waveforms")

    private fun fileFor(recordingId: Long) = File(dir, "$recordingId.wave")

    /**
     * Returns cached peaks when they match [signature] and [buckets], else null.
     */
    fun load(recordingId: Long, signature: String, buckets: Int): FloatArray? {
        val file = fileFor(recordingId)
        if (!file.exists()) return null
        return runCatching {
            DataInputStream(file.inputStream()).use { input ->
                val magic = input.readInt()
                val version = input.readInt()
                if (magic != MAGIC || version != VERSION) return null
                if (input.readInt() != buckets) return null
                val sig = input.readUTF()
                if (sig != signature) return null
                val peaks = FloatArray(buckets) { input.readFloat() }
                peaks
            }
        }.getOrNull()
    }

    /** Stores [peaks] for [recordingId] with the given [signature]. */
    fun save(recordingId: Long, signature: String, peaks: FloatArray) {
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            val tmp = File(dir, "${recordingId}.tmp")
            DataOutputStream(tmp.outputStream()).use { output ->
                output.writeInt(MAGIC)
                output.writeInt(VERSION)
                output.writeInt(peaks.size)
                output.writeUTF(signature)
                for (p in peaks) output.writeFloat(p)
            }
            // Atomic-ish replace so a half-written file is never read.
            val target = fileFor(recordingId)
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        }
    }

    /** Removes the cached waveform for [recordingId], if any. Called when a
     *  recording is deleted so stale cache files do not accumulate. */
    fun delete(recordingId: Long) {
        runCatching { fileFor(recordingId).delete() }
    }

    private companion object {
        const val MAGIC = 0x50574146 // "PWAF"
        const val VERSION = 1
    }
}