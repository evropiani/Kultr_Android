package app.kultr.core.edit

import app.kultr.core.util.t

/** The kinds of file the editor can change. */
enum class EditableFormat(val fileExtension: String) {
    MP3("mp3"), FLAC("flac"), MP4("m4a"), WAV("wav"), AIFF("aiff");

    companion object {
        fun detect(b: ByteArray, fileExtension: String): EditableFormat? {
            if (MP4Tags.isMP4(b)) return MP4
            if (Bytes.matches(b, 0, "RIFF") && Bytes.matches(b, 8, "WAVE")) return WAV
            if (Bytes.matches(b, 0, "FORM") && (Bytes.matches(b, 8, "AIFF") || Bytes.matches(b, 8, "AIFC"))) return AIFF
            var offset = 0
            while (true) offset += ID3Tag.parse(b, offset)?.length ?: break
            if (Bytes.matches(b, offset, "fLaC")) return FLAC
            if (MP3Audio.frame(b, offset) != null) return MP3
            // The name alone isn't enough: a server's error message can arrive under a song's name.
            val named = fileExtension.lowercase() in setOf("mp3", "mp2", "mpga")
            return if (named && MP3Audio.startsSoon(b, offset)) MP3 else null
        }

        /** File extensions worth offering the editor for. */
        val extensions = setOf("mp3", "flac", "m4a", "m4b", "mp4", "aac", "alac", "wav", "wave", "aif", "aiff", "aifc")
    }
}

/**
 * Reads and changes tags in every editable format, and cuts them at full
 * quality: MP3, WAV, AIFF and M4A (AAC and Apple Lossless) by copying the
 * bytes they keep, FLAC by decoding and encoding again losslessly.
 */
object AudioFileEditor {
    /** What the file is and what is in it, for the editor. */
    class Opened(
        val format: EditableFormat,
        val codec: String?,
        val values: TagValues,
        val durationMs: Long,
    ) {
        /** Whether the sound can be cut (tags can always be written). */
        val canCut: Boolean get() = format != EditableFormat.MP4 || codec == "mp4a" || codec == "alac"

        /** Whether cuts are exact to the sample, or land on the nearest frame or packet. */
        val cutsExactly: Boolean get() = format == EditableFormat.FLAC || format == EditableFormat.WAV || format == EditableFormat.AIFF
    }

    fun open(b: ByteArray, fileExtension: String): Opened {
        val format = EditableFormat.detect(b, fileExtension) ?: throw EditError.unsupported
        val codec = if (format == EditableFormat.MP4) MP4Tags.codec(b) else null
        return Opened(format, codec, values(b, format), durationMs(b, format))
    }

    fun durationMs(b: ByteArray, format: EditableFormat): Long = when (format) {
        EditableFormat.MP3 -> MP3Audio.durationMs(b)
        EditableFormat.FLAC -> runCatching {
            val info = FlacCodec.StreamInfo.parse(FLACMetadata.parse(b)?.streamInfo)
            info.totalSamples * 1000 / info.sampleRate
        }.getOrDefault(0)
        EditableFormat.MP4 -> MP4Audio.durationMs(b)
        EditableFormat.WAV, EditableFormat.AIFF -> PCMAudio.durationMs(b)
    }

    fun values(b: ByteArray, format: EditableFormat): TagValues = when (format) {
        EditableFormat.MP3 -> {
            val values = TagCollector()
            var offset = 0
            while (true) {
                val parsed = ID3Tag.parse(b, offset) ?: break
                val found = parsed.tag.values()
                found.fields.forEach { (field, value) -> values.offer(field, value) }
                if (values.cover == null) values.cover = found.cover
                offset += parsed.length
            }
            val v1 = ID3v1.start(b)
            if (v1 >= 0) {
                val tag = b.copyOfRange(v1, b.size)
                values.offer(TagField.TITLE, ID3v1.field(tag, 3, 30))
                values.offer(TagField.ARTIST, ID3v1.field(tag, 33, 30))
                values.offer(TagField.ALBUM, ID3v1.field(tag, 63, 30))
                values.offer(TagField.YEAR, ID3v1.field(tag, 93, 4))
            }
            values.build()
        }
        EditableFormat.FLAC -> FLACMetadata.parse(b)?.values() ?: TagValues()
        EditableFormat.MP4 -> MP4Tags.values(b)
        EditableFormat.WAV, EditableFormat.AIFF -> PCMAudio.values(b)
    }

