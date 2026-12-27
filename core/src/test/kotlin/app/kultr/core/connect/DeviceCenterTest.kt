package app.kultr.core.connect

import app.kultr.core.api.Credentials
import app.kultr.core.api.Song
import app.kultr.core.api.SubsonicClient
import app.kultr.core.engine.RepeatMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.addJsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** A messenger and a Navidrome account in one, as small as they get: rooms pass messages on, playlists keep their comments. */
private class PretendServers : Dispatcher() {
    private class Peer(val room: String, val name: String, val socket: WebSocket)

    private val peers = ArrayList<Peer>()
    private var count = 0
    val playlists = LinkedHashMap<String, JsonObject>()

    /** While off, Navidrome only gives errors. */
    @Volatile
    var answers = true

    /** Everything the messenger saw, which has to be sealed. */
    val passed = ArrayList<String>()

    /** Share links, with the songs in them. */
    val shares = ConcurrentHashMap<String, List<String>>()
    private var shareCount = 0

    /** False on a server whose owner switched share links off. */
    @Volatile
    var shareable = true

    /** While on, messages wait here instead of being passed on. */
    private var held: ArrayList<() -> Unit>? = null

    fun hold(on: Boolean) = synchronized(peers) {
        held?.forEach { it() }
        held = if (on) ArrayList() else null
    }

    override fun dispatch(request: RecordedRequest): MockResponse {
        val room = request.url.encodedPath.substringAfter("/v1/room/", "")
        return when {
            room.isNotEmpty() -> MockResponse.Builder().webSocketUpgrade(listener(room)).build()
            "/share/" in request.url.encodedPath -> shared(request)
            else -> navidrome(request)
        }
    }

    /** What Navidrome shows to anyone: a share as a playlist, and its songs. */
    private fun shared(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath.substringAfter("/share/").split('/')
        val gone = MockResponse.Builder().code(404).build()
        if (path[0] != "s") {
            val base = request.url.newBuilder().encodedPath("/share/s").build()
            val lines = shares[path[0]]?.joinToString("\n") { "#EXTINF:200,Artist - $it\n$base/${token(path[0], it)}" } ?: return gone
            return MockResponse.Builder().body("#EXTM3U\n$lines\n").build()
        }
        val (share, _, id) = path[1].split('.')
        val song = String(ConnectCrypto.bytes(id)!!)
        return if (song in shares[share].orEmpty()) file(song, request) else gone
    }

