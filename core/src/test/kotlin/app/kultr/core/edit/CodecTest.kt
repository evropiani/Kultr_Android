package app.kultr.core.edit

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * FLAC decoding and encoding, and cutting real files written by another
 * encoder (test resources: three-second tones whose pitch changes every
 * second, made with FFmpeg).
 */
class CodecTest {
    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/edit/$name")) { "missing $name" }.use { it.readBytes() }

    /** Every sample of a FLAC file, per channel. */
    private fun decodeAll(b: ByteArray): Pair<FlacCodec.StreamInfo, Array<IntArray>> {
        val chunks = ArrayList<Array<IntArray>>()
        val info = FlacCodec.decode(b) { samples, count -> chunks += Array(samples.size) { samples[it].copyOf(count) } }
        val total = chunks.sumOf { it[0].size }
        val out = Array(info.channels) { IntArray(total) }
        var at = 0
        for (chunk in chunks) {
            for (c in chunk.indices) chunk[c].copyInto(out[c], at)
            at += chunk[0].size
        }
        return info to out
    }

    @Test
    fun checksums() {
        val check = "123456789".toByteArray()
        assertEquals(0xF4, FlacCodec.crc8(check, 0, check.size))
        assertEquals(0xFEE8, FlacCodec.crc16(check, 0, check.size))
    }

    @Test
    fun decodesAnotherEncodersFLAC() {
        for (name in listOf("tone16.flac", "tone24.flac")) {
            val file = resource(name)
            // Its own MD5 says every sample came out right.
            assertTrue(FlacCodec.verify(file), name)
        }
        val (info, samples) = decodeAll(resource("tone16.flac"))
        assertEquals(22_050, info.sampleRate)
        assertEquals(2, info.channels)
        assertEquals(66_150, samples[0].size)
    }

    @Test
    fun encoderRoundTripIsLossless() {
        for (bits in listOf(8, 16, 20, 24)) {
            val rate = 44_100
            val n = rate * 2 + 1234
            val left = IntArray(n)
            val right = IntArray(n)
            val peak = (1 shl (bits - 1)) - 1
            var noise = 12345
            for (k in 0 until n) {
                noise = noise * 1103515245 + 12345
                val hiss = ((noise ushr 16) and 0xFF) - 128
                left[k] = (peak * 0.6 * sin(2 * PI * 440 * k / rate) + hiss * peak / 40_000.0).roundToInt().coerceIn(-peak - 1, peak)
                right[k] = if (k in 30_000..40_000) left[k] else (peak * 0.4 * sin(2 * PI * 660 * k / rate)).roundToInt()
            }
            // Silence and a constant stretch, too.
            for (k in 50_000 until 60_000) {
                left[k] = 0
                right[k] = 7
            }
            val encoder = FlacEncoder(rate, 2, bits)
            encoder.write(arrayOf(left, right), 0, 1000)
            encoder.write(arrayOf(left, right), 1000, n - 1000)
            val file = encoder.finish()
            assertTrue(FlacCodec.verify(file), "$bits bits")
            val (info, out) = decodeAll(file)
            assertEquals(bits, info.bitsPerSample)
            assertEquals(n.toLong(), info.totalSamples)
            assertContentEquals(left, out[0])
            assertContentEquals(right, out[1])
            // Compressed, not just stored.
            assertTrue(file.size < n * 2 * bits / 8, "$bits bits: ${file.size} bytes")
        }
    }

    @Test
    fun monoAndOddRates() {
        val rate = 37_800
        val n = 10_000
        val mono = IntArray(n) { (8000 * sin(2 * PI * 300 * it / rate)).roundToInt() }
        val encoder = FlacEncoder(rate, 1, 16)
        encoder.write(arrayOf(mono), 0, n)
        val file = encoder.finish()
        val (info, out) = decodeAll(file)
        assertEquals(rate, info.sampleRate)
        assertContentEquals(mono, out[0])
    }

