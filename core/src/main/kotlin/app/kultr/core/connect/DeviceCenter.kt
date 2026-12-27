package app.kultr.core.connect

import app.kultr.core.api.Song
import app.kultr.core.api.SubsonicClient
import app.kultr.core.connect.DevicesHost.Kind
import app.kultr.core.engine.RepeatMode
import app.kultr.core.util.t
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.KeyPair
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class DevicePhase {
    OFF, CONNECTING,

    /** Waiting for a linked device to let this one in. */
    ASKING,

    /** Let in, says a device: the person has to say whether that was them. */
    CONFIRMING, DENIED,

    /** The device's own music, and no device linked yet. */
    UNLINKED, OFFLINE, READY,
}

/** Another Kultr, connected right now. */
data class LinkedDevice(
    /** The device's own, or the visit's for one that isn't the person's. */
    val id: String,
    val name: String,
    /** `web`, `desktop`, `ios` or `android`. */
    val os: String,
    /** Its connection at the messenger. */
    val connection: String,
    val session: String,
    val pub: String,
    /** Signed in to the same Navidrome account, so ids mean the same there. */
    val sameLibrary: Boolean,
    val state: ConnectMessage? = null,
    /** The visit it is here on, or null for one of the person's own. */
    val visit: String? = null,
) {
    val isPlaying: Boolean get() = state != null && Playing.of(state.p).isActive
}

/** A device asking to be let in. */
data class JoinRequest(
    /** Which question this is: a device that asks twice is two of them. */
    val q: String,
    val id: String,
    val name: String,
    val os: String,
    val number: String,
)

@Serializable
data class KnownDevice(val id: String, val name: String, val os: String)

data class DevicesState(
    val enabled: Boolean = false,
    val name: String = "",
    val phase: DevicePhase = DevicePhase.OFF,
    /** What this device shows while it waits to be let in. */
    val number: String? = null,
    /** Whether anyone is there to let it in. */
    val company: Boolean = false,
    /** Someone is there, but it doesn't answer: an older Kultr. */
    val unanswered: Boolean = false,
    val devices: List<LinkedDevice> = emptyList(),
    /** Devices linked at some time, connected now or not. */
    val known: List<KnownDevice> = emptyList(),
    val requests: List<JoinRequest> = emptyList(),
    val code: String? = null,
    /** Devices that aren't the person's own, connected with a code for a while. */
    val visits: List<VisitShown> = emptyList(),
    /** The code this device shows for one of them. */
    val visitCode: String? = null,
    /** A code was typed in, and the device that shows it hasn't answered yet. */
    val knocking: Boolean = false,
    /** The device this Kultr is the remote control for. */
    val controlling: String? = null,
    /** Its volume, 0 to 100, or null when it can't be changed from here. */
    val volume: Int? = null,
    /** The device the music is moving to right now. */
    val busy: String? = null,
) {
    val controlled: LinkedDevice? get() = devices.firstOrNull { it.id == controlling }

    /** The controlled device's name, also while it is out of reach for a moment. */
    val controlledName: String?
        get() = controlling?.let { id -> controlled?.name ?: visits.firstOrNull { it.id == id }?.peer?.name ?: known.firstOrNull { it.id == id }?.name }
}

/** This device in one room: a new one for every connection, because what was said to the last one is void. */
internal class Me(
    val line: MessengerLine,
    val keys: KeyPair,
    val lock: ConnectLock,
    /** For being asked at the door, which only the group's room has. */
    val link: ConnectLock?,
    val visit: Visit?,
) {
    val session = ConnectCrypto.newSession()
    var count = 0

    /** The last number heard from each session, so nothing counts twice. */
    val heard = HashMap<String, Int>()

    /** Connections that show this device's queue and want to hear of changes. */
    val watchers = LinkedHashSet<String>()
}

/**
 * Konnekt: this Kultr, the others linked with it, and what they do for each
 * other. Every Kultr is both ends at once: it plays what another one asks
 * for, and can be the remote control for another.
 *
 * The person's own devices are a group and share one room. A device of
 * somebody else is a visit (Visits.kt) and has a room for the two of them.
 * What is said in either is the same; only the music travels differently
 * (VisitMusic.kt), because a visitor can't sign in to this library.
 *
 * How it works is in docs/KONNEKT.md in the Kultr repository.
 * Everything here happens on [scope]'s one thread.
 */
