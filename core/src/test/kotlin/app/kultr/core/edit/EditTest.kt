package app.kultr.core.edit

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EditPlanTest {
    @Test
    fun keptPiecesAndLength() {
        var plan = EditPlan(10_000)
        assertFalse(plan.changesAudio)
        plan = plan.withStart(1_000).withEnd(9_000)
        plan = plan.copy(cuts = listOf(EditPlan.Cut(4_000, 5_000), EditPlan.Cut(4_500, 6_000)))
        assertEquals(listOf(Span(1_000, 4_000), Span(6_000, 9_000)), plan.kept)
        assertEquals(6_000, plan.resultMs)
        assertTrue(plan.changesAudio)
        assertTrue(plan.isRemoved(500))
        assertTrue(plan.isRemoved(5_000))
        assertFalse(plan.isRemoved(7_000))
        assertEquals(6_000, plan.playable(4_200))
        assertEquals(1_000, plan.playable(0))
        assertNull(plan.playable(9_500))
        assertEquals(4_000, plan.resultPosition(7_000))
    }

    @Test
    fun startAndEndKeepASecond() {
        var plan = EditPlan(5_000)
        plan = plan.withStart(4_800)
        assertEquals(4_000, plan.start)
        plan = plan.withEnd(100)
        assertEquals(5_000, plan.end)
        val (withCut, id) = plan.addingCut(4_900, 2_000)
        assertNotNull(withCut.cuts.firstOrNull { it.id == id })
        assertTrue(withCut.cuts[0].from >= withCut.start)
        val moved = withCut.movingCut(id, from = 4_200)
        assertEquals(4_200, moved.cuts[0].from)
        assertTrue(moved.removingCut(id).cuts.isEmpty())
    }
}

class TagWriterTest {
    // ------------------------------------------------------------- helpers --

    private fun bytes(text: String) = text.toByteArray(Charsets.ISO_8859_1)
    private fun utf8(text: String) = text.toByteArray(Charsets.UTF_8)

    private fun id3Frame(id: String, data: ByteArray) = bytes(id) + Bytes.be(data.size, 4) + byteArrayOf(0, 0) + data

    private fun id3v23(frames: List<ByteArray>): ByteArray {
        val body = frames.fold(ByteArray(0)) { a, b -> a + b } + ByteArray(16)
        return bytes("ID3") + byteArrayOf(3, 0, 0) + Bytes.syncsafe(body.size) + body
    }

    private val jpeg: ByteArray = intArrayOf(0xFF, 0xD8, 0xFF, 0xC0, 0x00, 0x11, 0x08, 0x00, 0x20, 0x00, 0x40, 0x03, 0x01, 0x22, 0x00)
        .map { it.toByte() }.toByteArray() + ByteArray(40) { 7 }

    /** MPEG-1 Layer III, 128 kbps, 44.1 kHz, stereo: 417-byte frames of 1152 samples. */
    private fun mp3Frame(mainDataBegin: Int, fill: Int): ByteArray {
        val frame = ByteArray(417) { fill.toByte() }
        frame[0] = 0xFF.toByte()
        frame[1] = 0xFB.toByte()
        frame[2] = 0x90.toByte()
        frame[3] = 0x00
        for (k in 4 until 36) frame[k] = 0x11
        frame[4] = ((mainDataBegin shr 1) and 0xFF).toByte()
        frame[5] = (((mainDataBegin and 1) shl 7) or 0x11).toByte()
        return frame
    }

    private fun infoFrame(): ByteArray {
        val frame = ByteArray(417)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xFB.toByte()
        frame[2] = 0x90.toByte()
        frame[3] = 0x00
        bytes("Info").copyInto(frame, 36)
        return frame
    }

    private fun mp3(frames: Int, tag: ByteArray): ByteArray {
        val audio = ByteSink().add(infoFrame())
        for (index in 0 until frames) audio.add(mp3Frame(if (index == 0) 0 else 100, index % 200 + 1))
        return tag + audio.toByteArray()
    }

    // ----------------------------------------------------------------- ID3 --

