package app.kultr.core.edit

import app.kultr.core.util.t
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.roundToLong

/**
 * FLAC decoding and encoding, all in Kotlin, for cutting FLAC files at full
 * quality: the kept samples are decoded and encoded again, losslessly, with
 * the same rate, channels and bit depth. The encoder writes a standard
 * fixed-block stream (4096-sample frames, fixed and LPC predictors, stereo
 * decorrelation) and the MD5 of the audio, so the copy can be checked
 * against what went in.
 */
object FlacCodec {
    // ------------------------------------------------------------- stream info --

    class StreamInfo(
        val minBlock: Int,
        val maxBlock: Int,
        val minFrame: Int,
        val maxFrame: Int,
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int,
        val totalSamples: Long,
        val md5: ByteArray,
    ) {
        fun render(): ByteArray {
            val w = BitWriter(34)
            w.write(minBlock.toLong(), 16)
            w.write(maxBlock.toLong(), 16)
            w.write(minFrame.toLong(), 24)
            w.write(maxFrame.toLong(), 24)
            w.write(sampleRate.toLong(), 20)
            w.write((channels - 1).toLong(), 3)
            w.write((bitsPerSample - 1).toLong(), 5)
            w.write(totalSamples, 36)
            for (byte in md5) w.write((byte.toInt() and 0xFF).toLong(), 8)
            return w.toByteArray()
        }

        companion object {
            fun parse(data: ByteArray?): StreamInfo {
                if (data == null || data.size < 34) throw EditError.damaged
                val r = BitReader(data, 0, data.size)
                val info = StreamInfo(
                    minBlock = r.read(16).toInt(),
                    maxBlock = r.read(16).toInt(),
                    minFrame = r.read(24).toInt(),
                    maxFrame = r.read(24).toInt(),
                    sampleRate = r.read(20).toInt(),
                    channels = r.read(3).toInt() + 1,
                    bitsPerSample = r.read(5).toInt() + 1,
                    totalSamples = r.read(36),
                    md5 = data.copyOfRange(18, 34),
                )
                if (info.sampleRate <= 0 || info.bitsPerSample < 4) throw EditError.damaged
                return info
            }
        }
    }

    // ---------------------------------------------------------------- decoding --

    private class Header(
        val blockSize: Int,
        val sampleRate: Int,
        val assignment: Int,
        val bitsPerSample: Int,
        val end: Int,
    )

    private val blockSizes = intArrayOf(0, 192, 576, 1152, 2304, 4608, 0, 0, 256, 512, 1024, 2048, 4096, 8192, 16384, 32768)
    private val sampleRates = intArrayOf(0, 88200, 176400, 192000, 8000, 16000, 22050, 24000, 32000, 44100, 48000, 96000)
    private val sampleSizes = intArrayOf(0, 8, 12, 0, 16, 20, 24, 32)

    /** The frame header at [at], or null when there is none (or its checksum is wrong). */
    private fun header(b: ByteArray, at: Int, end: Int, info: StreamInfo): Header? {
        if (at + 6 > end || Bytes.u8(b, at) != 0xFF || Bytes.u8(b, at + 1) and 0xFE != 0xF8) return null
        val b2 = Bytes.u8(b, at + 2)
        val b3 = Bytes.u8(b, at + 3)
        val blockCode = b2 shr 4
        val rateCode = b2 and 0x0F
        val assignment = b3 shr 4
        val sizeCode = (b3 shr 1) and 7
        if (blockCode == 0 || rateCode == 15 || assignment > 10 || sizeCode == 3 || b3 and 1 != 0) return null
        var i = at + 4
        // The frame or sample number, coded like UTF-8.
        val lead = Bytes.u8(b, i++)
        val extra = when {
            lead < 0x80 -> 0
            lead and 0xE0 == 0xC0 -> 1
            lead and 0xF0 == 0xE0 -> 2
            lead and 0xF8 == 0xF0 -> 3
            lead and 0xFC == 0xF8 -> 4
            lead and 0xFE == 0xFC -> 5
            lead == 0xFE -> 6
            else -> return null
        }
        repeat(extra) {
            if (i >= end || Bytes.u8(b, i) and 0xC0 != 0x80) return null
            i++
        }
        val blockSize = when (blockCode) {
            6 -> Bytes.u8(b, i++) + 1
            7 -> Bytes.beInt(b, i, 2).also { i += 2 } + 1
            else -> blockSizes[blockCode]
        }
        val sampleRate = when (rateCode) {
            0 -> info.sampleRate
            12 -> Bytes.u8(b, i++) * 1000
            13 -> Bytes.beInt(b, i, 2).also { i += 2 }
            14 -> Bytes.beInt(b, i, 2).also { i += 2 } * 10
            else -> sampleRates[rateCode]
        }
        val bits = if (sizeCode == 0) info.bitsPerSample else sampleSizes[sizeCode]
        if (i >= end || crc8(b, at, i) != Bytes.u8(b, i)) return null
        return Header(blockSize, sampleRate, assignment, bits, i + 1)
    }

