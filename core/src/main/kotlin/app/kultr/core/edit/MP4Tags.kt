package app.kultr.core.edit

import app.kultr.core.util.t

/**
 * The iTunes-style item list of an MP4/M4A file (moov/udta/meta/ilst),
 * rewritten in place. When the movie box grows or shrinks and sits before
 * the audio, every chunk offset is moved by the same amount.
 */
object MP4Tags {
    /** An atom: where it (its header) starts, and its whole size. */
    data class Atom(val type: String, val start: Int, val size: Int, val headerSize: Int) {
        val contentStart: Int get() = start + headerSize
        val end: Int get() = start + size
    }

    fun atoms(b: ByteArray, from: Int, to: Int): List<Atom> {
        val result = ArrayList<Atom>()
        var offset = from
        while (offset + 8 <= to) {
            var size = Bytes.be(b, offset, 4)
            var header = 8
            if (size == 1L) {
                if (offset + 16 > to) break
                size = Bytes.be(b, offset + 8, 8)
                header = 16
            } else if (size == 0L) {
                size = (to - offset).toLong()
            }
            if (size < header || offset + size > to) break
            result += Atom(Bytes.fourCC(b, offset + 4), offset, size.toInt(), header)
            offset += size.toInt()
        }
        return result
    }

    fun atom(type: String, content: ByteArray): ByteArray = Bytes.be(content.size + 8, 4) + Bytes.fourCC(type) + content

    /** Where a "meta" atom's children start: it is a full atom in M4A files, a plain one in QuickTime files. */
    fun metaChildrenStart(b: ByteArray, meta: Atom): Int =
        if (Bytes.fourCC(b, meta.contentStart + 4) == "hdlr") meta.contentStart else meta.contentStart + 4

    class Located(val moov: Atom, var udta: Atom? = null, var meta: Atom? = null, var ilst: Atom? = null)

    fun locate(b: ByteArray): Located? {
        val moov = atoms(b, 0, b.size).firstOrNull { it.type == "moov" } ?: return null
        val found = Located(moov)
        found.udta = atoms(b, moov.contentStart, moov.end).firstOrNull { it.type == "udta" }
        found.udta?.let { udta -> found.meta = atoms(b, udta.contentStart, udta.end).firstOrNull { it.type == "meta" } }
        found.meta?.let { meta -> found.ilst = atoms(b, metaChildrenStart(b, meta), meta.end).firstOrNull { it.type == "ilst" } }
        return found
    }

    /** Whether the file is an MP4 at all ("ftyp" first). */
    fun isMP4(b: ByteArray): Boolean = Bytes.fourCC(b, 4) == "ftyp"

    /** The sample entry of the first audio track: "mp4a" (AAC) or "alac". */
    fun codec(b: ByteArray): String? {
        val moov = atoms(b, 0, b.size).firstOrNull { it.type == "moov" } ?: return null
        for (trak in atoms(b, moov.contentStart, moov.end)) {
            if (trak.type != "trak") continue
            var current: Atom? = trak
            for (name in listOf("mdia", "minf", "stbl", "stsd")) {
                val parent = current ?: break
                current = atoms(b, parent.contentStart, parent.end).firstOrNull { it.type == name }
            }
            // stsd: version and flags, entry count, then the first entry's size and type.
            val stsd = current
            if (stsd != null && stsd.type == "stsd" && stsd.size >= 24) return Bytes.fourCC(b, stsd.contentStart + 12)
        }
        return null
    }

    // ----------------------------------------------------------- reading --

    class Item(val type: String, val bytes: ByteArray)

    fun items(b: ByteArray): List<Item> {
        val ilst = locate(b)?.ilst ?: return emptyList()
        return atoms(b, ilst.contentStart, ilst.end).map { Item(it.type, b.copyOfRange(it.start, it.end)) }
    }

    /** A "----:com.apple.iTunes:iTunSMPB" item: the encoder's delay, padding and length. */
    fun isGaplessNote(item: Item): Boolean {
        if (item.type != "----") return false
        val b = item.bytes
        return atoms(b, 8, b.size).any { child ->
            child.type == "name" && child.size >= 12 && String(b, child.contentStart + 4, child.end - child.contentStart - 4, Charsets.UTF_8) == "iTunSMPB"
        }
    }

