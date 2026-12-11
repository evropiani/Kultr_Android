package app.kultr.core.edit

/**
 * A FLAC file's metadata blocks, changed in place: Vorbis comments and
 * pictures are rewritten, every other block is kept as it was.
 */
class FLACMetadata(
    /** Anything before "fLaC" (an ID3 tag some programs put there), kept as is. */
    var prefix: ByteArray,
    val blocks: MutableList<Block>,
    /** Where the audio frames start in the file this came from. */
    val audioOffset: Int,
) {
    class Block(val type: Int, var data: ByteArray)

    class Comments(val vendor: ByteArray, val entries: MutableList<String>)

    val comments: Comments
        get() {
            val block = blocks.firstOrNull { it.type == VORBIS_COMMENT } ?: return Comments("Kultr".toByteArray(), ArrayList())
            return parseComments(block.data)
        }

    val streamInfo: ByteArray? get() = blocks.firstOrNull { it.type == STREAM_INFO }?.data

    fun values(): TagValues {
        val values = TagCollector()
        val comments = this.comments
        for (field in TagField.entries) {
            val found = values(comments, KEYS[field].orEmpty()).filter { it.isNotBlank() }
            if (found.isEmpty()) continue
            when (field) {
                TagField.TRACK, TagField.DISC -> values.offer(field, leadingNumberText(found[0]))
                TagField.ARTIST, TagField.GENRE, TagField.ALBUM_ARTIST -> values.offer(field, found.joinToString("; "))
                else -> values.offer(field, found[0])
            }
        }
        val pictures = blocks.filter { it.type == PICTURE }.mapNotNull { parsePicture(it.data) }
        values.cover = (pictures.firstOrNull { it.type == 3 } ?: pictures.firstOrNull())?.let { CoverArt(it.data, it.mime) }
        return values.build()
    }

    fun apply(changes: TagChanges) {
        if (changes.fields.isNotEmpty()) {
            val comments = this.comments
            for ((field, value) in changes.fields) {
                val keys = KEYS[field].orEmpty()
                val old = values(comments, keys).firstOrNull()
                val upper = keys.map { it.uppercase() }.toSet()
                comments.entries.removeAll { entry ->
                    val equals = entry.indexOf('=')
                    equals >= 0 && entry.substring(0, equals).uppercase() in upper
                }
                val key = keys.firstOrNull() ?: continue
                if (value.isEmpty()) continue
                if (field == TagField.TRACK || field == TagField.DISC) {
                    // FLAC keeps totals in their own comment; only the number is written here.
                    val typed = TagChanges.number(value, old)
                    val (number, total) = TagChanges.numberAndTotal(typed)
                    comments.entries += "$key=${number?.toString() ?: typed}"
                    if (total != null) {
                        val totalKey = if (field == TagField.TRACK) "TRACKTOTAL" else "DISCTOTAL"
                        comments.entries.removeAll { it.uppercase().startsWith("$totalKey=") }
                        comments.entries += "$totalKey=$total"
                    }
                } else {
                    comments.entries += "$key=$value"
                }
            }
            val data = renderComments(comments)
            val index = blocks.indexOfFirst { it.type == VORBIS_COMMENT }
            if (index >= 0) blocks[index].data = data else blocks.add(minOf(1, blocks.size), Block(VORBIS_COMMENT, data))
        }
        when (val cover = changes.cover) {
            CoverChange.Keep -> Unit
            CoverChange.Remove -> blocks.removeAll { it.type == PICTURE }
            is CoverChange.Set -> {
                blocks.removeAll { it.type == PICTURE }
                blocks += Block(PICTURE, renderPicture(cover.art))
            }
        }
    }

    /**
     * The metadata of a re-encoded copy: its own stream info and seek table,
     * with everything else from the original (cue sheets go: they would
     * point at the wrong places).
     */
    fun adopting(original: FLACMetadata): FLACMetadata {
        val own = blocks.filter { it.type == STREAM_INFO || it.type == SEEK_TABLE }
        val kept = original.blocks.filter { it.type !in setOf(STREAM_INFO, SEEK_TABLE, CUE_SHEET, PADDING) }
            .map { Block(it.type, it.data) }
        return FLACMetadata(original.prefix, (own + kept).toMutableList(), audioOffset)
    }

    /** The metadata, ready to be followed by the audio frames. */
    fun renderHead(padding: Int = 4096): ByteArray {
        val out = ByteSink(blocks.sumOf { it.data.size + 4 } + padding + prefix.size + 16)
        out.add(prefix).add("fLaC")
        val all = blocks + Block(PADDING, ByteArray(padding))
        all.forEachIndexed { index, block ->
            val last = index == all.size - 1
            out.add((if (last) 0x80 else 0) or block.type)
            out.add(Bytes.be(minOf(block.data.size, 0xFFFFFF), 3))
            out.add(block.data)
        }
        return out.toByteArray()
    }

    /** The whole file: metadata, then the audio frames in [audio] from [from]. */
    fun render(audio: ByteArray, from: Int, to: Int = audio.size, padding: Int = 4096): ByteArray {
        val head = renderHead(padding)
        val out = ByteArray(head.size + (to - from))
        System.arraycopy(head, 0, out, 0, head.size)
        System.arraycopy(audio, from, out, head.size, to - from)
        return out
    }

    companion object {
        const val STREAM_INFO = 0
        const val PADDING = 1
        const val SEEK_TABLE = 3
        const val VORBIS_COMMENT = 4
        const val CUE_SHEET = 5
        const val PICTURE = 6

        fun parse(b: ByteArray): FLACMetadata? {
            var offset = 0
            while (true) offset += ID3Tag.parse(b, offset)?.length ?: break
            if (!Bytes.matches(b, offset, "fLaC")) return null
            val prefix = b.copyOfRange(0, offset)
            offset += 4
            val blocks = ArrayList<Block>()
            while (offset + 4 <= b.size) {
                val head = Bytes.u8(b, offset)
                val last = head and 0x80 != 0
                val type = head and 0x7F
                val length = Bytes.beInt(b, offset + 1, 3)
                if (offset + 4 + length > b.size) return null
                if (type != PADDING) blocks += Block(type, b.copyOfRange(offset + 4, offset + 4 + length))
                offset += 4 + length
                if (last) break
            }
            if (blocks.firstOrNull()?.type != STREAM_INFO) return null
            return FLACMetadata(prefix, blocks, offset)
        }

        fun parseComments(b: ByteArray): Comments {
            val vendorLength = Bytes.leInt(b, 0, 4)
            if (4 + vendorLength + 4 > b.size) return Comments("Kultr".toByteArray(), ArrayList())
            val vendor = b.copyOfRange(4, 4 + vendorLength)
            var i = 4 + vendorLength
            val count = Bytes.leInt(b, i, 4)
            i += 4
            val entries = ArrayList<String>()
            repeat(minOf(count, 10_000)) {
                val length = Bytes.leInt(b, i, 4)
                i += 4
                if (length < 0 || i + length > b.size) return Comments(vendor, entries)
                entries += String(b, i, length, Charsets.UTF_8)
                i += length
            }
            return Comments(vendor, entries)
        }

        fun renderComments(comments: Comments): ByteArray {
            val out = ByteSink()
            out.add(Bytes.le(comments.vendor.size, 4)).add(comments.vendor).add(Bytes.le(comments.entries.size, 4))
            for (entry in comments.entries) {
                val bytes = entry.toByteArray(Charsets.UTF_8)
                out.add(Bytes.le(bytes.size, 4)).add(bytes)
            }
            return out.toByteArray()
        }

        /** Every value of the comment [keys] (case does not matter). */
        fun values(comments: Comments, keys: List<String>): List<String> {
            val wanted = keys.map { it.uppercase() }.toSet()
            return comments.entries.mapNotNull { entry ->
                val equals = entry.indexOf('=')
                if (equals < 0 || entry.substring(0, equals).uppercase() !in wanted) null else entry.substring(equals + 1)
            }
        }

        val KEYS: Map<TagField, List<String>> = mapOf(
            TagField.TITLE to listOf("TITLE"),
            TagField.ARTIST to listOf("ARTIST"),
            TagField.ALBUM to listOf("ALBUM"),
            TagField.ALBUM_ARTIST to listOf("ALBUMARTIST", "ALBUM ARTIST", "ALBUM_ARTIST"),
            TagField.TRACK to listOf("TRACKNUMBER"),
            TagField.DISC to listOf("DISCNUMBER"),
            TagField.YEAR to listOf("DATE", "YEAR"),
            TagField.GENRE to listOf("GENRE"),
            TagField.LYRICS to listOf("LYRICS", "UNSYNCEDLYRICS"),
        )

        class Picture(val type: Int, val mime: String?, val data: ByteArray)

        fun parsePicture(b: ByteArray): Picture? {
            val type = Bytes.beInt(b, 0, 4)
            var i = 4
            val mimeLength = Bytes.beInt(b, i, 4)
            i += 4
            if (i + mimeLength > b.size) return null
            val mime = String(b, i, mimeLength, Charsets.ISO_8859_1)
            i += mimeLength
            val descriptionLength = Bytes.beInt(b, i, 4)
            i += 4 + descriptionLength + 16
            val length = Bytes.beInt(b, i, 4)
            i += 4
            if (length <= 0 || i + length > b.size) return null
            val normalized = if (mime.lowercase().contains("png")) "image/png" else "image/jpeg"
            return Picture(type, normalized, b.copyOfRange(i, i + length))
        }

        fun renderPicture(art: CoverArt): ByteArray {
            val mime = art.mimeType.toByteArray(Charsets.ISO_8859_1)
            val (width, height) = art.size
            return ByteSink(art.data.size + 64)
                .add(Bytes.be(3, 4)).add(Bytes.be(mime.size, 4)).add(mime).add(Bytes.be(0, 4))
                .add(Bytes.be(width, 4)).add(Bytes.be(height, 4)).add(Bytes.be(24, 4)).add(Bytes.be(0, 4))
                .add(Bytes.be(art.data.size, 4)).add(art.data)
                .toByteArray()
        }
    }
}