    /**
     * Decodes every frame of a FLAC file, handing each block of samples
     * (one array per channel, [count] long) to [onBlock].
     */
    fun decode(b: ByteArray, onBlock: (samples: Array<IntArray>, count: Int) -> Unit): StreamInfo {
        val meta = FLACMetadata.parse(b) ?: throw EditError.damaged
        val info = StreamInfo.parse(meta.streamInfo)
        val channels = info.channels
        val capacity = maxOf(info.maxBlock, 16)
        var output = Array(channels) { IntArray(capacity) }
        var scratch = Array(2) { LongArray(capacity) }
        var at = meta.audioOffset
        val end = b.size
        while (at + 6 <= end) {
            var head = header(b, at, end, info)
            if (head == null) {
                // Junk (or a tag at the end): look for the next frame, or stop.
                var next = at + 1
                while (next + 6 <= end && header(b, next, end, info) == null) next++
                if (next + 6 > end) break
                at = next
                head = header(b, at, end, info) ?: break
            }
            val n = head.blockSize
            if (n > output[0].size) {
                output = Array(channels) { IntArray(n) }
                scratch = Array(2) { LongArray(n) }
            }
            val frameChannels = if (head.assignment <= 7) head.assignment + 1 else 2
            if (frameChannels != channels) throw EditError.damaged
            val r = BitReader(b, head.end, end)
            if (head.assignment <= 7) {
                for (c in 0 until channels) {
                    subframe(r, head.bitsPerSample, n, scratch[0])
                    for (k in 0 until n) output[c][k] = scratch[0][k].toInt()
                }
            } else {
                val bps = head.bitsPerSample
                val first = scratch[0]
                val second = scratch[1]
                subframe(r, if (head.assignment == 9) bps + 1 else bps, n, first)
                subframe(r, if (head.assignment == 9) bps else bps + 1, n, second)
                val left = output[0]
                val right = output[1]
                when (head.assignment) {
                    8 -> for (k in 0 until n) {
                        left[k] = first[k].toInt()
                        right[k] = (first[k] - second[k]).toInt()
                    }
                    9 -> for (k in 0 until n) {
                        left[k] = (first[k] + second[k]).toInt()
                        right[k] = second[k].toInt()
                    }
                    else -> for (k in 0 until n) {
                        val side = second[k]
                        val mid = (first[k] shl 1) or (side and 1)
                        left[k] = ((mid + side) shr 1).toInt()
                        right[k] = ((mid - side) shr 1).toInt()
                    }
                }
            }
            r.alignToByte()
            val crcAt = r.bytePosition
            if (crcAt + 2 > end || crc16(b, at, crcAt) != Bytes.beInt(b, crcAt, 2)) throw EditError(t("The FLAC file is damaged (a frame's checksum is wrong)."))
            onBlock(output, n)
            at = crcAt + 2
        }
        return info
    }

    private fun subframe(r: BitReader, bps: Int, n: Int, out: LongArray) {
        if (r.read(1) != 0L) throw EditError.damaged
        val type = r.read(6).toInt()
        var wasted = 0
        if (r.read(1) == 1L) wasted = r.readUnary() + 1
        val bits = bps - wasted
        if (bits <= 0) throw EditError.damaged
        when {
            type == 0 -> {
                val value = r.readSigned(bits)
                for (k in 0 until n) out[k] = value
            }
            type == 1 -> for (k in 0 until n) out[k] = r.readSigned(bits)
            type in 8..12 -> {
                val order = type - 8
                if (order > n) throw EditError.damaged
                for (k in 0 until order) out[k] = r.readSigned(bits)
                residual(r, n, order, out)
                when (order) {
                    1 -> for (k in 1 until n) out[k] += out[k - 1]
                    2 -> for (k in 2 until n) out[k] += 2 * out[k - 1] - out[k - 2]
                    3 -> for (k in 3 until n) out[k] += 3 * out[k - 1] - 3 * out[k - 2] + out[k - 3]
                    4 -> for (k in 4 until n) out[k] += 4 * out[k - 1] - 6 * out[k - 2] + 4 * out[k - 3] - out[k - 4]
                }
            }
            type >= 32 -> {
                val order = type - 31
                if (order > n) throw EditError.damaged
                for (k in 0 until order) out[k] = r.readSigned(bits)
                val precision = r.read(4).toInt() + 1
                if (precision == 16) throw EditError.damaged
                val shift = r.readSigned(5).toInt()
                if (shift < 0) throw EditError.damaged
                val coefficients = LongArray(order) { r.readSigned(precision) }
                residual(r, n, order, out)
                for (k in order until n) {
                    var sum = 0L
                    for (j in 0 until order) sum += coefficients[j] * out[k - 1 - j]
                    out[k] += sum shr shift
                }
            }
            else -> throw EditError.damaged
        }
        if (wasted > 0) for (k in 0 until n) out[k] = out[k] shl wasted
    }