    @Test
    fun flacCutIsSampleExact() {
        val original = resource("tone16.flac")
        val titled = AudioFileEditor.applyTags(TagChanges(mapOf(TagField.TITLE to "Before")), original, EditableFormat.FLAC)
        val result = AudioFileEditor.render(titled, "flac", listOf(Span(0, 1_000), Span(2_000, 3_000)), TagChanges(mapOf(TagField.ARTIST to "After")))
        val opened = AudioFileEditor.open(result, "flac")
        assertEquals(EditableFormat.FLAC, opened.format)
        assertEquals("Before", opened.values[TagField.TITLE])
        assertEquals("After", opened.values[TagField.ARTIST])
        assertEquals(2_000, opened.durationMs)
        assertTrue(FlacCodec.verify(result))
        val (_, source) = decodeAll(original)
        val (info, cut) = decodeAll(result)
        assertEquals(16, info.bitsPerSample)
        assertEquals(44_100, cut[0].size)
        // The first second as it was; the second kept second starts at 2 s of the source.
        assertContentEquals(source[1].copyOfRange(0, 22_050), cut[1].copyOfRange(0, 22_050))
        assertContentEquals(source[0].copyOfRange(44_100, 66_150), cut[0].copyOfRange(22_050, 44_100))
    }

    @Test
    fun flac24CutKeepsTheDepth() {
        val original = resource("tone24.flac")
        val result = AudioFileEditor.render(original, "flac", listOf(Span(250, 750)), TagChanges())
        val (_, source) = decodeAll(original)
        val (info, cut) = decodeAll(result)
        assertEquals(24, info.bitsPerSample)
        assertContentEquals(source[0].copyOfRange(12_000, 36_000), cut[0])
    }

    @Test
    fun aacCutCopiesPackets() {
        val original = MP4Tags.apply(TagChanges(mapOf(TagField.ALBUM to "Kept album")), resource("tone-aac.m4a"))
        assertEquals("mp4a", MP4Tags.codec(original))
        assertTrue(abs(MP4Audio.durationMs(original) - 3_000) < 30)
        val result = AudioFileEditor.render(original, "m4a", listOf(Span(0, 1_000), Span(2_000, 3_000)), TagChanges())
        assertTrue(abs(MP4Audio.durationMs(result) - 2_000) < 60, "${MP4Audio.durationMs(result)} ms")
        assertEquals("Kept album", AudioFileEditor.values(result, EditableFormat.MP4)[TagField.ALBUM])
        // Every packet kept is a packet of the original, byte for byte.
        val (_, before) = MP4Audio.soundTrack(original)
        val (_, after) = MP4Audio.soundTrack(result)
        val packets = before.samples.map { original.copyOfRange(it.offset.toInt(), it.offset.toInt() + it.size).toList() }.toSet()
        assertTrue(after.samples.all { result.copyOfRange(it.offset.toInt(), it.offset.toInt() + it.size).toList() in packets })
    }

    @Test
    fun appleLosslessCutCopiesPackets() {
        val original = resource("tone-alac.m4a")
        assertEquals("alac", MP4Tags.codec(original))
        val result = AudioFileEditor.render(original, "m4a", listOf(Span(500, 1_500)), TagChanges(mapOf(TagField.TITLE to "Lossless")))
        assertEquals("Lossless", AudioFileEditor.values(result, EditableFormat.MP4)[TagField.TITLE])
        assertTrue(abs(MP4Audio.durationMs(result) - 1_000) < 100, "${MP4Audio.durationMs(result)} ms")
    }

    @Test
    fun nothingLeftIsRefused() {
        assertFailsWith<EditError> { AudioFileEditor.render(resource("tone16.flac"), "flac", listOf(Span(5_000, 6_000)), TagChanges()) }
    }

    @Test
    fun peaksFollowTheSound() {
        val flac = Peaks.of(resource("tone16.flac"), EditableFormat.FLAC, 60)!!
        assertEquals(60, flac.size)
        assertEquals(1f, flac.max())
        assertTrue(flac.all { it > 0.3f })
        // A WAV that is silent for its first half and loud for its second.
        val rate = 8_000
        val samples = ByteSink()
        for (k in 0 until rate * 2) samples.add(Bytes.le(if (k < rate) 0 else if (k % 2 == 0) 20_000 else -20_000, 2))
        val fmt = Bytes.le(1, 2) + Bytes.le(1, 2) + Bytes.le(rate, 4) + Bytes.le(rate * 2, 4) + Bytes.le(2, 2) + Bytes.le(16, 2)
        val chunks = ByteSink().add("fmt ").add(Bytes.le(fmt.size, 4)).add(fmt).add("data").add(Bytes.le(samples.size, 4)).add(samples.toByteArray())
        val wav = "RIFF".toByteArray() + Bytes.le(chunks.size + 4, 4) + "WAVE".toByteArray() + chunks.toByteArray()
        val peaks = Peaks.of(wav, EditableFormat.WAV, 10)!!
        assertTrue(peaks.take(5).all { it == 0f })
        assertTrue(peaks.drop(5).all { it == 1f })
    }
}