class DeviceCenter(
    private val host: DevicesHost,
    private val scope: CoroutineScope,
    private val messenger: String = MessengerLine.ADDRESS,
) {
    /** What the linked devices share: the secret their messages are locked with, and the key for asking to be let in. */
    @Serializable
    private data class Group(
        val secret: String,
        val link: String,
        /** Found through the Navidrome account rather than with a code. */
        val account: Boolean,
    ) {
        val secretBytes: ByteArray get() = ConnectCrypto.bytes(secret) ?: ByteArray(0)
        val linkBytes: ByteArray get() = ConnectCrypto.bytes(link) ?: ByteArray(0)
        val room: String get() = ConnectCrypto.roomOf(secretBytes)

        companion object {
            fun new(account: Boolean) =
                Group(ConnectCrypto.base64url(ConnectCrypto.randomBytes(32)), ConnectCrypto.base64url(ConnectCrypto.randomBytes(32)), account)
        }
    }

    /** What a new device gets in its box. */
    @Serializable
    private class Handover(val s: String, val p: String)

    @Serializable
    private data class Saved(
        val id: String = "",
        val name: String = "",
        val enabled: Boolean = false,
        /** By library: the devices linked at some time. */
        val known: Map<String, List<KnownDevice>> = emptyMap(),
    )

    /** Where asking happens: the group's own room, or the one a code opened. */
    private class Door(val line: MessengerLine, val lock: ConnectLock, val id: String, val pub: String, val from: String)

    /** A song of the controlled device's queue as shown here. */
    private class Shown(
        val song: Song,
        /** Its id over there. */
        val id: String,
        val karousel: Boolean,
        /** Whether this device has it too. */
        val here: Boolean,
    )

    private class Shared(val signature: ConnectMessage, val pos: Double, val at: Double)

    private class Clock(val pos: Double = 0.0, val at: Double = 0.0, val runs: Boolean = false, val dur: Double = 0.0)

    /** How an order went on the other device; [why] is `blocked`, `missing`, `unreachable` or `failed`. */
    private class Result(val ok: Boolean, val missing: Int = 0, val why: String? = null)

    private var saved = read()
    private val _state = MutableStateFlow(DevicesState(enabled = saved.enabled, name = saved.name.ifEmpty { host.defaultName }))
    val state: StateFlow<DevicesState> = _state.asStateFlow()

    /** This device's own name in the group. */
    val id: String get() = saved.id

    private val now get() = _state.value
    internal fun show(change: (DevicesState) -> DevicesState) = _state.update(change)

    /** Goes up with every start and stop, so what was under way for an old one can tell. */
    private var turn = 0
    private var profile: LinkedLibrary? = null
    private var line: MessengerLine? = null
    private var me: Me? = null
    private var group: Group? = null
    private var retry: Job? = null

    /** How often this device has looked around, and the last look each device answered. */
    private var looks = 0
    private val answered = HashMap<String, Int>()

    /** Who waits to be let in, by question. */
    private val doors = LinkedHashMap<String, Door>()

    /** Questions that were refused aren't shown again. */
    private val refused = HashSet<String>()

    /** Counts the questions in the group's own room, across reconnects. */
    private val keeper = Doorkeeper()
    private var oldKultrAt = Double.NEGATIVE_INFINITY

    /** A group this device was let into, until the person says that it was them, and the turn that was in. */
    private var offered: Pair<Group, Int>? = null
    private var codeLine: MessengerLine? = null
    private var codeTimer: Job? = null
    private var asleep = false
    internal val isAsleep: Boolean get() = asleep

    private val visits = Visits(this, host, scope, messenger)

    /** Signing a new device in with a code. Konnekt doesn't have to be switched on for it. */
    val logins = LoginCodes(this, host, scope, messenger)

    /** The switch as it was the last time anyone looked. */
    private var on = false

    /** This device in every room it is in right now, and in the one where [device] is. */
    private fun rooms(): List<Me> = listOfNotNull(me) + visits.all.mapNotNull { it.me }
    private fun roomWith(device: LinkedDevice): Me? = if (device.visit == null) me else visits[device.visit]?.me

    private var shared: Shared? = null
    private var shareTimer: Job? = null
    private var queueTimer: Job? = null
    private var sharedQueue: List<QueuedSong> = emptyList()
    private var sharedIndex = -1

    /** Being the remote control. */
    private var shown: List<Shown> = emptyList()
    private var shownIndex = -1

    /** Where [shown] begins in that device's whole queue. */
    private var shownFrom = 0
    private var theirs: ConnectMessage? = null
    private var clock = Clock()

    /** Whether the controlled device has been told that its queue is on screen here. */
    private var watching = false
    private var queueCount = 0
    private var grace: Job? = null
    private val orders = HashMap<Int, CompletableDeferred<ConnectMessage>>()
    private var orderCount = 0
    private var seekTimer: Job? = null
    private var volumeTimer: Job? = null

    /** After moving the slider here, what that device said before it heard is ignored for a moment. */
    private var volumeHeldUntil = 0.0

    init {
        // Clocks drift apart over a long track.
        scope.launch {
            while (true) {
                delay(20_000)
                if (isWatched() && host.player.picture.playing == Playing.PLAYING) shareState(always = true)
            }
        }
    }

    private fun isWatched() = rooms().any { it.watchers.isNotEmpty() }

    private fun time(): Double = System.nanoTime() / 1e6

    // ------------------------------------------------------------- saved --

    private fun read(): Saved {
        val old = host.load(SAVE_KEY)?.let { runCatching { json.decodeFromString(Saved.serializer(), it) }.getOrNull() }
        return old?.takeIf { it.id.isNotEmpty() } ?: Saved(id = ConnectCrypto.base64url(ConnectCrypto.randomBytes(12)))
    }

    private fun save(changed: Saved) {
        saved = changed
        host.save(SAVE_KEY, json.encodeToString(Saved.serializer(), changed))
    }

    private fun saveKnown(library: String, known: List<KnownDevice>) {
        save(saved.copy(known = saved.known + (library to known)))
        if (profile?.id == library) show { it.copy(known = known) }
    }

    private fun groupKey(library: String) = "$SAVE_KEY.$library"

    private fun savedGroup(library: String): Group? =
        host.loadSecret(groupKey(library))?.let { runCatching { json.decodeFromString(Group.serializer(), it) }.getOrNull() }

    /** A library that was removed takes its links along. */
    fun forget(library: String) {
        host.saveSecret(groupKey(library), null)
        save(saved.copy(known = saved.known - library))
    }

    // -------------------------------------------------------- connection --

    /** Starts, stops or starts over, to match the switch and the library in use. Called when either may have changed. */
    fun refreshConnection() {
        if (saved.enabled != on) {
            on = saved.enabled
            if (on) visits.resume() else visits.hideCode()
        }
        if (on) visits.tidy()
        refreshGroup()
    }

    /** The person's own devices, which come with the library in use. */
    private fun refreshGroup() {
        val wanted = host.library?.takeIf { saved.enabled && (it.local || it.client != null) }
        if (wanted?.id == profile?.id && (wanted != null) == (now.phase != DevicePhase.OFF)) {
            // The same account with a new password.
            if (wanted != null) profile = wanted
            return
        }
        stop()
        profile = wanted
        if (wanted == null) return
        show { it.copy(phase = DevicePhase.CONNECTING) }
        val mine = turn
        scope.launch { find(mine) }
    }

    private fun stop() {
        turn++
        retry?.cancel()
        letGoOfOwn()
        hideCode()
        line?.close()
        line = null
        me = null
        group = null
        offered = null
        doors.clear()
        show {
            it.copy(
                phase = DevicePhase.OFF, number = null, company = false, unanswered = false, devices = it.visitors, known = emptyList(), requests = emptyList(), busy = null,
            )
        }
    }

    private val DevicesState.visitors get() = devices.filter { it.visit != null }

    /** The group changes, which a shared device being controlled has nothing to do with. */
    private fun letGoOfOwn() {
        if (visits[now.controlling] == null) letGo()
    }

    private fun findAgain(seconds: Int, mine: Int) {
        retry?.cancel()
        retry = scope.launch {
            delay(seconds * 1000L)
            find(mine)
        }
    }

    /** Works out which group this device is in, or has to ask. */
    private suspend fun find(mine: Int) {
        val here = profile
        if (mine != turn || here == null) return
        val own = savedGroup(here.id)
        show { it.copy(known = saved.known[here.id].orEmpty()) }
        // Linked with a code: the account has nothing to do with it.
        if (own != null && !own.account) return meet(own)
        val client = here.client
        if (client == null) {
            show { it.copy(phase = DevicePhase.UNLINKED) }
            return
        }
        val links = attempt { client.findLinks() }
        if (mine != turn) return
        if (links == null) {
            // The server is away: a device that is linked already doesn't need it.
            if (own != null) return meet(own)
            show { it.copy(phase = DevicePhase.OFFLINE) }
            findAgain(20, mine)
            return
        }
        val link = links.firstOrNull()
        when {
            // The first device of this account, or someone deleted the link.
            link == null -> found(client, own ?: Group.new(account = true), mine)
            own != null && own.room == link.room -> meet(own.copy(link = ConnectCrypto.base64url(link.key)))
            // Not linked, or the others moved on without this one.
            else -> ask(link.room, link.key, account = true)
        }
    }

    /** What [work] gives, or null when the server couldn't be reached or refused. */
    private suspend fun <T : Any> attempt(work: suspend () -> T): T? = try {
        work()
    } catch (err: CancellationException) {
        throw err
    } catch (_: Exception) {
        null
    }

    private suspend fun found(client: SubsonicClient, made: Group, mine: Int) {
        val links = attempt {
            client.writeLink(made.room, made.linkBytes)
            // Two devices can do this at the same moment; the older link counts.
            client.findLinks()
        }
        if (mine != turn) return
        if (links == null) {
            show { it.copy(phase = DevicePhase.OFFLINE) }
            findAgain(60, mine)
            return
        }
        val first = links.firstOrNull()
        if (first != null && first.room != made.room) {
            links.firstOrNull { it.room == made.room }?.let { extra -> attempt { client.deletePlaylist(extra.playlistId) } }
            if (mine == turn) ask(first.room, first.key, account = true)
            return
        }
        meet(made)
    }

    /** Joins the group's room as one of its devices. */
    private fun meet(joined: Group) {
        val here = profile ?: return
        group = joined
        if (joined != savedGroup(here.id)) host.saveSecret(groupKey(here.id), json.encodeToString(Group.serializer(), joined))
        val lock = ConnectLock.group(joined.secretBytes)
        val link = ConnectLock.link(lock.room, joined.linkBytes)
        val keys = ConnectCrypto.newKeys()
        line?.close()
        me = null
        doors.clear()
        show { it.copy(phase = DevicePhase.CONNECTING, number = null, unanswered = false, devices = it.visitors, requests = emptyList()) }
        lateinit var through: MessengerLine
        through = MessengerLine(host.http, messenger, lock.room, scope, object : MessengerLine.Events {
            override fun onOpen(others: List<String>) {
                val mine = Me(through, keys, lock, link, visit = null)
                me = mine
                show { it.copy(phase = DevicePhase.READY) }
                lookAround()
                shareState(always = true, who = mine)
                if (now.controlling != null && visits[now.controlling] == null) {
                    watching = false
                    startGrace()
                }
            }

            override fun onMessage(from: String, message: String) {
                me?.let { receive(from, message, it) }
            }

            override fun onLeft(connection: String) {
                me?.watchers?.remove(connection)
                forgetRequests(connection)
                gone(connection, visit = null)
            }

            override fun onDown() {
                if (now.phase == DevicePhase.READY) show { it.copy(phase = DevicePhase.OFFLINE) }
            }
        })
        line = through
        if (asleep) through.close()
    }

    /** Joins the room of a visit; the visit keeps itself up from here. */
    internal fun join(visit: Visit) {
        val lock = ConnectLock.group(ConnectCrypto.bytes(visit.kept.secret) ?: ByteArray(0))
        val keys = ConnectCrypto.newKeys()
        lateinit var through: MessengerLine
        through = MessengerLine(host.http, messenger, lock.room, scope, object : MessengerLine.Events {
            override fun onOpen(others: List<String>) {
                val mine = Me(through, keys, lock, link = null, visit = visit)
                visit.me = mine
                if (now.controlling == visit.id) watching = false
                greet(askBack = true, who = mine)
                shareState(always = true, who = mine)
                // Nobody there, or somebody whose phone froze and who won't answer.
                visits.lost(visit)
            }

            override fun onMessage(from: String, message: String) {
                visit.me?.let { receive(from, message, it) }
            }

            override fun onLeft(connection: String) {
                visit.me?.watchers?.remove(connection)
                gone(connection, visit.id)
                if (visit.connection == connection) visits.lost(visit)
            }

            override fun onDown() {
                now.devices.firstOrNull { it.visit == visit.id }?.let { gone(it.connection, visit.id) }
                visits.lost(visit)
            }
        })
        visit.line = through
        if (asleep) through.close()
    }

    /** Leaves it for good: the visit is over, and its songs go with it. */
    internal fun leave(visit: Visit) {
        if (now.controlling == visit.id) letGo()
        visit.me = null
        show { state -> state.copy(devices = state.devices.filter { it.visit != visit.id }, busy = state.busy.takeIf { it != visit.id }) }
        host.player.dropVisit(visit.id)
    }

    /** Sends to everyone in a room, or to one connection there. */
    internal fun say(message: ConnectMessage, connection: String? = null, who: Me?) {
        val sender = who ?: return
        sender.line.send(sender.lock.seal(message.copy(s = sender.session, n = ++sender.count)), connection)
    }

    /** To one device, wherever it is. */
    private fun sayTo(device: LinkedDevice, message: ConnectMessage) = say(message, device.connection, roomWith(device))

    private fun visitor(visit: String): LinkedDevice? = now.devices.firstOrNull { it.visit == visit }

    /** To the other device of [visit], about a direct connection. */
    internal fun signal(visit: Visit, message: ConnectMessage) {
        scope.launch { visitor(visit.id)?.let { sayTo(it, message.copy(to = it.session)) } }
    }

    /** False when that device isn't there right now. */
    internal fun ask(visit: String, message: ConnectMessage): Boolean {
        sayTo(visitor(visit) ?: return false, message)
        return true
    }

    private fun greet(askBack: Boolean, connection: String? = null, who: Me) {
        val hello = introduction("hello", ConnectCrypto.publicText(who.keys)).copy(
            v = ConnectProtocol.VERSION, lib = if (who.visit == null && group?.account == true) "n" else "", ask = if (askBack) true else null,
        )
        say(hello, connection, who)
    }

    internal fun introduction(kind: String, pub: String) = ConnectMessage(kind, id = saved.id, name = now.name, os = host.os, pub = pub)

    /** Asks who is there, and lets go of those who don't answer: a phone that was put to sleep still looks connected. */
    fun lookAround() {
        val open = rooms().filter { it.line.isOpen }
        if (open.isEmpty()) return
        val before = now.devices
        val look = ++looks
        open.forEach { greet(askBack = true, who = it) }
        scope.after(ANSWER_MS) {
            for (old in before) {
                if ((answered[old.id] ?: 0) >= look) continue
                now.devices.firstOrNull { it.id == old.id && it.session == old.session }?.let { gone(it.connection, it.visit) }
            }
        }
    }

    private fun receive(from: String, sealed: String, reader: Me) {
        val visit = reader.visit
        val link = reader.link
        if (link != null && link.fits(sealed)) {
            link.read(sealed)?.let { heardAtTheDoor(from, it, reader.line, link, keeper) }
            return
        }
        val message = reader.lock.read(sealed) ?: return
        if (message.n <= (reader.heard[message.s] ?: 0)) return
        reader.heard[message.s] = message.n

        if (message.k == "hello") {
            if (message.id == saved.id) return
            heardHello(from, message, reader)
            if (message.ask == true) {
                greet(askBack = false, connection = from, who = reader)
                shareState(always = true, connection = from, who = reader)
            }
            return
        }
        val device = now.devices.firstOrNull { it.connection == from && it.session == message.s && it.visit == visit?.id } ?: return
        when (message.k) {
            "state" -> {
                show { state -> state.copy(devices = state.devices.map { if (it.id == device.id) it.copy(state = message) else it }) }
                if (now.controlling == device.id) heardState(message)
            }
            "queue" -> if (now.controlling == device.id) heardQueue(message, device)
            "watch" -> if (message.on == true) {
                reader.watchers += from
                shareQueue(from, reader)
                shareState(always = true, connection = from, who = reader)
            } else {
                reader.watchers -= from
            }
            "cmd" -> if (message.to == reader.session) scope.launch { obey(message, device) }
            "done" -> if (message.to == reader.session) orders.remove(message.c)?.complete(message)
            "moved" -> if (visit == null && message.to == saved.id) moveOn(message, reader)
            "removed" -> if (visit == null && message.to == saved.id) wasRemoved()
            "bye" -> visit?.let { visits.end(it, Visits.How.THERE) }
            "nap" -> visit?.let(visits::naps)
            "art" -> visit?.let { sendCover(it, device, message.id.orEmpty()) }
            "pic" -> visit?.let { visits.covers.heard(it.id, message.id.orEmpty(), message.d?.let(ConnectCrypto::bytes)) }
            "rtc" -> if (visit != null && message.to == reader.session) scope.launch { visit.music.heard(message) }
        }
    }

    /** The other device wants a cover of one of this one's songs. */
    private fun sendCover(visit: Visit, device: LinkedDevice, id: String) {
        val song = visit.music.offeredSong(id)
        scope.launch {
            val picture = song?.let { host.smallCover(it, VisitCovers.SIDE) }
            if (!visit.over) sayTo(device, ConnectMessage("pic", id = id, d = picture?.let(ConnectCrypto::base64url)))
        }
    }

    private fun heardHello(connection: String, hello: ConnectMessage, reader: Me) {
        val visit = reader.visit
        if (visit != null) {
            // The code let in one device, and only that one.
            if (hello.id != visit.peer.id) return
            visits.here(visit, connection, hello)
        }
        val id = visit?.id ?: hello.id ?: return
        answered[id] = looks
        val old = now.devices.firstOrNull { it.id == id }
        val device = LinkedDevice(
            id = id,
            name = hello.name.orEmpty().take(NAME_LENGTH),
            os = hello.os.orEmpty(),
            connection = connection,
            session = hello.s,
            pub = hello.pub.orEmpty(),
            sameLibrary = visit == null && hello.lib == "n" && group?.account == true,
            state = old?.state?.takeIf { old.session == hello.s },
            visit = visit?.id,
        )
        show { state -> state.copy(devices = (state.devices.filter { it.id != id } + device).sortedWith(compareBy({ it.name.lowercase() }, { it.id }))) }
        if (visit == null) remember(KnownDevice(id, device.name, device.os))
        // Back after a dropout, while this Kultr is its remote control.
        if (now.controlling == id && (!watching || old?.session != hello.s)) {
            grace?.cancel()
            watch(device, true)
        }
    }

    private fun watch(device: LinkedDevice, on: Boolean) {
        watching = on
        sayTo(device, ConnectMessage("watch", on = on))
    }

    private fun remember(device: KnownDevice) {
        val here = profile ?: return
        val list = saved.known[here.id].orEmpty()
        if (device !in list) saveKnown(here.id, list.filter { it.id != device.id } + device)
    }

    /** Off the list. One that was only slow to answer still hears of changes. */
    private fun gone(connection: String, visit: String?) {
        val device = now.devices.firstOrNull { it.connection == connection && it.visit == visit } ?: return
        show { state -> state.copy(devices = state.devices.filter { it !== device && it.id != device.id }) }
        // A visit lasts a while longer than this, and ends for both at once.
        if (visit != null) {
            visits[visit]?.let(visits::lost)
        } else if (now.controlling == device.id) {
            // It may only have changed networks.
            startGrace()
        }
    }

    private fun startGrace() {
        grace?.cancel()
        grace = scope.after(GRACE_MS) {
            if (now.controlling == null || now.controlled != null || asleep || visits[now.controlling] != null) return@after
            val name = now.controlledName ?: t("The other device")
            letGo()
            host.message(t("%@ can’t be reached any more.", name), Kind.WARNING)
        }
    }

    // ---------------------------------------------------- being let in --

    /** Asks the devices in [room] to let this one in. */
    private fun ask(room: String, key: ByteArray, account: Boolean) {
        val mine = turn
        val lock = ConnectLock.link(room, key)
        val keys = ConnectCrypto.newKeys()
        val pub = ConnectCrypto.publicText(keys)
        val r = ConnectCrypto.randomBytes(16)
        val q = ConnectCrypto.commitment(pub, r)
        val session = ConnectCrypto.newSession()
        var count = 0
        var checked: ConnectMessage? = null
        var checkedAt = 0.0
        var silent: Job? = null
        line?.close()
        me = null
        group = null
        show {
            it.copy(
                phase = DevicePhase.ASKING, number = null, company = false, unanswered = false, devices = it.visitors, requests = emptyList(),
            )
        }
        lateinit var through: MessengerLine
        through = MessengerLine(host.http, messenger, room, scope, object : MessengerLine.Events {
            private val current get() = mine == turn && line === through && now.phase == DevicePhase.ASKING

            private fun knock() {
                if (!current) return
                val answer = checked
                // The answer only counts for a while. A new question brings a new number.
                if (answer != null && time() - checkedAt > 9 * 60_000) return ask(room, key, account)
                var message = ConnectMessage("ask", s = session, n = ++count, id = saved.id, name = now.name, os = host.os, q = q)
                if (answer != null) message = message.copy(pub = pub, r = ConnectCrypto.base64url(r), t = answer.t)
                through.send(lock.seal(message))
                silent?.cancel()
                if (answer == null) {
                    silent = scope.after(SILENT_MS) {
                        if (current && checked == null && now.company) show { it.copy(unanswered = true) }
                    }
                }
            }

            override fun onOpen(others: List<String>) {
                if (!current) return
                show { it.copy(company = others.isNotEmpty()) }
                knock()
            }

            // Someone opened Kultr on another device: it hasn't heard the question.
            override fun onJoined(connection: String) {
                if (!current) return
                show { it.copy(company = true) }
                knock()
            }

            override fun onMessage(from: String, message: String) {
                val answer = lock.read(message)
                if (answer == null || !current || answer.k == "ask" || answer.to != saved.id || answer.q != q) return
                when (answer.k) {
                    "check" -> {
                        // The first answer counts: another one can't change the number.
                        if (checked != null) return
                        val given = ConnectCrypto.bytes(answer.a.orEmpty()) ?: return
                        checked = answer
                        checkedAt = time()
                        show { it.copy(number = ConnectCrypto.checkNumber(q, r, given), unanswered = false) }
                        knock()
                    }
                    "deny" -> show { it.copy(phase = DevicePhase.DENIED) }
                    "allow" -> {
                        // Nobody can have compared a number that wasn't shown yet.
                        val check = checked ?: return
                        val given = opened(answer, keys) ?: return
                        val joined = Group(given.s, given.p, account)
                        // The number came from this group, and nobody in between.
                        if (ConnectCrypto.base64url(ConnectCrypto.checkAnswer(joined.secretBytes, q, check.t ?: return)) != check.a) return
                        // Only the account's own devices know the secret this room is made from.
                        if (account && joined.room != room) return
                        if (!account) {
                            // Whoever has the code is the device that showed it.
                            meet(joined)
                            linked()
                            return
                        }
                        // Everyone who can change the account's playlists could have led this
                        // device to a group of their own. Only the person knows better.
                        offered = joined to mine
                        line?.close()
                        line = null
                        show { it.copy(phase = DevicePhase.CONFIRMING) }
                    }
                }
            }
        })
        line = through
        if (asleep) through.close()
    }

    private fun linked() = host.message(t("This device is linked. Your devices are under Konnekt."), Kind.SUCCESS)

    /** The answer to "Did you just allow this device?" */
    fun confirmLink(yes: Boolean) {
        val (joined, mine) = offered ?: return
        offered = null
        if (mine != turn || now.phase != DevicePhase.CONFIRMING) return
        if (yes) {
            meet(joined)
            linked()
            return
        }
        show { it.copy(phase = DevicePhase.DENIED) }
        host.message(
            t("Not linked. If none of your devices asked you, someone else can get into your Navidrome account: change its password."), Kind.WARNING,
        )
    }

    /** The handover inside an `allow` or `moved`, or null when it isn't one for this device. */
    private fun opened(message: ConnectMessage, keys: KeyPair): Handover? = runCatching {
        json.decodeFromString(Handover.serializer(), String(ConnectCrypto.openBox(saved.id, keys, message.pub!!, message.box!!)))
    }.getOrNull()

    private fun handover(group: Group): ByteArray = json.encodeToString(Handover.serializer(), Handover(group.secret, group.link)).toByteArray()

    private fun closeRequests(questions: Collection<String>) {
        if (questions.isEmpty()) return
        doors.keys.removeAll(questions.toSet())
        show { state -> state.copy(requests = state.requests.filter { it.q !in questions }) }
    }

    private fun forgetRequests(connection: String) = closeRequests(doors.filterValues { it.from == connection }.keys.toList())

    private fun heardAtTheDoor(from: String, message: ConnectMessage, through: MessengerLine, lock: ConnectLock, keeper: Doorkeeper) {
        if (message.k == "check") return
        if (message.k != "ask") {
            // Answered on another device.
            val question = message.q ?: return
            if (doors[question]?.id == message.to) closeRequests(listOf(question))
            return
        }
        val id = message.id ?: return
        val here = group ?: return
        if (id == saved.id) return
        val q = message.q
        if (q == null) {
            // Up to 2.5, a device in between could have made the numbers match.
            if (time() - oldKultrAt > 10 * 60_000) {
                host.message(
                    t("“%@” wants to be linked for Konnekt, but its Kultr is too old. Update it first.", message.name.orEmpty().take(NAME_LENGTH)),
                    Kind.WARNING,
                )
            }
            oldKultrAt = time()
            return
        }
        val clock = System.currentTimeMillis()
        if (q in refused || !keeper.hears(q, clock)) return
        val pub = message.pub
        if (pub == null) {
            val step = Doorkeeper.stepAt(clock)
            val answer = ConnectCrypto.base64url(ConnectCrypto.checkAnswer(here.secretBytes, q, step))
            through.send(lock.seal(ConnectMessage("check", s = ConnectCrypto.newSession(), n = 1, to = id, q = q, t = step, a = answer)), from)
            return
        }
        val r = ConnectCrypto.bytes(message.r.orEmpty()) ?: return
        val step = message.t ?: return
        if (!Doorkeeper.timely(step, clock) || ConnectCrypto.commitment(pub, r) != q) return
        val number = ConnectCrypto.checkNumber(q, r, ConnectCrypto.checkAnswer(here.secretBytes, q, step))
        // One for each connection, and none that pushes another off the screen.
        closeRequests(doors.filter { (other, door) -> other != q && door.from == from }.keys.toList())
        if (q !in doors && doors.size >= Doorkeeper.WAITING) return
        doors[q] = Door(through, lock, id, pub, from)
        val request = JoinRequest(q, id, message.name.orEmpty().take(NAME_LENGTH), message.os.orEmpty(), number)
        show { state ->
            val known = state.requests.any { it.q == q }
            state.copy(requests = if (known) state.requests.map { if (it.q == q) request else it } else state.requests + request)
        }
    }

    /** The answer to "Allow this device?" about the question [q]. */
    fun answer(q: String, allow: Boolean) {
        val door = doors[q]
        closeRequests(listOf(q))
        val here = group
        if (door == null || here == null) return
        var message = ConnectMessage(if (allow) "allow" else "deny", s = ConnectCrypto.newSession(), n = 1, to = door.id, q = q)
        if (allow) {
            val made = runCatching { ConnectCrypto.boxFor(door.id, door.pub, handover(here)) }.getOrNull() ?: return
            message = message.copy(pub = made.pub, box = made.box)
        } else {
            refused += q
        }
        door.line.send(door.lock.seal(message))
        // The code has done its work. Through the account, the other end asks back.
        if (allow) if (door.line === codeLine) hideCode() else host.message(t("Now confirm it on the other device."), Kind.INFO)
    }

    /** Leaves the question for another time, or another device. */
    fun ignoreRequests() = closeRequests(now.requests.map { it.q })

    // ------------------------------------------------------------- codes --

    /** Shows a code another device can type in to be linked with this one. */
    fun showCode() {
        hideCode()
        if (profile == null) return
        // The device's own music has no account to meet through: the first code makes the group.
        if (group == null) meet(Group.new(account = false))
        val mine = turn
        val code = ConnectCrypto.newCode()
        show { it.copy(code = code) }
        scope.launch {
            // On its own: this takes a moment on purpose.
            val link = withContext(Dispatchers.Default) { ConnectCrypto.linkOfCode(code) }
            if (mine != turn || now.code != code) return@launch
            val lock = ConnectLock.link(link.room, link.key)
            val codeKeeper = Doorkeeper()
            codeLine = MessengerLine(host.http, messenger, link.room, scope, object : MessengerLine.Events {
                override fun onMessage(from: String, message: String) {
                    val through = codeLine ?: return
                    lock.read(message)?.let { heardAtTheDoor(from, it, through, lock, codeKeeper) }
                }

                override fun onLeft(connection: String) = forgetRequests(connection)
            })
            codeTimer = scope.after(CODE_MS, ::hideCode)
        }
    }

    fun hideCode() {
        codeTimer?.cancel()
        val old = codeLine
        codeLine = null
        // An answer may still be on its way through it.
        if (old != null) scope.after(3_000) { old.close() }
        if (now.code != null) show { it.copy(code = null) }
    }

    /** Asks the device that shows [code] to link this one. */
    fun enterCode(code: String) {
        // Typing in a code says it all: the switch goes on with it.
        if (!saved.enabled) setEnabled(true)
        if (profile == null) {
            host.message(t("Sign in to a server or choose a music folder first."), Kind.WARNING)
            return
        }
        val mine = ++turn
        retry?.cancel()
        letGoOfOwn()
        hideCode()
        show { it.copy(phase = DevicePhase.CONNECTING) }
        scope.launch {
            val link = withContext(Dispatchers.Default) { ConnectCrypto.linkOfCode(code) }
            if (mine == turn) ask(link.room, link.key, account = false)
        }
    }

    // -------------------------------------------------------- the switch --

    fun setEnabled(on: Boolean) {
        // Switched off, this device is nobody's: the visits end too.
        if (!on) visits.endAll()
        save(saved.copy(enabled = on))
        show { it.copy(enabled = on) }
        refreshConnection()
    }

    /** An empty name brings back the phone's own. */
    fun rename(text: String) {
        val name = text.trim().take(NAME_LENGTH).takeIf { it != host.defaultName }.orEmpty()
        if (name == saved.name) return
        save(saved.copy(name = name))
        show { it.copy(name = name.ifEmpty { host.defaultName }) }
        rooms().forEach { greet(askBack = false, who = it) }
    }

    /** From "waiting to be let in" or "not allowed": asks again, or goes back to the group it had. */
    fun askAgain() {
        val mine = ++turn
        retry?.cancel()
        line?.close()
        line = null
        show { it.copy(phase = DevicePhase.CONNECTING) }
        scope.launch { find(mine) }
    }

    /** Nobody left to let this device in: a new group that begins with it. The others have to ask from now on. */
    fun startOver() {
        val here = profile ?: return
        val client = here.client ?: return
        val mine = ++turn
        line?.close()
        line = null
        show { it.copy(phase = DevicePhase.CONNECTING) }
        scope.launch {
            val done = attempt { client.findLinks().forEach { client.deletePlaylist(it.playlistId) } }
            if (mine != turn) return@launch
            if (done == null) {
                show { it.copy(phase = DevicePhase.OFFLINE) }
                findAgain(20, mine)
                return@launch
            }
            saveKnown(here.id, emptyList())
            found(client, Group.new(account = true), mine)
        }
    }

    /**
     * Removes a device. The group gets a new secret, which every other device
     * that is connected is handed in a box only it can open; the removed one
     * is left with the old one. Devices that are off right now have to ask
     * again.
     *
     * The link in the account changes first: while it still leads to the old
     * room, the removed device would find its way back to whoever comes there.
     */
    fun removeDevice(id: String) {
        val here = profile ?: return
        val old = group ?: return
        if (me == null) return
        val mine = turn
        val next = Group.new(old.account)
        scope.launch {
            if (next.account) {
                val written = here.client?.let { client ->
                    attempt { client.writeLink(next.room, next.linkBytes, client.findLinks().firstOrNull()?.playlistId) }
                }
                if (written == null) {
                    host.message(t("Your server couldn’t be reached, so the device wasn’t removed. Try again when it answers."), Kind.WARNING)
                    return@launch
                }
            }
            // Kept at once: from here on nobody else has the new secret.
            host.saveSecret(groupKey(here.id), json.encodeToString(Group.serializer(), next))
            // Another library was picked meanwhile, or the switch turned off.
            if (mine != turn || group !== old) return@launch
            if (now.controlling == id) letGo()
            val devices = now.devices.filter { it.visit == null }
            for (device in devices) {
                if (device.id == id) {
                    sayTo(device, ConnectMessage("removed", to = id))
                } else {
                    val made = runCatching { ConnectCrypto.boxFor(device.id, device.pub, handover(next)) }.getOrNull() ?: continue
                    sayTo(device, ConnectMessage("moved", to = device.id, pub = made.pub, box = made.box))
                }
            }
            saveKnown(here.id, saved.known[here.id].orEmpty().filter { known -> known.id != id && devices.any { it.id == known.id } })
            val then = ++turn
            show { it.copy(phase = DevicePhase.CONNECTING) }
            // The messages above are still on their way out.
            delay(400)
            if (then == turn) meet(next)
        }
    }

    private fun moveOn(message: ConnectMessage, was: Me) {
        val here = profile ?: return
        val old = group ?: return
        val given = opened(message, was.keys) ?: return
        // Whoever moved along says hello there; the others aren't linked any more.
        saveKnown(here.id, emptyList())
        turn++
        meet(Group(given.s, given.p, old.account))
    }

    private fun wasRemoved() {
        profile?.let { forget(it.id) }
        setEnabled(false)
        host.message(t("This device was removed from Konnekt."), Kind.WARNING)
    }

    // ---------------------------------------------------- shared devices --

    /** Shows a code that connects one other device for a while, whoever's it is. */
    fun showVisitCode() {
        if (!saved.enabled) setEnabled(true)
        visits.showCode()
    }

    fun hideVisitCode() = visits.hideCode()

    /** What was typed or scanned: links this device, connects it with somebody else's, or looks for the one that wants to be signed in. */
    fun enter(typed: TypedCode) = when (typed.kind) {
        CodeKind.LINK -> enterCode(typed.code)
        CodeKind.VISIT -> visits.enterCode(typed.code)
        CodeKind.LOGIN -> logins.look(typed.code)
    }

    /** The ✕ beside its name. */
    fun disconnect(visit: String) {
        visits[visit]?.let { visits.end(it, Visits.How.HERE) }
    }

    /** For the player: a song of somebody else's. Null when that device isn't connected any more. From any thread. */
    fun visitorSong(song: Song): VisitorSong? = visits[song.kultrVisit?.visit]?.let { VisitorSong(it, song) }

    /** The picture behind a visitor's cover id ([Visiting.coverOf]), or null when there is none. From any thread. */
    suspend fun cover(visit: String, song: String): ByteArray? =
        withContext(scope.coroutineContext.minusKey(Job)) { if (visits[visit] == null) null else visits.covers.get(visit, song) }

    // ----------------------------------------------- in the background --

    /** The app is about to be put to sleep: says goodbye, so nobody waits for an answer. */
    fun sleep() {
        if (asleep) return
        asleep = true
        visits.sleep()
        line?.close()
        codeLine?.close()
        if (now.phase == DevicePhase.READY) show { it.copy(phase = DevicePhase.OFFLINE) }
    }

    /** The app is in front again, or plays. */
    fun wake() {
        val slept = asleep
        asleep = false
        if (slept && me != null && now.phase == DevicePhase.OFFLINE) show { it.copy(phase = DevicePhase.CONNECTING) }
        line?.resume()
        codeLine?.resume()
        visits.wake()
        logins.wake()
        if (!slept) lookAround()
    }

    /** The network is back, or another one. */
    fun networkChanged() {
        if (asleep) return
        line?.resume()
        visits.networkChanged()
    }

    // --------------------------------------------- playing for the others --

    /** The player here did something: the others may want to know. */
    fun playerChanged() {
        if (rooms().isEmpty()) return
        if (isWatched() && queueTimer == null) {
            val own = host.player.picture
            // A long queue travels in part, and the part moves along with the track.
            if (own.queue != sharedQueue || (own.index != sharedIndex && own.queue.size > ConnectProtocol.WINDOW)) {
                queueTimer = scope.after(200) {
                    queueTimer = null
                    shareQueue()
                }
            }
        }
        shareSoon()
    }

    private fun shareSoon() {
        if (shareTimer != null || rooms().isEmpty()) return
        shareTimer = scope.after(150) {
            shareTimer = null
            shareState(always = false)
        }
    }

    /** [song] as a device on [visit] hears of it, or one of the person's own. */
    private fun refFor(song: Song, visit: Visit?, karousel: Boolean = false) = visit?.music?.ref(song, karousel) ?: SongRef.of(song, karousel)

    /** What this device itself is doing. As a remote control, its own music is paused and out of sight. */
    private fun stateMessage(visit: Visit?): ConnectMessage {
        val own = host.player.picture
        return ConnectMessage(
            "state",
            p = own.playing.word,
            i = own.index,
            total = own.queue.size,
            pos = host.player.positionMs.coerceAtLeast(0).toDouble(),
            dur = own.durationMs.coerceAtLeast(0).toDouble(),
            vol = host.player.volume?.toDouble(),
            shuffle = own.shuffle,
            karousel = own.karousel,
            repeat = own.repeat.word,
            src = own.source,
            song = own.current?.let { refFor(it, visit) },
        )
    }

    /** Tells the others what is playing here, when that changed or [always]: everyone, one room, or one device in it. */
    private fun shareState(always: Boolean, connection: String? = null, who: Me? = null) {
        val audience = who?.let(::listOf) ?: rooms()
        if (audience.isEmpty()) return
        val state = stateMessage(visit = null)
        val pos = state.pos ?: 0.0
        val signature = state.copy(pos = null, dur = state.dur?.div(1000)?.roundToLong()?.toDouble())
        val last = shared
        if (!always && last != null) {
            // The others run the clock themselves; only a jump is news.
            val expected = last.pos + if (state.p == Playing.PLAYING.word) time() - last.at else 0.0
            if (signature == last.signature && abs(expected - pos) < 1_500) return
        }
        if (connection == null && who == null) shared = Shared(signature, pos, time())
        for (one in audience) say(if (one.visit == null) state else stateMessage(one.visit), connection, one)
    }

    /** The queue, for one device that asked or for everyone who shows it. */
    private fun shareQueue(connection: String? = null, who: Me? = null) {
        val own = host.player.picture
        val part = ConnectProtocol.windowOf(own.queue.size, own.index)
        if (connection == null) {
            sharedQueue = own.queue
            sharedIndex = own.index
        }
        for (one in who?.let(::listOf) ?: rooms()) {
            val listeners = connection?.let(::listOf) ?: one.watchers.toList()
            if (listeners.isEmpty()) continue
            val songs = own.queue.slice(part).map { refFor(it.song, one.visit, it.karousel) }
            val message = ConnectMessage("queue", from = part.first, total = own.queue.size, i = own.index, songs = songs)
            listeners.forEach { say(message, it, one) }
        }
    }

    private suspend fun obey(command: ConnectMessage, from: LinkedDevice) {
        // Two devices can't be each other's remote control: this one plays now.
        letGo()
        val player = host.player
        var result = Result(ok = true)
        when (command.order) {
            "play" -> if (!player.picture.playing.isActive) player.play()
            "pause" -> if (player.picture.playing.isActive) player.pause()
            "next" -> player.next()
            "previous" -> player.previous()
            "mix" -> player.mix()
            "seek" -> player.seekTo(max(0L, (command.pos ?: 0.0).roundToLong()))
            "volume" -> player.setVolume((command.vol ?: 100.0).roundToInt().coerceIn(0, 100))
            "shuffle" -> player.cycleShuffle()
            "repeat" -> player.cycleRepeat()
            "clear" -> player.clearUpcoming()
            "give" -> {
                // It wants to hear there what plays here: the same as picking it from here.
                sayTo(from, ConnectMessage("done", to = command.s, c = command.c, ok = true))
                playOn(from.id)
                return
            }
            "jump", "remove", "move" -> {
                val queue = player.picture.queue
                val place = ConnectProtocol.placeOf(command.id.orEmpty(), command.i ?: 0, queue.map { Visiting.wireId(it.song, from.visit) })
                if (place != null) {
                    when (command.order) {
                        "jump" -> player.jumpTo(place)
                        "remove" -> player.remove(place)
                        else -> player.move(place, (command.dest ?: place).coerceIn(0, queue.size - 1))
                    }
                }
            }
            "add", "start", "load" -> result = take(command, from)
            else -> result = Result(ok = false, why = "failed")
        }
        sayTo(from, ConnectMessage("done", to = command.s, c = command.c, ok = result.ok, missing = result.missing.takeIf { it > 0 }, why = result.why))
        shareSoon()
    }

    /** Songs from another device: into the queue, played, or taken over as they are. */
    private suspend fun take(command: ConnectMessage, from: LinkedDevice): Result {
        val refs = command.songs.orEmpty()
        val all = songsFor(refs, from, command.b)
        val songs = all.filterNotNull()
        val missing = all.size - songs.size
        if (songs.isEmpty()) return Result(ok = false, missing = missing, why = "missing")
        val player = host.player
        if (command.order == "add") {
            player.add(songs, next = command.at == "next")
            return Result(ok = true, missing = missing)
        }
        // The song asked for, or the next one after it that is here.
        val asked = (command.i ?: 0).coerceIn(0, all.size - 1)
        val index = min(all.take(asked).count { it != null }, songs.size - 1)
        val play = command.order == "start" || command.play == true
        // Somebody else's music: make sure it gets here before anything stops.
        val first = songs[index]
        if (first.kultrVisit != null && !first.isRadio && visits[from.visit]?.music?.reach(first) != true) {
            return Result(ok = false, missing = missing, why = "unreachable")
        }
        if (command.order == "start") {
            player.start(songs, index, command.src.orEmpty())
        } else {
            player.takeOver(
                queue = refs.zip(all).mapNotNull { (ref, song) -> song?.let { QueuedSong(it, ref.k == true) } },
                index = index,
                positionMs = if (all[asked] == null) 0 else max(0L, (command.pos ?: 0.0).roundToLong()),
                play = play,
                source = command.src.orEmpty(),
                repeat = repeatOf(command.repeat),
            )
        }
        if (!play) return Result(ok = true, missing = missing)
        val sounds = player.settled()
        if (sounds && command.order == "load") host.message(t("%@ moved its music here.", from.name))
        return Result(ok = sounds, missing = missing, why = if (sounds) null else "failed")
    }

    /**
     * The songs in this library; null for the ones it doesn't have. On a
     * visit the songs are the other device's and play from there, but for
     * those it got from here in the first place.
     */
    private suspend fun songsFor(refs: List<SongRef>, from: LinkedDevice, base: String? = null): List<Song?> {
        val wanted = if (from.visit == null) refs else refs.filter { it.v == true }
        val byId = if (wanted.isEmpty()) emptyMap() else host.songsByIds(wanted.map { it.id }).associateBy { it.id }
        if (from.visit == null) return ConnectProtocol.findSongs(refs, from.sameLibrary, byId) { host.allSongs() }
        val covers = HashMap<String, String>()
        return refs.map { ref ->
            when {
                ref.v == true -> byId[ref.id] ?: visits[from.visit]?.music?.offeredSong(ref.id)
                // A third device's: only the one it is on has a way to it.
                Visiting.isVisiting(ref.id) -> null
                else -> ref.toVisitor(from.visit, base, cover = ref.ai?.let { album -> covers.getOrPut(album) { ref.id } } ?: ref.id)
            }
        }
    }

    /** Songs as they travel to [device], on a visit with addresses it can play them from. */
    private suspend fun packed(songs: List<QueuedSong>, device: LinkedDevice?): Packed =
        visits[device?.visit]?.music?.pack(songs) ?: Packed(songs.map { SongRef.of(it.song, it.karousel) })

    // ------------------------------------------ being the remote control --

    private suspend fun order(device: LinkedDevice, what: ConnectMessage): Result {
        val c = ++orderCount
        val answer = CompletableDeferred<ConnectMessage>()
        orders[c] = answer
        sayTo(device, what.copy(to = device.session, c = c))
        // Orders that start music wait for it to load.
        val done = withTimeoutOrNull(if (what.order == "start" || what.order == "load") LOAD_MS else ORDER_MS) { answer.await() }
        orders -= c
        return if (done == null) Result(ok = false, why = "failed") else Result(done.ok == true, done.missing ?: 0, done.why)
    }

    /** Tells the controlled device to do something, and the person when it couldn't. */
    private fun tell(what: ConnectMessage) = tell { what }

    private fun tell(what: suspend (LinkedDevice) -> ConnectMessage) {
        val device = now.controlled
        if (device == null || roomWith(device)?.line?.isOpen != true) {
            host.message(t("%@ can’t be reached right now.", now.controlledName ?: t("The other device")), Kind.WARNING)
            return
        }
        scope.launch { report(device, order(device, what(device))) }
    }

    private fun report(device: LinkedDevice, result: Result): Boolean {
        when {
            result.ok && result.missing == 1 -> host.message(t("1 track left out: not on %@.", device.name))
            result.ok && result.missing > 0 -> host.message(t("%@ tracks left out: not on %@.", result.missing, device.name))
            result.ok -> Unit
            result.why == "blocked" -> host.message(t("%@ has to be clicked once before it may play. Then try again.", device.name), Kind.WARNING)
            result.why == "missing" -> host.message(t("%@ doesn’t have this music.", device.name), Kind.WARNING)
            result.why == "unreachable" -> host.message(
                t("The music can’t get to %@: your server can’t be reached from there, and the two devices found no direct way to each other. It may work when one of them is on another network.", device.name),
                Kind.WARNING,
            )
            else -> host.message(t("%@ didn’t answer.", device.name), Kind.WARNING)
        }
        return result.ok
    }

    private fun clockNow(): Double {
        val pos = clock.pos + if (clock.runs) time() - clock.at else 0.0
        return if (clock.dur > 0) min(pos, clock.dur) else pos
    }

    private fun setClock(pos: Double, runs: Boolean, dur: Double = clock.dur) {
        clock = Clock(pos, time(), runs, dur)
    }

    private fun heardState(state: ConnectMessage) {
        theirs = state
        setClock(state.pos ?: 0.0, runs = state.p == Playing.PLAYING.word, dur = state.dur ?: 0.0)
        if (time() > volumeHeldUntil) show { it.copy(volume = state.vol?.roundToInt()) }
        // The queue comes in its own message; until it does, the old one stays.
        val index = (state.i ?: 0) - shownFrom
        if (shown.getOrNull(index)?.id == state.song?.id) shownIndex = index
        showTheirs()
    }

    private fun heardQueue(message: ConnectMessage, device: LinkedDevice) {
        val mine = ++queueCount
        scope.launch {
            val refs = message.songs.orEmpty()
            val found = songsFor(refs, device)
            // Another one may have come in the meantime.
            if (mine != queueCount || now.controlling != device.id) return@launch
            // Not in this library: shown by name, without a cover it couldn't load.
            shown = refs.zip(found) { ref, song -> Shown(song ?: ref.toStranger(), ref.id, ref.k == true, here = song != null) }
            shownFrom = message.from ?: 0
            shownIndex = (message.i ?: 0) - shownFrom
            showTheirs()
        }
    }

    /** Puts the other device's player on this screen. */
    private fun showTheirs() {
        if (now.controlling == null) return
        val state = theirs
        val current = shown.getOrNull(shownIndex)?.song
        host.show(
            PlayerPicture(
                playing = if (current == null) Playing.IDLE else Playing.of(state?.p),
                queue = shown.map { QueuedSong(it.song, it.karousel) },
                index = if (current == null) -1 else shownIndex,
                durationMs = if (clock.dur > 0) clock.dur.toLong() else (current?.duration ?: 0) * 1000L,
                shuffle = state?.shuffle == true,
                karousel = state?.karousel == true,
                repeat = repeatOf(state?.repeat),
                source = state?.src.orEmpty(),
            ),
        )
    }

    /**
     * Shows [device]'s music here instead of this device's own. [from] is
     * where the queue on screen begins in that device's, when it was just
     * moved there; otherwise the screen starts with the song that plays there.
     */
    private fun takeControl(device: LinkedDevice, moved: PlayerPicture?, from: Int = 0) {
        now.controlled?.let { if (it.id != device.id) watch(it, false) }
        if (moved != null) {
            shown = moved.queue.map { Shown(it.song, Visiting.wireId(it.song, device.visit), it.karousel, here = true) }
            shownFrom = from
            shownIndex = moved.index
        } else {
            val song = device.state?.song
            shown = listOfNotNull(
                song?.let {
                    val visitor = if (device.visit != null && it.v != true) it.toVisitor(device.visit, base = null) else null
                    Shown(visitor ?: if (device.sameLibrary) it.toSong() else it.toStranger(), it.id, false, here = visitor != null || device.sameLibrary)
                },
            )
            shownFrom = device.state?.i ?: 0
            shownIndex = if (song == null) -1 else 0
        }
        grace?.cancel()
        volumeHeldUntil = 0.0
        show { it.copy(controlling = device.id, volume = device.state?.vol?.roundToInt()) }
        host.control(remote)
        val state = device.state
        if (state != null) heardState(state) else showTheirs()
        watch(device, true)
        shareSoon()
    }

    /** Stops being the remote control. That device plays on; this one shows its own music again, paused. */
    fun letGo() {
        if (now.controlling == null) return
        now.controlled?.let { watch(it, false) }
        grace?.cancel()
        queueCount++
        theirs = null
        shown = emptyList()
        show { it.copy(controlling = null, volume = null) }
        host.control(null)
    }

    /**
     * Picking a device. What plays here moves there, song, place and queue.
     * If nothing plays here but music is on there already, this just becomes
     * its remote control.
     */
    fun playOn(id: String) {
        val device = now.devices.firstOrNull { it.id == id }
        if (device == null || now.busy != null || now.controlling == id) return
        val from = now.controlled
        val screen = if (now.controlling == null) host.player.picture else theirPicture()
        if (screen.queue.isEmpty() || (!screen.playing.isActive && device.isPlaying)) {
            takeControl(device, moved = null)
            return
        }
        val part = ConnectProtocol.windowOf(screen.queue.size, screen.index)
        show { it.copy(busy = id) }
        scope.launch {
            val songs = packed(screen.queue.slice(part), device)
            val load = ConnectMessage.load(
                songs,
                index = max(0, screen.index) - part.first,
                positionMs = if (now.controlling == null) host.player.positionMs else clockNow().toLong(),
                play = screen.playing.isActive,
                source = screen.source,
                repeat = screen.repeat.word,
            )
            val result = order(device, load)
            show { it.copy(busy = null) }
            val there = now.devices.firstOrNull { it.id == id }
            if (!report(device, result) || there == null) return@launch
            if (from != null) launch { order(from, ConnectMessage.order("pause")) }
            takeControl(there, moved = screen, from = -part.first)
        }
    }

    private fun theirPicture() = PlayerPicture(
        playing = Playing.of(theirs?.p),
        queue = shown.map { QueuedSong(it.song, it.karousel) },
        index = shownIndex,
        repeat = repeatOf(theirs?.repeat),
        source = theirs?.src.orEmpty(),
    )

    /** Brings the music back to this device, and pauses the other one. */
    fun playHere() {
        if (now.controlling == null) return
        val there = now.controlled
        if (there?.visit != null && shown.getOrNull(shownIndex)?.song?.kultrVisit?.visit == there.visit) {
            // Its music, not ours: it has to send it over, as if it had picked this device.
            show { it.copy(busy = saved.id) }
            scope.launch {
                val result = order(there, ConnectMessage.order("give"))
                show { it.copy(busy = null) }
                report(there, result)
            }
            return
        }
        val queue = shown
        val songs = queue.filter { it.here }
        if (queue.isNotEmpty() && songs.isEmpty()) {
            host.message(t("This music isn’t on this device, so it plays on over there."), Kind.WARNING)
            letGo()
            return
        }
        val screen = theirPicture()
        val position = if (queue.getOrNull(screen.index)?.here == true) clockNow().toLong() else 0
        val index = min(queue.take(max(0, screen.index)).count { it.here }, songs.size - 1)
        now.controlled?.let { device -> scope.launch { order(device, ConnectMessage.order("pause")) } }
        letGo()
        if (songs.isEmpty()) return
        host.player.takeOver(songs.map { QueuedSong(it.song, it.karousel) }, index, position, screen.playing.isActive, screen.source, screen.repeat)
    }

    /** The volume slider: the controlled device's, or Kultr's own here. */
    fun setVolume(percent: Int) {
        if (now.controlling == null) {
            host.player.setVolume(percent)
            return
        }
        show { it.copy(volume = percent) }
        volumeHeldUntil = time() + 1_000
        // Sliders say many things a second; the last one is the one that counts.
        if (volumeTimer != null) return
        volumeTimer = scope.after(200) {
            volumeTimer = null
            now.volume?.let { tell(ConnectMessage.volume(it)) }
        }
    }

    /** The player's buttons while another device is controlled. */
    private val remote = object : RemotePlayer {
        override val positionMs: Long get() = max(0.0, clockNow()).toLong()

        /** Shows it at once; the device says it again when it has done it. */
        private fun pretend(playing: Playing) {
            setClock(clockNow(), runs = playing == Playing.PLAYING)
            theirs = theirs?.copy(p = playing.word)
            showTheirs()
        }

        override fun resume() {
            if (theirs?.p == Playing.PLAYING.word) return
            pretend(Playing.PLAYING)
            tell(ConnectMessage.order("play"))
        }

        override fun pause() {
            pretend(Playing.PAUSED)
            tell(ConnectMessage.order("pause"))
        }

        override fun toggle() = if (Playing.of(theirs?.p).isActive) pause() else resume()
        override fun next() = tell(ConnectMessage.order("next"))
        override fun previous() = tell(ConnectMessage.order("previous"))
        override fun mix() = tell(ConnectMessage.order("mix"))
        override fun clearUpcoming() = tell(ConnectMessage.order("clear"))
        override fun cycleShuffle() = tell(ConnectMessage.order("shuffle"))
        override fun cycleRepeat() = tell(ConnectMessage.order("repeat"))

        override fun seekTo(positionMs: Long) {
            setClock(positionMs.toDouble(), runs = clock.runs)
            if (seekTimer != null) return
            seekTimer = scope.after(200) {
                seekTimer = null
                tell(ConnectMessage.seek(clockNow().roundToLong()))
            }
        }

        override fun jumpTo(index: Int) {
            shown.getOrNull(index)?.let { tell(ConnectMessage.jump(shownFrom + index, it.id)) }
        }

        override fun remove(index: Int) {
            shown.getOrNull(index)?.let { tell(ConnectMessage.remove(shownFrom + index, it.id)) }
        }

        override fun move(from: Int, to: Int) {
            shown.getOrNull(from)?.let { tell(ConnectMessage.move(shownFrom + from, it.id, shownFrom + to)) }
        }

        override fun start(songs: List<Song>, index: Int, source: String) {
            val part = ConnectProtocol.windowOf(songs.size, index)
            tell { device -> ConnectMessage.start(packed(songs.slice(part).map(::QueuedSong), device), index - part.first, source) }
        }

        override fun add(songs: List<Song>, next: Boolean) =
            tell { device -> ConnectMessage.add(packed(songs.take(ConnectProtocol.WINDOW).map(::QueuedSong), device), next) }
    }

    internal companion object {
        const val SAVE_KEY = "devices"
        const val NAME_LENGTH = 60
        const val ANSWER_MS = 2_500L
        const val SILENT_MS = 8_000L
        const val ORDER_MS = 8_000L
        const val LOAD_MS = 25_000L
        const val GRACE_MS = 15_000L
        const val CODE_MS = 10 * 60_000L
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        val RepeatMode.word: String get() = name.lowercase()

        fun repeatOf(word: String?): RepeatMode = RepeatMode.entries.firstOrNull { it.name.lowercase() == word } ?: RepeatMode.OFF
    }
}