    /** Reads the coded residual into [out] from [order] on (the residual is added to the prediction later). */
    private fun residual(r: BitReader, n: Int, order: Int, out: LongArray) {
        val method = r.read(2).toInt()
        if (method > 1) throw EditError.damaged
        val paramBits = if (method == 0) 4 else 5
        val escape = if (method == 0) 15 else 31
        val partitionOrder = r.read(4).toInt()
        val partitions = 1 shl partitionOrder
        val perPartition = n shr partitionOrder
        var i = order
        for (p in 0 until partitions) {
            val count = if (p == 0) perPartition - order else perPartition
            if (count < 0 || i + count > n) throw EditError.damaged
            val param = r.read(paramBits).toInt()
            if (param == escape) {
                val bits = r.read(5).toInt()
                for (k in 0 until count) out[i++] = r.readSigned(bits)
            } else {
                for (k in 0 until count) {
                    val q = r.readUnary().toLong()
                    val u = if (param > 0) (q shl param) or r.read(param) else q
                    out[i++] = (u ushr 1) xor -(u and 1)
                }
            }
        }
    }

    /** Decodes [b] and checks the audio against the MD5 in its stream info. */
    fun verify(b: ByteArray): Boolean {
        val meta = FLACMetadata.parse(b) ?: return false
        val expected = StreamInfo.parse(meta.streamInfo)
        if (expected.md5.all { it == 0.toByte() }) return false
        val md5 = AudioMD5(expected.channels, expected.bitsPerSample)
        var total = 0L
        decode(b) { samples, count ->
            md5.add(samples, 0, count)
            total += count
        }
        return md5.digest().contentEquals(expected.md5) && (expected.totalSamples == 0L || expected.totalSamples == total)
    }

    // ---------------------------------------------------------------- cutting --

    /**
     * The kept parts of a FLAC file as a new FLAC stream ("fLaC", stream info,
     * seek table, frames), sample-exact and lossless.
     */
    fun cut(b: ByteArray, kept: List<Span>): ByteArray {
        val meta = FLACMetadata.parse(b) ?: throw EditError.damaged
        val info = StreamInfo.parse(meta.streamInfo)
        if (info.channels > 8 || info.bitsPerSample > 32) throw EditError.unsupported
        val rate = info.sampleRate.toDouble()
        val ranges = kept.map { LongRange((it.first * rate / 1000).roundToLong(), (it.last * rate / 1000).roundToLong() - 1) }
        val encoder = FlacEncoder(info.sampleRate, info.channels, info.bitsPerSample)
        var position = 0L
        decode(b) { samples, count ->
            val blockStart = position
            val blockEnd = position + count
            for (range in ranges) {
                val from = maxOf(blockStart, range.first)
                val to = minOf(blockEnd, range.last + 1)
                if (to > from) encoder.write(samples, (from - blockStart).toInt(), (to - from).toInt())
            }
            position = blockEnd
        }
        if (encoder.totalSamples == 0L) throw EditError.nothingLeft
        return encoder.finish()
    }

    // --------------------------------------------------------------- checksums --

    private val crc8Table = IntArray(256) { n ->
        var crc = n
        repeat(8) { crc = if (crc and 0x80 != 0) ((crc shl 1) xor 0x07) and 0xFF else (crc shl 1) and 0xFF }
        crc
    }

    private val crc16Table = IntArray(256) { n ->
        var crc = n shl 8
        repeat(8) { crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x8005) and 0xFFFF else (crc shl 1) and 0xFFFF }
        crc
    }

    fun crc8(b: ByteArray, from: Int, to: Int): Int {
        var crc = 0
        for (k in from until to) crc = crc8Table[crc xor (b[k].toInt() and 0xFF)]
        return crc
    }

    fun crc16(b: ByteArray, from: Int, to: Int): Int {
        var crc = 0
        for (k in from until to) crc = ((crc shl 8) and 0xFFFF) xor crc16Table[(crc shr 8) xor (b[k].toInt() and 0xFF)]
        return crc
    }
}

/** The MD5 FLAC keeps of its audio: every sample, interleaved, little-endian, in whole bytes. */
class AudioMD5(private val channels: Int, bitsPerSample: Int) {
    private val bytes = (bitsPerSample + 7) / 8
    private val digest = MessageDigest.getInstance("MD5")
    private var buffer = ByteArray(0)

    fun add(samples: Array<IntArray>, from: Int, count: Int) {
        val size = count * channels * bytes
        if (buffer.size < size) buffer = ByteArray(size)
        var i = 0
        for (k in from until from + count) {
            for (c in 0 until channels) {
                var value = samples[c][k]
                for (n in 0 until bytes) {
                    buffer[i++] = value.toByte()
                    value = value shr 8
                }
            }
        }
        digest.update(buffer, 0, size)
    }

    fun digest(): ByteArray = digest.digest()
}