    @Test
    fun id3ChangesKeepOtherFramesAndVersion() {
        val tag = id3v23(
            listOf(
                id3Frame("TIT2", byteArrayOf(0) + bytes("Old title")),
                id3Frame("TRCK", byteArrayOf(0) + bytes("3/12")),
                id3Frame("TXXX", byteArrayOf(0) + bytes("KEEP") + byteArrayOf(0) + bytes("me")),
                id3Frame("APIC", byteArrayOf(0) + bytes("image/jpeg") + byteArrayOf(0, 3, 0) + jpeg),
            ),
        )
        val file = mp3(40, tag)
        val before = AudioFileEditor.values(file, EditableFormat.MP3)
        assertEquals("Old title", before[TagField.TITLE])
        assertEquals("3", before[TagField.TRACK])
        assertContentEquals(jpeg, before.cover?.data)

        val after = before.with(TagField.TITLE, "Nová píseň").with(TagField.TRACK, "5").with(TagField.YEAR, "2021").with(TagField.LYRICS, "Line one\nLine two")
        val changes = TagChanges.between(before, after)
        assertEquals(setOf(TagField.TITLE, TagField.TRACK, TagField.YEAR, TagField.LYRICS), changes.fields.keys)
        val written = AudioFileEditor.applyTags(changes, file, EditableFormat.MP3)

        val parsed = assertNotNull(ID3Tag.parse(written))
        assertEquals(3, parsed.tag.version)
        assertEquals("5/12", parsed.tag.rawText("TRCK"))
        assertEquals("2021", parsed.tag.rawText("TYER"))
        assertEquals(1, parsed.tag.frames("TXXX").size)
        val values = parsed.tag.values()
        assertEquals("Nová píseň", values[TagField.TITLE])
        assertEquals("Line one\nLine two", values[TagField.LYRICS])
        assertContentEquals(jpeg, values.cover?.data)
        // The audio is untouched, right after the new tag.
        assertContentEquals(file.copyOfRange(tag.size, file.size), written.copyOfRange(parsed.length, written.size))
    }

    @Test
    fun id3CoverReplaceAndRemove() {
        val file = mp3(10, ByteArray(0))
        val png = intArrayOf(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13).map { it.toByte() }.toByteArray() +
            bytes("IHDR") + Bytes.be(300, 4) + Bytes.be(200, 4) + byteArrayOf(8, 6, 0, 0, 0)
        val art = CoverArt(png)
        assertEquals("image/png", art.mimeType)
        assertEquals(300 to 200, art.size)
        val withCover = AudioFileEditor.applyTags(TagChanges(cover = CoverChange.Set(art)), file, EditableFormat.MP3)
        assertContentEquals(png, AudioFileEditor.values(withCover, EditableFormat.MP3).cover?.data)
        assertEquals(4, ID3Tag.parse(withCover)?.tag?.version)
        val without = AudioFileEditor.applyTags(TagChanges(cover = CoverChange.Remove), withCover, EditableFormat.MP3)
        assertNull(AudioFileEditor.values(without, EditableFormat.MP3).cover)
    }

    @Test
    fun jpegSize() {
        assertEquals(64 to 32, CoverArt(jpeg).size)
    }

    @Test
    fun id3v1KeptInStep() {
        val v1 = bytes("TAG") + ByteArray(125)
        bytes("Old").copyInto(v1, 3)
        val file = mp3(10, ByteArray(0)) + v1
        assertEquals("Old", AudioFileEditor.values(file, EditableFormat.MP3)[TagField.TITLE])
        val written = AudioFileEditor.applyTags(TagChanges(mapOf(TagField.TITLE to "Newer")), file, EditableFormat.MP3)
        val start = ID3v1.start(written)
        assertTrue(start > 0)
        assertEquals("Newer", ID3v1.field(written.copyOfRange(start, written.size), 3, 30))
    }

    // ----------------------------------------------------------------- MP3 --

