package app.kultr.core.connect

import app.kultr.core.api.Song
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What the devices tell each other. The full description, shared with Kultr
 * on the web and for iOS, is docs/KONNEKT.md in the Kultr repository.
 */
object ConnectProtocol {
    const val VERSION = 1

    /** Songs that travel at once: what was played last and what is up next. */
    const val WINDOW = 500
    private const val BEFORE = 50

    /** The part of a long queue around the current track. */
    fun windowOf(total: Int, index: Int): IntRange {
        if (total <= WINDOW) return 0 until total
        val from = max(0, min(index - BEFORE, total - WINDOW))
        return from until from + WINDOW
    }

    /** Where the song with [id] is now: at [index] if it still is, else the nearest one with that id. */
    fun placeOf(id: String, index: Int, queue: List<String>): Int? =
        if (queue.getOrNull(index) == id) index else queue.indices.filter { queue[it] == id }.minByOrNull { abs(it - index) }

    /**
     * Finds the songs in this device's library. With [sameLibrary] (both
     * signed in to one Navidrome account) an id is enough, even for a song
     * the copy here hasn't heard of yet. Otherwise ids mean nothing by
     * themselves: the song has to have the same title, or is looked for by
     * title and artist. Null where this device doesn't have it.
     */
    suspend fun findSongs(
        refs: List<SongRef>,
        sameLibrary: Boolean,
        byId: Map<String, Song>,
        everything: suspend () -> List<Song>,
    ): List<Song?> {
        var byName: Map<String, List<Song>>? = null
        return refs.map { ref ->
            val own = byId[ref.id]
            when {
                ref.st != null -> ref.toSong()
                // Somebody else's, playing on a device of one's own: only that one has it.
                Visiting.isVisiting(ref.id) -> null
                own != null && (sameLibrary || plain(own.title) == plain(ref.t)) -> own
                sameLibrary -> ref.toSong()
                else -> {
                    val names = byName ?: everything().groupBy { name(it.title, it.artist) }.also { byName = it }
                    // The same song can be on several albums: the same album first, then the closest length.
                    names[name(ref.t, ref.a)]?.minByOrNull { song ->
                        (if (plain(song.album) == plain(ref.al)) 0.0 else 1000.0) + abs((song.duration ?: 0) - (ref.d ?: 0.0))
                    }
                }
            }
        }
    }

    private val spaces = Regex("\\s+")

    private fun plain(text: String?): String = Normalizer.normalize(text.orEmpty(), Normalizer.Form.NFKC).lowercase().trim().replace(spaces, " ")

    private fun name(title: String?, artist: String?): String = "${plain(title)}\n${plain(artist)}"
}

/** A song as it travels: enough to find it in the other device's library, or to play it without. */
@Serializable
data class SongRef(
    val id: String,
    /** Title, artist, album, seconds. */
    val t: String,
    val a: String? = null,
    val al: String? = null,
    val d: Double? = null,
    /** Cover, album and artist ids, and the file's format. */
    val c: String? = null,
    val ai: String? = null,
    val ri: String? = null,
    val sf: String? = null,
    /** Internet radio: the stream's own address. */
    val st: String? = null,
    /** Added by Karousel. */
    val k: Boolean? = null,
    /** On a visit: the song's address for the time of the visit, after the order's `b`. */
    val u: String? = null,
    /** On a visit: this song belongs to the device that hears this, not to the one that says it. */
    val v: Boolean? = null,
) {
    internal val isFine: Boolean get() = st == null || st.startsWith("https://", ignoreCase = true) || st.startsWith("http://", ignoreCase = true)

    /** A song made from what travelled, for a library that doesn't have it (yet). */
    fun toSong(): Song = Song(
        id = id, title = t, album = al, artist = a, albumId = ai, artistId = ri, coverArt = c, suffix = sf,
        duration = d?.roundToInt(), kultrStreamUrl = st,
    )

    /** The same with only its name, for a song that isn't in this library: covers and pages wouldn't open. */
    fun toStranger(): Song = Song(id = id, title = t, album = al, artist = a, duration = d?.roundToInt(), kultrStreamUrl = st)

    companion object {
        fun of(song: Song, karousel: Boolean = false) = SongRef(
            id = song.id, t = song.title, a = song.artist, al = song.album, d = song.duration?.toDouble(), c = song.coverArt,
            ai = song.albumId, ri = song.artistId, sf = song.suffix, st = song.kultrStreamUrl, k = if (karousel) true else null,
        )

        /**
         * A song of this device, or one it got from the visit [visit], as that
         * visit's other device knows it. Its own cover and artist pages mean
         * nothing there; the album does, for asking for its cover only once.
         */
        fun onVisit(song: Song, visit: String, karousel: Boolean = false): SongRef {
            val ref = of(song, karousel).copy(c = null, ri = null)
            val from = song.kultrVisit
            return when {
                from?.visit == visit -> ref.copy(id = from.id, v = true)
                soundsLikeAlac(song) -> ref.copy(sf = "alac")
                else -> ref
            }
        }

        /** Apple Lossless hides in the same files as AAC, and few devices play it. Nobody makes AAC with a bitrate like that. */
        private fun soundsLikeAlac(song: Song) = song.suffix?.lowercase() in setOf("m4a", "mp4") && (song.bitRate ?: 0) > 500
    }

    /**
     * What came along with an order on [visit], as a song to be played from
     * there. [base] is what the addresses in that order begin with, [cover]
     * the song whose cover stands for the whole album.
     */
    fun toVisitor(visit: String, base: String?, cover: String = id): Song {
        val link = u?.let { base.orEmpty() + it }?.takeIf(Visiting::isShared)
        return Song(
            id = "${Visiting.PREFIX}$visit:$id", title = t, album = al, artist = a, suffix = sf, duration = d?.roundToInt(), kultrStreamUrl = st,
            coverArt = if (st == null) "${Visiting.COVER}$visit:$cover" else null, kultrVisit = Visiting(visit, id, ai, link),
        )
    }
}

