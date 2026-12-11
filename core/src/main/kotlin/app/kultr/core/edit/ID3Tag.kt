package app.kultr.core.edit

/**
 * An ID3v2 tag that can be read, changed and written again. Frames Kultr
 * doesn't edit are kept byte for byte. Writes version 2.3 when the file had
 * 2.3, otherwise 2.4.
 */
class ID3Tag(var version: Int = 4, val frames: MutableList<Frame> = ArrayList()) {
    /** [flags] are the two flag bytes (2.3 and 2.4); zero for frames Kultr writes. */
    class Frame(val id: String, val flags: ByteArray = byteArrayOf(0, 0), val data: ByteArray)

    fun frames(id: String): List<Frame> = frames.filter { it.id == id }

    /** The values the editor shows. */
    fun values(): TagValues {
        val values = TagCollector()
        fun first(id: String): String? = frames(id).firstNotNullOfOrNull { text(it) }
        values.offer(TagField.TITLE, first("TIT2"))
        values.offer(TagField.ARTIST, first("TPE1"))
        values.offer(TagField.ALBUM, first("TALB"))
        values.offer(TagField.ALBUM_ARTIST, first("TPE2"))
        values.offer(TagField.TRACK, leadingNumberText(first("TRCK")))
        values.offer(TagField.DISC, leadingNumberText(first("TPOS")))
        values.offer(TagField.YEAR, first("TDRC") ?: first("TYER") ?: first("TORY") ?: first("TDOR"))
        values.offer(TagField.GENRE, first("TCON")?.let(Genres::clean))
        frames("USLT").firstOrNull()?.let { lyrics ->
            if (lyrics.data.size > 4) {
                val encoding = lyrics.data[0].toInt() and 0xFF
                val textStart = afterTerminatedString(lyrics.data, 4, encoding)
                if (textStart < lyrics.data.size) {
                    values.offer(TagField.LYRICS, decode(lyrics.data.copyOfRange(textStart, lyrics.data.size), encoding))
                }
            }
        }
        val pictures = frames("APIC").mapNotNull { picture(it) }
        values.cover = (pictures.firstOrNull { it.type == 3 } ?: pictures.firstOrNull())?.let { CoverArt(it.data, it.mime) }
        return values.build()
    }

    /** The raw value of a text frame, for keeping a total ("3/12") when only the number changes. */
    fun rawText(id: String): String? = frames(id).firstNotNullOfOrNull { text(it) }

    // ----------------------------------------------------------- writing --