    @Test
    fun mp3CutKeepsWholeFramesAndFixesHeader() {
        val tag = id3v23(listOf(id3Frame("TIT2", byteArrayOf(0) + bytes("Song"))))
        val file = mp3(200, tag) + bytes("TAG") + ByteArray(125)
        assertEquals(200L * 1152 * 1000 / 44100, MP3Audio.durationMs(file))
        val cut = MP3Audio.cut(file, listOf(Span(0, 1_000), Span(2_000, 3_000)))
        val (start, end) = MP3Audio.audioBounds(cut)
        assertEquals(tag.size, start)
        assertEquals(128, cut.size - end)
        val frames = MP3Audio.frames(cut, start, end)
        assertEquals("Info", MP3Audio.headerKind(cut, frames[0]))
        val audioFrames = frames.size - 1
        // 26.12 ms frames: about 38 in each second.
        assertEquals(76, audioFrames)
        assertEquals(audioFrames.toLong(), Bytes.be(cut, frames[0].offset + 36 + 8, 4))
        assertEquals((end - start).toLong(), Bytes.be(cut, frames[0].offset + 36 + 12, 4))
        assertTrue(abs(MP3Audio.durationMs(cut) - 2_000) <= 30)
        // The first frame after the cut borrowed from a dropped frame: silenced. The one after it is intact.
        val afterCut = frames[1 + 38]
        assertEquals(0, MP3Audio.mainDataBegin(cut.copyOfRange(afterCut.offset, afterCut.offset + afterCut.length), afterCut))
        val next = frames[1 + 39]
        assertEquals(100, MP3Audio.mainDataBegin(cut.copyOfRange(next.offset, next.offset + next.length), next))
        // Frames before the cut are unchanged.
        val second = frames[2]
        assertContentEquals(mp3Frame(100, 2), cut.copyOfRange(second.offset, second.offset + 417))
    }

    @Test
    fun mp3CRC() {
        assertNotEquals(MP3Audio.crc16(byteArrayOf(1)), MP3Audio.crc16(byteArrayOf(2)))
        // CRC-16 with poly 0x8005 starting at 0xFFFF (CRC-16/CMS): "123456789" → 0xAEE7.
        assertEquals(0xAEE7, MP3Audio.crc16(utf8("123456789")))
    }

    // ---------------------------------------------------------------- FLAC --

    private fun flac(comments: List<String>, picture: Boolean): ByteArray {
        val streamInfo = ByteArray(34)
        // 44100 Hz, 2 channels, 16 bits, 441000 samples.
        val rate = 44100
        streamInfo[10] = ((rate shr 12) and 0xFF).toByte()
        streamInfo[11] = ((rate shr 4) and 0xFF).toByte()
        streamInfo[12] = (((rate and 0x0F) shl 4) or (1 shl 1)).toByte()
        streamInfo[13] = 0xF0.toByte()
        Bytes.be(441_000, 4).copyInto(streamInfo, 14)
        val blocks = mutableListOf(0 to streamInfo)
        blocks += 4 to FLACMetadata.renderComments(FLACMetadata.Comments(utf8("test"), comments.toMutableList()))
        if (picture) blocks += 6 to FLACMetadata.renderPicture(CoverArt(jpeg))
        blocks += 1 to ByteArray(10)
        val out = ByteSink().add("fLaC")
        blocks.forEachIndexed { index, (type, data) ->
            out.add((if (index == blocks.size - 1) 0x80 else 0) or type)
            out.add(Bytes.be(data.size, 3)).add(data)
        }
        return out.add(intArrayOf(0xFF, 0xF8, 0x69, 0x08, 1, 2, 3, 4, 5).map { it.toByte() }.toByteArray()).toByteArray()
    }

    @Test
    fun flacCommentsAndPictures() {
        val file = flac(listOf("TITLE=Old", "ARTIST=A", "ARTIST=B", "TRACKNUMBER=3", "TRACKTOTAL=12", "COMMENT=keep"), picture = true)
        val before = AudioFileEditor.values(file, EditableFormat.FLAC)
        assertEquals("A; B", before[TagField.ARTIST])
        assertEquals("3", before[TagField.TRACK])
        assertNotNull(before.cover)
        val after = before.with(TagField.TITLE, "New").with(TagField.ARTIST, "Solo").with(TagField.TRACK, "4").with(TagField.LYRICS, "la la").copy(cover = null)
        val written = AudioFileEditor.applyTags(TagChanges.between(before, after), file, EditableFormat.FLAC)
        val values = AudioFileEditor.values(written, EditableFormat.FLAC)
        assertEquals("New", values[TagField.TITLE])
        assertEquals("Solo", values[TagField.ARTIST])
        assertEquals("4", values[TagField.TRACK])
        assertEquals("la la", values[TagField.LYRICS])
        assertNull(values.cover)
        val meta = assertNotNull(FLACMetadata.parse(written))
        assertTrue("COMMENT=keep" in meta.comments.entries)
        assertTrue("TRACKTOTAL=12" in meta.comments.entries)
        assertContentEquals(intArrayOf(0xFF, 0xF8, 0x69, 0x08, 1, 2, 3, 4, 5).map { it.toByte() }.toByteArray(), written.copyOfRange(meta.audioOffset, written.size))
        assertEquals(10_000, AudioFileEditor.durationMs(written, EditableFormat.FLAC))
    }