    /** The first "data" atom of an item: its type code and value. */
    fun data(item: Item): Pair<Int, ByteArray>? {
        val b = item.bytes
        for (child in atoms(b, 8, b.size)) {
            if (child.type == "data" && child.size >= 16) {
                return (Bytes.beInt(b, child.contentStart, 4) and 0xFFFFFF) to b.copyOfRange(child.contentStart + 8, child.end)
            }
        }
        return null
    }

    val names: Map<TagField, String> = mapOf(
        TagField.TITLE to "©nam", TagField.ARTIST to "©ART", TagField.ALBUM to "©alb", TagField.ALBUM_ARTIST to "aART",
        TagField.YEAR to "©day", TagField.GENRE to "©gen", TagField.LYRICS to "©lyr", TagField.TRACK to "trkn", TagField.DISC to "disk",
    )

    fun values(b: ByteArray): TagValues {
        val values = TagCollector()
        for (item in items(b)) {
            val (_, value) = data(item) ?: continue
            val text = String(value, Charsets.UTF_8)
            when (item.type) {
                "©nam" -> values.offer(TagField.TITLE, text)
                "©ART" -> values.offer(TagField.ARTIST, text)
                "©alb" -> values.offer(TagField.ALBUM, text)
                "aART" -> values.offer(TagField.ALBUM_ARTIST, text)
                "©day" -> values.offer(TagField.YEAR, text)
                "©gen" -> values.offer(TagField.GENRE, text)
                "©lyr" -> values.offer(TagField.LYRICS, text)
                "gnre" -> if (value.size >= 2) {
                    Genres.names.getOrNull(Bytes.beInt(value, 0, 2) - 1)?.let { values.offer(TagField.GENRE, it) }
                }
                "trkn" -> if (value.size >= 4) {
                    val number = Bytes.beInt(value, 2, 2)
                    if (number > 0) values.offer(TagField.TRACK, number.toString())
                }
                "disk" -> if (value.size >= 4) {
                    val number = Bytes.beInt(value, 2, 2)
                    if (number > 0) values.offer(TagField.DISC, number.toString())
                }
                "covr" -> if (values.cover == null && value.isNotEmpty()) values.cover = CoverArt(value)
            }
        }
        return values.build()
    }

    // ----------------------------------------------------------- writing --

    fun textItem(type: String, text: String): ByteArray =
        atom(type, atom("data", Bytes.be(1, 4) + Bytes.be(0, 4) + text.toByteArray(Charsets.UTF_8)))

    fun numberItem(type: String, number: Int, total: Int): ByteArray {
        var value = byteArrayOf(0, 0) + Bytes.be(number, 2) + Bytes.be(total, 2)
        if (type == "trkn") value += byteArrayOf(0, 0)
        return atom(type, atom("data", Bytes.be(0, 4) + Bytes.be(0, 4) + value))
    }

    fun coverItem(art: CoverArt): ByteArray =
        atom("covr", atom("data", Bytes.be(if (art.isPNG) 14 else 13, 4) + Bytes.be(0, 4) + art.data))

    fun applied(changes: TagChanges, original: List<Item>): List<Item> {
        val items = original.toMutableList()
        for ((field, value) in changes.fields) {
            val name = names[field] ?: continue
            val old = items.firstOrNull { it.type == name }
            val position = items.indexOfFirst { it.type == name }
            items.removeAll { it.type == name || (field == TagField.GENRE && it.type == "gnre") }
            if (value.isEmpty()) continue
            val newItem = if (field == TagField.TRACK || field == TagField.DISC) {
                val oldValue = old?.let { data(it)?.second } ?: ByteArray(0)
                val oldTotal = if (oldValue.size >= 6) Bytes.beInt(oldValue, 4, 2) else 0
                val (number, total) = TagChanges.numberAndTotal(value)
                number ?: continue
                Item(name, numberItem(name, number, total ?: oldTotal))
            } else {
                Item(name, textItem(name, value))
            }
            if (position >= 0 && position <= items.size) items.add(position, newItem) else items += newItem
        }
        when (val cover = changes.cover) {
            CoverChange.Keep -> Unit
            CoverChange.Remove -> items.removeAll { it.type == "covr" }
            is CoverChange.Set -> {
                items.removeAll { it.type == "covr" }
                items += Item("covr", coverItem(cover.art))
            }
        }
        return items
    }

