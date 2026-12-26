package app.kultr.core.connect

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.coroutineContext
import kotlin.random.Random

/*
 * Music straight from one device to the other, for when it can't be fetched
 * from a server: a WebRTC data channel, which finds a way between two
 * networks and is encrypted by itself. The two agree on it through their
 * visit's room.
 *
 * The device that wants to hear asks, over the channel:
 *   {"r":1,"id":"song","from":0,"f":["mp3","flac"]}    song `id` from byte `from`
 *   {"r":1,"stop":true}                                 no more of it
 * and the other one answers:
 *   {"r":1,"ok":true,"size":123,"type":"audio/mpeg"}    then binary messages: the
 *     number of the request (4 bytes, big-endian) and up to 16 KB of the file
 *   {"r":1,"end":true}
 *   {"r":1,"ok":false,"why":"missing"}
 */

/** What Kultr needs from WebRTC, so everything else can be tried out without it. */
interface DirectConnections {
    /** The end that wants to hear: a new connection with a channel for the music. Throws [IOException] where there is no WebRTC. */
    fun offer(events: DirectEvents): DirectConnection

    /** The end that has the music, for an offer that came in. */
    fun answer(offer: String, events: DirectEvents): DirectConnection
}

interface DirectConnection {
    val isOpen: Boolean

    /** Bytes that haven't left yet. */
    val waiting: Long

    /** The offer or the answer, with all of this device's addresses in it. Null when there is none. */
    suspend fun describe(): String?

    /** The other end's answer to the offer. */
    fun answered(answer: String)
    fun send(text: String)
    fun send(bytes: ByteArray)
    fun close()
}

/** What happens on a connection, on threads of its own. Every call but [DirectConnection.send] may be made from there. */
interface DirectEvents {
    fun onOpen() {}
    fun onText(text: String) {}
    fun onBytes(bytes: ByteArray) {}

    /** It failed, or the other end closed it. */
    fun onClosed() {}
}

/** A song's file, or the song converted: what is sent over a direct connection. [format] is its ending when that isn't the song's own. */
class SongSource(val size: Long, val type: String, val format: String? = null, val open: (from: Long) -> InputStream)

@Serializable
private class Wanted(val r: Int, val id: String? = null, val from: Long? = null, val f: List<String>? = null, val stop: Boolean? = null)

@Serializable
private class Answered(val r: Int, val ok: Boolean? = null, val size: Long? = null, val type: String? = null, val end: Boolean? = null, val why: String? = null)

private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

private const val CONNECT_MS = 12_000L
private const val PIECE = 16 * 1024
private const val HIGH_WATER = 1024 * 1024L

// ------------------------------------------------------------- wanting it --