    // ----------------------------------------------------------------- MP4 --

    private fun mp4(withTags: Boolean): Pair<ByteArray, List<ByteArray>> {
        val ftyp = MP4Tags.atom("ftyp", bytes("M4A ") + Bytes.be(0, 4) + bytes("M4A mp42isom"))
        val stsdEntry = MP4Tags.atom("mp4a", ByteArray(28))
        val stsd = MP4Tags.atom("stsd", Bytes.be(0, 4) + Bytes.be(1, 4) + stsdEntry)
        fun moov(offsets: List<Int>): ByteArray {
            val stco = MP4Tags.atom("stco", Bytes.be(0, 4) + Bytes.be(offsets.size, 4) + offsets.fold(ByteArray(0)) { a, o -> a + Bytes.be(o, 4) })
            val stbl = MP4Tags.atom("stbl", stsd + stco)
            val trak = MP4Tags.atom("trak", MP4Tags.atom("mdia", MP4Tags.atom("minf", stbl)))
            val mvhd = MP4Tags.atom("mvhd", ByteArray(100))
            var udta = ByteArray(0)
            if (withTags) {
                val ilst = MP4Tags.atom("ilst", MP4Tags.textItem("©nam", "Old") + MP4Tags.numberItem("trkn", 2, 9))
                val hdlr = MP4Tags.atom("hdlr", Bytes.be(0, 4) + Bytes.be(0, 4) + bytes("mdir") + bytes("appl") + ByteArray(9))
                udta = MP4Tags.atom("udta", MP4Tags.atom("meta", Bytes.be(0, 4) + hdlr + ilst))
            }
            return MP4Tags.atom("moov", mvhd + trak + udta)
        }
        val markers = listOf(bytes("CHUNKONE"), bytes("CHUNKTWO"))
        val mdatContent = markers[0] + ByteArray(20) { 9 } + markers[1]
        val draft = moov(listOf(0, 0))
        val mdatStart = ftyp.size + draft.size
        val offsets = listOf(mdatStart + 8, mdatStart + 8 + markers[0].size + 20)
        return (ftyp + moov(offsets) + MP4Tags.atom("mdat", mdatContent)) to markers
    }

    private fun chunkOffsets(b: ByteArray): List<Int> {
        val result = ArrayList<Int>()
        fun walk(start: Int, end: Int) {
            for (atom in MP4Tags.atoms(b, start, end)) {
                if (atom.type in setOf("moov", "trak", "mdia", "minf", "stbl")) {
                    walk(atom.contentStart, atom.end)
                } else if (atom.type == "stco") {
                    val count = Bytes.beInt(b, atom.contentStart + 4, 4)
                    for (k in 0 until count) result += Bytes.beInt(b, atom.contentStart + 8 + 4 * k, 4)
                }
            }
        }
        walk(0, b.size)
        return result
    }

    @Test
    fun mp4TagsMoveChunkOffsets() {
        val (file, markers) = mp4(withTags = false)
        assertEquals("mp4a", MP4Tags.codec(file))
        for ((offset, marker) in chunkOffsets(file).zip(markers)) assertContentEquals(marker, file.copyOfRange(offset, offset + marker.size))
        val changes = TagChanges(mapOf(TagField.TITLE to "Brand new title", TagField.TRACK to "7/10"), CoverChange.Set(CoverArt(jpeg)))
        val written = MP4Tags.apply(changes, file)
        assertTrue(written.size > file.size)
        for ((offset, marker) in chunkOffsets(written).zip(markers)) assertContentEquals(marker, written.copyOfRange(offset, offset + marker.size))
        val values = MP4Tags.values(written)
        assertEquals("Brand new title", values[TagField.TITLE])
        assertEquals("7", values[TagField.TRACK])
        assertContentEquals(jpeg, values.cover?.data)
    }