    private fun token(share: String, song: String) =
        "$share.${ConnectCrypto.base64url("""{"id":"$song"}""".toByteArray())}.${ConnectCrypto.base64url(song.toByteArray())}"

    private fun file(song: String, request: RecordedRequest): MockResponse {
        val bytes = musicOf(song)
        val from = request.headers["Range"]?.substringAfter("bytes=")?.substringBefore('-')?.toInt() ?: 0
        return MockResponse.Builder().code(if (request.headers["Range"] != null) 206 else 200).setHeader("Content-Type", "audio/mpeg")
            .body(Buffer().write(bytes, from, bytes.size - from)).build()
    }

    private fun listener(room: String) = object : WebSocketListener() {
        private lateinit var me: Peer
        private fun others() = peers.filter { it.room == room && it !== me }

        override fun onOpen(webSocket: WebSocket, response: Response) = synchronized(peers) {
            me = Peer(room, "c${++count}", webSocket)
            webSocket.send(buildJsonObject { put("you", me.name); putJsonArray("peers") { others().forEach { add(JsonPrimitive(it.name)) } } }.toString())
            others().forEach { it.socket.send(buildJsonObject { put("joined", me.name) }.toString()) }
            peers += me
        }

        override fun onMessage(webSocket: WebSocket, text: String): Unit = synchronized(peers) {
            if (text == "ping") {
                webSocket.send("pong")
                return
            }
            val parcel = Json.parseToJsonElement(text).jsonObject
            val message = parcel.getValue("m").jsonPrimitive.content
            val to = parcel["to"]?.jsonPrimitive?.content
            passed += message
            val pass = {
                others().filter { to == null || it.name == to }.forEach { it.socket.send(buildJsonObject { put("from", me.name); put("m", message) }.toString()) }
            }
            val waiting = held
            if (waiting != null) waiting += pass else pass()
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            left()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = left()

        private fun left() = synchronized(peers) {
            if (peers.remove(me)) others().forEach { it.socket.send(buildJsonObject { put("left", me.name) }.toString()) }
        }
    }

    private fun navidrome(request: RecordedRequest): MockResponse = synchronized(playlists) {
        if (!answers) return MockResponse.Builder().code(503).build()
        fun param(name: String) = request.url.queryParameter(name)
        var more = buildJsonObject {}
        when (request.url.encodedPath.substringAfterLast('/')) {
            "getPlaylists" -> more = buildJsonObject { putJsonObject("playlists") { put("playlist", buildJsonArray { playlists.values.forEach(::add) }) } }
            "createPlaylist" -> {
                val id = "p${playlists.size + 1}"
                playlists[id] = buildJsonObject { put("id", id); put("name", param("name")); put("owner", param("u")); put("created", "2026-01-01T00:00:0${playlists.size}Z") }
                more = buildJsonObject { put("playlist", playlists.getValue(id)) }
            }
            "updatePlaylist" -> param("playlistId")!!.let { id -> playlists[id] = JsonObject(playlists.getValue(id) + ("comment" to JsonPrimitive(param("comment")))) }
            "deletePlaylist" -> playlists.remove(param("id"))
            "createShare" -> if (shareable) {
                val id = "share${++shareCount}"
                shares[id] = request.url.queryParameterValues("id").filterNotNull()
                more = buildJsonObject { putJsonObject("shares") { putJsonArray("share") { addJsonObject { put("id", id); put("url", "http://localhost/share/$id") } } } }
            } else {
                return MockResponse.Builder().code(501).build()
            }
            "deleteShare" -> shares.remove(param("id"))
            "stream" -> return file(param("id")!!, request)
        }
        val body = JsonObject(buildJsonObject { put("status", "ok"); put("version", "1.16.1") } + more)
        MockResponse.Builder().body(buildJsonObject { put("subsonic-response", body) }.toString()).build()
    }
}

/** What is in a song's file: enough for a few hundred pieces, and different everywhere. */
private fun musicOf(song: String) = ByteArray(3_000_000) { (it * 31 + it / 256 + song.hashCode()).toByte() }

/** WebRTC without a network: an offer finds its answer by its number. */
private class PretendDirect : DirectConnections {
    /** While off, the two find no way to each other. */
    @Volatile
    var works = true
    private val offers = ConcurrentHashMap<String, End>()
    private val threads = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } }

    /** What was asked for over it, and connections made. */
    val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
    val made = java.util.concurrent.atomic.AtomicInteger()

    inner class End(val events: DirectEvents, val name: String) : DirectConnection {
        @Volatile
        var other: End? = null
        override val isOpen get() = other != null
        override val waiting = 0L
        override suspend fun describe() = name
        private fun on(end: End?, what: (DirectEvents) -> Unit) {
            if (end != null) threads.execute { what(end.events) }
        }

        override fun answered(answer: String) {
            val there = offers.remove(answer) ?: return
            if (!works) return
            made.incrementAndGet()
            other = there
            there.other = this
            on(this) { it.onOpen() }
            on(there) { it.onOpen() }
        }

        override fun send(text: String) {
            if ("\"from\"" in text) asked += text
            on(other) { it.onText(text) }
        }

        override fun send(bytes: ByteArray) = on(other) { it.onBytes(bytes) }

        override fun close() {
            val there = other
            other = null
            there?.other = null
            on(there) { it.onClosed() }
        }
    }

    override fun offer(events: DirectEvents): DirectConnection = End(events, "offer")
    override fun answer(offer: String, events: DirectEvents): DirectConnection =
        "answer ${ConnectCrypto.newSession()}".let { name -> End(events, name).also { offers[name] = it } }
}

/** A Kultr without a screen or a sound: a player that only keeps the books, and what the person was told. */
private class TestDevice(
    name: String, val songs: List<Song>, account: Boolean, server: String, messenger: String, scope: CoroutineScope,
    override val folder: File, override val direct: DirectConnections?, signedIn: Boolean = true,
) : DevicesHost {
    override val http = client
    override val os = "android"
    override val defaultName = name
    override val library = if (signedIn) LinkedLibrary(name, !account, if (account) SubsonicClient(Credentials(server, "demo", "demo"), http) else null) else null
    override val formats = listOf("mp3", "flac")
    override val streamLimit = 0

    /** Without an account, the songs are files here. */
    override suspend fun fileOf(song: Song) = if (library?.local == true) musicOf(song.id).let { SongSource(it.size.toLong(), "audio/mpeg") { from -> ByteArrayInputStream(it, from.toInt(), it.size) } } else null
    override suspend fun smallCover(song: Song, side: Int) = if (song.id == "s3") null else "cover of ${song.album}".toByteArray()
    val told = ArrayList<String>()
    var screen: PlayerPicture? = null
    var buttons: RemotePlayer? = null
    private val kept = HashMap<String, String?>()

    override val player = object : OwnPlayer {
        override var picture = PlayerPicture()
        private var pos = 0L
        private var since = 0L
        private fun time() = System.nanoTime() / 1_000_000
        override val positionMs get() = pos + if (picture.playing == Playing.PLAYING) time() - since else 0
        override var volume: Int? = 100

        private fun change(position: Long = positionMs, make: (PlayerPicture) -> PlayerPicture) {
            pos = position
            since = time()
            picture = make(picture).let { it.copy(durationMs = (it.current?.duration ?: 0) * 1000L) }
            center.playerChanged()
        }

        override fun setVolume(percent: Int) = change { volume = percent; it }
        override fun play() = change { it.copy(playing = Playing.PLAYING) }
        override fun pause() = change { it.copy(playing = Playing.PAUSED) }
        override fun next() = jumpTo(picture.index + 1)
        override fun previous() = jumpTo(picture.index - 1)
        override fun mix() = next()
        override fun seekTo(positionMs: Long) = change(positionMs) { it }
        override fun jumpTo(index: Int) = change(0) { it.copy(index = index, playing = Playing.PLAYING) }
        override fun move(from: Int, to: Int) = change { it.copy(queue = it.queue.toMutableList().apply { add(to, removeAt(from)) }) }
        override fun remove(index: Int) = change { it.copy(queue = it.queue.filterIndexed { at, _ -> at != index }) }
        override fun clearUpcoming() = change { it.copy(queue = it.queue.take(it.index + 1)) }
        override fun cycleShuffle() = change { it.copy(shuffle = !it.shuffle) }
        override fun cycleRepeat() = change { it.copy(repeat = RepeatMode.entries[(it.repeat.ordinal + 1) % 3]) }
        override fun dropVisit(visit: String) {
            val queue = picture.queue.filter { it.song.kultrVisit?.visit != visit }
            if (queue.size == picture.queue.size) return
            val stops = picture.current?.kultrVisit?.visit == visit
            val before = picture.queue.take(picture.index).count { it in queue }
            change(if (stops) 0 else positionMs) { it.copy(queue = queue, index = before.coerceAtMost(queue.size - 1), playing = if (stops) Playing.PAUSED else it.playing) }
        }

        override fun add(songs: List<Song>, next: Boolean) =
            change { it.copy(queue = it.queue.toMutableList().apply { addAll(if (next) it.index + 1 else size, songs.map(::QueuedSong)) }) }

        override fun start(songs: List<Song>, index: Int, source: String) = takeOver(songs.map(::QueuedSong), index, 0, true, source, RepeatMode.OFF)
        override fun takeOver(queue: List<QueuedSong>, index: Int, positionMs: Long, play: Boolean, source: String, repeat: RepeatMode) = change(positionMs) {
            it.copy(queue = queue, index = index, source = source, repeat = repeat, playing = if (play) Playing.PLAYING else Playing.PAUSED)
        }

        override suspend fun settled(): Boolean {
            delay(50)
            return picture.playing == Playing.PLAYING
        }
    }

    override suspend fun songsByIds(ids: List<String>) = ids.mapNotNull { id -> songs.firstOrNull { it.id == id } }
    override suspend fun allSongs() = songs
    override fun load(key: String) = kept[key]
    override fun save(key: String, value: String?) {
        kept[key] = value
    }
    override fun loadSecret(key: String) = kept[key]
    override fun saveSecret(key: String, value: String?) {
        kept[key] = value
    }

    override fun control(remote: RemotePlayer?) {
        buttons = remote
        if (remote != null) player.pause() else screen = null
    }

    override fun show(picture: PlayerPicture) {
        screen = picture
    }

    override fun message(text: String, kind: DevicesHost.Kind) {
        told += text
    }

    val center: DeviceCenter = DeviceCenter(this, scope, messenger)
    val state get() = center.state.value
    val login get() = center.logins.state.value
    fun ids() = screen?.queue?.map { it.song.id }

    companion object {
        val client: OkHttpClient = OkHttpClient.Builder().readTimeout(20, TimeUnit.SECONDS).build()
    }
}

/** Konnekt from one end to the other, with real connections between the devices. */
class DeviceCenterTest {
    private val servers = PretendServers()
    private val web = MockWebServer().apply { dispatcher = servers }
    private val thread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(thread + Job())
    private val direct = PretendDirect()

    @get:Rule
    val folders = TemporaryFolder()

    @Before
    fun start() = web.start()

    @After
    fun stop() {
        scope.cancel()
        web.close()
        thread.close()
    }

    private val songs = (1..12).map { Song("s$it", title = "Song $it", artist = "Artist", album = "Album ${(it + 5) / 6}", duration = 200) }

    private fun device(name: String, account: Boolean = true, library: List<Song> = songs, signedIn: Boolean = true) = TestDevice(
        name, library, account, "http://127.0.0.1:${web.port}", "ws://127.0.0.1:${web.port}", scope, folders.newFolder(), direct, signedIn,
    )

    /** Everything about the devices happens on their one thread, the looking too. */
    private fun run(work: suspend () -> Unit) = runBlocking(thread) { work() }

    private suspend fun until(what: String, check: () -> Boolean) {
        repeat(600) {
            if (check()) return
            delay(10)
        }
        assertTrue(check(), "never happened: $what")
    }

    private suspend fun link(first: TestDevice, second: TestDevice) {
        first.center.setEnabled(true)
        until("the first device is ready") { first.state.phase == DevicePhase.READY }
        second.center.setEnabled(true)
        until("the second asks") { first.state.requests.isNotEmpty() }
        assertEquals(DevicePhase.ASKING, second.state.phase)
        assertEquals(second.state.number, first.state.requests.single().number)
        assertEquals(6, second.state.number!!.length)
        letIn(first, second)
        meet(first, second)
    }

    /** "Allow" on one device, "Yes, link it" on the other. */
    private suspend fun letIn(first: TestDevice, second: TestDevice) {
        first.center.answer(first.state.requests.single().q, allow = true)
        until("it asks back") { second.state.phase == DevicePhase.CONFIRMING }
        assertTrue(first.told.any { "Now confirm it" in it })
        second.center.confirmLink(true)
    }

    private suspend fun meet(vararg devices: TestDevice) = until("they see each other") {
        devices.all { device -> device.state.phase == DevicePhase.READY && device.state.devices.size == devices.size - 1 }
    }

    @Test
    fun oneAccount() = run {
        val phone = device("Phone")
        val laptop = device("Laptop")
        link(phone, laptop)
        assertEquals(1, servers.playlists.size)
        assertTrue(phone.library!!.client!!.getPlaylists().isEmpty(), "the link isn't among the playlists")

        // The music moves over, with its queue and place.
        phone.player.takeOver(songs.take(6).map(::QueuedSong), 1, 20_000, true, "Album 1", RepeatMode.ALL)
        phone.center.playOn(laptop.center.id)
        until("it plays there") { laptop.player.picture.playing == Playing.PLAYING }
        assertEquals(songs.take(6), laptop.player.picture.queue.map { it.song })
        assertEquals(1 to RepeatMode.ALL, laptop.player.picture.index to laptop.player.picture.repeat)
        assertEquals("Album 1", laptop.player.picture.source)
        assertTrue(laptop.player.positionMs in 20_000..23_000)
        until("the phone shows it") { phone.screen?.playing == Playing.PLAYING && phone.ids()?.size == 6 }
        assertEquals(Playing.PAUSED, phone.player.picture.playing)

        // Its buttons.
        val buttons = phone.buttons!!
        buttons.pause()
        until("paused") { laptop.player.picture.playing == Playing.PAUSED }
        buttons.toggle()
        buttons.next()
        until("next") { laptop.player.picture.index == 2 && phone.screen?.index == 2 }
        buttons.seekTo(50_000)
        until("jumped") { laptop.player.positionMs >= 50_000 }
        assertTrue(buttons.positionMs in 50_000..53_000)
        phone.center.setVolume(30)
        until("volume") { laptop.player.volume == 30 }
        buttons.remove(5)
        buttons.move(4, 3)
        until("the queue follows") { phone.ids() == listOf("s1", "s2", "s3", "s5", "s4") }
        buttons.start(songs.drop(6), 2, "Album 2")
        until("other music") { phone.screen?.current?.id == "s9" && laptop.player.picture.current?.id == "s9" }

        // And back again.
        phone.center.playHere()
        until("it plays here") { phone.player.picture.playing == Playing.PLAYING && phone.player.picture.current?.id == "s9" }
        until("and not there") { laptop.player.picture.playing == Playing.PAUSED }
        assertEquals(null, phone.screen)
        assertTrue(servers.passed.none { "Song" in it || "demo" in it }, "the messenger only sees sealed messages")
    }

    @Test
    fun playsOnWhenTheRemoteLeavesAndIsFoundAgain() = run {
        val phone = device("Phone")
        val laptop = device("Laptop")
        link(phone, laptop)
        laptop.player.start(songs.take(3), 0, "")
        until("the phone hears of it") { phone.state.devices.single().isPlaying }
        phone.center.playOn(laptop.center.id)
        until("the queue") { phone.ids()?.size == 3 }

        phone.center.sleep()
        until("gone") { laptop.state.devices.isEmpty() }
        laptop.player.next()
        assertEquals(Playing.PLAYING, laptop.player.picture.playing)
        phone.center.wake()
        meet(phone, laptop)
        until("the phone caught up") { phone.screen?.current?.id == "s2" }
        laptop.player.remove(0)
        until("and hears of changes again") { phone.ids() == listOf("s2", "s3") }

        // Someone presses play on the phone from the laptop: roles swap.
        laptop.center.playOn(phone.center.id)
        until("the phone plays") { phone.player.picture.playing == Playing.PLAYING && phone.state.controlling == null }
        until("from the laptop") { laptop.state.controlling == phone.center.id }
    }

    @Test
    fun slowAnswersDontLoseTheRemote() = run {
        val phone = device("Phone")
        val laptop = device("Laptop")
        link(phone, laptop)
        laptop.player.start(songs.take(6), 0, "")
        until("the phone hears of it") { phone.state.devices.single().isPlaying }
        phone.center.playOn(laptop.center.id)
        until("the queue") { phone.ids()?.size == 6 }

        // The laptop looks around twice, and the second answer takes until after the first look has ended.
        laptop.center.lookAround()
        delay(DeviceCenter.ANSWER_MS - 300)
        servers.hold(true)
        laptop.center.lookAround()
        delay(600)
        assertEquals(1, laptop.state.devices.size, "the phone answered the first look")
        servers.hold(false)
        laptop.player.remove(5)
        until("the phone hears of changes") { phone.ids()?.size == 5 }

        // An answer that takes too long: gone from the list for a moment, but still the remote control.
        delay(DeviceCenter.ANSWER_MS)
        servers.hold(true)
        laptop.center.lookAround()
        until("taken for gone") { laptop.state.devices.isEmpty() }
        servers.hold(false)
        meet(phone, laptop)
        laptop.player.remove(4)
        until("the phone still hears of changes") { phone.ids()?.size == 4 }
    }

    @Test
    fun removedDevicesStayOutside() = run {
        val phone = device("Phone")
        val laptop = device("Laptop")
        val old = device("Old phone")
        link(phone, laptop)
        old.center.setEnabled(true)
        until("both are asked") { phone.state.requests.isNotEmpty() && laptop.state.requests.isNotEmpty() }
        assertEquals(phone.state.requests, laptop.state.requests)
        letIn(laptop, old)
        until("answered for both") { phone.state.requests.isEmpty() }
        meet(phone, laptop, old)
        val before = servers.playlists.values.single().toString()

        phone.center.removeDevice(old.center.id)
        until("switched off there") { !old.state.enabled }
        meet(phone, laptop)
        assertEquals(listOf("Laptop"), phone.state.known.map { it.name })
        assertNotEquals(before, servers.playlists.values.single().toString())
        // It has to ask again.
        old.center.setEnabled(true)
        until("asks") { phone.state.requests.isNotEmpty() }
        phone.center.answer(phone.state.requests.single().q, allow = false)
        until("refused") { old.state.phase == DevicePhase.DENIED }
        assertEquals(1, phone.state.devices.size)
    }

    @Test
    fun removingNeedsTheServer() = run {
        val phone = device("Phone")
        val laptop = device("Laptop")
        link(phone, laptop)
        val before = servers.playlists.values.single().toString()
        // As long as the account leads to the old group, the removed device would find it.
        servers.answers = false
        phone.center.removeDevice(laptop.center.id)
        until("told") { phone.told.any { "wasn’t removed" in it } }
        servers.answers = true
        delay(600)
        assertTrue(laptop.state.enabled)
        assertEquals(DevicePhase.READY to 1, phone.state.phase to phone.state.devices.size)
        assertEquals(before, servers.playlists.values.single().toString())
        phone.center.removeDevice(laptop.center.id)
        until("now it is") { !laptop.state.enabled }
    }

    @Test
    fun aStrangersGroupAsksFirst() = run {
        val phone = device("Phone")
        val laptop = device("Laptop")
        link(phone, laptop)
        // Someone who can change the account's playlists leads devices to a group of their own, and lets everyone in.
        val stranger = device("Phone")
        servers.playlists.clear()
        stranger.center.setEnabled(true)
        until("the stranger is ready") { stranger.state.phase == DevicePhase.READY }
        val tablet = device("Tablet")
        tablet.center.setEnabled(true)
        until("it asks the stranger") { stranger.state.requests.isNotEmpty() }
        stranger.center.answer(stranger.state.requests.single().q, allow = true)
        until("it asks back") { tablet.state.phase == DevicePhase.CONFIRMING }
        assertTrue(tablet.state.devices.isEmpty() && stranger.state.devices.isEmpty())
        tablet.center.confirmLink(false)
        assertEquals(DevicePhase.DENIED, tablet.state.phase)
        assertTrue(tablet.told.any { "change its password" in it })
        delay(300)
        assertTrue(stranger.state.devices.isEmpty())
        assertEquals(1, phone.state.devices.size)
    }

    @Test
    fun theDoorHoldsAgainstAFlood() = run {
        val phone = device("Phone")
        phone.center.setEnabled(true)
        until("ready") { phone.state.phase == DevicePhase.READY && servers.playlists.isNotEmpty() }
        // Anyone signed in to the account can read this.
        val link = phone.library!!.client!!.findLinks().first()
        val lock = ConnectLock.link(link.room, link.key)
        var opened = false
        val checks = ArrayList<ConnectMessage>()
        val line = MessengerLine(TestDevice.client, "ws://127.0.0.1:${web.port}", link.room, scope, object : MessengerLine.Events {
            override fun onOpen(others: List<String>) {
                opened = true
            }

            override fun onMessage(from: String, message: String) {
                lock.read(message)?.let(checks::add)
            }
        })
        until("connected") { opened }
        // Without a question, as Kultr up to 2.5 asks: a hint, and no request.
        val pub = ConnectCrypto.publicText(ConnectCrypto.newKeys())
        line.send(lock.seal(ConnectMessage("ask", s = "x", n = 1, id = "evil", name = "Old", os = "web", pub = pub)))
        until("the hint") { phone.told.any { "too old" in it } }
        // Every question is a try at the number: they run out, and there is one request for a connection at most.
        repeat(60) { at ->
            val r = ConnectCrypto.randomBytes(16)
            val q = ConnectCrypto.commitment(pub, r)
            val ask = ConnectMessage("ask", s = "s$at", n = 1, id = "evil$at", name = "Phone", os = "web", q = q)
            line.send(lock.seal(ask))
            line.send(lock.seal(ask.copy(n = 2, pub = pub, r = ConnectCrypto.base64url(r), t = Doorkeeper.stepAt(System.currentTimeMillis()))))
        }
        until("answers") { checks.size >= Doorkeeper.QUESTIONS - 1 }
        delay(300)
        assertTrue(checks.all { it.k == "check" } && checks.size <= Doorkeeper.QUESTIONS)
        assertEquals(1, phone.state.requests.size)
        // A key that doesn't belong to the question isn't shown.
        val shown = phone.state.requests.single()
        val other = ConnectMessage(
            "ask", s = "z", n = 1, id = "evil", name = "Phone", os = "web", q = shown.q, pub = ConnectCrypto.publicText(ConnectCrypto.newKeys()),
            r = ConnectCrypto.base64url(ConnectCrypto.randomBytes(16)), t = Doorkeeper.stepAt(System.currentTimeMillis()),
        )
        line.send(lock.seal(other))
        delay(300)
        assertEquals(listOf(shown), phone.state.requests)
        line.close()
        until("gone with its connection") { phone.state.requests.isEmpty() }
    }

    @Test
    fun aCodeLinksDifferentLibraries() = run {
        // The same music under other ids, but not all of it.
        val phone = device("Phone", account = false, library = songs.take(5).mapIndexed { at, song -> song.copy(id = "local$at") })
        val laptop = device("Laptop")
        laptop.center.setEnabled(true)
        phone.center.setEnabled(true)
        until("nothing linked yet") { phone.state.phase == DevicePhase.UNLINKED && laptop.state.phase == DevicePhase.READY }
        phone.center.showCode()
        val code = phone.state.code!!
        delay(1_500)
        laptop.center.enter(ConnectCrypto.readCode(code)!!)
        until("asked") { phone.state.requests.isNotEmpty() }
        phone.center.answer(phone.state.requests.single().q, allow = true)
        // The code was typed in here a moment ago: no need to ask back.
        meet(phone, laptop)
        assertEquals(null, phone.state.code)

        laptop.player.takeOver(songs.take(6).map(::QueuedSong), 1, 0, true, "", RepeatMode.OFF)
        laptop.center.playOn(phone.center.id)
        until("the phone plays its own copy") { phone.player.picture.current?.id == "local1" }
        until("one is missing") { laptop.told.any { "1 track left out" in it } && laptop.ids()?.size == 5 }
        assertEquals("s2", laptop.screen?.current?.id)
        laptop.buttons!!.jumpTo(3)
        until("places mean the phone's queue") { phone.player.picture.current?.id == "local3" && laptop.screen?.current?.id == "s4" }
        laptop.buttons!!.start(listOf(songs[10]), 0, "")
        until("nothing it has") { laptop.told.any { "doesn’t have this music" in it } }
    }

    /** One shows a code, the other types it in. */
    private suspend fun visit(host: TestDevice, guest: TestDevice): String {
        host.center.showVisitCode()
        val typed = ConnectCrypto.readCode(ConnectCrypto.showCode(host.state.visitCode!!))!!
        assertEquals(CodeKind.VISIT, typed.kind)
        delay(1_000)
        guest.center.enter(typed)
        until("connected") { host.state.visits.any { it.here } && guest.state.visits.any { it.here } && !guest.state.knocking }
        assertEquals(null, host.state.visitCode)
        val id = guest.state.visits.last().id
        until("both listed") { listOf(host, guest).all { device -> device.state.devices.any { it.visit == id && it.id == id } } }
        return id
    }

    /** All of a song, as the player would take it: by address, or piece by piece. */
    private suspend fun hear(device: TestDevice, song: Song, address: Boolean): ByteArray {
        val from = device.center.visitorSong(song)!!
        return runInterruptible(Dispatchers.IO) {
            val url = from.address()
            assertEquals(address, url != null, "played from an address")
            if (url != null) {
                TestDevice.client.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { it.body.bytes() }
            } else {
                val all = ByteArray(from.open().toInt())
                var at = 0
                while (at < all.size) at += from.read(at.toLong(), all, at, minOf(65_536, all.size - at))
                all
            }
        }
    }

    @Test
    fun aVisitorPlaysItsMusicHereAndGoes() = run {
        // A phone with an account, and somebody's tablet that isn't signed in to anything.
        val phone = device("Phone")
        val tablet = device("Tablet", signedIn = false, library = emptyList())
        val id = visit(host = tablet, guest = phone)
        assertTrue(phone.told.any { "Connected with Tablet" in it } && tablet.told.any { "Connected with Phone" in it })

        phone.player.takeOver(songs.take(6).map(::QueuedSong), 1, 20_000, true, "Album 1", RepeatMode.ALL)
        phone.center.playOn(id)
        until("it plays there") { tablet.player.picture.playing == Playing.PLAYING }
        val there = tablet.player.picture
        assertEquals(songs.take(6).map { "konnekt:$id:${it.id}" }, there.queue.map { it.song.id })
        assertEquals("Song 2" to "Album 1", there.current?.title to there.current?.album)
        assertEquals(1, servers.shares.size)
        assertTrue(musicOf("s2").contentEquals(hear(tablet, there.current!!, address = true)))
        assertEquals(0, direct.made.get())
        until("the phone shows its own songs") { phone.ids() == songs.take(6).map { it.id } && phone.screen?.playing == Playing.PLAYING }
        // Covers, one for each album; and none is none.
        assertEquals("cover of Album 1", tablet.center.cover(id, Visiting.coverOf(there.current!!.coverArt)!!.second)?.let(::String))
        assertEquals(null, tablet.center.cover(id, "s3"))
        assertEquals(null, tablet.center.cover(id, "never heard of"))

        // Its buttons, the volume among them.
        val buttons = phone.buttons!!
        buttons.next()
        until("next") { tablet.player.picture.index == 2 && phone.screen?.index == 2 }
        phone.center.setVolume(35)
        until("volume") { tablet.player.volume == 35 }
        buttons.move(5, 3)
        buttons.remove(4)
        until("the queue follows") { phone.ids() == listOf("s1", "s2", "s3", "s6", "s4") }
        buttons.add(listOf(songs[8]), next = true)
        until("one more") { phone.ids() == listOf("s1", "s2", "s3", "s9", "s6", "s4") }

        // Back to the phone, then over again, and the end: nothing is left of it.
        phone.center.playHere()
        until("it plays here") { phone.player.picture.playing == Playing.PLAYING && phone.player.picture.current?.id == "s3" }
        phone.center.playOn(id)
        until("and there again") { tablet.player.picture.playing == Playing.PLAYING && phone.state.controlling == id }
        tablet.center.disconnect(id)
        until("over for both") { phone.state.visits.isEmpty() && phone.state.devices.isEmpty() && phone.state.controlling == null }
        assertTrue(tablet.state.visits.isEmpty() && tablet.player.picture.queue.isEmpty())
        assertTrue(phone.told.any { "Tablet disconnected" in it })
        assertEquals(null, phone.screen)
        until("the share links are gone") { servers.shares.isEmpty() }
        assertEquals(null, tablet.center.visitorSong(there.current!!))
        assertTrue(servers.passed.none { "Song" in it || "demo" in it || "share" in it }, "the messenger only sees sealed messages")
    }

    @Test
    fun withoutAnAddressTheMusicGoesStraight() = run {
        servers.shareable = false
        val phone = device("Phone")
        val tablet = device("Tablet", signedIn = false, library = emptyList())
        val id = visit(host = phone, guest = tablet)
        phone.player.start(songs.take(4), 0, "")
        phone.center.playOn(id)
        until("it plays there") { tablet.player.picture.playing == Playing.PLAYING }
        assertTrue(musicOf("s1").contentEquals(hear(tablet, tablet.player.picture.current!!, address = false)))
        assertTrue(musicOf("s2").contentEquals(hear(tablet, tablet.player.picture.queue[1].song, address = false)))
        assertEquals(1, direct.made.get(), "one connection for all of it")
        // Somewhere in the middle, without all that comes before.
        val before = direct.asked.size
        val late = tablet.center.visitorSong(tablet.player.picture.queue[2].song)!!
        val part = ByteArray(1_000)
        runInterruptible(Dispatchers.IO) { assertTrue(late.read(2_900_000, part, 0, 1_000) > 0) }
        assertEquals(musicOf("s3")[2_900_000], part[0])
        assertTrue("\"from\":2900000" in direct.asked[before], "first what is needed")
    }

    @Test
    fun aFolderOnThePhonePlaysThereToo() = run {
        // No server at all: files on the device, and a guest that is signed in somewhere else.
        val phone = device("Phone", account = false, library = songs.take(3).map { it.copy(id = "file-${it.id}") })
        val laptop = device("Laptop")
        val id = visit(host = phone, guest = laptop)
        phone.player.start(phone.songs, 2, "")
        phone.center.playOn(id)
        until("it plays there") { laptop.player.picture.playing == Playing.PLAYING && phone.state.controlling == id }
        assertTrue(musicOf("file-s3").contentEquals(hear(laptop, laptop.player.picture.current!!, address = false)))
        assertTrue(servers.shares.isEmpty())

        // From the laptop: the phone's music goes back to it, and the laptop's own comes after.
        laptop.center.playOn(id)
        until("back on the phone") { phone.player.picture.playing == Playing.PLAYING && phone.state.controlling == null && laptop.state.controlling == id }
        assertEquals("file-s3", phone.player.picture.current?.id, "its own songs are its own again")
        laptop.buttons!!.start(songs.drop(3).take(2), 0, "")
        until("the laptop's music") { phone.player.picture.current?.id == "konnekt:$id:s4" }
        assertTrue(musicOf("s4").contentEquals(hear(phone, phone.player.picture.current!!, address = true)))

        // The phone is asked for its music from the other end: it sends it over.
        phone.player.start(phone.songs, 1, "")
        until("the laptop shows it") { laptop.screen?.current?.id == "konnekt:$id:file-s2" }
        laptop.center.playHere()
        until("it plays on the laptop") { laptop.player.picture.playing == Playing.PLAYING && phone.state.controlling == id }
        assertEquals("konnekt:$id:file-s2", laptop.player.picture.current?.id)
        assertEquals(Playing.PAUSED, phone.player.picture.playing)
    }

    @Test
    fun withNoWayAtAllItSaysSo() = run {
        servers.shareable = false
        direct.works = false
        val phone = device("Phone")
        val tablet = device("Tablet")
        val id = visit(host = phone, guest = tablet)
        tablet.player.start(songs.take(2), 0, "")
        phone.player.start(songs.drop(6), 0, "")
        phone.center.playOn(id)
        repeat(3) { delay(5_000) }
        until("told") { phone.told.any { "can’t get to Tablet" in it } }
        assertEquals("s1", tablet.player.picture.current?.id, "what played there plays on")
        assertEquals(Playing.PLAYING, phone.player.picture.playing)
        assertEquals(null, phone.state.controlling)
    }

    @Test
    fun visitsAndLinkedDevicesSideBySide() = run {
        val phone = device("Phone")
        val laptop = device("Laptop")
        link(phone, laptop)
        val tablet = device("Tablet", signedIn = false, library = emptyList())
        val id = visit(host = tablet, guest = phone)
        assertEquals(2, phone.state.devices.size)
        assertEquals(listOf(null), laptop.state.devices.map { it.visit }, "the laptop has nothing to do with it")
        assertEquals(1, tablet.state.devices.size)

        // The tablet's code was for one device.
        phone.player.start(songs.take(3), 0, "")
        phone.center.playOn(id)
        until("the tablet plays") { phone.state.controlling == id }
        // The person's own group starts over, which the visit doesn't notice.
        phone.center.lookAround()
        laptop.center.playOn(phone.center.id)
        delay(300)
        phone.center.removeDevice(laptop.center.id)
        until("without the laptop") { !laptop.state.enabled && phone.state.phase == DevicePhase.READY }
        assertEquals(id, phone.state.devices.single().id)
        assertEquals(1, phone.state.visits.size)

        // Asleep for a while, and still there afterwards.
        tablet.center.sleep()
        until("away") { phone.state.devices.isEmpty() }
        assertEquals(1, phone.state.visits.size)
        assertTrue(phone.state.visits.single().let { !it.here && it.asleep })
        tablet.center.wake()
        until("back") { phone.state.visits.single().here && tablet.state.visits.single().here }

        // The switch ends them all.
        phone.center.setEnabled(false)
        until("over") { tablet.state.visits.isEmpty() && phone.state.visits.isEmpty() }
        assertTrue(tablet.state.enabled)
    }

    @Test
    fun aWrongCodeAndASecondGuest() = run {
        val phone = device("Phone", signedIn = false, library = emptyList())
        val tablet = device("Tablet")
        phone.center.showVisitCode()
        val code = phone.state.visitCode!!
        visitWith(phone, tablet, code)
        // The same code again, on another device.
        val other = device("Somebody")
        other.center.enter(TypedCode(CodeKind.VISIT, code))
        until("it knocks") { other.state.knocking }
        delay(DeviceCenter.ANSWER_MS)
        assertTrue(other.state.visits.isEmpty())
        repeat(4) { delay(4_500) }
        until("nobody") { !other.state.knocking && other.told.any { "No device answered" in it } }
        assertEquals(1, phone.state.visits.size)
    }

    /** The new device shows a code, the signed-in one types it in, and they have found each other. */
    private suspend fun findNew(new: TestDevice, own: TestDevice, use: suspend (PassedLogin) -> String?) {
        new.center.logins.show(use)
        own.center.enter(TypedCode(CodeKind.LOGIN, new.login.code!!))
        assertTrue(own.login.looking)
        until("they find each other") { own.login.found != null && new.login.from != null }
        assertEquals("New phone" to "Laptop", own.login.found!!.name to new.login.from)
        assertTrue(!own.login.looking)
    }

    @Test
    fun signingANewDeviceIn() = run {
        val laptop = device("Laptop")
        val phone = device("New phone", signedIn = false)
        val login = PassedLogin("https://music.example.com", "demo", "secret words", "token", "Home")

        // Somebody says no, and the login stays where it is.
        val tried = ArrayList<PassedLogin>()
        findNew(phone, laptop) { tried += it; null }
        laptop.center.logins.leave()
        until("it hears the no") { phone.login.over == LoginState.Over.REFUSED }
        assertEquals(LoginState(), laptop.login)
        assertTrue(tried.isEmpty() && phone.login.code == null)

        // And yes, without Konnekt being on at either end.
        findNew(phone, laptop) { tried += it; phone.center.logins.hide(); null }
        laptop.center.logins.give(login, "Home")
        until("signed in") { laptop.told.lastOrNull() == "“New phone” is signed in." }
        assertEquals(listOf(login), tried)
        assertEquals(LoginState() to LoginState(), laptop.login to phone.login)
        assertTrue(!laptop.state.enabled && !phone.state.enabled)
        assertTrue(servers.passed.none { "secret" in it || "demo" in it || "example" in it }, "the messenger only sees sealed messages")

        // A login that doesn't work there is no secret.
        findNew(phone, laptop) { "Wrong password." }
        laptop.center.logins.give(login, "Home")
        until("the new device says so") { phone.login.failed == "Wrong password." && phone.login.server == "music.example.com" }
        until("it says so") { laptop.told.lastOrNull() == "“New phone” got your login, but couldn’t sign in to Home with it." }

        // A code is for the first device that comes with it.
        val stranger = device("Stranger")
        findNew(phone, laptop) { null }
        stranger.center.enter(TypedCode(CodeKind.LOGIN, phone.login.code!!))
        delay(500)
        assertEquals("Laptop", phone.login.from)
        assertTrue(stranger.login.looking && stranger.login.found == null)
        stranger.center.logins.leave()
        assertEquals(LoginState(), stranger.login)
    }

    private suspend fun visitWith(host: TestDevice, guest: TestDevice, code: String) {
        delay(1_000)
        guest.center.enter(TypedCode(CodeKind.VISIT, code))
        until("connected") { host.state.visits.any { it.here } && guest.state.visits.any { it.here } }
    }

    /**
     * Against another implementation: with KULTR_PEER set to the pretend
     * Navidrome's address and KULTR_PEER_MESSENGER to a messenger, plays the
     * phone's part for .github/e2e/peer.mjs.
     */
    @Test
    fun withAnotherImplementation() = run {
        val server = System.getenv("KULTR_PEER")
        assumeTrue(server != null)
        val phone = TestDevice("Phone", songs.map { it.copy(title = PEER_TITLES[songs.indexOf(it)]) }, true, server, System.getenv("KULTR_PEER_MESSENGER"), scope, folders.newFolder(), direct)
        phone.center.setEnabled(true)
        until("asked") { phone.state.requests.isNotEmpty() }
        val laptop = phone.state.requests.single().id
        phone.center.answer(phone.state.requests.single().q, allow = true)
        until("turned down") { phone.player.volume == 40 }
        until("and up again") { phone.player.volume == 100 }
        delay(300)
        phone.center.playOn(laptop)
        until("moved") { phone.state.controlling == laptop && phone.screen?.index == 2 && phone.screen?.playing == Playing.PLAYING }
        assertEquals(listOf("s1", "s2", "s3", "s5", "s4"), phone.ids())
        val buttons = phone.buttons!!
        buttons.pause()
        until("paused") { phone.state.controlled?.isPlaying == false }
        buttons.toggle()
        buttons.next()
        until("next") { phone.screen?.index == 3 }
        buttons.seekTo(30_000)
        phone.center.setVolume(55)
        delay(400)
        buttons.remove(4)
        until("removed") { phone.ids()?.size == 4 }
        buttons.start(phone.songs.drop(6), 2, "")
        until("other music") { phone.screen?.current?.id == "s9" && phone.ids()?.size == 6 }
        phone.center.playHere()
        until("back") { phone.player.picture.current?.id == "s9" }
        delay(1_000)
    }

    private companion object {
        val PEER_TITLES = listOf(
            "Aurora", "Meridian", "Fjord Lights", "Slow Compass", "Polar Day", "Afterglow",
            "Last Stop", "Neon Rain", "Window Seat", "Terminal", "Quiet Streets", "Home by Four",
        )
    }
}