/** The end that hears the music: asks for songs, and connects when it has to. */
internal class Taker(
    private val connections: DirectConnections?,
    private val scope: CoroutineScope,
    private val signal: (attempt: Int, offer: String) -> Unit,
) {
    interface Request {
        /** The file's size, or null and why there is none. */
        fun head(size: Long?, why: String?)
        fun piece(bytes: ByteArray, offset: Int)
        fun end(whole: Boolean)
    }

    private val lock = Any()
    private var connection: DirectConnection? = null
    private var attempt = 0
    private var opening: Deferred<Boolean>? = null
    private var count = 0
    private val requests = HashMap<Int, Request>()

    /** Sending waits for WebRTC's own threads, which may be waiting for whoever asks: it gets a thread for itself. */
    private val outbox = Dispatchers.Default.limitedParallelism(1)

    private val isOpen: Boolean get() = synchronized(lock) { connection }?.isOpen == true

    suspend fun connect(): Boolean {
        if (isOpen) return true
        val under = synchronized(lock) {
            opening?.takeIf { it.isActive } ?: scope.async { open() }.also { opening = it }
        }
        return under.await()
    }

    private suspend fun open(): Boolean {
        connections ?: return false
        close()
        val opened = CompletableDeferred<Boolean>()
        var made: DirectConnection? = null
        val events = object : DirectEvents {
            override fun onOpen() {
                opened.complete(true)
            }

            override fun onText(text: String) = read(text)
            override fun onBytes(bytes: ByteArray) = read(bytes)
            override fun onClosed() {
                opened.complete(false)
                made?.let(::close)
            }
        }
        // Not on the screen's thread: the first one has to start WebRTC up.
        val offer = withContext(Dispatchers.Default) {
            try {
                made = connections.offer(events)
            } catch (_: IOException) {
                return@withContext null
            }
            made.describe()
        }
        if (offer == null) {
            made?.close()
            return false
        }
        val mine = Random.nextInt(1, Int.MAX_VALUE)
        synchronized(lock) {
            connection = made
            attempt = mine
        }
        signal(mine, offer)
        val well = withTimeoutOrNull(CONNECT_MS) { opened.await() } == true
        if (!well) made?.let(::close)
        return well
    }

    /** The answer to the offer. */
    fun heard(attempt: Int, answer: String) {
        synchronized(lock) { connection.takeIf { this.attempt == attempt } }?.answered(answer)
    }

    /** Asks for a song from byte [from] on. What comes back stops it. */
    fun ask(id: String, from: Long, formats: List<String>, request: Request): () -> Unit {
        val (r, through) = synchronized(lock) { (++count).also { requests[it] = request } to connection }
        say(through, Wanted(r, id, from, formats))
        return { if (synchronized(lock) { requests.remove(r) != null }) say(through, Wanted(r, stop = true)) }
    }

    private fun say(through: DirectConnection?, wanted: Wanted) {
        scope.launch(outbox) { if (through?.isOpen == true) through.send(json.encodeToString(Wanted.serializer(), wanted)) }
    }

    private fun read(text: String) {
        val answer = runCatching { json.decodeFromString(Answered.serializer(), text) }.getOrNull() ?: return
        val request = synchronized(lock) {
            if (answer.end == true || answer.ok != true) requests.remove(answer.r) else requests[answer.r]
        } ?: return
        when {
            answer.end == true -> request.end(whole = true)
            answer.ok == true -> request.head(answer.size, null)
            else -> request.head(null, answer.why ?: "failed")
        }
    }

    private fun read(bytes: ByteArray) {
        if (bytes.size < 4) return
        val r = ByteBuffer.wrap(bytes).int
        synchronized(lock) { requests[r] }?.piece(bytes, 4)
    }

    private fun close(which: DirectConnection) {
        val waiting = synchronized(lock) {
            if (connection !== which) return@synchronized emptyList()
            connection = null
            requests.values.toList().also { requests.clear() }
        }
        which.close()
        waiting.forEach { it.end(whole = false) }
    }

    fun close() {
        synchronized(lock) { connection }?.let(::close)
    }
}

// -------------------------------------------------------------- giving it --

