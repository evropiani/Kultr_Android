package app.kultr.core.edit

import kotlin.math.ceil

/**
 * MP3s cut without re-encoding: whole frames (about 26 ms each) are kept or
 * dropped. A frame right after a cut that borrows bits from a dropped frame
 * (MP3's bit reservoir) is made silent rather than left to crackle, and the
 * Xing/Info header is rewritten so players get the new length right.
 */
object MP3Audio {
    data class Frame(
        val offset: Int,
        val length: Int,
        val mpeg1: Boolean,
        val layer: Int,
        val protected: Boolean,
        val mono: Boolean,
        val sampleRate: Int,
        val samples: Int,
    ) {
        val sideInfoLength: Int get() = if (layer == 3) (if (mpeg1) (if (mono) 17 else 32) else (if (mono) 9 else 17)) else 0
        val sideInfoOffset: Int get() = 4 + if (protected) 2 else 0
        val mainDataLength: Int get() = maxOf(0, length - sideInfoOffset - sideInfoLength)
    }

    private val bitrates = arrayOf(
        intArrayOf(0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448),
        intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384),
        intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320),
        intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256),
        intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160),
    )
    private val rates = arrayOf(intArrayOf(44100, 48000, 32000), intArrayOf(22050, 24000, 16000), intArrayOf(11025, 12000, 8000))

    fun frame(b: ByteArray, i: Int): Frame? {
        if (i < 0 || i + 4 > b.size || Bytes.u8(b, i) != 0xFF || Bytes.u8(b, i + 1) and 0xE0 != 0xE0) return null
        val b1 = Bytes.u8(b, i + 1)
        val b2 = Bytes.u8(b, i + 2)
        val b3 = Bytes.u8(b, i + 3)
        val version = (b1 shr 3) and 3
        val layerBits = (b1 shr 1) and 3
        if (version == 1 || layerBits == 0) return null
        val bitrateIndex = b2 shr 4
        val rateIndex = (b2 shr 2) and 3
        if (bitrateIndex == 0 || bitrateIndex == 15 || rateIndex == 3) return null
        val mpeg1 = version == 3
        val layer = 4 - layerBits
        val sampleRate = rates[if (mpeg1) 0 else if (version == 2) 1 else 2][rateIndex]
        val table = if (mpeg1) layer - 1 else if (layer == 1) 3 else 4
        val bitrate = bitrates[table][bitrateIndex] * 1000
        val padding = (b2 shr 1) and 1
        val length = when (layer) {
            1 -> (12 * bitrate / sampleRate + padding) * 4
            2 -> 144 * bitrate / sampleRate + padding
            else -> (if (mpeg1) 144 else 72) * bitrate / sampleRate + padding
        }
        if (length <= 4) return null
        val samples = if (layer == 1) 384 else if (layer == 2 || mpeg1) 1152 else 576
        return Frame(i, length, mpeg1, layer, b1 and 1 == 0, (b3 shr 6) == 3, sampleRate, samples)
    }

    /** Whether MP3 sound begins a little after [offset]: some files have padding or junk before their first frame. */
    fun startsSoon(b: ByteArray, offset: Int): Boolean =
        (offset until minOf(b.size, offset + 128 * 1024)).any { i ->
            val first = frame(b, i) ?: return@any false
            first.offset + first.length < b.size && frame(b, first.offset + first.length) != null
        }

    /** Where the audio starts (after ID3v2) and ends (before APE, Lyrics3 and ID3v1 at the end). */
    fun audioBounds(b: ByteArray): Pair<Int, Int> {
        var start = 0
        while (true) start += ID3Tag.parse(b, start)?.length ?: break
        var end = b.size
        if (ID3v1.start(b) >= 0) end -= 128
        if (end - 32 >= start && Bytes.matches(b, end - 32, "APETAGEX")) {
            val size = Bytes.leInt(b, end - 32 + 12, 4)
            val flags = Bytes.le(b, end - 32 + 20, 4)
            end -= size + if (flags and (1L shl 31) != 0L) 32 else 0
        }
        if (end - 15 >= start && Bytes.matches(b, end - 9, "LYRICS200")) {
            String(b, end - 15, 6, Charsets.ISO_8859_1).toIntOrNull()?.let { end -= it + 15 }
        }
        return start to maxOf(start, minOf(end, b.size))
    }

    /** Every frame between [start] and [end], skipping junk between them. */
    fun frames(b: ByteArray, start: Int, end: Int): List<Frame> {
        val result = ArrayList<Frame>()
        var i = start
        var stream: Triple<Boolean, Int, Int>? = null
        while (i + 4 <= end) {
            val f = frame(b, i)
            if (f != null && i + f.length <= end) {
                val current = stream
                if (current != null) {
                    if (current.first == f.mpeg1 && current.second == f.layer && current.third == f.sampleRate) {
                        result += f
                        i += f.length
                        continue
                    }
                } else {
                    // The first frame counts only if another one follows it.
                    val next = i + f.length
                    val following = frame(b, next)
                    if (next + 4 > end || (following != null && following.mpeg1 == f.mpeg1 && following.layer == f.layer && following.sampleRate == f.sampleRate)) {
                        stream = Triple(f.mpeg1, f.layer, f.sampleRate)
                        result += f
                        i += f.length
                        continue
                    }
                }
            }
            i += 1
        }
        return result
    }

    /** "Xing", "Info" or "VBRI" when [f] is a header frame rather than sound. */
    fun headerKind(b: ByteArray, f: Frame): String? {
        val at = f.offset + f.sideInfoOffset + f.sideInfoLength
        return when {
            Bytes.matches(b, at, "Xing") -> "Xing"
            Bytes.matches(b, at, "Info") -> "Info"
            Bytes.matches(b, f.offset + 36, "VBRI") -> "VBRI"
            else -> null
        }
    }

    fun mainDataBegin(bytes: ByteArray, f: Frame): Int {
        val s = f.sideInfoOffset
        if (s + 1 >= bytes.size) return 0
        return if (f.mpeg1) (Bytes.u8(bytes, s) shl 1) or (Bytes.u8(bytes, s + 1) shr 7) else Bytes.u8(bytes, s)
    }

    /** Clears a frame's side info, which makes it decode as silence, and fixes its checksum. */
    fun silence(bytes: ByteArray, f: Frame) {
        val s = f.sideInfoOffset
        for (k in s until minOf(bytes.size, s + f.sideInfoLength)) bytes[k] = 0
        if (f.protected && bytes.size >= s + f.sideInfoLength) {
            val crc = crc16(bytes.copyOfRange(2, 4) + bytes.copyOfRange(s, s + f.sideInfoLength))
            bytes[4] = (crc shr 8).toByte()
            bytes[5] = (crc and 0xFF).toByte()
        }
    }

    fun crc16(data: ByteArray): Int {
        var crc = 0xFFFF
        for (byte in data) {
            crc = crc xor ((byte.toInt() and 0xFF) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x8005) and 0xFFFF else (crc shl 1) and 0xFFFF }
        }
        return crc
    }

    /** The length in milliseconds, counted from the frames. */
    fun durationMs(b: ByteArray): Long {
        val (start, end) = audioBounds(b)
        val all = frames(b, start, end).toMutableList()
        if (all.isNotEmpty() && headerKind(b, all[0]) != null) all.removeAt(0)
        val first = all.firstOrNull() ?: return 0
        return all.size.toLong() * first.samples * 1000 / first.sampleRate
    }

    fun cut(b: ByteArray, kept: List<Span>): ByteArray {
        val (start, end) = audioBounds(b)
        val all = frames(b, start, end).toMutableList()
        if (all.isEmpty()) throw EditError.damaged
        var header: Frame? = null
        var headerType: String? = null
        headerKind(b, all[0])?.let { kind ->
            header = all[0]
            headerType = kind
            all.removeAt(0)
        }
        val firstAudio = all.firstOrNull() ?: throw EditError.damaged
        val msPerFrame = firstAudio.samples.toDouble() * 1000 / firstAudio.sampleRate

        // A frame stays when its middle falls inside a kept piece.
        val chosen = ArrayList<Int>()
        for (piece in kept) {
            val from = maxOf(0, ceil(piece.first / msPerFrame - 0.5).toInt())
            val to = minOf(all.size, ceil(piece.last / msPerFrame - 0.5).toInt())
            for (k in from until to) chosen += k
        }
        if (chosen.isEmpty()) throw EditError.nothingLeft

        val audio = ByteSink(chosen.size * firstAudio.length + 4096)
        val offsets = IntArray(chosen.size)
        var reservoir = 0
        var previous: Int? = null
        chosen.forEachIndexed { n, index ->
            val f = all[index]
            val joined = previous?.let { index == it + 1 } ?: (index == 0)
            if (!joined) reservoir = 0
            val bytes = b.copyOfRange(f.offset, f.offset + f.length)
            if (f.layer == 3) {
                if (mainDataBegin(bytes, f.copy(offset = 0)) > reservoir) silence(bytes, f.copy(offset = 0))
                reservoir += f.mainDataLength
            }
            offsets[n] = audio.size
            audio.add(bytes)
            previous = index
        }

        var head = ByteArray(0)
        val h = header
        val kind = headerType
        if (h != null && kind != null) {
            head = b.copyOfRange(h.offset, h.offset + h.length)
            for (k in 4 until head.size) head[k] = 0
            head[1] = (head[1].toInt() or 0x01).toByte() // no checksum on the header frame
            val plain = h.copy(protected = false)
            val at = plain.sideInfoOffset + plain.sideInfoLength
            val tag = if (kind == "Info") "Info" else "Xing"
            val total = head.size + audio.size
            if (head.size >= at + 16) {
                val withTOC = head.size >= at + 116
                val fields = ByteSink(120).add(tag).add(Bytes.be(if (withTOC) 7 else 3, 4)).add(Bytes.be(chosen.size, 4)).add(Bytes.be(total, 4))
                if (withTOC) {
                    for (k in 0 until 100) {
                        val frameIndex = minOf(offsets.size - 1, (k.toDouble() / 100 * offsets.size).toInt())
                        val position = head.size.toLong() + offsets[frameIndex]
                        fields.add(minOf(255L, position * 256 / maxOf(1, total)).toInt())
                    }
                }
                fields.toByteArray().forEachIndexed { k, byte -> head[at + k] = byte }
            } else {
                head = ByteArray(0)
            }
        }
        return ByteSink(start + head.size + audio.size + (b.size - end))
            .add(b, 0, start).add(head).add(audio.toByteArray()).add(b, end, b.size)
            .toByteArray()
    }
}