    /** [b] with [changes] written into its tags. */
    fun applyTags(changes: TagChanges, b: ByteArray, format: EditableFormat): ByteArray {
        if (changes.isEmpty) return b
        return when (format) {
            EditableFormat.MP3 -> {
                var offset = 0
                var merged: ID3Tag? = null
                while (true) {
                    val parsed = ID3Tag.parse(b, offset) ?: break
                    val first = merged
                    if (first != null) {
                        // A second tag right after the first: keep what only it has.
                        val ids = first.frames.map { it.id }.toSet()
                        first.frames += parsed.tag.frames.filter { it.id !in ids }
                    } else {
                        merged = parsed.tag
                    }
                    offset += parsed.length
                }
                val tag = merged ?: ID3Tag(4)
                tag.apply(changes)
                val rendered = tag.render()
                val v1 = ID3v1.start(b)
                val result = ByteArray(rendered.size + b.size - offset)
                System.arraycopy(rendered, 0, result, 0, rendered.size)
                System.arraycopy(b, offset, result, rendered.size, b.size - offset)
                if (v1 >= offset) {
                    val start = rendered.size + (v1 - offset)
                    val old = result.copyOfRange(start, start + 128)
                    ID3v1.apply(changes, old)
                    System.arraycopy(old, 0, result, start, 128)
                }
                result
            }
            EditableFormat.FLAC -> {
                val meta = FLACMetadata.parse(b) ?: throw EditError.damaged
                meta.apply(changes)
                meta.render(b, meta.audioOffset)
            }
            EditableFormat.MP4 -> MP4Tags.apply(changes, b)
            EditableFormat.WAV, EditableFormat.AIFF -> PCMAudio.apply(changes, b)
        }
    }

    /**
     * The edited song. [kept] is null when only the tags change. [original]
     * is never changed; FLAC cuts are checked against their own MD5 before
     * they are returned.
     */
    fun render(original: ByteArray, fileExtension: String, kept: List<Span>?, changes: TagChanges): ByteArray {
        val format = EditableFormat.detect(original, fileExtension) ?: throw EditError.unsupported
        if (kept == null) return applyTags(changes, original, format)
        return when (format) {
            EditableFormat.MP3 -> applyTags(changes, MP3Audio.cut(original, kept), format)
            EditableFormat.WAV, EditableFormat.AIFF -> applyTags(changes, PCMAudio.cut(original, kept), format)
            EditableFormat.FLAC -> {
                val originalMeta = FLACMetadata.parse(original) ?: throw EditError.damaged
                val fresh = FlacCodec.cut(original, kept)
                if (!FlacCodec.verify(fresh)) throw EditError(t("The cut FLAC didn't match the original sound, so Kultr didn't save it."))
                val freshMeta = FLACMetadata.parse(fresh) ?: throw EditError(t("The cut FLAC could not be read back."))
                val meta = freshMeta.adopting(originalMeta)
                meta.apply(changes)
                meta.render(fresh, freshMeta.audioOffset)
            }
            EditableFormat.MP4 -> when (MP4Tags.codec(original)) {
                // Packets are copied as they are: nothing is encoded again.
                "mp4a", "alac" -> MP4Tags.apply(changes, MP4Audio.cut(original, kept), afterCut = true)
                else -> throw EditError(t("Kultr can cut AAC and Apple Lossless M4A files, not this one."))
            }
        }
    }
}
