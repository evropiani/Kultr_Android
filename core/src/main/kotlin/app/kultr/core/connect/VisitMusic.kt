package app.kultr.core.connect

import app.kultr.core.api.Song
import app.kultr.core.api.SubsonicClient
import app.kultr.core.util.t
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * How music gets to the other device of a visit, which isn't signed in to
 * this library, and from there to here. First choice: addresses on the server
 * that work without a login (Navidrome's share links), made for the queue
 * that is sent over, good for a day and taken back when the visit ends. When
 * the server doesn't allow them or can't be reached from there, and for music
 * that is on a device only, the song goes straight from one device to the
 * other (Direct.kt).
 */
internal class VisitMusic(
    private val visit: Visit,
    private val host: DevicesHost,
    private val scope: CoroutineScope,
    signal: (ConnectMessage) -> Unit,
    /** Share links were made on this library's server. */
    private val made: (library: String, share: String) -> Unit,
    /** The other device gets music straight from this one, or not any more. */
    serving: (Boolean) -> Unit,
) {
    private val taker = Taker(host.direct, scope) { attempt, offer -> signal(ConnectMessage("rtc", c = attempt, o = offer)) }
    private val giver = Giver(host.direct, scope, { attempt, answer -> signal(ConnectMessage("rtc", c = attempt, a = answer)) }, serving, ::give)

    /** This device's songs the other one knows of, and so may ask for. */
    private val offered = ConcurrentHashMap<String, Song>()

    suspend fun heard(message: ConnectMessage) {
        val attempt = message.c ?: return
        try {
            if (message.o != null) giver.heard(attempt, message.o) else message.a?.let { taker.heard(attempt, it) }
        } catch (err: CancellationException) {
            throw err
        } catch (_: Exception) {
            // An offer WebRTC can't make sense of: the other end gives up by itself.
        }
    }

    fun close() {
        taker.close()
        giver.close()
        synchronized(songs) { songs.toList().also { songs.clear() } }.forEach { it.close() }
        synchronized(converted) { converted.toList().also { converted.clear() } }.forEach { it.delete() }
    }

    // ---------------------------------------------------------- sending --

    /** [song] as the other device hears of it. It may ask for the ones it heard of. */
    fun ref(song: Song, karousel: Boolean = false): SongRef {
        if (!song.isForeign) offered[song.id] = song
        return SongRef.onVisit(song, visit.id, karousel)
    }

    fun offeredSong(id: String): Song? = offered[id]

    /** Songs to be played over there, with addresses for the ones that can have one. */
    suspend fun pack(songs: List<QueuedSong>): Packed {
        val refs = songs.map { ref(it.song, it.karousel) }
        val wanted = songs.map { it.song }.filter { !it.isForeign }.map { it.id }.distinct()
        val links = withTimeoutOrNull(LINKS_WAIT_MS) { linksFor(wanted) }.orEmpty()
        val base = links.values.firstOrNull()?.substringBeforeLast('/')?.plus("/") ?: return Packed(refs)
        return Packed(refs.map { ref -> links[ref.id]?.takeIf { ref.v != true && it.startsWith(base) }?.let { ref.copy(u = it.removePrefix(base)) } ?: ref }, base)
    }

    private class Link(val url: String, val until: Long)

    /** Addresses made so far, by library and song. */
    private val links = ConcurrentHashMap<String, Link>()

    private suspend fun linksFor(ids: List<String>): Map<String, String> {
        val library = host.library?.takeIf { !it.local } ?: return emptyMap()
        val client = library.client ?: return emptyMap()
        fun known(id: String) = links["${library.id}:$id"]?.takeIf { it.until > System.currentTimeMillis() }?.url
        val missing = ids.filter { known(it) == null }
        coroutineScope {
            missing.chunked(IN_A_SHARE).map { part ->
                async {
                    try {
                        val expires = System.currentTimeMillis() + LINK_LIFE_MS
                        val share = client.createShare(part, "Konnekt · ${visit.peer.name}", expires) ?: return@async
                        made(library.id, share.id)
                        for ((id, url) in addressesIn(client.sharePlaylist(share.id), client.baseUrl)) {
                            // Not to the last minute: a long queue plays on for a while.
                            links["${library.id}:$id"] = Link(url, expires - LINK_LIFE_MS / 2)
                        }
                    } catch (err: CancellationException) {
                        throw err
                    } catch (_: Exception) {
                        // No share links from this server: the music goes directly.
                    }
                }
            }.awaitAll()
        }
        return ids.mapNotNull { id -> known(id)?.let { id to it } }.toMap()
    }

    // ---------------------------------------------------------- hearing --

    private val songs = ArrayList<IncomingSong>()

    /** Servers that can't be reached from here, and until when that is believed. */
    private val away = ConcurrentHashMap<String, Long>()

    /** Addresses that were tried a moment ago and work. */
    private val fine = ConcurrentHashMap<String, Long>()

    /** Songs whose address the player got nowhere with. */
    private val useless = ConcurrentHashMap.newKeySet<String>()

    /** [song]'s address, if it works from here; the player on this device can also do without a conversion then. Blocks. */
    fun address(song: Song): String? {
        val from = song.kultrVisit ?: return null
        val link = from.link ?: return null
        val suffix = song.suffix?.lowercase()
        return link.takeIf { (suffix.isNullOrEmpty() || suffix in host.formats) && from.id !in useless && works(link) }
    }

    fun addressFailed(song: Song) {
        song.kultrVisit?.let { useless += it.id }
    }

    /** The song straight from the other device. */
    fun incoming(id: String): IncomingSong = synchronized(songs) {
        songs.firstOrNull { it.id == id && !it.dead } ?: IncomingSong(taker, scope, host.folder, id, host.formats).also { song ->
            songs += song
            while (songs.size > KEPT) songs.removeAt(0).close()
        }
    }

    /** Whether a song can be had right now, one way or the other. */
    suspend fun reach(song: Song): Boolean = try {
        runInterruptible(Dispatchers.IO) { address(song) != null || incoming(song.kultrVisit!!.id).open() > 0 }
    } catch (_: SongTrouble) {
        false
    }

    private val quick: OkHttpClient by lazy { host.http.newBuilder().callTimeout(LINK_TEST_MS, TimeUnit.MILLISECONDS).build() }

    private fun works(link: String): Boolean {
        val url = link.toHttpUrlOrNull() ?: return false
        val server = "${url.scheme}://${url.host}:${url.port}"
        val now = System.currentTimeMillis()
        if ((away[server] ?: 0) > now) return false
        if ((fine[link] ?: 0) > now) return true
        return try {
            val works = quick.newCall(Request.Builder().url(url).header("Range", "bytes=0-1").build()).execute().use { it.isSuccessful && isMusic(it.header("Content-Type")) }
            if (works) fine[link] = now + FINE_FOR_MS
            works
        } catch (err: IOException) {
            // The player has moved on, which says nothing about the server.
            if (Thread.currentThread().isInterrupted) throw err
            away[server] = now + BAD_FOR_MS
            false
        }
    }

    // ----------------------------------------------------------- giving --

    private var lately: List<Pair<String, Deferred<SongSource?>>> = emptyList()
    private val converted = ArrayList<File>()

    /** A song the other device asks for: only one it has heard of from here. */
    private suspend fun give(id: String, wanted: List<String>): SongSource? {
        val song = offered[id] ?: return null
        val suffix = SongRef.onVisit(song, visit.id).sf.orEmpty().lowercase()
        val asIs = suffix.isEmpty() || wanted.isEmpty() || suffix in wanted
        // A downloaded copy may be of another kind than the song on the server.
        host.fileOf(song)?.let { file ->
            // The same kind as there: what the song says about itself knows Apple Lossless from AAC, a file's name doesn't.
            val same = file.format == null || file.format == song.suffix?.lowercase()
            val fits = if (same) asIs else wanted.isEmpty() || file.format in wanted
            if (fits) return file
        }
        val key = "$id:$asIs"
        val source = synchronized(converted) {
            lately.firstOrNull { it.first == key }?.second ?: scope.async(Dispatchers.IO) { runCatching { open(song, suffix, asIs) }.getOrElse { if (it is CancellationException) throw it else null } }
                .also { lately = lately.takeLast(1) + (key to it) }
        }
        return source.await().also { if (it == null) synchronized(converted) { lately = lately.filter { entry -> entry.second !== source } } }
    }

    /** The song from this device's own server: as it is there, or as MP3 when the other end can't play the file ([asIs] false). */
    private suspend fun open(song: Song, suffix: String, asIs: Boolean): SongSource? {
        val library = host.library?.takeIf { !it.local } ?: return null
        val client = library.client ?: return null
        val limit = host.streamLimit
        if (asIs && limit == 0 && (song.size ?: 0) > 0) {
            val url = client.streamUrl(song.id, format = "raw")
            return SongSource(song.size!!, "audio/$suffix") { from -> stream(url, from) }
        }
        // Converted by the server, whose size nobody knows before it is done.
        return runInterruptible {
            host.folder.mkdirs()
            val file = File.createTempFile("given", null, host.folder)
            synchronized(converted) {
                converted += file
                while (converted.size > KEPT) converted.removeAt(0).delete()
            }
            stream(client.streamUrl(song.id, limit.takeIf { it > 0 } ?: 320, "mp3"), 0).use { from -> file.outputStream().use(from::copyTo) }
            SongSource(file.length(), "audio/mpeg") { from -> FileInputStream(file).also { it.channel.position(from) } }
        }
    }

    private fun stream(url: String, from: Long): InputStream {
        val request = Request.Builder().url(url).apply { if (from > 0) header("Range", "bytes=$from-") }.build()
        val response = host.http.newCall(request).execute()
        if (!response.isSuccessful || (from > 0 && response.code != 206) || !isMusic(response.header("Content-Type"))) {
            response.close()
            throw IOException("HTTP ${response.code}")
        }
        return response.body.byteStream()
    }

    internal companion object {
        /** Most servers and what is in front of them take an address this long: about 36 letters for each song. */
        const val IN_A_SHARE = 100
        const val LINK_LIFE_MS = 24 * 60 * 60_000L
        const val LINKS_WAIT_MS = 10_000L
        const val LINK_TEST_MS = 4_000L
        const val FINE_FOR_MS = 60_000L
        const val BAD_FOR_MS = 5 * 60_000L

        /** Songs that are kept while they may still be played: the last, this and the next one. */
        const val KEPT = 3

        /** A server that refuses says so in a text, often with "200 OK". */
        fun isMusic(type: String?): Boolean = type == null || !Regex("json|xml|html|text", RegexOption.IGNORE_CASE).containsMatchIn(type)

        private val address = Regex("(\\S*)/share/s/([\\w-]+\\.([\\w-]+)\\.[\\w-]+)")

        /** The songs' own addresses in a share: Navidrome lists them as a playlist, and each says in its token which song it is. */
        fun addressesIn(playlist: String, server: String): Map<String, String> = playlist.lines().mapNotNull { line ->
            val (given, token, claims) = address.matchEntire(line.trim())?.destructured ?: return@mapNotNull null
            val id = runCatching { ConnectMessage.json.parseToJsonElement(String(ConnectCrypto.bytes(claims)!!)).jsonObject["id"]!!.jsonPrimitive.content }.getOrNull()
            id?.let { it to "${publicBase(server, given)}/share/s/$token" }
        }.toMap()

        /**
         * Where the other device finds the server: at the address the server
         * gives for sharing, unless that is one only this network knows (or
         * plain http where Kultr itself uses https), as with a proxy in front
         * that isn't set up for it. Then at the one Kultr uses.
         */
        fun publicBase(mine: String, given: String): String {
            val own = mine.toHttpUrlOrNull() ?: return mine
            val other = given.toHttpUrlOrNull() ?: return mine
            val same = own.host == other.host && own.port == other.port
            return if (same || isPrivate(other.host) || (own.isHttps && !other.isHttps)) mine.trimEnd('/') else given
        }

        private val inHouse = Regex("^(localhost|127\\.|10\\.|192\\.168\\.|169\\.254\\.|172\\.(1[6-9]|2\\d|3[01])\\.|100\\.(6[4-9]|[7-9]\\d|1[01]\\d|12[0-7])\\.|0\\.0\\.0\\.0).*")

        fun isPrivate(host: String): Boolean =
            inHouse.matches(host) || ':' in host || '.' !in host || Regex(".*\\.(local|lan|home|internal)$").matches(host)

        /** Takes back share links nobody needs any more. Gives the ones that are left to do later. */
        suspend fun takeBack(client: SubsonicClient, shares: List<String>): List<String> {
            shares.forEachIndexed { at, id ->
                try {
                    client.deleteShare(id)
                } catch (err: CancellationException) {
                    throw err
                } catch (_: IOException) {
                    // A server that is away gets another go later.
                    return shares.drop(at)
                } catch (_: Exception) {
                    // Not there any more is fine too.
                }
            }
            return emptyList()
        }
    }
}

/**
 * A song of somebody else's for the player here, from [address] or, without
 * one, piece by piece from the device it is on. Everything but [addressFailed]
 * waits for the network: not for the screen's thread.
 */
class VisitorSong internal constructor(private val visit: Visit, private val song: Song) {
    private val incoming by lazy { visit.music.incoming(song.kultrVisit!!.id) }

    /** Where the song can be streamed from right now, or null: then [open] and [read] it. */
    fun address(): String? = visit.music.address(song)

    /** The player couldn't do anything with it. */
    fun addressFailed() = visit.music.addressFailed(song)

    /** The song's size. Throws [SongTrouble] when it can't be had. */
    fun open(): Long = incoming.open()

    /** At least one byte from [from] on, or -1 at the end. */
    fun read(from: Long, buffer: ByteArray, offset: Int, length: Int): Int = incoming.read(from, buffer, offset, length)

    /** What to tell the person about it. */
    fun explain(trouble: SongTrouble): String = when {
        visit.over || trouble.why == "gone" -> ENDED()
        trouble.why == "unreachable" -> t("No way to %@ right now: its server can’t be reached from here, and neither can the device itself.", visit.peer.name)
        else -> t("%@ couldn’t send this song.", visit.peer.name)
    }

    companion object {
        val ENDED = { t("This song was on a device that isn’t connected any more.") }
    }
}