/** Where a song comes from that belongs to the other device of a visit. */
@Serializable
data class Visiting(
    val visit: String,
    /** Its id over there. */
    val id: String,
    val album: String? = null,
    /** An address on its server that works without a login. */
    val link: String? = null,
) {
    companion object {
        /** Songs that belong to the other device of a visit have ids of their own here, so none is taken for one of this library. */
        const val PREFIX = "konnekt:"

        /** And so do their covers: `konnekt-cover:<visit>:<song>`. */
        const val COVER = "konnekt-cover:"

        fun isVisiting(id: String): Boolean = id.startsWith(PREFIX)

        /** The visit and the song a cover's id stands for, or null when it isn't a visitor's. */
        fun coverOf(id: String?): Pair<String, String>? {
            val (visit, song) = id?.takeIf { it.startsWith(COVER) }?.removePrefix(COVER)?.split(':', limit = 2)?.takeIf { it.size == 2 } ?: return null
            return visit to song
        }

        private val shared = Regex("https?://[^/?#\\s]+(?:/[^?#\\s]*)?/share/s/[\\w-]+\\.[\\w-]+\\.[\\w-]+", RegexOption.IGNORE_CASE)

        /** The only addresses taken from somebody else: songs in a share link of Navidrome. */
        fun isShared(link: String): Boolean = shared.matches(link)

        /** The id by which the other device of [visit] (null: a device of one's own) knows [song]. */
        fun wireId(song: Song, visit: String?): String = song.kultrVisit?.takeIf { visit != null && it.visit == visit }?.id ?: song.id
    }
}

/** Songs ready to travel; [base] is what the addresses in them begin with, on a visit. */
class Packed(val refs: List<SongRef>, val base: String? = null)

/** What a signed-in device hands to a new one: everything it needs to sign in to the same server. */
@Serializable
data class PassedLogin(
    /** The server's address, with http or https. */
    val url: String,
    val user: String,
    val pass: String,
    /** `plain` when the server takes no tokens. */
    val auth: String? = null,
    /** What the person calls the server. */
    val name: String? = null,
) {
    fun toJson(): ByteArray = ConnectMessage.json.encodeToString(serializer(), this).toByteArray()

    companion object {
        private val address = Regex("https?://[^/\\s]+\\S*", RegexOption.IGNORE_CASE)

        /** The login that was in a box, or null when that isn't one. */
        fun read(bytes: ByteArray): PassedLogin? {
            val login = runCatching { ConnectMessage.json.decodeFromString(serializer(), String(bytes)) }.getOrNull() ?: return null
            if (login.user.isEmpty() || !address.matches(login.url)) return null
            return login.copy(auth = if (login.auth == "plain") "plain" else "token", name = login.name?.take(100)?.ifEmpty { null })
        }
    }
}

/**
 * One message of any kind. Every message has its kind [k], the sender's
 * session [s] and a number [n] that only goes up; the rest depends on the
 * kind, and [isComplete] says whether all of it is there.
 */
