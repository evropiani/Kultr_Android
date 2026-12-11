package app.kultr.core.edit

import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * WAV and AIFF files: cut sample-exactly by copying the kept samples (no
 * re-encoding at all), and tagged through their ID3 chunk and, in WAV, the
 * INFO list.
 */
object PCMAudio {
    class Chunk(val id: String, var content: ByteArray)

    class Layout(
        val aiff: Boolean,
        val formType: String,
        val chunks: MutableList<Chunk>,
        val sampleRate: Double,
        val blockAlign: Int,
    )

    fun layout(b: ByteArray): Layout? {
        val aiff = when {
            Bytes.matches(b, 0, "RIFF") && Bytes.matches(b, 8, "WAVE") -> false
            Bytes.matches(b, 0, "FORM") && (Bytes.matches(b, 8, "AIFF") || Bytes.matches(b, 8, "AIFC")) -> true
            else -> return null
        }
        val chunks = ArrayList<Chunk>()
        var offset = 12
        while (offset + 8 <= b.size) {
            val id = Bytes.fourCC(b, offset)
            var size = if (aiff) Bytes.beInt(b, offset + 4, 4) else Bytes.leInt(b, offset + 4, 4)
            // A data chunk written while recording can claim more than the file holds.
            size = minOf(size, b.size - offset - 8)
            chunks += Chunk(id, b.copyOfRange(offset + 8, offset + 8 + size))
            offset += 8 + size + (size and 1)
        }
        var rate: Double
        var align: Int
        if (aiff) {
            val comm = chunks.firstOrNull { it.id == "COMM" }?.content ?: return null
            if (comm.size < 18) return null
            val channels = Bytes.beInt(comm, 0, 2)
            val bits = Bytes.beInt(comm, 6, 2)
            rate = extended(comm, 8)
            align = channels * ((bits + 7) / 8)
            if (Bytes.matches(b, 8, "AIFC") && comm.size >= 22) {
                val compression = Bytes.fourCC(comm, 18)
                if (compression !in setOf("NONE", "sowt", "twos", "fl32", "FL32", "fl64", "FL64", "raw ")) return null
            }
        } else {
            val fmt = chunks.firstOrNull { it.id == "fmt " }?.content ?: return null
            if (fmt.size < 16) return null
            var format = Bytes.leInt(fmt, 0, 2)
            if (format == 0xFFFE && fmt.size >= 26) format = Bytes.leInt(fmt, 24, 2)
            if (format != 1 && format != 3) return null
            rate = Bytes.le(fmt, 4, 4).toDouble()
            align = Bytes.leInt(fmt, 12, 2)
        }
        if (rate <= 0 || align <= 0) return null
        return Layout(aiff, Bytes.fourCC(b, 8), chunks, rate, align)
    }

    /** An 80-bit extended float, which is how AIFF writes its sample rate. */
    fun extended(b: ByteArray, i: Int): Double {
        if (i + 10 > b.size) return 0.0
        val exponent = ((Bytes.u8(b, i) and 0x7F) shl 8) or Bytes.u8(b, i + 1)
        var mantissa = 0L
        for (k in 0 until 8) mantissa = (mantissa shl 8) or Bytes.u8(b, i + 2 + k).toLong()
        if (exponent == 0 && mantissa == 0L) return 0.0
        val sign = if (Bytes.u8(b, i) and 0x80 != 0) -1.0 else 1.0
        // The mantissa is unsigned: read its top bit separately.
        val unsigned = (mantissa ushr 1).toDouble() * 2 + (mantissa and 1)
        return sign * unsigned * 2.0.pow((exponent - 16383 - 63).toDouble())
    }

    /** The number of sample frames and the rate, for the length of the song. */
    fun durationMs(b: ByteArray): Long {
        val layout = layout(b) ?: return 0
        val data = layout.chunks.firstOrNull { it.id == if (layout.aiff) "SSND" else "data" }?.content ?: return 0
        val header = if (layout.aiff) 8 + Bytes.beInt(data, 0, 4) else 0
        val frames = maxOf(0, data.size - header) / layout.blockAlign
        return (frames * 1000.0 / layout.sampleRate).roundToLong()
    }

    fun render(layout: Layout): ByteArray {
        val body = ByteSink(layout.chunks.sumOf { it.content.size + 9 } + 8)
        body.add(Bytes.fourCC(layout.formType))
        for (chunk in layout.chunks) {
            body.add(Bytes.fourCC(chunk.id))
            body.add(if (layout.aiff) Bytes.be(chunk.content.size, 4) else Bytes.le(chunk.content.size, 4))
            body.add(chunk.content)
            if (chunk.content.size and 1 == 1) body.add(0)
        }
        val size = if (layout.aiff) Bytes.be(body.size, 4) else Bytes.le(body.size, 4)
        return Bytes.fourCC(if (layout.aiff) "FORM" else "RIFF") + size + body.toByteArray()
    }

    // --------------------------------------------------------------- cut --

