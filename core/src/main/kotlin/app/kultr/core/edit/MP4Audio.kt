package app.kultr.core.edit

import app.kultr.core.edit.MP4Tags.Atom
import app.kultr.core.util.t

/**
 * Cuts the sound of an M4A by copying the packets it keeps into a new file,
 * without decoding or encoding anything (AAC and Apple Lossless alike).
 * Joins fall on packet edges (1024 samples for AAC, about 23 ms; 4096 for
 * Apple Lossless); the start of the first kept part is exact, through the
 * edit list, with one packet before it to warm the decoder up. The new file
 * has its movie box first and one sound track.
 */
object MP4Audio {
    class Sample(val offset: Long, val size: Int, val time: Long, val duration: Long)

    class Track(
        val trak: Atom,
        val timescale: Long,
        val samples: List<Sample>,
        /** Where playback starts in the media (the encoder's start-up samples), from the edit list. */
        val mediaStart: Long,
        /** How much plays, in media units, from the edit list; null without one. */
        val presented: Long?,
        val sampleDescription: Int,
    ) {
        val mediaDuration: Long get() = samples.lastOrNull()?.let { it.time + it.duration } ?: 0
    }

    private fun children(b: ByteArray, parent: Atom): List<Atom> = MP4Tags.atoms(b, parent.contentStart, parent.end)

    private fun child(b: ByteArray, parent: Atom, type: String): Atom? = children(b, parent).firstOrNull { it.type == type }

    private fun path(b: ByteArray, from: Atom, types: List<String>): Atom? {
        var current = from
        for (type in types) current = child(b, current, type) ?: return null
        return current
    }

    /** mvhd and mdhd: the timescale, by version. */
    private fun timescale(b: ByteArray, header: Atom): Long =
        Bytes.be(b, header.contentStart + if (Bytes.u8(b, header.contentStart) == 1) 20 else 12, 4)

    private fun isSound(b: ByteArray, trak: Atom): Boolean {
        val hdlr = path(b, trak, listOf("mdia", "hdlr")) ?: return false
        return Bytes.fourCC(b, hdlr.contentStart + 8) == "soun"
    }

    // ------------------------------------------------------------ reading --