/** The end that has the music: answers offers and sends what is asked for. */
internal class Giver(
    private val connections: DirectConnections?,
    private val scope: CoroutineScope,
    private val signal: (attempt: Int, answer: String) -> Unit,
    /** The other end is connected, or isn't any more. */
    private val serving: (Boolean) -> Unit,
    /** The song [id] as one of these formats, or null when there is none to give. */
    private val source: suspend (id: String, formats: List<String>) -> SongSource?,
) {
    private val lock = Any()
    private var connection: DirectConnection? = null
    private val sending = HashMap<Int, Job>()

    suspend fun heard(attempt: Int, offer: String) {
        connections ?: return
        close()
        lateinit var made: DirectConnection
        val answer = withContext(Dispatchers.Default) {
            made = connections.answer(
                offer,
                object : DirectEvents {
                    override fun onOpen() = serving(true)
                    override fun onText(text: String) = asked(made, text)
                    override fun onClosed() = close(made)
                },
            )
            synchronized(lock) { connection = made }
            made.describe()
        }
        if (answer != null && synchronized(lock) { connection } === made) signal(attempt, answer) else close(made)
    }

    private fun asked(through: DirectConnection, text: String) {
        val wanted = runCatching { json.decodeFromString(Wanted.serializer(), text) }.getOrNull() ?: return
        if (wanted.stop == true) {
            synchronized(lock) { sending.remove(wanted.r) }?.cancel()
            return
        }
        val id = wanted.id ?: return
        val job = scope.launch(Dispatchers.IO) { send(through, wanted.r, id, wanted.from ?: 0, wanted.f.orEmpty()) }
        synchronized(lock) { if (job.isActive) sending[wanted.r] = job }
        job.invokeOnCompletion { synchronized(lock) { if (sending[wanted.r] === job) sending.remove(wanted.r) } }
    }

    private suspend fun send(through: DirectConnection, r: Int, id: String, wanted: Long, formats: List<String>) {
        fun tell(answer: Answered) {
            if (through.isOpen) through.send(json.encodeToString(Answered.serializer(), answer))
        }
        try {
            val file = source(id, formats) ?: return tell(Answered(r, ok = false, why = "missing"))
            val from = wanted.coerceIn(0, file.size)
            runInterruptible { file.open(from) }.use { stream ->
                tell(Answered(r, ok = true, size = file.size, type = file.type))
                val number = ByteBuffer.allocate(4).putInt(r).array()
                val buffer = ByteArray(PIECE)
                while (coroutineContext.isActive) {
                    val count = runInterruptible { stream.read(buffer) }
                    if (count < 0) break
                    // Not more on its way than the network takes.
                    while (through.isOpen && through.waiting > HIGH_WATER) delay(20)
                    if (!through.isOpen) return
                    through.send(number + buffer.copyOf(count))
                }
            }
            tell(Answered(r, end = true))
        } catch (err: CancellationException) {
            throw err
        } catch (_: Exception) {
            tell(Answered(r, ok = false, why = "failed"))
        }
    }

    private fun close(which: DirectConnection) {
        val jobs = synchronized(lock) {
            if (connection !== which) return@synchronized emptyList()
            connection = null
            sending.values.toList().also { sending.clear() }
        }
        jobs.forEach { it.cancel() }
        which.close()
        serving(synchronized(lock) { connection }?.isOpen == true)
    }

    fun close() {
        synchronized(lock) { connection }?.let(::close)
    }
}

// ------------------------------------------------------ a song on its way --

/** Why a song can't be had: `unreachable`, `missing`, `failed` or `gone`. */
class SongTrouble(val why: String) : IOException(why)

/**
 * A song coming in from the other device, kept in a file while it plays. It
 * is read like any file, from whichever thread: whoever wants a part of it
 * waits until it is there, and a jump ahead is fetched from that place on.
 */