    fun cut(b: ByteArray, kept: List<Span>): ByteArray {
        val layout = layout(b) ?: throw EditError.damaged
        val dataId = if (layout.aiff) "SSND" else "data"
        val dataIndex = layout.chunks.indexOfFirst { it.id == dataId }
        if (dataIndex < 0) throw EditError.damaged
        val content = layout.chunks[dataIndex].content
        val header = if (layout.aiff) 8 + Bytes.beInt(content, 0, 4) else 0
        if (header > content.size) throw EditError.damaged
        val align = layout.blockAlign
        val frames = (content.size - header) / align
        val samples = ByteSink(content.size)
        var keptFrames = 0
        for (piece in kept) {
            val from = minOf(frames.toLong(), (piece.first * layout.sampleRate / 1000).roundToLong()).toInt()
            val to = minOf(frames.toLong(), (piece.last * layout.sampleRate / 1000).roundToLong()).toInt()
            if (to <= from) continue
            samples.add(content, header + from * align, header + to * align)
            keptFrames += to - from
        }
        if (keptFrames <= 0) throw EditError.nothingLeft
        layout.chunks[dataIndex].content = if (layout.aiff) Bytes.be(0, 4) + Bytes.be(0, 4) + samples.toByteArray() else samples.toByteArray()
        if (layout.aiff) {
            layout.chunks.firstOrNull { it.id == "COMM" }?.let { comm ->
                val count = Bytes.be(keptFrames, 4)
                for (k in 0 until 4) comm.content[2 + k] = count[k]
            }
        }
        // Markers and loop points would point at the wrong places now.
        layout.chunks.removeAll { it.id in setOf("cue ", "smpl", "MARK", "INST", "inst", "fact") }
        return render(layout)
    }

    // -------------------------------------------------------------- tags --

    private val infoIds = mapOf(
        TagField.TITLE to "INAM", TagField.ARTIST to "IART", TagField.ALBUM to "IPRD",
        TagField.GENRE to "IGNR", TagField.YEAR to "ICRD", TagField.TRACK to "ITRK",
    )

    private fun isID3(id: String) = id == "id3 " || id == "ID3 "

    private fun isInfo(chunk: Chunk) = chunk.id == "LIST" && Bytes.matches(chunk.content, 0, "INFO")

    fun info(content: ByteArray): MutableList<Pair<String, ByteArray>> {
        val entries = ArrayList<Pair<String, ByteArray>>()
        var i = 4
        while (i + 8 <= content.size) {
            val id = Bytes.fourCC(content, i)
            val size = minOf(Bytes.leInt(content, i + 4, 4), content.size - i - 8)
            entries += id to content.copyOfRange(i + 8, i + 8 + size)
            i += 8 + size + (size and 1)
        }
        return entries
    }

    fun values(b: ByteArray): TagValues {
        val layout = layout(b) ?: return TagValues()
        val fromID3 = layout.chunks.firstOrNull { isID3(it.id) }?.let { ID3Tag.parse(it.content)?.tag?.values() } ?: TagValues()
        val values = TagCollector()
        fromID3.fields.forEach { (field, value) -> values.offer(field, value) }
        values.cover = fromID3.cover
        layout.chunks.firstOrNull(::isInfo)?.let { list ->
            val entries = info(list.content)
            for ((field, id) in infoIds) {
                val entry = entries.firstOrNull { it.first == id } ?: continue
                val text = String(entry.second, Charsets.UTF_8)
                values.offer(field, if (field == TagField.TRACK) leadingNumberText(text) else text)
            }
        }
        return values.build()
    }

    fun apply(changes: TagChanges, b: ByteArray): ByteArray {
        val layout = layout(b) ?: throw EditError.damaged
        if (changes.isEmpty) return b
        val tag = layout.chunks.firstOrNull { isID3(it.id) }?.let { ID3Tag.parse(it.content)?.tag } ?: ID3Tag(4)
        tag.apply(changes)
        val rendered = tag.render(padding = 0)
        val id3 = layout.chunks.firstOrNull { isID3(it.id) }
        if (id3 != null) id3.content = rendered else layout.chunks += Chunk(if (layout.aiff) "ID3 " else "id3 ", rendered)
        layout.chunks.firstOrNull(::isInfo)?.let { list ->
            val entries = info(list.content)
            for ((field, value) in changes.fields) {
                val id = infoIds[field] ?: continue
                val position = entries.indexOfFirst { it.first == id }
                entries.removeAll { it.first == id }
                if (value.isEmpty()) continue
                val entry = id to (value.toByteArray(Charsets.UTF_8) + byteArrayOf(0))
                if (position >= 0 && position <= entries.size) entries.add(position, entry) else entries += entry
            }
            val content = ByteSink().add(Bytes.fourCC("INFO"))
            for ((id, value) in entries) {
                content.add(Bytes.fourCC(id)).add(Bytes.le(value.size, 4)).add(value)
                if (value.size and 1 == 1) content.add(0)
            }
            list.content = content.toByteArray()
        }
        return render(layout)
    }
}
