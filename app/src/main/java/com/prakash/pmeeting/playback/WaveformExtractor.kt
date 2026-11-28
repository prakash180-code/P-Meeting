package com.prakash.pmeeting.playback

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer

/**
 * Builds a downsampled amplitude envelope (peaks) for a media file so the UI
 * can draw a real, seekable waveform.
 *
 * The file is decoded once with [MediaExtractor]/[MediaCodec] and reduced to a
 * small [FloatArray] of `bucketCount` peaks (0..1). Only the peaks and the
 * decoder's own buffers are held in memory — the full PCM signal is never
 * accumulated — so this stays cheap on low-end devices (e.g. Moto G32). This is
 * not a second player: it produces no sound and holds no playback state.
 */
object WaveformExtractor {

    /** Default number of peaks; ~1 per 2px on a typical phone width. */
    const val DEFAULT_BUCKETS = 240

    /**
     * Decodes [uri] and returns [bucketCount] normalized peaks. Returns an empty
     * array when no audio track can be read. Runs on the calling thread; callers
     * should use [kotlinx.coroutines.Dispatchers.IO].
     *
     * @param fileUriPath absolute path for app-private files, or null for a
     *   content:// URI opened through [context].
     */
    fun extract(
        context: Context,
        uri: Uri,
        fileUriPath: String?,
        bucketCount: Int = DEFAULT_BUCKETS
    ): FloatArray {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var tempFile: File? = null
        try {
            val opened = openSource(extractor, context, uri, fileUriPath)
            tempFile = opened.second
            if (!opened.first) {
                return FloatArray(0)
            }
            val trackIndex = selectAudioTrack(extractor) ?: return FloatArray(0)
            extractor.selectTrack(trackIndex)

            val inputFormat = extractor.getTrackFormat(trackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return FloatArray(0)
            val sampleRate = inputFormat.getIntOr(MediaFormat.KEY_SAMPLE_RATE, 44_100)
            val durationUs = inputFormat.getIntOr(MediaFormat.KEY_DURATION, 0).toLong()
            // Estimate total frames so samples can be mapped to fixed buckets.
            val totalFrames = if (durationUs > 0L && sampleRate > 0) {
                (durationUs * sampleRate / 1_000_000L).coerceAtLeast(1L)
            } else {
                0L
            }

            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()

            val buckets = FloatArray(bucketCount)
            val bufferInfo = MediaCodec.BufferInfo()
            var channels = inputFormat.getIntOr(MediaFormat.KEY_CHANNEL_COUNT, 1).coerceAtLeast(1)
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            var frameCounter = 0L
            var sawEos = false
            var decoderDone = false

            while (!decoderDone) {
                if (!sawEos) {
                    val inputIndex = decoder.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val inputBuffer = decoder.getInputBuffer(inputIndex)
                        val sampleSize = if (inputBuffer == null) -1
                        else extractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(
                                inputIndex, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            sawEos = true
                        } else {
                            decoder.queueInputBuffer(inputIndex, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                when (val outputIndex = decoder.dequeueOutputBuffer(bufferInfo, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outputFormat = decoder.outputFormat
                        channels = outputFormat.getIntOr(MediaFormat.KEY_CHANNEL_COUNT, channels)
                            .coerceAtLeast(1)
                        pcmEncoding = if (outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            outputFormat.getIntOr(
                                MediaFormat.KEY_PCM_ENCODING,
                                AudioFormat.ENCODING_PCM_16BIT
                            )
                        } else {
                            AudioFormat.ENCODING_PCM_16BIT
                        }
                    }

                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit

                    else -> if (outputIndex >= 0) {
                        val outputBuffer = decoder.getOutputBuffer(outputIndex)
                        if (outputBuffer != null && bufferInfo.size > 0) {
                            val frames = accumulatePeak(
                                buffer = outputBuffer,
                                info = bufferInfo,
                                channels = channels,
                                pcmEncoding = pcmEncoding,
                                buckets = buckets,
                                frameCounter = frameCounter,
                                totalFrames = totalFrames
                            )
                            frameCounter += frames
                        }
                        decoder.releaseOutputBuffer(outputIndex, false)
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            decoderDone = true
                        }
                    }
                }
            }

            return normalize(buckets)
        } catch (e: Exception) {
            return FloatArray(0)
        } finally {
            runCatching { decoder?.stop() }
            decoder?.release()
            extractor.release()
            tempFile?.delete()
        }
    }

    /**
     * Opens [extractor] on the audio source, trying the most reliable path
     * first: a direct file path, then a content-URI file descriptor, then the
     * context/uri overload, and finally copying the stream into a temp file.
     * Returns (success, tempFileToUse) where tempFileToUse is non-null only when
     * a temporary copy was created (the caller deletes it).
     */
    private fun openSource(
        extractor: MediaExtractor,
        context: Context,
        uri: Uri,
        fileUriPath: String?
    ): Pair<Boolean, File?> {
        // 1) Direct app-private file path (recordings and copied imports).
        if (!fileUriPath.isNullOrEmpty()) {
            if (runCatching { extractor.setDataSource(fileUriPath) }.isSuccess) {
                return true to null
            }
        }
        // 2) Content URI via file descriptor (works for most SAF/MediaStore URIs).
        if (runCatching {
                context.contentResolver.openFileDescriptor(uri, "r")?.use {
                    extractor.setDataSource(it.fileDescriptor)
                } ?: error("no fd")
            }.isSuccess) {
            return true to null
        }
        // 3) Context/uri overload.
        if (runCatching { extractor.setDataSource(context, uri, null) }.isSuccess) {
            return true to null
        }
        // 4) Last resort: stream the content into a temp file and open that.
        return runCatching {
            val tmp = File.createTempFile("wf_", ".tmp", context.cacheDir)
            context.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            } ?: error("cannot open input stream")
            extractor.setDataSource(tmp.absolutePath)
            true to tmp
        }.getOrDefault(false to null)
    }

    /**
     * Adds the max absolute amplitude of one decoded buffer into the matching
     * buckets. Returns the number of frames consumed so the caller can advance
     * the global frame counter.
     */
    private fun accumulatePeak(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        channels: Int,
        pcmEncoding: Int,
        buckets: FloatArray,
        frameCounter: Long,
        totalFrames: Long
    ): Long {
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        val channelCount = channels.coerceAtLeast(1)

        if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            val floats = buffer.asFloatBuffer()
            val frames = floats.remaining() / channelCount
            var f = 0
            while (f < frames) {
                var peak = 0f
                for (c in 0 until channelCount) {
                    val v = kotlin.math.abs(floats.get())
                    if (v > peak) peak = v
                }
                addSample(buckets, frameCounter + f, totalFrames, peak)
                f++
            }
            return frames.toLong()
        } else {
            val shorts = buffer.asShortBuffer()
            val frames = shorts.remaining() / channelCount
            var f = 0
            while (f < frames) {
                var peak = 0
                for (c in 0 until channelCount) {
                    val v = kotlin.math.abs(shorts.get().toInt())
                    if (v > peak) peak = v
                }
                addSample(buckets, frameCounter + f, totalFrames, peak / 32768f)
                f++
            }
            return frames.toLong()
        }
    }

    private fun addSample(buckets: FloatArray, frame: Long, totalFrames: Long, amplitude: Float) {
        val index = if (totalFrames > 0L) {
            (frame * buckets.size / totalFrames).toInt().coerceIn(0, buckets.size - 1)
        } else {
            // Unknown length: spread by a large virtual length so the envelope
            // still fills left-to-right instead of piling into bucket 0.
            (frame % buckets.size).toInt()
        }
        if (amplitude > buckets[index]) buckets[index] = amplitude
    }

    /** Scales peaks so the loudest bucket is 1.0 and applies a mild curve. */
    private fun normalize(buckets: FloatArray): FloatArray {
        var max = 0f
        for (v in buckets) if (v > max) max = v
        if (max <= 0f) return buckets
        for (i in buckets.indices) {
            val scaled = (buckets[i] / max).coerceIn(0f, 1f)
            buckets[i] = kotlin.math.sqrt(scaled) // lift quiet detail
        }
        return buckets
    }

    private fun selectAudioTrack(extractor: MediaExtractor): Int? {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) return i
        }
        return null
    }

    private fun MediaFormat.getIntOr(key: String, default: Int): Int =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(default) else default
}