/** Reads bits from a byte array, most significant first. */
class BitReader(private val b: ByteArray, start: Int, private val end: Int) {
    private var position: Long = start.toLong() * 8

    val bytePosition: Int get() = (position ushr 3).toInt()

    /** [count] bits (up to 64) as an unsigned number. */
    fun read(count: Int): Long {
        var value = 0L
        var need = count
        while (need > 0) {
            val index = (position ushr 3).toInt()
            if (index >= end) throw EditError.damaged
            val offset = (position and 7).toInt()
            val available = 8 - offset
            val take = if (need < available) need else available
            val bits = ((b[index].toInt() and 0xFF) ushr (available - take)) and ((1 shl take) - 1)
            value = (value shl take) or bits.toLong()
            need -= take
            position += take
        }
        return value
    }

    fun readSigned(count: Int): Long {
        if (count == 0) return 0
        val value = read(count)
        return (value shl (64 - count)) shr (64 - count)
    }

    /** The number of zero bits before the next one bit (which is read too). */
    fun readUnary(): Int {
        var count = 0
        while (true) {
            val index = (position ushr 3).toInt()
            if (index >= end) throw EditError.damaged
            val offset = (position and 7).toInt()
            val rest = ((b[index].toInt() and 0xFF) shl offset) and 0xFF
            if (rest == 0) {
                count += 8 - offset
                position += 8 - offset
                continue
            }
            val zeros = Integer.numberOfLeadingZeros(rest) - 24
            count += zeros
            position += zeros + 1
            return count
        }
    }

    fun alignToByte() {
        position = (position + 7) and 7L.inv()
    }
}

/** Writes bits into a growing byte array, most significant first. */
class BitWriter(capacity: Int = 1 shl 16) {
    private var buffer = ByteArray(maxOf(16, capacity))
    private var size = 0
    private var accumulator = 0L
    private var bits = 0

    val byteCount: Int get() = size

    private fun put(byte: Int) {
        if (size == buffer.size) buffer = buffer.copyOf(buffer.size * 2)
        buffer[size++] = byte.toByte()
    }

    /** The low [count] bits of [value] (up to 64). */
    fun write(value: Long, count: Int) {
        if (count <= 0) return
        if (count > 32) {
            write(value ushr 32, count - 32)
            write(value and 0xFFFF_FFFFL, 32)
            return
        }
        accumulator = (accumulator shl count) or (value and ((1L shl count) - 1))
        bits += count
        while (bits >= 8) {
            bits -= 8
            put((accumulator ushr bits).toInt() and 0xFF)
        }
        accumulator = accumulator and ((1L shl bits) - 1)
    }

    fun writeZeros(count: Int) {
        var left = count
        while (left > 0) {
            val k = if (left > 32) 32 else left
            write(0, k)
            left -= k
        }
    }

    /** [u] Rice-coded with parameter [k]: the high part in unary, then the low [k] bits. */
    fun writeRice(u: Long, k: Int) {
        val q = u ushr k
        if (q < 32) {
            write(1, q.toInt() + 1)
        } else {
            writeZeros(q.toInt())
            write(1, 1)
        }
        if (k > 0) write(u and ((1L shl k) - 1), k)
    }

    fun alignToByte() {
        if (bits > 0) write(0, 8 - bits)
    }

    /** The bytes written so far (call after [alignToByte]). */
    fun array(): ByteArray = buffer

    fun toByteArray(): ByteArray = buffer.copyOf(size)

    fun reset() {
        size = 0
        accumulator = 0
        bits = 0
    }
}

/**
 * A FLAC encoder for whole blocks of samples. Frames hold [blockSize]
 * samples (the last one fewer); each channel gets the best of a constant,
 * fixed or LPC predictor, and stereo the best of left/right, left/side,
 * side/right and mid/side.
 */
