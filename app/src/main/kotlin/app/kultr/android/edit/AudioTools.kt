package app.kultr.android.edit

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import app.kultr.core.edit.CoverArt
import app.kultr.core.edit.EditableFormat
import app.kultr.core.edit.Peaks
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** What the editor needs from the phone's own media tools: a waveform, a length, a cover. */
object AudioTools {
    /**
     * The song's waveform: FLAC, WAV and AIFF read by Kultr itself, the rest
     * decoded by the phone. Empty when it can't be read (the editor still works).
     */
    fun peaks(file: File, bytes: ByteArray, format: EditableFormat, durationMs: Long, count: Int): FloatArray =
        Peaks.of(bytes, format, count) ?: runCatching { decodePeaks(file, durationMs, count) }.getOrNull() ?: FloatArray(0)

    private fun decodePeaks(file: File, durationMs: Long, count: Int): FloatArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.path)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            extractor.selectTrack(track)
            val input = extractor.getTrackFormat(track)
            val mime = input.getString(MediaFormat.KEY_MIME) ?: return null
            val rate = input.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val totalFrames = max(1L, durationMs * rate / 1000)
            val collector = Peaks.Collector(totalFrames, count)
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(input, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var channels = input.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var floats = false
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index) ?: return null
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val format = codec.outputFormat
                        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        floats = format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    }
                    out >= 0 -> {
                        val buffer = codec.getOutputBuffer(out)
                        if (buffer != null && info.size > 0) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val ordered = buffer.slice().order(ByteOrder.nativeOrder())
                            if (floats) {
                                val samples = ordered.asFloatBuffer()
                                while (samples.remaining() >= channels) {
                                    var loudest = 0f
                                    repeat(channels) { loudest = max(loudest, abs(samples.get())) }
                                    collector.add(loudest)
                                }
                            } else {
                                val samples = ordered.asShortBuffer()
                                while (samples.remaining() >= channels) {
                                    var loudest = 0
                                    repeat(channels) { loudest = max(loudest, abs(samples.get().toInt())) }
                                    collector.add(loudest / 32768f)
                                }
                            }
                        }
                        codec.releaseOutputBuffer(out, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            return collector.result()
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** How long the phone's player thinks the file is, in milliseconds, or null when it can't tell. */
    fun playbackMs(file: File): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** A picture for a song's file: JPEG or PNG under about 1.5 MB as it is; anything else made a 1200-pixel JPEG. */
    fun prepareCover(data: ByteArray): CoverArt? {
        val art = CoverArt(data)
        val isJPEG = data.size > 2 && data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        if ((isJPEG || art.isPNG) && data.size <= 1_500_000) return art
        val longest = max(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longest / (sample * 2) >= 1200) sample *= 2
        val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val scale = minOf(1f, 1200f / max(bitmap.width, bitmap.height))
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt().coerceAtLeast(1), (bitmap.height * scale).roundToInt().coerceAtLeast(1), true)
        } else {
            bitmap
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 88, out)
        return CoverArt(out.toByteArray(), "image/jpeg")
    }
}
