package app.kultr.core.edit

import app.kultr.core.util.t

/** Reading and writing numbers in byte arrays, for the file editors. Out-of-range reads give 0. */
object Bytes {
    fun u8(b: ByteArray, i: Int): Int = if (i in b.indices) b[i].toInt() and 0xFF else 0

    fun be(b: ByteArray, i: Int, count: Int): Long {
        if (i < 0 || count <= 0 || i + count > b.size) return 0
        var value = 0L
        for (k in 0 until count) value = (value shl 8) or (b[i + k].toLong() and 0xFF)
        return value
    }

    fun le(b: ByteArray, i: Int, count: Int): Long {
        if (i < 0 || count <= 0 || i + count > b.size) return 0
        var value = 0L
        for (k in count - 1 downTo 0) value = (value shl 8) or (b[i + k].toLong() and 0xFF)
        return value
    }

    /** Small numbers (sizes, counts) as an Int. */
    fun beInt(b: ByteArray, i: Int, count: Int): Int = be(b, i, count).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    fun leInt(b: ByteArray, i: Int, count: Int): Int = le(b, i, count).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()

    fun be(value: Long, count: Int): ByteArray = ByteArray(count) { (value shr (8 * (count - 1 - it))).toByte() }
    fun be(value: Int, count: Int): ByteArray = be(value.toLong(), count)

    fun le(value: Long, count: Int): ByteArray = ByteArray(count) { (value shr (8 * it)).toByte() }
    fun le(value: Int, count: Int): ByteArray = le(value.toLong(), count)

    /** ID3's 28-bit numbers: seven bits in each of four bytes. */
    fun syncsafe(b: ByteArray, i: Int): Int {
        if (i < 0 || i + 4 > b.size) return 0
        return ((b[i].toInt() and 0x7F) shl 21) or ((b[i + 1].toInt() and 0x7F) shl 14) or
            ((b[i + 2].toInt() and 0x7F) shl 7) or (b[i + 3].toInt() and 0x7F)
    }

    fun syncsafe(value: Int): ByteArray = byteArrayOf(
        ((value shr 21) and 0x7F).toByte(),
        ((value shr 14) and 0x7F).toByte(),
        ((value shr 7) and 0x7F).toByte(),
        (value and 0x7F).toByte(),
    )

    /** A four-character code, read as Latin-1 so MP4's "©nam" survives. */
    fun fourCC(b: ByteArray, i: Int): String {
        if (i < 0 || i + 4 > b.size) return ""
        return String(b, i, 4, Charsets.ISO_8859_1)
    }

    fun fourCC(code: String): ByteArray {
        val bytes = code.toByteArray(Charsets.ISO_8859_1)
        return ByteArray(4) { if (it < bytes.size) bytes[it] else 0x20 }
    }

    fun matches(b: ByteArray, i: Int, text: String): Boolean {
        val expected = text.toByteArray(Charsets.UTF_8)
        if (i < 0 || i + expected.size > b.size) return false
        for (k in expected.indices) if (b[i + k] != expected[k]) return false
        return true
    }

    fun startsWith(b: ByteArray, prefix: ByteArray, at: Int = 0): Boolean {
        if (at < 0 || at + prefix.size > b.size) return false
        for (k in prefix.indices) if (b[at + k] != prefix[k]) return false
        return true
    }

    /** Text as Latin-1 when it fits, for the old formats that only take that. */
    fun latin1(text: String): ByteArray? {
        val encoder = Charsets.ISO_8859_1.newEncoder()
        return if (encoder.canEncode(text)) text.toByteArray(Charsets.ISO_8859_1) else null
    }

    fun latin1Lossy(text: String): ByteArray = text.toByteArray(Charsets.ISO_8859_1)

    fun slice(b: ByteArray, from: Int, to: Int = b.size): ByteArray = b.copyOfRange(from.coerceIn(0, b.size), to.coerceIn(from.coerceIn(0, b.size), b.size))
}

/** A growable byte buffer for putting files together. */
class ByteSink(capacity: Int = 1024) {
    private var buffer = ByteArray(maxOf(16, capacity))
    var size = 0
        private set

    private fun ensure(extra: Int) {
        val needed = size + extra
        if (needed <= buffer.size) return
        var next = buffer.size.toLong() * 2
        while (next < needed) next *= 2
        if (next > Int.MAX_VALUE - 16) next = (Int.MAX_VALUE - 16).toLong()
        if (next < needed) throw OutOfMemoryError("File too big")
        buffer = buffer.copyOf(next.toInt())
    }

    fun add(byte: Int): ByteSink {
        ensure(1)
        buffer[size++] = byte.toByte()
        return this
    }

    fun add(bytes: ByteArray): ByteSink = add(bytes, 0, bytes.size)

    fun add(bytes: ByteArray, from: Int, to: Int): ByteSink {
        val count = to - from
        if (count <= 0) return this
        ensure(count)
        System.arraycopy(bytes, from, buffer, size, count)
        size += count
        return this
    }

    fun add(text: String): ByteSink = add(text.toByteArray(Charsets.ISO_8859_1))

    operator fun plusAssign(bytes: ByteArray) {
        add(bytes)
    }

    fun toByteArray(): ByteArray = buffer.copyOf(size)
}

/** What went wrong while changing a file, in words for the person editing it. */
open class EditError(message: String) : Exception(message) {
    companion object {
        val unsupported: EditError get() = EditError(t("Kultr can't edit this kind of file. MP3, FLAC, M4A, WAV and AIFF files work."))
        val damaged: EditError get() = EditError(t("The file doesn't look like what its name says, so Kultr left it alone."))
        val nothingLeft: EditError get() = EditError(t("Nothing would be left of the song."))
    }
}