    /**
     * [b] with [changes] in its item list. [itemsFrom], when given, is where
     * the items come from (the original of a cut file). After a cut, the old
     * gapless note (iTunSMPB) would give the old length, so it is dropped;
     * [b]'s own, written for the new sound, stays.
     */
    fun apply(changes: TagChanges, b: ByteArray, itemsFrom: ByteArray? = null, afterCut: Boolean = false): ByteArray {
        if (!isMP4(b)) throw EditError.damaged
        val found = locate(b) ?: throw EditError.damaged
        val top = atoms(b, 0, b.size)
        if (top.any { it.type == "moof" }) throw EditError(t("Kultr can't change the tags of a fragmented MP4 file."))
        var startItems = itemsFrom?.let { items(it) } ?: items(b)
        if (afterCut) {
            startItems = startItems.filterNot(::isGaplessNote)
            if (itemsFrom != null) startItems = startItems + items(b).filter(::isGaplessNote)
        }
        if (changes.isEmpty && !afterCut && itemsFrom == null) return b
        val newItems = applied(changes, startItems)
        val ilst = atom("ilst", newItems.fold(ByteSink()) { sink, item -> sink.add(item.bytes) }.toByteArray())

        // meta: keep its other children (the handler), with the new list.
        var metaChildren = ByteSink()
        var metaIsFull = true
        found.meta?.let { meta ->
            val childrenStart = metaChildrenStart(b, meta)
            metaIsFull = childrenStart != meta.contentStart
            for (child in atoms(b, childrenStart, meta.end)) {
                if (child.type != "ilst" && child.type != "free") metaChildren.add(b, child.start, child.end)
            }
        }
        var children = metaChildren.toByteArray()
        if (atoms(children, 0, children.size).none { it.type == "hdlr" }) {
            children = atom("hdlr", Bytes.be(0, 4) + Bytes.be(0, 4) + Bytes.fourCC("mdir") + Bytes.fourCC("appl") + ByteArray(9)) + children
        }
        val meta = atom("meta", (if (metaIsFull) Bytes.be(0, 4) else ByteArray(0)) + children + ilst)

        val udtaChildren = ByteSink()
        var metaPlaced = false
        found.udta?.let { udta ->
            for (child in atoms(b, udta.contentStart, udta.end)) {
                if (child.type == "meta") {
                    if (!metaPlaced) {
                        udtaChildren.add(meta)
                        metaPlaced = true
                    }
                } else {
                    udtaChildren.add(b, child.start, child.end)
                }
            }
        }
        if (!metaPlaced) udtaChildren.add(meta)
        val udta = atom("udta", udtaChildren.toByteArray())

        val moovChildren = ByteSink()
        var udtaPlaced = false
        for (child in atoms(b, found.moov.contentStart, found.moov.end)) {
            if (child.type == "udta") {
                if (!udtaPlaced) {
                    moovChildren.add(udta)
                    udtaPlaced = true
                }
            } else {
                moovChildren.add(b, child.start, child.end)
            }
        }
        if (!udtaPlaced) moovChildren.add(udta)
        val moov = atom("moov", moovChildren.toByteArray())

        val delta = moov.size - found.moov.size
        val mediaAfter = top.any { it.type == "mdat" && it.start > found.moov.start }
        if (delta != 0 && mediaAfter) shiftChunkOffsets(moov, delta)
        return ByteSink(b.size + delta + 16)
            .add(b, 0, found.moov.start).add(moov).add(b, found.moov.end, b.size)
            .toByteArray()
    }

    /** Adds [delta] to every chunk offset (stco, co64) in a moov atom. */
    fun shiftChunkOffsets(moov: ByteArray, delta: Int) {
        val containers = setOf("moov", "trak", "mdia", "minf", "stbl")
        fun walk(start: Int, end: Int) {
            for (child in atoms(moov, start, end)) {
                if (child.type in containers) {
                    walk(child.contentStart, child.end)
                } else if (child.type == "stco" || child.type == "co64") {
                    val width = if (child.type == "co64") 8 else 4
                    val count = Bytes.beInt(moov, child.contentStart + 4, 4)
                    var i = child.contentStart + 8
                    repeat(count) {
                        if (i + width > child.end) return@repeat
                        val value = Bytes.be(moov, i, width) + delta
                        val bytes = Bytes.be(value, width)
                        for (k in 0 until width) moov[i + k] = bytes[k]
                        i += width
                    }
                }
            }
        }
        walk(8, moov.size)
    }
}