    @Test
    fun mp4KeepsTotalsAndShrinks() {
        val (file, markers) = mp4(withTags = true)
        assertEquals("Old", MP4Tags.values(file)[TagField.TITLE])
        val written = MP4Tags.apply(TagChanges(mapOf(TagField.TITLE to "", TagField.TRACK to "4")), file)
        assertNull(MP4Tags.values(written).fields[TagField.TITLE])
        val trkn = MP4Tags.items(written).firstOrNull { it.type == "trkn" }?.let { MP4Tags.data(it) }
        assertEquals(4, trkn?.let { Bytes.beInt(it.second, 2, 2) })
        assertEquals(9, trkn?.let { Bytes.beInt(it.second, 4, 2) })
        for ((offset, marker) in chunkOffsets(written).zip(markers)) assertContentEquals(marker, written.copyOfRange(offset, offset + marker.size))
        // Carrying the tags of one file over to another.
        val (plain, _) = mp4(withTags = false)
        val carried = MP4Tags.apply(TagChanges(), plain, itemsFrom = file)
        assertEquals("Old", MP4Tags.values(carried)[TagField.TITLE])
    }

    // ------------------------------------------------------------ WAV/AIFF --

    private fun wav(seconds: Int, rate: Int, info: Boolean): ByteArray {
        val frames = seconds * rate
        val samples = ByteSink(frames * 4)
        for (k in 0 until frames) samples.add(Bytes.le(k and 0xFFFF, 2)).add(Bytes.le(k and 0xFFFF, 2))
        val fmt = Bytes.le(1, 2) + Bytes.le(2, 2) + Bytes.le(rate, 4) + Bytes.le(rate * 4, 4) + Bytes.le(4, 2) + Bytes.le(16, 2)
        val chunks = ByteSink().add("fmt ").add(Bytes.le(fmt.size, 4)).add(fmt)
        chunks.add("data").add(Bytes.le(samples.size, 4)).add(samples.toByteArray())
        if (info) {
            val entry = bytes("INAM") + Bytes.le(4, 4) + bytes("Old") + byteArrayOf(0)
            val list = bytes("INFO") + entry
            chunks.add("LIST").add(Bytes.le(list.size, 4)).add(list)
        }
        return bytes("RIFF") + Bytes.le(chunks.size + 4, 4) + bytes("WAVE") + chunks.toByteArray()
    }

    @Test
    fun wavCutIsSampleExact() {
        val file = wav(2, 8_000, info = true)
        assertEquals(2_000, PCMAudio.durationMs(file))
        val cut = PCMAudio.cut(file, listOf(Span(0, 500), Span(1_000, 1_500)))
        val layout = assertNotNull(PCMAudio.layout(cut))
        val data = assertNotNull(layout.chunks.firstOrNull { it.id == "data" }).content
        assertEquals(8_000 * 4, data.size)
        // Frame 4000 of the result is frame 8000 of the original.
        assertEquals(8_000L, Bytes.le(data, 4_000 * 4, 2))
        assertEquals((cut.size - 8).toLong(), Bytes.le(cut, 4, 4))
        assertEquals("Old", AudioFileEditor.values(cut, EditableFormat.WAV)[TagField.TITLE])
        val tagged = AudioFileEditor.applyTags(TagChanges(mapOf(TagField.TITLE to "New", TagField.ARTIST to "Someone")), cut, EditableFormat.WAV)
        assertEquals("New", AudioFileEditor.values(tagged, EditableFormat.WAV)[TagField.TITLE])
        assertEquals("Someone", AudioFileEditor.values(tagged, EditableFormat.WAV)[TagField.ARTIST])
        assertEquals(1_000, AudioFileEditor.durationMs(tagged, EditableFormat.WAV))
        val entries = PCMAudio.info(PCMAudio.layout(tagged)!!.chunks.first { it.id == "LIST" }.content)
        assertEquals("New", entries.first { it.first == "INAM" }.second.let { String(it, 0, it.size - 1, Charsets.UTF_8) })
    }