@Serializable
data class ConnectMessage(
    val k: String,
    val s: String = "",
    val n: Int = 0,

    // hello, ask
    val v: Int? = null,
    /** The device; in an order, the song expected at [i]. */
    val id: String? = null,
    val name: String? = null,
    val os: String? = null,
    /** The public key of this session, or of whoever made [box]. */
    val pub: String? = null,
    /** `n`: found through the Navidrome account, so ids mean the same on both. */
    val lib: String? = null,
    val ask: Boolean? = null,

    // state, queue
    /** `playing`, `paused`, `loading` or `idle`. */
    val p: String? = null,
    val i: Int? = null,
    val total: Int? = null,
    /** Position and length in milliseconds. */
    val pos: Double? = null,
    val dur: Double? = null,
    /** 0 to 100, or absent when that device can't change it. */
    val vol: Double? = null,
    val shuffle: Boolean? = null,
    val karousel: Boolean? = null,
    /** `off`, `all` or `one`. */
    val repeat: String? = null,
    val src: String? = null,
    val song: SongRef? = null,
    /** Where in the whole queue [songs] begins. */
    val from: Int? = null,
    val songs: List<SongRef>? = null,

    // watch
    val on: Boolean? = null,

    // cmd, done, moved, removed, allow, deny, login, used
    /** The session (cmd, done) or device (the others) it is meant for. */
    val to: String? = null,
    val c: Int? = null,
    @SerialName("do") val order: String? = null,
    val dest: Int? = null,
    val at: String? = null,
    val play: Boolean? = null,
    val ok: Boolean? = null,
    val missing: Int? = null,
    val why: String? = null,
    val box: String? = null,

    // ask, check, allow, deny
    // on a visit: orders with songs; pic; rtc
    /** What the addresses in [songs] begin with. */
    val b: String? = null,
    /** A small JPEG as base64url. */
    val d: String? = null,
    /** What WebRTC wants the other end to know: an offer here, or the answer to it in [a]. [c] says which attempt it is. */
    val o: String? = null,

    /** Which question to be let in it is about. Absent from Kultr up to 2.5, which can't be let in any more. */
    val q: String? = null,
    /** The 16 random bytes [q] was made from, shown together with [pub] once a linked device has answered. */
    val r: String? = null,
    /** When the answer was given, and the answer: 32 bytes only the group's devices can work out. */
    val t: Long? = null,
    val a: String? = null,
) {
    fun toJson(): String = json.encodeToString(serializer(), this)

    /** Only linked devices can make a message, but a newer Kultr may say things this one doesn't know. */
    val isComplete: Boolean
        get() {
            if (s.isEmpty()) return false
            val songsFit = songs != null && songs.size <= ConnectProtocol.WINDOW && songs.all { it.isFine }
            return when (k) {
                "hello" -> id != null && name != null && os != null && pub != null
                "ask" -> id != null && name != null && os != null && when {
                    q == null -> pub != null
                    else -> isKey(q, 43) && (pub == null || (isKey(r, 22) && t != null))
                }
                "check" -> to != null && isKey(q, 43) && isKey(a, 43) && t != null
                "state" -> p != null && repeat != null && src != null && i != null && total != null && pos != null && dur != null && song?.isFine != false
                "queue" -> from != null && total != null && i != null && songsFit
                "watch" -> on != null
                "done" -> to != null && c != null && ok != null
                "moved" -> to != null && pub != null && box != null
                "allow" -> to != null && q != null && pub != null && box != null
                "removed" -> to != null
                "bye", "nap" -> true
                "art", "pic" -> id != null
                "rtc" -> to != null && c != null && (o != null || a != null)
                "knock" -> id != null && name != null && os != null && isKey(pub, 87)
                "welcome" -> to != null && id != null && name != null && os != null && isKey(pub, 87)
                // Without a box: the person there said no.
                "login" -> to != null
                "used" -> to != null && ok != null
                "deny" -> to != null && q != null
                "cmd" -> to != null && c != null && when (order) {
                    null -> false
                    "seek" -> pos != null
                    "volume" -> vol != null
                    "jump", "remove" -> i != null && id != null
                    "move" -> i != null && dest != null && id != null
                    "add" -> at != null && songsFit
                    "start" -> i != null && src != null && songsFit
                    "load" -> i != null && pos != null && src != null && repeat != null && songsFit
                    else -> true
                }
                else -> false
            }
        }

    private fun isKey(text: String?, letters: Int) = text != null && text.length == letters && text.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }

    companion object {
        // Nulls stay out; what a newer Kultr adds is skipped.
        internal val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

        fun read(text: String): ConnectMessage? =
            runCatching { json.decodeFromString(serializer(), text) }.getOrNull()?.takeIf { it.isComplete }

        // ------------------------------------------------------------ orders --

        /** An order without anything more to say: play, pause, next, previous, mix, shuffle, repeat, clear; and give, on a visit. */
        fun order(what: String) = ConnectMessage("cmd", order = what)

        fun seek(positionMs: Long) = ConnectMessage("cmd", order = "seek", pos = positionMs.toDouble())

        fun volume(percent: Int) = ConnectMessage("cmd", order = "volume", vol = percent.toDouble())

        /** Places in the queue come with the song's id: when it has moved since, that song is looked for. */
        fun jump(index: Int, id: String) = ConnectMessage("cmd", order = "jump", i = index, id = id)

        fun remove(index: Int, id: String) = ConnectMessage("cmd", order = "remove", i = index, id = id)

        fun move(index: Int, id: String, dest: Int) = ConnectMessage("cmd", order = "move", i = index, id = id, dest = dest)

        fun add(songs: Packed, next: Boolean) =
            ConnectMessage("cmd", order = "add", songs = songs.refs, b = songs.base, at = if (next) "next" else "end")

        /** Play these as if picked on that device. */
        fun start(songs: Packed, index: Int, source: String) =
            ConnectMessage("cmd", order = "start", songs = songs.refs, b = songs.base, i = index, src = source)

        /** Take over a queue as it is, order, place and all. */
        fun load(songs: Packed, index: Int, positionMs: Long, play: Boolean, source: String, repeat: String) = ConnectMessage(
            "cmd", order = "load", songs = songs.refs, b = songs.base, i = index, pos = positionMs.toDouble(), play = play, src = source, repeat = repeat,
        )
    }
}