class FlacEncoder(
    private val sampleRate: Int,
    private val channels: Int,
    private val bitsPerSample: Int,
    private val blockSize: Int = 4096,
) {
    private val frames = ByteSink(1 shl 20)
    private val pending = Array(channels) { IntArray(blockSize) }
    private var filled = 0
    private var frameNumber = 0L
    private val md5 = AudioMD5(channels, bitsPerSample)
    private val writer = BitWriter(blockSize * channels * 4 + 64)
    private var minFrame = Int.MAX_VALUE
    private var maxFrame = 0
    /** Sample number and byte offset of every frame, for the seek table. */
    private val seekSamples = ArrayList<Long>()
    private val seekOffsets = ArrayList<Long>()

    var totalSamples = 0L
        private set

    private val maxLpcOrder = if (sampleRate <= 48_000) 8 else 12
    private val precision = if (bitsPerSample <= 16) 12 else 15

    // Scratch, sized for one block.
    private val signals = Array(4) { LongArray(blockSize) }
    private val work = LongArray(blockSize)
    private val residualBuffer = LongArray(blockSize)
    private val bestResidual = LongArray(blockSize)
    private val window = DoubleArray(blockSize)
    private val windowed = DoubleArray(blockSize)
    private var windowFor = -1

    /** Adds [count] samples of each channel, from [from] in [samples]. */
    fun write(samples: Array<IntArray>, from: Int, count: Int) {
        var done = 0
        while (done < count) {
            val take = minOf(blockSize - filled, count - done)
            for (c in 0 until channels) System.arraycopy(samples[c], from + done, pending[c], filled, take)
            filled += take
            done += take
            if (filled == blockSize) flush()
        }
    }

    private fun flush() {
        if (filled == 0) return
        md5.add(pending, 0, filled)
        seekSamples += totalSamples
        seekOffsets += frames.size.toLong()
        val start = frames.size
        encodeFrame(filled)
        val size = frames.size - start
        // The last frame may be short; the stream's frame sizes count all of them.
        minFrame = minOf(minFrame, size)
        maxFrame = maxOf(maxFrame, size)
        totalSamples += filled
        filled = 0
        frameNumber++
    }

    /** "fLaC", the stream info, a seek table and every frame. */
    fun finish(): ByteArray {
        flush()
        val info = FlacCodec.StreamInfo(
            minBlock = blockSize,
            maxBlock = blockSize,
            minFrame = if (minFrame == Int.MAX_VALUE) 0 else minFrame,
            maxFrame = maxFrame,
            sampleRate = sampleRate,
            channels = channels,
            bitsPerSample = bitsPerSample,
            totalSamples = totalSamples,
            md5 = md5.digest(),
        ).render()
        // A seek point about every ten seconds.
        val seek = ByteSink()
        val every = sampleRate.toLong() * 10
        var next = 0L
        for (k in seekSamples.indices) {
            if (seekSamples[k] < next) continue
            seek.add(Bytes.be(seekSamples[k], 8)).add(Bytes.be(seekOffsets[k], 8))
            seek.add(Bytes.be(minOf(blockSize.toLong(), totalSamples - seekSamples[k]), 2))
            next = seekSamples[k] + every
        }
        val seekTable = seek.toByteArray()
        val out = ByteSink(frames.size + info.size + seekTable.size + 16)
        out.add("fLaC")
        out.add(FLACMetadata.STREAM_INFO).add(Bytes.be(info.size, 3)).add(info)
        out.add(0x80 or FLACMetadata.SEEK_TABLE).add(Bytes.be(seekTable.size, 3)).add(seekTable)
        out.add(frames.toByteArray())
        return out.toByteArray()
    }

    // ----------------------------------------------------------------- frames --

    private fun encodeFrame(n: Int) {
        val w = writer
        w.reset()
        w.write(0xFFF8, 16)
        val blockCode = when (n) {
            192 -> 1
            576 -> 2
            1152 -> 3
            2304 -> 4
            4608 -> 5
            256 -> 8
            512 -> 9
            1024 -> 10
            2048 -> 11
            4096 -> 12
            8192 -> 13
            16384 -> 14
            32768 -> 15
            else -> if (n <= 256) 6 else 7
        }
        val rateCode = when (sampleRate) {
            88200 -> 1
            176400 -> 2
            192000 -> 3
            8000 -> 4
            16000 -> 5
            22050 -> 6
            24000 -> 7
            32000 -> 8
            44100 -> 9
            48000 -> 10
            96000 -> 11
            else -> when {
                sampleRate % 1000 == 0 && sampleRate <= 255_000 -> 12
                sampleRate < 65_536 -> 13
                sampleRate % 10 == 0 && sampleRate / 10 < 65_536 -> 14
                else -> 0
            }
        }
        val sizeCode = when (bitsPerSample) {
            8 -> 1
            12 -> 2
            16 -> 4
            20 -> 5
            24 -> 6
            32 -> 7
            else -> 0
        }
        // Stereo: pick the pair of channels that codes smallest.
        var assignment = channels - 1
        if (channels == 2 && bitsPerSample < 32) {
            val left = signals[0]
            val right = signals[1]
            val mid = signals[2]
            val side = signals[3]
            for (k in 0 until n) {
                val l = pending[0][k].toLong()
                val r = pending[1][k].toLong()
                left[k] = l
                right[k] = r
                mid[k] = (l + r) shr 1
                side[k] = l - r
            }
            val cl = fixedCost(left, n)
            val cr = fixedCost(right, n)
            val cm = fixedCost(mid, n)
            val cs = fixedCost(side, n)
            val options = longArrayOf(cl + cr, cl + cs, cs + cr, cm + cs)
            var best = 0
            for (k in 1..3) if (options[k] < options[best]) best = k
            assignment = if (best == 0) 1 else 7 + best
        }
        w.write(blockCode.toLong(), 4)
        w.write(rateCode.toLong(), 4)
        w.write(assignment.toLong(), 4)
        w.write(sizeCode.toLong(), 3)
        w.write(0, 1)
        writeNumber(w, frameNumber)
        if (blockCode == 6) w.write((n - 1).toLong(), 8) else if (blockCode == 7) w.write((n - 1).toLong(), 16)
        when (rateCode) {
            12 -> w.write((sampleRate / 1000).toLong(), 8)
            13 -> w.write(sampleRate.toLong(), 16)
            14 -> w.write((sampleRate / 10).toLong(), 16)
        }
        val headerEnd = w.byteCount
        w.write(FlacCodec.crc8(w.array(), 0, headerEnd).toLong(), 8)

        if (channels == 2 && assignment != 1) {
            when (assignment) {
                8 -> {
                    subframe(w, signals[0], n, bitsPerSample)
                    subframe(w, signals[3], n, bitsPerSample + 1)
                }
                9 -> {
                    subframe(w, signals[3], n, bitsPerSample + 1)
                    subframe(w, signals[1], n, bitsPerSample)
                }
                else -> {
                    subframe(w, signals[2], n, bitsPerSample)
                    subframe(w, signals[3], n, bitsPerSample + 1)
                }
            }
        } else {
            for (c in 0 until channels) {
                val signal = signals[0]
                for (k in 0 until n) signal[k] = pending[c][k].toLong()
                subframe(w, signal, n, bitsPerSample)
            }
        }
        w.alignToByte()
        val crc = FlacCodec.crc16(w.array(), 0, w.byteCount)
        w.write(crc.toLong(), 16)
        frames.add(w.array(), 0, w.byteCount)
    }

    /** The frame number, coded like UTF-8. */
    private fun writeNumber(w: BitWriter, value: Long) {
        if (value < 0x80) {
            w.write(value, 8)
            return
        }
        var extra = 1
        while (extra < 6 && value >= (1L shl (5 * extra + 6))) extra++
        val lead = ((0xFF shl (7 - extra)) and 0xFF).toLong() or (value ushr (6 * extra))
        w.write(lead and 0xFF, 8)
        for (k in extra - 1 downTo 0) w.write(0x80L or ((value ushr (6 * k)) and 0x3F), 8)
    }

    // -------------------------------------------------------------- subframes --

    /** About how many bits the best fixed predictor's residual takes, for choosing the stereo mode. */
    private fun fixedCost(x: LongArray, n: Int): Long {
        if (n < 5) return n.toLong() * bitsPerSample
        var e0 = 0L
        var e1 = 0L
        var e2 = 0L
        var e3 = 0L
        var e4 = 0L
        var a = x[3]
        var b = a - x[2]
        var c = b - (x[2] - x[1])
        var d = c - (x[2] - 2 * x[1] + x[0])
        for (k in 4 until n) {
            val v = x[k]
            val r1 = v - a
            val r2 = r1 - b
            val r3 = r2 - c
            val r4 = r3 - d
            e0 += kotlin.math.abs(v)
            e1 += kotlin.math.abs(r1)
            e2 += kotlin.math.abs(r2)
            e3 += kotlin.math.abs(r3)
            e4 += kotlin.math.abs(r4)
            a = v
            b = r1
            c = r2
            d = r3
        }
        val best = minOf(minOf(e0, e1), minOf(minOf(e2, e3), e4))
        return estimateBits(best, n - 4)
    }

    private fun estimateBits(absSum: Long, count: Int): Long {
        if (count <= 0) return 0
        val mean = absSum.toDouble() / count
        val perSample = if (mean > 0) maxOf(1.0, ln(mean * 2) / ln(2.0) + 1) else 1.0
        return (perSample * count).toLong()
    }

    private fun subframe(w: BitWriter, x: LongArray, n: Int, bps: Int) {
        // Constant.
        var constant = true
        for (k in 1 until n) if (x[k] != x[0]) {
            constant = false
            break
        }
        if (constant) {
            w.write(0, 8)
            w.write(x[0], bps)
            return
        }
        // Bits every sample has at zero at the bottom.
        var or = 0L
        for (k in 0 until n) or = or or x[k]
        val wasted = java.lang.Long.numberOfTrailingZeros(or).coerceAtMost(bps - 1)
        val signal: LongArray
        if (wasted > 0) {
            signal = work
            for (k in 0 until n) signal[k] = x[k] shr wasted
        } else {
            signal = x
        }
        val bits = bps - wasted

        // Fixed: the order with the smallest residual.
        var bestOrder = 0
        var bestSum = Long.MAX_VALUE
        for (order in 0..minOf(4, n - 1)) {
            var sum = 0L
            for (k in order until n) sum += kotlin.math.abs(fixedResidual(signal, k, order))
            if (sum < bestSum) {
                bestSum = sum
                bestOrder = order
            }
        }
        var fixedFits = true
        for (k in bestOrder until n) {
            val r = fixedResidual(signal, k, bestOrder)
            if (r > Int.MAX_VALUE / 2 || r < Int.MIN_VALUE / 2) fixedFits = false
            residualBuffer[k] = r
        }
        var bestKind = 0 // 0 fixed, 1 LPC
        var bestRice = if (fixedFits) rice(residualBuffer, n, bestOrder) else null
        var bestBits = 2L + 4 + bestOrder.toLong() * bits + (bestRice?.bits ?: Long.MAX_VALUE / 4)
        if (bestRice != null) System.arraycopy(residualBuffer, 0, bestResidual, 0, n)

        // LPC, when the block is long enough to be worth it.
        var lpc: Lpc? = null
        if (n > maxLpcOrder * 4) {
            lpc = lpc(signal, n, bits)
            if (lpc != null) {
                val order = lpc.coefficients.size
                var fits = true
                for (k in order until n) {
                    var sum = 0L
                    for (j in 0 until order) sum += lpc.coefficients[j] * signal[k - 1 - j]
                    val r = signal[k] - (sum shr lpc.shift)
                    if (r > Int.MAX_VALUE / 2 || r < Int.MIN_VALUE / 2) {
                        fits = false
                        break
                    }
                    residualBuffer[k] = r
                }
                val coded = if (fits) rice(residualBuffer, n, order) else null
                if (coded != null) {
                    val total = 2L + 4 + order.toLong() * bits + 4 + 5 + order.toLong() * precision + coded.bits
                    if (total < bestBits) {
                        bestBits = total
                        bestKind = 1
                        bestRice = coded
                        System.arraycopy(residualBuffer, 0, bestResidual, 0, n)
                    }
                }
            }
        }

        val verbatimBits = n.toLong() * bits
        val rice = bestRice
        if (rice == null || bestBits >= verbatimBits) {
            writeSubframeHeader(w, 1, wasted)
            for (k in 0 until n) w.write(signal[k], bits)
            return
        }
        if (bestKind == 0) {
            writeSubframeHeader(w, 8 + bestOrder, wasted)
            for (k in 0 until bestOrder) w.write(signal[k], bits)
            writeResidual(w, bestResidual, n, bestOrder, rice)
        } else {
            val chosen = checkNotNull(lpc)
            val order = chosen.coefficients.size
            writeSubframeHeader(w, 31 + order, wasted)
            for (k in 0 until order) w.write(signal[k], bits)
            w.write((precision - 1).toLong(), 4)
            w.write(chosen.shift.toLong(), 5)
            for (c in chosen.coefficients) w.write(c, precision)
            writeResidual(w, bestResidual, n, order, rice)
        }
    }

    private fun writeSubframeHeader(w: BitWriter, type: Int, wasted: Int) {
        w.write(0, 1)
        w.write(type.toLong(), 6)
        if (wasted > 0) {
            w.write(1, 1)
            w.writeZeros(wasted - 1)
            w.write(1, 1)
        } else {
            w.write(0, 1)
        }
    }

    private fun fixedResidual(x: LongArray, k: Int, order: Int): Long = when (order) {
        0 -> x[k]
        1 -> x[k] - x[k - 1]
        2 -> x[k] - 2 * x[k - 1] + x[k - 2]
        3 -> x[k] - 3 * x[k - 1] + 3 * x[k - 2] - x[k - 3]
        else -> x[k] - 4 * x[k - 1] + 6 * x[k - 2] - 4 * x[k - 3] + x[k - 4]
    }

    // -------------------------------------------------------------------- LPC --

    private class Lpc(val coefficients: LongArray, val shift: Int)

    private fun lpc(x: LongArray, n: Int, bits: Int): Lpc? {
        if (windowFor != n) {
            // Tukey (0.5), as the reference encoder uses.
            val taper = (0.25 * n).toInt().coerceAtLeast(1)
            for (k in 0 until n) {
                window[k] = when {
                    k < taper -> 0.5 * (1 - cos(PI * k / taper))
                    k >= n - taper -> 0.5 * (1 - cos(PI * (n - 1 - k) / taper))
                    else -> 1.0
                }
            }
            windowFor = n
        }
        val maxOrder = maxLpcOrder
        val windowed = windowed
        for (k in 0 until n) windowed[k] = x[k] * window[k]
        val autoc = DoubleArray(maxOrder + 1)
        for (lag in 0..maxOrder) {
            var sum = 0.0
            for (k in lag until n) sum += windowed[k] * windowed[k - lag]
            autoc[lag] = sum
        }
        if (autoc[0] <= 0.0) return null
        // Levinson-Durbin: coefficients and the error for every order.
        val coefficients = Array(maxOrder) { DoubleArray(maxOrder) }
        val errors = DoubleArray(maxOrder)
        val lpc = DoubleArray(maxOrder)
        var error = autoc[0]
        var computed = maxOrder
        for (i in 0 until maxOrder) {
            var r = -autoc[i + 1]
            for (j in 0 until i) r -= lpc[j] * autoc[i - j]
            r /= error
            lpc[i] = r
            for (j in 0 until i / 2) {
                val tmp = lpc[j]
                lpc[j] += r * lpc[i - 1 - j]
                lpc[i - 1 - j] += r * tmp
            }
            if (i % 2 == 1) lpc[i / 2] += lpc[i / 2] * r
            error *= 1.0 - r * r
            for (j in 0..i) coefficients[i][j] = -lpc[j]
            errors[i] = error
            if (error <= 0.0 || !error.isFinite()) {
                computed = i + 1
                break
            }
        }
        // The order whose residual should code smallest, counting what its coefficients cost.
        var bestOrder = 1
        var bestBits = Double.MAX_VALUE
        val scale = 0.5 / n
        for (order in 1..computed) {
            val perSample = if (errors[order - 1] > 0) maxOf(0.0, 0.5 * ln(scale * errors[order - 1]) / ln(2.0)) else 0.0
            val total = perSample * (n - order) + order * (precision + bits).toDouble()
            if (total < bestBits) {
                bestBits = total
                bestOrder = order
            }
        }
        return quantize(coefficients[bestOrder - 1], bestOrder)
    }

    private fun quantize(lp: DoubleArray, order: Int): Lpc? {
        val p = precision - 1
        val qmax = (1L shl p) - 1
        val qmin = -(1L shl p)
        var cmax = 0.0
        for (k in 0 until order) cmax = maxOf(cmax, kotlin.math.abs(lp[k]))
        if (cmax <= 0.0 || !cmax.isFinite()) return null
        val log2cmax = Math.getExponent(cmax)
        var shift = p - log2cmax - 1
        if (shift > 15) shift = 15
        if (shift < 0) return null
        val q = LongArray(order)
        var error = 0.0
        for (k in 0 until order) {
            error += lp[k] * (1L shl shift)
            var value = kotlin.math.round(error).toLong()
            if (value > qmax) value = qmax else if (value < qmin) value = qmin
            error -= value
            q[k] = value
        }
        return Lpc(q, shift)
    }

    // ------------------------------------------------------------------ Rice --

    private class Rice(val partitionOrder: Int, val parameters: IntArray, val bits: Long)

    /** The best partitioning and Rice parameters for the residual from [order] on, or null if it can't be coded. */
    private fun rice(residual: LongArray, n: Int, order: Int): Rice? {
        var maxPartitionOrder = 0
        while (maxPartitionOrder < 8 && n % (1 shl (maxPartitionOrder + 1)) == 0 && (n shr (maxPartitionOrder + 1)) > order) maxPartitionOrder++
        val finest = 1 shl maxPartitionOrder
        val per = n shr maxPartitionOrder
        val sums = LongArray(finest)
        val counts = IntArray(finest)
        for (p in 0 until finest) {
            val from = if (p == 0) order else p * per
            val to = (p + 1) * per
            var sum = 0L
            for (k in from until to) {
                val r = residual[k]
                sum += (r shl 1) xor (r shr 63)
            }
            sums[p] = sum
            counts[p] = to - from
        }
        var best: Rice? = null
        var level = maxPartitionOrder
        var levelSums = sums
        var levelCounts = counts
        while (level >= 0) {
            val partitions = 1 shl level
            val parameters = IntArray(partitions)
            var bits = 2L + 4
            for (p in 0 until partitions) {
                val (k, cost) = bestParameter(levelSums[p], levelCounts[p])
                parameters[p] = k
                bits += 5 + cost
            }
            if (best == null || bits < best.bits) best = Rice(level, parameters, bits)
            if (level == 0) break
            levelSums = LongArray(partitions / 2) { levelSums[2 * it] + levelSums[2 * it + 1] }
            levelCounts = IntArray(partitions / 2) { levelCounts[2 * it] + levelCounts[2 * it + 1] }
            level--
        }
        return best
    }

    private fun bestParameter(sum: Long, count: Int): Pair<Int, Long> {
        if (count == 0) return 0 to 0
        val mean = sum / count
        var guess = if (mean > 0) 63 - java.lang.Long.numberOfLeadingZeros(mean) else 0
        guess = guess.coerceIn(0, 30)
        var bestK = guess
        var bestCost = Long.MAX_VALUE
        for (k in maxOf(0, guess - 1)..minOf(30, guess + 1)) {
            val cost = count.toLong() * (k + 1) + (sum shr k)
            if (cost < bestCost) {
                bestCost = cost
                bestK = k
            }
        }
        return bestK to bestCost
    }

    private fun writeResidual(w: BitWriter, residual: LongArray, n: Int, order: Int, rice: Rice) {
        val wide = rice.parameters.any { it > 14 }
        w.write(if (wide) 1L else 0L, 2)
        w.write(rice.partitionOrder.toLong(), 4)
        val partitions = 1 shl rice.partitionOrder
        val per = n shr rice.partitionOrder
        for (p in 0 until partitions) {
            val k = rice.parameters[p]
            w.write(k.toLong(), if (wide) 5 else 4)
            val from = if (p == 0) order else p * per
            val to = (p + 1) * per
            for (i in from until to) {
                val r = residual[i]
                w.writeRice((r shl 1) xor (r shr 63), k)
            }
        }
    }
}
