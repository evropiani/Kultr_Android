package app.kultr.core.edit

import kotlin.math.abs

/**
 * The loudest moment in each of [count] slices of a song, from 0 to 1, for
 * the editor's waveform. FLAC, WAV and AIFF are read here; the app reads
 * the other formats with the phone's own decoders and feeds a [Collector].
 */
object Peaks {
    /** Takes sample frames in order and keeps the loudest one per slice. */
    class Collector(private val totalFrames: Long, private val count: Int) {
        private val values = FloatArray(count)
        private var frame = 0L

        /** One frame's loudness, 0 to 1 (the loudest of its channels). */
        fun add(value: Float) {
            if (count == 0) return
            val index = (frame * count / maxOf(1L, totalFrames)).toInt().coerceIn(0, count - 1)
            if (value > values[index]) values[index] = value
            frame++
        }

        fun result(): FloatArray {
            val top = values.maxOrNull() ?: 0f
            return if (top > 0f) FloatArray(count) { minOf(1f, values[it] / top) } else values.copyOf()
        }
    }

    fun of(b: ByteArray, format: EditableFormat, count: Int): FloatArray? = runCatching {
        when (format) {
            EditableFormat.FLAC -> flac(b, count)
            EditableFormat.WAV, EditableFormat.AIFF -> pcm(b, count)
            else -> null
        }
    }.getOrNull()

    fun flac(b: ByteArray, count: Int): FloatArray? {
        val meta = FLACMetadata.parse(b) ?: return null
        val info = FlacCodec.StreamInfo.parse(meta.streamInfo)
        val scale = (1L shl (info.bitsPerSample - 1)).toFloat()
        val collector = Collector(info.totalSamples.takeIf { it > 0 } ?: return null, count)
        FlacCodec.decode(b) { samples, frames ->
            for (i in 0 until frames) {
                var loudest = 0
                for (channel in samples) loudest = maxOf(loudest, abs(channel[i]))
                collector.add(loudest / scale)
            }
        }
        return collector.result()
    }

    fun pcm(b: ByteArray, count: Int): FloatArray? {
        val layout = PCMAudio.layout(b) ?: return null
        val channels: Int
        val bits: Int
        var float = false
        var bigEndian = layout.aiff
        if (layout.aiff) {
            val comm = layout.chunks.first { it.id == "COMM" }.content
            channels = Bytes.beInt(comm, 0, 2)
            bits = Bytes.beInt(comm, 6, 2)
            if (layout.formType == "AIFC" && comm.size >= 22) {
                when (Bytes.fourCC(comm, 18)) {
                    "sowt" -> bigEndian = false
                    "fl32", "FL32" -> float = true
                    "fl64", "FL64" -> return null
                }
            }
        } else {
            val fmt = layout.chunks.first { it.id == "fmt " }.content
            var tag = Bytes.leInt(fmt, 0, 2)
            if (tag == 0xFFFE && fmt.size >= 26) tag = Bytes.leInt(fmt, 24, 2)
            float = tag == 3
            channels = Bytes.leInt(fmt, 2, 2)
            bits = Bytes.leInt(fmt, 14, 2)
        }
        val data = layout.chunks.firstOrNull { it.id == if (layout.aiff) "SSND" else "data" }?.content ?: return null
        val start = if (layout.aiff) 8 + Bytes.beInt(data, 0, 4) else 0
        val width = (bits + 7) / 8
        if (channels <= 0 || width <= 0 || width > 4 || (float && width != 4)) return null
        val frames = maxOf(0, data.size - start) / layout.blockAlign
        val collector = Collector(frames.toLong(), count)
        val scale = (1L shl (width * 8 - 1)).toFloat()
        for (frame in 0 until frames) {
            var loudest = 0f
            for (channel in 0 until channels) {
                val at = start + frame * layout.blockAlign + channel * width
                if (at + width > data.size) break
                var raw = 0L
                for (k in 0 until width) {
                    val byte = Bytes.u8(data, at + if (bigEndian) k else width - 1 - k).toLong()
                    raw = (raw shl 8) or byte
                }
                val value = when {
                    float -> abs(java.lang.Float.intBitsToFloat(raw.toInt()))
                    width == 1 && !layout.aiff -> abs((raw - 128).toFloat()) / 128f
                    else -> abs(((raw shl (64 - width * 8)) shr (64 - width * 8)).toFloat()) / scale
                }
                if (value > loudest) loudest = value
            }
            collector.add(loudest)
        }
        return collector.result()
    }
}
