package app.kultr.core.edit

import app.kultr.core.util.t

/** The tag fields the editor shows and changes. */
enum class TagField(private val english: String) {
    TITLE("Title"),
    ARTIST("Artist"),
    ALBUM("Album"),
    ALBUM_ARTIST("Album artist"),
    TRACK("Track"),
    DISC("Disc"),
    YEAR("Year"),
    GENRE("Genre"),
    LYRICS("Lyrics"),
    ;

    val label: String get() = t(english)

    val isNumber: Boolean get() = this == TRACK || this == DISC || this == YEAR

    companion object {
        /** The fields that belong to the whole album, for editing every song of one at once. */
        val albumFields = listOf(ALBUM, ALBUM_ARTIST, YEAR, GENRE)
    }
}

/** A picture for inside a file. */
class CoverArt(val data: ByteArray, mimeType: String? = null) {
    val mimeType: String = mimeType ?: sniff(data)
    val isPNG: Boolean get() = mimeType == "image/png"

    /** Width and height, read from the PNG or JPEG header; zero when they can't be found. */
    val size: Pair<Int, Int>
        get() {
            val b = data
            if (isPNG) {
                // The IHDR chunk comes first: width and height right after its type.
                if (b.size < 24) return 0 to 0
                return Bytes.beInt(b, 16, 4) to Bytes.beInt(b, 20, 4)
            }
            val limit = minOf(b.size, 64 * 1024)
            var i = 2
            while (i + 9 < limit) {
                if (Bytes.u8(b, i) != 0xFF) {
                    i += 1
                    continue
                }
                val marker = Bytes.u8(b, i + 1)
                if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) {
                    i += 2
                    continue
                }
                val length = Bytes.beInt(b, i + 2, 2)
                // Start-of-frame markers carry the size; C4, C8 and CC are other tables.
                if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                    return Bytes.beInt(b, i + 7, 2) to Bytes.beInt(b, i + 5, 2)
                }
                i += 2 + maxOf(length, 2)
            }
            return 0 to 0
        }

    override fun equals(other: Any?): Boolean = other is CoverArt && other.mimeType == mimeType && other.data.contentEquals(data)
    override fun hashCode(): Int = data.contentHashCode()

    companion object {
        fun sniff(data: ByteArray): String =
            if (data.size >= 4 && Bytes.u8(data, 0) == 0x89 && Bytes.matches(data, 1, "PNG")) "image/png" else "image/jpeg"
    }
}

/** What a file's tags say, field by field, as text the editor shows. */
data class TagValues(
    val fields: Map<TagField, String> = emptyMap(),
    val cover: CoverArt? = null,
) {
    operator fun get(field: TagField): String = fields[field] ?: ""

    fun with(field: TagField, value: String): TagValues = copy(fields = fields + (field to value))
}

/** Collects what a file says, first value wins (formats can say the same thing twice). */
class TagCollector {
    val fields = LinkedHashMap<TagField, String>()
    var cover: CoverArt? = null

    fun offer(field: TagField, value: String?) {
        if (value == null || fields.containsKey(field)) return
        val trimmed = value.trim { it.isWhitespace() || it == '\u0000' }
        if (trimmed.isNotEmpty()) fields[field] = trimmed
    }

    fun build(): TagValues = TagValues(fields.toMap(), cover)
}

/** What happens to the picture inside a file. */
sealed interface CoverChange {
    data object Keep : CoverChange
    data object Remove : CoverChange
    data class Set(val art: CoverArt) : CoverChange
}