    /** The first sound track and every one of its packets. */
    fun soundTrack(b: ByteArray): Pair<Atom, Track> {
        val top = MP4Tags.atoms(b, 0, b.size)
        if (top.any { it.type == "moof" }) throw EditError(t("Kultr can't cut a fragmented MP4 file."))
        val moov = top.firstOrNull { it.type == "moov" }
        if (!MP4Tags.isMP4(b) || moov == null) throw EditError.damaged
        val trak = children(b, moov).firstOrNull { it.type == "trak" && isSound(b, it) } ?: throw EditError.unsupported
        val mdhd = path(b, trak, listOf("mdia", "mdhd")) ?: throw EditError.damaged
        val stbl = path(b, trak, listOf("mdia", "minf", "stbl")) ?: throw EditError.damaged
        val scale = timescale(b, mdhd)
        if (scale <= 0) throw EditError.damaged

        // Sizes.
        val stsz = child(b, stbl, "stsz") ?: throw EditError(t("Kultr can't cut this M4A (compact sample sizes)."))
        val uniform = Bytes.beInt(b, stsz.contentStart + 4, 4)
        val count = Bytes.beInt(b, stsz.contentStart + 8, 4)
        if (count <= 0 || (uniform == 0 && stsz.contentStart.toLong() + 12 + count.toLong() * 4 > stsz.end)) throw EditError.damaged
        val sizes = IntArray(count) { if (uniform != 0) uniform else Bytes.beInt(b, stsz.contentStart + 12 + it * 4, 4) }

        // Chunk offsets.
        val stco = child(b, stbl, "stco")
        val co64 = child(b, stbl, "co64")
        val chunks: LongArray = when {
            stco != null -> {
                val n = Bytes.beInt(b, stco.contentStart + 4, 4)
                if (stco.contentStart.toLong() + 8 + n.toLong() * 4 > stco.end) throw EditError.damaged
                LongArray(n) { Bytes.be(b, stco.contentStart + 8 + it * 4, 4) }
            }
            co64 != null -> {
                val n = Bytes.beInt(b, co64.contentStart + 4, 4)
                if (co64.contentStart.toLong() + 8 + n.toLong() * 8 > co64.end) throw EditError.damaged
                LongArray(n) { Bytes.be(b, co64.contentStart + 8 + it * 8, 8) }
            }
            else -> throw EditError.damaged
        }

        // Samples per chunk.
        val stsc = child(b, stbl, "stsc") ?: throw EditError.damaged
        val entryCount = Bytes.beInt(b, stsc.contentStart + 4, 4)
        if (entryCount <= 0 || stsc.contentStart.toLong() + 8 + entryCount.toLong() * 12 > stsc.end) throw EditError.damaged
        val firsts = IntArray(entryCount) { Bytes.beInt(b, stsc.contentStart + 8 + it * 12, 4) }
        val perChunk = IntArray(entryCount) { Bytes.beInt(b, stsc.contentStart + 8 + it * 12 + 4, 4) }
        val description = Bytes.beInt(b, stsc.contentStart + 8 + 8, 4)
        val offsets = LongArray(count)
        var filled = 0
        var entry = 0
        for ((index, start) in chunks.withIndex()) {
            while (entry + 1 < entryCount && firsts[entry + 1] <= index + 1) entry += 1
            var position = start
            repeat(perChunk[entry]) {
                if (filled < count) {
                    offsets[filled] = position
                    position += sizes[filled]
                    filled += 1
                }
            }
        }
        if (filled != count) throw EditError.damaged
        for (k in 0 until count) if (offsets[k] < 0 || offsets[k] + sizes[k] > b.size) throw EditError.damaged

        // Durations.
        val stts = child(b, stbl, "stts") ?: throw EditError.damaged
        val runs = Bytes.beInt(b, stts.contentStart + 4, 4)
        if (stts.contentStart.toLong() + 8 + runs.toLong() * 8 > stts.end) throw EditError.damaged
        val samples = ArrayList<Sample>(count)
        var time = 0L
        for (run in 0 until runs) {
            val at = stts.contentStart + 8 + run * 8
            val n = Bytes.beInt(b, at, 4)
            val delta = Bytes.be(b, at + 4, 4)
            repeat(n) {
                if (samples.size < count) {
                    val k = samples.size
                    samples += Sample(offsets[k], sizes[k], time, delta)
                    time += delta
                }
            }
        }
        if (samples.size != count) throw EditError.damaged

        // The edit list: the first edit that plays something.
        var mediaStart = 0L
        var presented: Long? = null
        path(b, trak, listOf("edts", "elst"))?.let { elst ->
            val wide = Bytes.u8(b, elst.contentStart) == 1
            val width = if (wide) 8 else 4
            val n = Bytes.beInt(b, elst.contentStart + 4, 4)
            var at = elst.contentStart + 8
            val movieScale = child(b, moov, "mvhd")?.let { timescale(b, it) } ?: scale
            for (k in 0 until n) {
                if (at + width * 2 + 4 > elst.end) break
                val segment = Bytes.be(b, at, width)
                var start = Bytes.be(b, at + width, width)
                if (!wide && start == 0xFFFF_FFFFL) start = -1
                if (wide && start == -1L) start = -1
                at += width * 2 + 4
                if (start >= 0) {
                    mediaStart = start
                    if (segment > 0 && movieScale > 0) presented = segment * scale / movieScale
                    break
                }
            }
        }
        return moov to Track(trak, scale, samples, mediaStart, presented, maxOf(1, description))
    }

    /** How long the song plays, in milliseconds. */
    fun durationMs(b: ByteArray): Long {
        val track = runCatching { soundTrack(b).second }.getOrNull() ?: return 0
        val played = track.presented ?: (track.mediaDuration - track.mediaStart)
        return maxOf(0, played) * 1000 / track.timescale
    }

    // ------------------------------------------------------------ cutting --

    class Plan(val indices: List<Int>, val mediaStart: Long, val presented: Long)