    fun apply(changes: TagChanges) {
        for ((field, value) in changes.fields) {
            when (field) {
                TagField.TITLE -> setText("TIT2", value)
                TagField.ARTIST -> setText("TPE1", value)
                TagField.ALBUM -> setText("TALB", value)
                TagField.ALBUM_ARTIST -> setText("TPE2", value)
                TagField.TRACK -> setText("TRCK", TagChanges.number(value, rawText("TRCK")))
                TagField.DISC -> setText("TPOS", TagChanges.number(value, rawText("TPOS")))
                TagField.GENRE -> setText("TCON", value)
                TagField.YEAR -> {
                    remove(setOf("TDRC", "TYER", "TDAT", "TIME", "TRDA"))
                    if (value.isNotEmpty()) {
                        if (version == 3) setText("TYER", value.take(4)) else setText("TDRC", value)
                    }
                }
                TagField.LYRICS -> {
                    remove(setOf("USLT"))
                    if (value.isNotEmpty()) {
                        val encoding = textEncoding(value)
                        frames += Frame("USLT", data = byteArrayOf(encoding.toByte()) + "eng".toByteArray(Charsets.ISO_8859_1) + terminator(encoding) + encode(value, encoding))
                    }
                }
            }
        }
        when (val cover = changes.cover) {
            CoverChange.Keep -> Unit
            CoverChange.Remove -> remove(setOf("APIC"))
            is CoverChange.Set -> {
                remove(setOf("APIC"))
                frames += Frame("APIC", data = byteArrayOf(0) + cover.art.mimeType.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0, 3, 0) + cover.art.data)
            }
        }
    }

    fun remove(ids: Set<String>) {
        frames.removeAll { it.id in ids }
    }

    /** Replaces every frame [id] with one holding [value]; empty removes them. Keeps the frame's place. */
    fun setText(id: String, value: String) {
        val position = frames.indexOfFirst { it.id == id }
        frames.removeAll { it.id == id }
        if (value.isEmpty()) return
        val encoding = textEncoding(value)
        val frame = Frame(id, data = byteArrayOf(encoding.toByte()) + encode(value, encoding))
        if (position >= 0 && position <= frames.size) frames.add(position, frame) else frames += frame
    }

    /** Latin-1 when the text fits; otherwise UTF-16 for 2.3 and UTF-8 for 2.4. */
    private fun textEncoding(text: String): Int = when {
        Bytes.latin1(text) != null -> 0
        version == 3 -> 1
        else -> 3
    }

    private fun terminator(encoding: Int): ByteArray = if (encoding == 1 || encoding == 2) byteArrayOf(0, 0) else byteArrayOf(0)

    private fun encode(text: String, encoding: Int): ByteArray = when (encoding) {
        0 -> Bytes.latin1Lossy(text)
        1 -> byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        else -> text.toByteArray(Charsets.UTF_8)
    }

    /** The whole tag, with [padding] zero bytes for later edits. */
    fun render(padding: Int = 2048): ByteArray {
        val body = ByteSink(frames.sumOf { it.data.size + 10 } + padding + 16)
        for (frame in frames) {
            val size = frame.data.size
            body.add(Bytes.fourCC(frame.id))
            body.add(if (version == 3) Bytes.be(size, 4) else Bytes.syncsafe(size))
            body.add(if (frame.flags.size == 2) frame.flags else byteArrayOf(0, 0))
            body.add(frame.data)
        }
        body.add(ByteArray(maxOf(0, padding)))
        val head = ByteSink(10).add("ID3").add(version).add(0).add(0).add(Bytes.syncsafe(body.size))
        return head.toByteArray() + body.toByteArray()
    }

    companion object {
        class Parsed(val tag: ID3Tag, val length: Int)

        /** The tag at [offset] and its whole length on disk, or null when there is none. */
        fun parse(b: ByteArray, offset: Int = 0): Parsed? {
            if (offset < 0 || offset + 10 > b.size || !Bytes.matches(b, offset, "ID3")) return null
            val major = Bytes.u8(b, offset + 3)
            val flags = Bytes.u8(b, offset + 5)
            if (major !in 2..4) return null
            val size = Bytes.syncsafe(b, offset + 6)
            val footer = if (major == 4 && flags and 0x10 != 0) 10 else 0
            val total = 10 + size + footer
            if (offset + 10 + size > b.size) return null
            var body = b.copyOfRange(offset + 10, offset + 10 + size)
            if (flags and 0x80 != 0 && major < 4) body = unsynchronise(body)
            var i = 0
            if (flags and 0x40 != 0) {
                if (major == 3) i = 4 + Bytes.beInt(body, 0, 4) else if (major == 4) i = Bytes.syncsafe(body, 0)
            }
            val frames = ArrayList<Frame>()
            val wholeTagUnsynced = major == 4 && flags and 0x80 != 0
            while (i < body.size) {
                if (major == 2) {
                    if (i + 6 > body.size || !isFrameId(body, i, 3)) break
                    val id = String(body, i, 3, Charsets.ISO_8859_1)
                    val length = Bytes.beInt(body, i + 3, 3)
                    if (length <= 0 || i + 6 + length > body.size) break
                    convert22(id, body.copyOfRange(i + 6, i + 6 + length))?.let { frames += it }
                    i += 6 + length
                } else {
                    if (i + 10 > body.size || !isFrameId(body, i, 4)) break
                    val id = String(body, i, 4, Charsets.ISO_8859_1)
                    val length = if (major == 4) Bytes.syncsafe(body, i + 4) else Bytes.beInt(body, i + 4, 4)
                    if (length < 0 || i + 10 + length > body.size) break
                    val frameFlags = byteArrayOf(body[i + 8], body[i + 9])
                    var data = body.copyOfRange(i + 10, i + 10 + length)
                    if (major == 4) {
                        // Undo per-frame unsynchronisation and drop the length indicator that goes with it.
                        val second = frameFlags[1].toInt() and 0xFF
                        val unsynced = second and 0x02 != 0 || wholeTagUnsynced
                        val packed = second and 0x0C != 0
                        if (unsynced && !packed) {
                            if (second and 0x01 != 0 && data.size >= 4) data = data.copyOfRange(4, data.size)
                            data = unsynchronise(data)
                            frameFlags[1] = (second and 0x03.inv()).toByte()
                        }
                    }
                    frames += Frame(id, frameFlags, data)
                    i += 10 + length
                }
            }
            return Parsed(ID3Tag(if (major == 3) 3 else 4, frames), total)
        }

        private fun isFrameId(b: ByteArray, i: Int, count: Int): Boolean {
            if (i + count > b.size) return false
            for (k in i until i + count) {
                val c = b[k].toInt() and 0xFF
                if (!((c in 0x41..0x5A) || (c in 0x30..0x39))) return false
            }
            return true
        }

        fun unsynchronise(data: ByteArray): ByteArray {
            val out = ByteSink(data.size)
            var i = 0
            while (i < data.size) {
                out.add(data[i].toInt())
                if (data[i] == 0xFF.toByte() && i + 1 < data.size && data[i + 1] == 0.toByte()) i += 1
                i += 1
            }
            return out.toByteArray()
        }

        private val names22 = mapOf(
            "TT2" to "TIT2", "TP1" to "TPE1", "TP2" to "TPE2", "TAL" to "TALB", "TRK" to "TRCK", "TPA" to "TPOS",
            "TYE" to "TYER", "TCO" to "TCON", "TCM" to "TCOM", "TBP" to "TBPM", "TEN" to "TENC", "TT1" to "TIT1",
            "TT3" to "TIT3", "TP3" to "TPE3", "TP4" to "TPE4", "TPB" to "TPUB", "TCR" to "TCOP", "ULT" to "USLT", "COM" to "COMM",
        )

        /** The 2.2 frames worth keeping, renamed to their 2.3/2.4 names. */
        private fun convert22(id: String, data: ByteArray): Frame? {
            if (id == "PIC" && data.size >= 5) {
                // 2.2 pictures name the format in three letters where 2.3 has a MIME type.
                val format = String(data, 1, 3, Charsets.ISO_8859_1).uppercase()
                val mime = if (format == "PNG") "image/png" else "image/jpeg"
                return Frame("APIC", data = byteArrayOf(data[0]) + mime.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0) + data.copyOfRange(4, data.size))
            }
            val name = names22[id] ?: return null
            return Frame(name, data = data)
        }

        /** The text of a text frame, its values joined with "; ". */
        fun text(frame: Frame): String? {
            if (frame.data.isEmpty()) return null
            val encoding = frame.data[0].toInt() and 0xFF
            val strings = decodeList(frame.data.copyOfRange(1, frame.data.size), encoding)
            val joined = strings.filter { it.isNotEmpty() }.joinToString("; ")
            return joined.ifEmpty { null }
        }

        /** Text in one of ID3's four encodings, split at its terminators. */
        fun decodeList(bytes: ByteArray, encoding: Int): List<String> {
            val parts = ArrayList<ByteArray>()
            if (encoding == 1 || encoding == 2) {
                var start = 0
                var i = 0
                while (i + 1 < bytes.size) {
                    if (bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte()) {
                        parts += bytes.copyOfRange(start, i)
                        start = i + 2
                    }
                    i += 2
                }
                if (start < bytes.size - (bytes.size - start) % 2) parts += bytes.copyOfRange(start, bytes.size - (bytes.size - start) % 2)
            } else {
                var start = 0
                for (i in bytes.indices) {
                    if (bytes[i] == 0.toByte()) {
                        parts += bytes.copyOfRange(start, i)
                        start = i + 1
                    }
                }
                parts += bytes.copyOfRange(start, bytes.size)
            }
            return parts.map { decode(it, encoding) }
        }

        fun decode(bytes: ByteArray, encoding: Int): String = when (encoding) {
            1 -> when {
                bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
                bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
                else -> String(bytes, Charsets.UTF_16LE)
            }
            2 -> String(bytes, Charsets.UTF_16BE)
            3 -> String(bytes, Charsets.UTF_8)
            else -> String(bytes, Charsets.ISO_8859_1)
        }

        /** Where the text after an encoded, terminated string starts. */
        fun afterTerminatedString(bytes: ByteArray, from: Int, encoding: Int): Int {
            var i = from
            if (encoding == 1 || encoding == 2) {
                while (i + 1 < bytes.size) {
                    if (bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte()) return i + 2
                    i += 2
                }
                return bytes.size
            }
            while (i < bytes.size) {
                if (bytes[i] == 0.toByte()) return i + 1
                i += 1
            }
            return bytes.size
        }

        class Picture(val type: Int, val mime: String?, val data: ByteArray)

        fun picture(frame: Frame): Picture? {
            val b = frame.data
            if (b.size <= 4) return null
            val encoding = b[0].toInt() and 0xFF
            val mimeEnd = afterTerminatedString(b, 1, 0)
            val mime = String(b, 1, maxOf(0, mimeEnd - 1 - 1), Charsets.ISO_8859_1)
            if (mimeEnd >= b.size) return null
            val type = b[mimeEnd].toInt() and 0xFF
            val dataStart = afterTerminatedString(b, mimeEnd + 1, encoding)
            if (dataStart >= b.size) return null
            val normalized = if (mime.lowercase().contains("png")) "image/png" else "image/jpeg"
            return Picture(type, normalized, b.copyOfRange(dataStart, b.size))
        }
    }
}

/** The 128-byte ID3v1 tag at the end of old MP3s: title, artist, album and year are kept in step. */
object ID3v1 {
    /** Where the tag starts, or -1. */
    fun start(b: ByteArray): Int = if (b.size >= 128 && Bytes.matches(b, b.size - 128, "TAG")) b.size - 128 else -1

    fun apply(changes: TagChanges, tag: ByteArray) {
        if (tag.size != 128) return
        fun put(text: String, at: Int, length: Int) {
            val bytes = Bytes.latin1Lossy(text)
            for (k in 0 until length) tag[at + k] = if (k < bytes.size) bytes[k] else 0
        }
        changes.fields[TagField.TITLE]?.let { put(it, 3, 30) }
        changes.fields[TagField.ARTIST]?.let { put(it, 33, 30) }
        changes.fields[TagField.ALBUM]?.let { put(it, 63, 30) }
        changes.fields[TagField.YEAR]?.let { put(it.take(4), 93, 4) }
    }

    fun field(tag: ByteArray, start: Int, length: Int): String {
        var end = start
        while (end < start + length && tag[end] != 0.toByte()) end++
        return String(tag, start, end - start, Charsets.ISO_8859_1)
    }
}