internal class IncomingSong(
    private val taker: Taker,
    private val scope: CoroutineScope,
    private val folder: File,
    val id: String,
    private val formats: List<String>,
) {
    private class Fetch(var at: Long) {
        var stop: (() -> Unit)? = null
    }

    private class Reader(val from: Long)

    private val lock = ReentrantLock()
    private val news = lock.newCondition()
    private var size = 0L
    private var path: File? = null
    private var file: RandomAccessFile? = null

    /** The parts that are here, as from and to, in order. */
    private var have: List<Pair<Long, Long>> = emptyList()

    /** What is being fetched, and where its next bytes go. */
    private var job: Fetch? = null
    private var broken: String? = null
    private var failed = 0
    private var gone = false

    /** Who reads right now, the latest last: that one decides where to fetch from. */
    private val readers = ArrayList<Reader>()

    /** Not to be had, or let go of. */
    val dead: Boolean get() = lock.withLock { gone || (broken != null && job == null) }

    /** Waits for the song's size. Throws [SongTrouble] when it can't be had. */
    fun open(): Long = lock.withLock {
        if (size == 0L && job == null && broken == null) fetch(0)
        while (size == 0L) {
            broken?.let { throw SongTrouble(it) }
            if (gone) throw SongTrouble("gone")
            news.await()
        }
        size
    }

    /** At least one byte from [from] on, or -1 at the end. Waits for it. */
    fun read(from: Long, buffer: ByteArray, offset: Int, length: Int): Int = lock.withLock {
        if (size in 1..from) return -1
        val place = Reader(from)
        readers += place
        var again = false
        try {
            while (true) {
                if (gone) throw SongTrouble("gone")
                val count = minOf(length.toLong(), end(from) - from).toInt()
                val here = file
                if (count > 0 && here != null) {
                    here.seek(from)
                    here.readFully(buffer, offset, count)
                    return count
                }
                val under = job
                val why = broken
                if (why != null && under == null) {
                    // One more go: the two may have found each other again.
                    if (again) throw SongTrouble(why)
                    again = true
                    broken = null
                    fetch(from)
                } else if (readers.last() === place && (under == null || from < under.at || from > under.at + LEAP)) {
                    fetch(from)
                }
                news.await()
            }
            @Suppress("UNREACHABLE_CODE")
            -1
        } finally {
            readers -= place
            // Someone else may have waited for a turn.
            if (readers.isNotEmpty()) news.signalAll()
        }
    }

    private fun fetch(from: Long) {
        job?.stop?.invoke()
        val mine = Fetch(from)
        job = mine
        scope.launch {
            val connected = taker.connect()
            lock.withLock {
                if (job !== mine) return@launch
                if (!connected) return@launch fail("unreachable")
                mine.stop = taker.ask(id, from, formats, listener(mine, from))
            }
        }
    }

    private fun listener(mine: Fetch, from: Long) = object : Taker.Request {
        override fun head(size: Long?, why: String?): Unit = lock.withLock {
            if (job !== mine) return
            when {
                size == null || size !in 1..LARGEST -> fail(why ?: "failed")
                this@IncomingSong.size == 0L -> begin(size)
                // Not the file it was a moment ago.
                this@IncomingSong.size != size -> fail("failed")
            }
        }

        override fun piece(bytes: ByteArray, offset: Int) = lock.withLock { if (job === mine) arrived(mine, bytes, offset) }

        override fun end(whole: Boolean): Unit = lock.withLock {
            if (job !== mine) return
            job = null
            val next = gap()
            if (next != null) {
                // Cut off: again from where it stopped, a few times.
                if (if (whole) next != from else ++failed < TRIES) fetch(next) else fail("failed")
            }
            news.signalAll()
        }
    }

    private fun begin(whole: Long) {
        try {
            folder.mkdirs()
            val made = File.createTempFile("song", null, folder)
            path = made
            file = RandomAccessFile(made, "rw")
            size = whole
        } catch (_: IOException) {
            fail("failed")
        }
        news.signalAll()
    }

    private fun fail(why: String) {
        job = null
        broken = why
        news.signalAll()
    }

    private fun arrived(mine: Fetch, bytes: ByteArray, offset: Int) {
        val out = file ?: return
        failed = 0
        val from = mine.at
        val count = minOf(size - from, (bytes.size - offset).toLong()).toInt()
        if (count <= 0) return
        try {
            out.seek(from)
            out.write(bytes, offset, count)
        } catch (_: IOException) {
            // No room left on the device.
            mine.stop?.invoke()
            return fail("failed")
        }
        val to = from + count
        mine.at = to
        have = joined(have, from to to)
        news.signalAll()
        // What follows is here already: go on where something is missing.
        if (end(to) - to > LEAP / 4) {
            val next = gap()
            if (next != null) {
                fetch(next)
            } else {
                mine.stop?.invoke()
                job = null
            }
        }
    }

    /** The next place something is missing, after where it is being read if there is one. */
    private fun gap(): Long? {
        if (size == 0L) return 0
        val after = end(readers.lastOrNull()?.from ?: 0)
        if (after < size) return after
        return end(0).takeIf { it < size }
    }

    /** How far the part that contains [from] reaches; [from] itself when nothing is there. */
    private fun end(from: Long): Long = have.firstOrNull { from >= it.first && from < it.second }?.second ?: from

    fun close() = lock.withLock {
        gone = true
        job?.stop?.invoke()
        job = null
        runCatching { file?.close() }
        path?.delete()
        file = null
        news.signalAll()
    }

    internal companion object {
        /** How far ahead of what is arriving a reader may be before the song is asked for from there. */
        const val LEAP = 512 * 1024L
        const val TRIES = 5

        /** No song is larger than that, whatever the other end says. */
        const val LARGEST = 1024L * 1024 * 1024

        fun joined(parts: List<Pair<Long, Long>>, more: Pair<Long, Long>): List<Pair<Long, Long>> {
            val out = ArrayList<Pair<Long, Long>>(parts.size + 1)
            for (part in (parts + more).sortedBy { it.first }) {
                val last = out.lastOrNull()
                if (last != null && part.first <= last.second) out[out.size - 1] = last.first to maxOf(last.second, part.second) else out += part
            }
            return out
        }
    }
}