    /** Which packets to keep for [kept] (in milliseconds of what plays), and where playback starts and stops. */
    fun plan(track: Track, kept: List<Span>): Plan {
        val samples = track.samples
        val scale = track.timescale
        val total = track.mediaDuration
        val playedEnd = minOf(total, track.mediaStart + (track.presented ?: (total - track.mediaStart)))
        val ranges = kept
            .map { Span(track.mediaStart + it.first * scale / 1000, minOf(playedEnd, track.mediaStart + it.last * scale / 1000)) }
            .filter { !it.isEmpty }
        val first = ranges.firstOrNull() ?: throw EditError.nothingLeft
        val last = ranges.last()

        fun containing(time: Long): Int {
            var low = 0
            var high = samples.size - 1
            while (low < high) {
                val mid = (low + high + 1) / 2
                if (samples[mid].time <= time) low = mid else high = mid - 1
            }
            return low
        }

        val keep = BooleanArray(samples.size)
        // The first part: exact, with one packet before it for the decoder.
        val firstIndex: Int
        var mediaStart: Long
        if (first.first <= track.mediaStart) {
            firstIndex = 0
            mediaStart = track.mediaStart
        } else {
            val at = containing(first.first)
            firstIndex = maxOf(0, at - 1)
            mediaStart = first.first - samples[firstIndex].time
        }
        ranges.forEachIndexed { n, range ->
            val reachesEnd = n == ranges.size - 1 && range.last >= playedEnd
            for (k in samples.indices) {
                val mid = samples[k].time + samples[k].duration / 2
                val inside = if (n == 0) k >= firstIndex && mid < range.last else mid in range
                if (inside || (reachesEnd && mid >= range.first)) keep[k] = true
            }
        }
        val indices = keep.indices.filter { keep[it] }
        if (indices.isEmpty()) throw EditError.nothingLeft
        val keptDuration = indices.sumOf { samples[it].duration }
        val trailing = if (last.last >= playedEnd) total - playedEnd else 0
        mediaStart = maxOf(0, minOf(mediaStart, keptDuration - 1))
        val presented = maxOf(1, keptDuration - mediaStart - trailing)
        return Plan(indices, mediaStart, presented)
    }