/** The changes to make: fields with their new text (empty removes the field), and the picture. */
data class TagChanges(
    val fields: Map<TagField, String> = emptyMap(),
    val cover: CoverChange = CoverChange.Keep,
) {
    val isEmpty: Boolean get() = fields.isEmpty() && cover == CoverChange.Keep

    companion object {
        /** Only what differs between what the file said and what was typed. */
        fun between(old: TagValues, new: TagValues): TagChanges {
            val changed = LinkedHashMap<TagField, String>()
            for (field in TagField.entries) {
                val before = old[field].trim()
                val after = if (field == TagField.LYRICS) new[field].trim() else new[field].trim().replace("\n", " ")
                if (before != after) changed[field] = after
            }
            val cover = if (old.cover != new.cover) new.cover?.let { CoverChange.Set(it) } ?: CoverChange.Remove else CoverChange.Keep
            return TagChanges(changed, cover)
        }

        /**
         * The number to write for a track or disc: what was typed, keeping the
         * total ("3/12") the file had when only the number was typed.
         */
        fun number(typed: String, keepingTotalOf: String?): String {
            val value = typed.trim()
            if (value.isEmpty() || value.contains("/")) return value
            val old = keepingTotalOf ?: return value
            val slash = old.indexOf('/')
            if (slash < 0) return value
            val total = old.substring(slash + 1).trim()
            return if (total.isEmpty()) value else "$value/$total"
        }

        /** "3/12" → (3, 12); "3" → (3, null). */
        fun numberAndTotal(text: String): Pair<Int?, Int?> {
            val parts = text.split("/", limit = 2).map { it.trim() }
            val number = parts.firstOrNull()?.toIntOrNull()
            val total = if (parts.size > 1) parts[1].toIntOrNull() else null
            return number to total
        }
    }
}

/** "3/12" → "3", for showing a track or disc number. */
fun leadingNumberText(text: String?): String? {
    if (text == null) return null
    val digits = text.trim().takeWhile { it.isDigit() }
    if (digits.isEmpty()) return null
    return digits.toLongOrNull()?.toString() ?: digits
}

/** ID3v1's numbered genres, which ID3v2 and MP4 can point at. */
object Genres {
    val names = listOf(
        "Blues", "Classic Rock", "Country", "Dance", "Disco", "Funk", "Grunge", "Hip-Hop", "Jazz", "Metal",
        "New Age", "Oldies", "Other", "Pop", "R&B", "Rap", "Reggae", "Rock", "Techno", "Industrial",
        "Alternative", "Ska", "Death Metal", "Pranks", "Soundtrack", "Euro-Techno", "Ambient", "Trip-Hop", "Vocal", "Jazz+Funk",
        "Fusion", "Trance", "Classical", "Instrumental", "Acid", "House", "Game", "Sound Clip", "Gospel", "Noise",
        "AlternRock", "Bass", "Soul", "Punk", "Space", "Meditative", "Instrumental Pop", "Instrumental Rock", "Ethnic", "Gothic",
        "Darkwave", "Techno-Industrial", "Electronic", "Pop-Folk", "Eurodance", "Dream", "Southern Rock", "Comedy", "Cult", "Gangsta",
        "Top 40", "Christian Rap", "Pop/Funk", "Jungle", "Native American", "Cabaret", "New Wave", "Psychadelic", "Rave", "Showtunes",
        "Trailer", "Lo-Fi", "Tribal", "Acid Punk", "Acid Jazz", "Polka", "Retro", "Musical", "Rock & Roll", "Hard Rock",
        "Folk", "Folk-Rock", "National Folk", "Swing", "Fast Fusion", "Bebob", "Latin", "Revival", "Celtic", "Bluegrass",
        "Avantgarde", "Gothic Rock", "Progressive Rock", "Psychedelic Rock", "Symphonic Rock", "Slow Rock", "Big Band", "Chorus", "Easy Listening", "Acoustic",
        "Humour", "Speech", "Chanson", "Opera", "Chamber Music", "Sonata", "Symphony", "Booty Bass", "Primus", "Porn Groove",
        "Satire", "Slow Jam", "Club", "Tango", "Samba", "Folklore", "Ballad", "Power Ballad", "Rhythmic Soul", "Freestyle",
        "Duet", "Punk Rock", "Drum Solo", "A capella", "Euro-House", "Dance Hall", "Goa", "Drum & Bass", "Club-House", "Hardcore",
        "Terror", "Indie", "BritPop", "Negerpunk", "Polsk Punk", "Beat", "Christian Gangsta Rap", "Heavy Metal", "Black Metal", "Crossover",
        "Contemporary Christian", "Christian Rock", "Merengue", "Salsa", "Thrash Metal", "Anime", "JPop", "Synthpop",
    )

    /** "(17)", "17" or "(17)Rock" → "Rock"; anything else as it is. */
    fun clean(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val match = Regex("^\\((\\d+)\\)(.*)$").find(text)
        if (match != null) {
            val rest = match.groupValues[2].trim()
            if (rest.isNotEmpty()) return rest
            return names.getOrNull(match.groupValues[1].toInt()) ?: text
        }
        text.toIntOrNull()?.let { return names.getOrNull(it) ?: text }
        return text
    }
}