    @Test
    fun aiffCutUpdatesFrameCount() {
        val rate = 8_000
        // 8000 Hz as an 80-bit float: exponent 16383 + 12, mantissa 8000 << 51.
        val exponent = 16383 + 12
        val mantissa = 8_000L shl 51
        val rateBytes = byteArrayOf((exponent shr 8).toByte(), (exponent and 0xFF).toByte()) + Bytes.be(mantissa, 8)
        val frames = 2 * rate
        val comm = Bytes.be(1, 2) + Bytes.be(frames, 4) + Bytes.be(16, 2) + rateBytes
        val samples = ByteSink()
        for (k in 0 until frames) samples.add(Bytes.be(k and 0xFFFF, 2))
        val ssnd = Bytes.be(0, 4) + Bytes.be(0, 4) + samples.toByteArray()
        val chunks = bytes("COMM") + Bytes.be(comm.size, 4) + comm + bytes("SSND") + Bytes.be(ssnd.size, 4) + ssnd
        val file = bytes("FORM") + Bytes.be(chunks.size + 4, 4) + bytes("AIFF") + chunks
        assertEquals(8_000.0, PCMAudio.layout(file)?.sampleRate)
        val cut = PCMAudio.cut(file, listOf(Span(250, 750)))
        val layout = assertNotNull(PCMAudio.layout(cut))
        val newComm = layout.chunks.first { it.id == "COMM" }.content
        val newSsnd = layout.chunks.first { it.id == "SSND" }.content
        assertEquals(4_000L, Bytes.be(newComm, 2, 4))
        assertEquals(8 + 4_000 * 2, newSsnd.size)
        assertEquals(2_000L, Bytes.be(newSsnd, 8, 2))
        val tagged = AudioFileEditor.applyTags(TagChanges(mapOf(TagField.TITLE to "Aiff title")), cut, EditableFormat.AIFF)
        assertEquals("Aiff title", AudioFileEditor.values(tagged, EditableFormat.AIFF)[TagField.TITLE])
        assertEquals(EditableFormat.AIFF, EditableFormat.detect(tagged, "aiff"))
    }

    @Test
    fun formatDetection() {
        assertEquals(EditableFormat.MP3, EditableFormat.detect(mp3(3, ByteArray(0)), "bin"))
        assertEquals(EditableFormat.FLAC, EditableFormat.detect(flac(emptyList(), false), "bin"))
        assertEquals(EditableFormat.MP4, EditableFormat.detect(mp4(false).first, "bin"))
        assertEquals(EditableFormat.WAV, EditableFormat.detect(wav(1, 8_000, false), "bin"))
        assertNull(EditableFormat.detect(utf8("OggS-not-supported"), "ogg"))
        // Some files have junk before the sound, but a server's "no" isn't a song, whatever its name.
        assertEquals(EditableFormat.MP3, EditableFormat.detect(ByteArray(300) + mp3(3, ByteArray(0)), "mp3"))
        assertNull(EditableFormat.detect(utf8("{\"subsonic-response\":{\"status\":\"failed\",\"error\":{\"code\":50}}}"), "mp3"))
        assertNull(EditableFormat.detect(utf8("<?xml version=\"1.0\"?><subsonic-response status=\"failed\"/>"), "mp3"))
    }

    @Test
    fun changesOnlyWhatDiffers() {
        val old = TagValues().with(TagField.TITLE, "Same").with(TagField.ARTIST, "Before")
        val new = old.with(TagField.ARTIST, "  After  ")
        val changes = TagChanges.between(old, new)
        assertEquals(mapOf(TagField.ARTIST to "After"), changes.fields)
        assertEquals(CoverChange.Keep, changes.cover)
        assertEquals("5/12", TagChanges.number("5", "3/12"))
        assertEquals("5/6", TagChanges.number("5/6", "3/12"))
        assertEquals("5", TagChanges.number("5", null))
        assertEquals("Rock", Genres.clean("(17)"))
        assertEquals("Rock", Genres.clean("17"))
        assertEquals("Trip Hop", Genres.clean("Trip Hop"))
    }
}