    fun cut(b: ByteArray, kept: List<Span>): ByteArray {
        val (moov, track) = soundTrack(b)
        val plan = plan(track, kept)
        val samples = plan.indices.map { track.samples[it] }
        val movieScale = child(b, moov, "mvhd")?.let { timescale(b, it) } ?: track.timescale
        val moviePresented = plan.presented * movieScale / track.timescale
        val mediaDuration = samples.sumOf { it.duration }
        val dataSize = samples.sumOf { it.size.toLong() }
        val ftyp = MP4Tags.atoms(b, 0, b.size).firstOrNull { it.type == "ftyp" } ?: throw EditError.damaged

        // Chunks of up to 32 packets; offsets relative to the start of the new mdat's data.
        val perChunk = 32
        val chunkStarts = ArrayList<Long>()
        var position = 0L
        samples.forEachIndexed { k, sample ->
            if (k % perChunk == 0) chunkStarts += position
            position += sample.size
        }
        val wide = b.size.toLong() > 0xFFFF_FFFFL - 1024

        fun stbl(base: Long): ByteArray {
            val original = path(b, track.trak, listOf("mdia", "minf", "stbl")) ?: return ByteArray(0)
            val stsd = child(b, original, "stsd") ?: return ByteArray(0)
            val runs = ArrayList<LongArray>()
            for (sample in samples) {
                val lastRun = runs.lastOrNull()
                if (lastRun != null && lastRun[1] == sample.duration) lastRun[0] += 1 else runs += longArrayOf(1, sample.duration)
            }
            val sttsBody = ByteSink().add(Bytes.be(0, 4)).add(Bytes.be(runs.size, 4))
            for (run in runs) sttsBody.add(Bytes.be(run[0], 4)).add(Bytes.be(run[1], 4))
            val stts = MP4Tags.atom("stts", sttsBody.toByteArray())
            val stscEntries = ByteSink().add(Bytes.be(1, 4)).add(Bytes.be(minOf(perChunk, samples.size), 4)).add(Bytes.be(track.sampleDescription, 4))
            var stscCount = 1
            val remainder = samples.size % perChunk
            if (remainder != 0 && samples.size > perChunk) {
                stscEntries.add(Bytes.be(chunkStarts.size, 4)).add(Bytes.be(remainder, 4)).add(Bytes.be(track.sampleDescription, 4))
                stscCount = 2
            }
            val stsc = MP4Tags.atom("stsc", Bytes.be(0, 4) + Bytes.be(stscCount, 4) + stscEntries.toByteArray())
            val same = samples.all { it.size == samples[0].size }
            val stszBody = ByteSink().add(Bytes.be(0, 4)).add(Bytes.be(if (same) samples[0].size else 0, 4)).add(Bytes.be(samples.size, 4))
            if (!same) for (sample in samples) stszBody.add(Bytes.be(sample.size, 4))
            val stsz = MP4Tags.atom("stsz", stszBody.toByteArray())
            val offsetsBody = ByteSink().add(Bytes.be(0, 4)).add(Bytes.be(chunkStarts.size, 4))
            for (start in chunkStarts) offsetsBody.add(Bytes.be(base + start, if (wide) 8 else 4))
            val offsets = MP4Tags.atom(if (wide) "co64" else "stco", offsetsBody.toByteArray())
            return MP4Tags.atom("stbl", b.copyOfRange(stsd.start, stsd.end) + stts + stsc + stsz + offsets)
        }

        fun newMoov(base: Long): ByteArray {
            val trak = track.trak
            val trakChildren = ByteSink()
            var placedEdit = false
            val edit = MP4Tags.atom(
                "edts",
                MP4Tags.atom("elst", Bytes.be(0x0100_0000, 4) + Bytes.be(1, 4) + Bytes.be(moviePresented, 8) + Bytes.be(plan.mediaStart, 8) + Bytes.be(0x0001_0000, 4)),
            )
            for (item in children(b, trak)) {
                when (item.type) {
                    "tkhd" -> {
                        trakChildren.add(withDuration(b, item, moviePresented, 20, 28))
                        trakChildren.add(edit)
                        placedEdit = true
                    }
                    "edts", "tref" -> Unit
                    "mdia" -> {
                        val mdia = ByteSink()
                        for (part in children(b, item)) {
                            when (part.type) {
                                "mdhd" -> mdia.add(withDuration(b, part, mediaDuration, 16, 24))
                                "minf" -> {
                                    val minf = ByteSink()
                                    for (piece in children(b, part)) {
                                        if (piece.type == "stbl") minf.add(stbl(base)) else minf.add(b, piece.start, piece.end)
                                    }
                                    mdia.add(MP4Tags.atom("minf", minf.toByteArray()))
                                }
                                else -> mdia.add(b, part.start, part.end)
                            }
                        }
                        trakChildren.add(MP4Tags.atom("mdia", mdia.toByteArray()))
                    }
                    else -> trakChildren.add(b, item.start, item.end)
                }
            }
            val trakBytes = if (placedEdit) trakChildren.toByteArray() else edit + trakChildren.toByteArray()
            val moovChildren = ByteSink()
            for (item in children(b, moov)) {
                when (item.type) {
                    "mvhd" -> moovChildren.add(withDuration(b, item, moviePresented, 16, 24))
                    "trak" -> if (item.start == trak.start) moovChildren.add(MP4Tags.atom("trak", trakBytes))
                    else -> moovChildren.add(b, item.start, item.end)
                }
            }
            return MP4Tags.atom("moov", moovChildren.toByteArray())
        }

        val head = b.copyOfRange(ftyp.start, ftyp.end)
        val mdatHeader = if (dataSize + 8 > 0xFFFF_FFFFL) 16 else 8
        val sized = newMoov(0).size
        val moovBytes = newMoov((head.size + sized + mdatHeader).toLong())
        if (head.size.toLong() + moovBytes.size + mdatHeader + dataSize > Int.MAX_VALUE - 64) throw EditError(t("This file is too big to edit on this phone."))
        val result = ByteSink((head.size + moovBytes.size + mdatHeader + dataSize).toInt())
        result.add(head).add(moovBytes)
        if (mdatHeader == 16) {
            result.add(Bytes.be(1, 4)).add(Bytes.fourCC("mdat")).add(Bytes.be(dataSize + 16, 8))
        } else {
            result.add(Bytes.be(dataSize + 8, 4)).add(Bytes.fourCC("mdat"))
        }
        for (sample in samples) result.add(b, sample.offset.toInt(), sample.offset.toInt() + sample.size)
        return result.toByteArray()
    }

    /** A copy of a version-0 or version-1 header atom with a new duration. */
    private fun withDuration(b: ByteArray, atom: Atom, duration: Long, v0: Int, v1: Int): ByteArray {
        val bytes = b.copyOfRange(atom.start, atom.end)
        val wide = Bytes.u8(b, atom.contentStart) == 1
        val at = atom.headerSize + if (wide) v1 else v0
        val width = if (wide) 8 else 4
        if (at + width > bytes.size) return bytes
        val value = if (wide) duration else minOf(duration, 0xFFFF_FFFFL)
        val encoded = Bytes.be(value, width)
        for (k in 0 until width) bytes[at + k] = encoded[k]
        return bytes
    }
}
