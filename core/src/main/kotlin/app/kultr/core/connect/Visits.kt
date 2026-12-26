package app.kultr.core.connect

import app.kultr.core.connect.DevicesHost.Kind
import app.kultr.core.util.t
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap

/** A visit as it is kept: enough to get back to it after Kultr was closed for a moment. */
@Serializable
internal data class SavedVisit(
    val id: String,
    /** What the two rooms and keys are made from, as with a group. */
    val secret: String,
    val peer: KnownDevice,
    /** When the two last had each other, in milliseconds. */
    val at: Long,
    /** One of the two said that it goes to sleep. */
    val asleep: Boolean = false,
    /** Share links made on the server for it, by library. */
    val links: Map<String, List<String>> = emptyMap(),
)

/** As the list shows it. [serving]: it gets music straight from this device, so Kultr has to stay awake here. */
data class VisitShown(val id: String, val peer: KnownDevice, val here: Boolean, val asleep: Boolean, val serving: Boolean)

/** Another device that isn't the person's own, connected for a while. */
internal class Visit(var kept: SavedVisit) {
    val id: String get() = kept.id
    val peer: KnownDevice get() = kept.peer

    /** This device in the visit's room, once it is there. */
    var me: Me? = null
    var line: MessengerLine? = null

    /** The other device's connection, or null while it is away. */
    var connection: String? = null
    var timer: Job? = null
    lateinit var music: VisitMusic
    var serving = false

    @Volatile
    var over = false
}

/**
 * Visits: a device that isn't the person's own, connected with a code for a
 * while. It may be in another network and signed in to nothing; either of the
 * two can play its music on the other.
 *
 * A visit ends when one of them says so, or when they have lost each other
 * for a minute. Then nothing is left of it, and the next one takes a new code.
 */
internal class Visits(
    private val center: DeviceCenter,
    private val host: DevicesHost,
    private val scope: CoroutineScope,
    private val messenger: String,
) {
    @Serializable
    private data class Kept(
        val visits: List<SavedVisit> = emptyList(),
        /** Share links on a server that couldn't be deleted yet, by library. */
        val oldLinks: Map<String, List<String>> = emptyMap(),
    )

    private val open = ConcurrentHashMap<String, Visit>()
    private var oldLinks: Map<String, List<String>> = emptyMap()
    val covers = VisitCovers { visit, song -> center.ask(visit, ConnectMessage("art", id = song)) }

    val all: Collection<Visit> get() = open.values
    operator fun get(id: String?): Visit? = id?.let { open[it] }

    init {
        // So a Kultr that was closed knows how long ago the two had each other.
        scope.launch {
            while (true) {
                delay(30_000)
                if (all.any { it.connection != null }) changed()
            }
        }
    }

    private fun changed() {
        val now = System.currentTimeMillis()
        for (visit in all) if (visit.connection != null) visit.kept = visit.kept.copy(at = now)
        val kept = Kept(all.map { it.kept }, oldLinks)
        host.saveSecret(SAVE_KEY, if (kept == Kept()) null else DeviceCenter.json.encodeToString(Kept.serializer(), kept))
        val shown = all.map { VisitShown(it.id, it.peer, it.connection != null, it.kept.asleep, it.serving) }.sortedWith(compareBy({ it.peer.name.lowercase() }, { it.id }))
        center.show { it.copy(visits = shown) }
    }

    private fun start(from: SavedVisit) {
        val visit = Visit(from)
        visit.music = VisitMusic(
            visit, host, scope,
            signal = { message -> center.signal(visit, message) },
            made = { library, share ->
                scope.launch {
                    if (visit.over) {
                        // The visit ended while the server was at it.
                        leaveLinks(mapOf(library to listOf(share)))
                    } else {
                        visit.kept = visit.kept.copy(links = visit.kept.links + (library to visit.kept.links[library].orEmpty() + share))
                    }
                    changed()
                }
            },
            serving = { on ->
                scope.launch {
                    if (visit.serving != on) {
                        visit.serving = on
                        changed()
                    }
                }
            },
        )
        open[visit.id] = visit
        center.join(visit)
    }

    /** After Kultr was opened again: back to the visits that can't have ended meanwhile. */
    fun resume() {
        val kept = host.loadSecret(SAVE_KEY)?.let { runCatching { DeviceCenter.json.decodeFromString(Kept.serializer(), it) }.getOrNull() } ?: Kept()
        oldLinks = kept.oldLinks
        val now = System.currentTimeMillis()
        for (entry in kept.visits) {
            // The other end has given up on this one by now.
            if (now - entry.at > (if (entry.asleep) ASLEEP_MS else AWAY_MS * 3 / 2)) leaveLinks(entry.links) else start(entry)
        }
        changed()
    }

    /** The other device is there. */
    fun here(visit: Visit, connection: String, hello: ConnectMessage) {
        visit.timer?.cancel()
        visit.timer = null
        visit.connection = connection
        val peer = KnownDevice(visit.peer.id, hello.name.orEmpty().take(DeviceCenter.NAME_LENGTH), hello.os.orEmpty())
        visit.kept = visit.kept.copy(peer = peer, asleep = false)
        changed()
    }

    /** The other device says it goes to sleep. */
    fun naps(visit: Visit) {
        visit.kept = visit.kept.copy(asleep = true)
    }

    /** The two have lost each other: a dropout for now, and the end of the visit if it lasts. */
    fun lost(visit: Visit) {
        if (visit.over) return
        if (visit.connection != null) visit.kept = visit.kept.copy(at = System.currentTimeMillis())
        visit.connection = null
        changed()
        // Asleep, nothing is heard of the other device, which says nothing about it.
        if (visit.timer != null || center.isAsleep) return
        visit.timer = scope.after(if (visit.kept.asleep) ASLEEP_MS else AWAY_MS) { end(visit, How.LOST) }
    }

    enum class How {
        /** The person did it. */
        HERE,

        /** The other device did. */
        THERE, LOST,

        /** The same device came with a new code. */
        REPLACED,
    }

    fun end(visit: Visit, how: How) {
        if (visit.over) return
        if (how == How.HERE) center.say(ConnectMessage("bye"), who = visit.me)
        visit.over = true
        visit.timer?.cancel()
        open.remove(visit.id)
        center.leave(visit)
        visit.music.close()
        covers.drop(visit.id)
        // What was said last may still be on its way.
        val line = visit.line
        scope.after(500) { line?.close() }
        leaveLinks(visit.kept.links)
        changed()
        when (how) {
            How.THERE -> host.message(t("%@ disconnected.", visit.peer.name))
            How.LOST -> host.message(t("The connection to %@ was lost. Connect again with a new code.", visit.peer.name), Kind.WARNING)
            else -> Unit
        }
    }

    fun endAll() = all.toList().forEach { end(it, How.HERE) }

    /** Its share links on the server have no use any more. */
    private fun leaveLinks(links: Map<String, List<String>>) {
        if (links.isEmpty()) return
        oldLinks = (oldLinks.keys + links.keys).associateWith { oldLinks[it].orEmpty() + links[it].orEmpty() }
        tidy()
    }

    private var tidying = false

    /** Takes back the share links of visits that are over, as far as the server in use made them. */
    fun tidy() {
        val library = host.library ?: return
        val client = library.client ?: return
        val old = oldLinks[library.id].orEmpty()
        if (old.isEmpty() || tidying) return
        tidying = true
        scope.launch {
            val left = try {
                VisitMusic.takeBack(client, old)
            } finally {
                tidying = false
            }
            // More may have come meanwhile.
            val now = left + oldLinks[library.id].orEmpty().drop(old.size)
            oldLinks = if (now.isEmpty()) oldLinks - library.id else oldLinks + (library.id to now)
            changed()
            if (left.isEmpty()) tidy()
        }
    }

    // ------------------------------------------------- in the background --

    /** The phone goes to sleep, and the visits go on. */
    fun sleep() {
        for (visit in all) {
            center.say(ConnectMessage("nap"), who = visit.me)
            visit.timer?.cancel()
            visit.timer = null
            if (visit.connection != null) visit.kept = visit.kept.copy(at = System.currentTimeMillis())
            visit.connection = null
            visit.kept = visit.kept.copy(asleep = true)
            visit.line?.close()
        }
        codeLine?.close()
        if (all.isNotEmpty()) changed()
    }

    fun wake() {
        val now = System.currentTimeMillis()
        for (visit in all.toList()) {
            if (visit.connection == null && now - visit.kept.at > ASLEEP_MS) {
                end(visit, How.LOST)
                continue
            }
            // The other device may have gone to sleep meanwhile as well: until it says hello, the night counts.
            visit.line?.resume()
        }
        codeLine?.resume()
    }

    fun networkChanged() = all.forEach { it.line?.resume() }

    // ------------------------------------------------------- the code --

    private var codeLine: MessengerLine? = null
    private var codeTimer: Job? = null

    private fun begin(secret: ByteArray, peer: KnownDevice) {
        // The same device with a new code: the old visit is this one now.
        for (visit in all.toList()) if (visit.peer.id == peer.id) end(visit, How.REPLACED)
        val named = peer.copy(name = peer.name.take(DeviceCenter.NAME_LENGTH))
        start(SavedVisit(ConnectCrypto.roomOf(secret).take(ID_LENGTH), ConnectCrypto.base64url(secret), named, System.currentTimeMillis()))
        changed()
        host.message(t("Connected with %@.", named.name), Kind.SUCCESS)
    }

    private fun isFull(): Boolean {
        if (open.size < MOST) return false
        host.message(t("Up to five shared devices can be connected. Disconnect one first."), Kind.WARNING)
        return true
    }

    /** Shows a code that connects one other device, whoever's it is. */
    fun showCode() {
        hideCode()
        if (isFull()) return
        val code = ConnectCrypto.newCode(CodeKind.VISIT)
        center.show { it.copy(visitCode = code) }
        scope.launch {
            // On its own: this takes a moment on purpose.
            val (link, keys) = withContext(Dispatchers.Default) { ConnectCrypto.linkOfCode(code, CodeKind.VISIT) to ConnectCrypto.newKeys() }
            if (center.state.value.visitCode != code) return@launch
            val lock = ConnectLock.link(link.room, link.key)
            val pub = ConnectCrypto.publicText(keys)
            /** Who was let in, and the answer it got. */
            var guest: Pair<String, String>? = null
            lateinit var through: MessengerLine
            through = MessengerLine(host.http, messenger, link.room, scope, object : MessengerLine.Events {
                override fun onMessage(from: String, message: String) {
                    val knock = lock.read(message)?.takeIf { it.k == "knock" && it.id != center.id } ?: return
                    val known = guest
                    if (known != null) {
                        // It didn't hear the answer. Anybody else is too late: a code is for one device.
                        if (known.first == knock.pub) through.send(known.second, from)
                        return
                    }
                    val theirs = knock.pub ?: return
                    val secret = runCatching { ConnectCrypto.visitSecret(keys, theirs, guest = theirs, host = pub, door = link.key) }.getOrNull() ?: return
                    val welcome = lock.seal(center.introduction("welcome", pub).copy(s = ConnectCrypto.newSession(), n = 1, to = theirs))
                    guest = theirs to welcome
                    through.send(welcome, from)
                    if (codeLine === through) hideCode()
                    begin(secret, KnownDevice(knock.id.orEmpty(), knock.name.orEmpty(), knock.os.orEmpty()))
                }
            })
            codeLine = through
            codeTimer = scope.after(DeviceCenter.CODE_MS, ::hideCode)
        }
    }

    fun hideCode() {
        codeTimer?.cancel()
        val old = codeLine
        codeLine = null
        // The answer may have to be said again.
        if (old != null) scope.after(15_000) { old.close() }
        if (center.state.value.visitCode != null) center.show { it.copy(visitCode = null) }
    }

    private var knocks = 0

    /** Connects with the device that shows [code]. */
    fun enterCode(code: String) {
        if (isFull()) return
        val mine = ++knocks
        // Typing in a code says it all: the switch goes on with it.
        if (!center.state.value.enabled) center.setEnabled(true)
        center.show { it.copy(knocking = true) }
        scope.launch {
            val (link, keys) = withContext(Dispatchers.Default) { ConnectCrypto.linkOfCode(code, CodeKind.VISIT) to ConnectCrypto.newKeys() }
            val lock = ConnectLock.link(link.room, link.key)
            val pub = ConnectCrypto.publicText(keys)
            val session = ConnectCrypto.newSession()
            var count = 0
            val answer = CompletableDeferred<ConnectMessage>()
            lateinit var through: MessengerLine
            fun knock() {
                through.send(lock.seal(center.introduction("knock", pub).copy(s = session, n = ++count)))
            }
            through = MessengerLine(host.http, messenger, link.room, scope, object : MessengerLine.Events {
                override fun onOpen(others: List<String>) = knock()
                override fun onJoined(connection: String) = knock()
                override fun onMessage(from: String, message: String) {
                    lock.read(message)?.takeIf { it.k == "welcome" && it.to == pub }?.let(answer::complete)
                }
            })
            val again = scope.launch {
                while (true) {
                    delay(KNOCK_MS)
                    if (mine != knocks) answer.cancel() else knock()
                }
            }
            val welcome = try {
                withTimeoutOrNull(NOBODY_MS) { runCatching { answer.await() }.getOrNull() }
            } finally {
                again.cancel()
                through.close()
            }
            if (mine != knocks) return@launch
            center.show { it.copy(knocking = false) }
            val secret = welcome?.pub?.let { theirs ->
                runCatching { ConnectCrypto.visitSecret(keys, theirs, guest = pub, host = theirs, door = link.key) }.getOrNull()
            }
            if (secret == null) {
                host.message(t("No device answered to this code. Check it, and that the other device still shows it."), Kind.WARNING)
                return@launch
            }
            if (!center.state.value.enabled) return@launch
            begin(secret, KnownDevice(welcome.id.orEmpty(), welcome.name.orEmpty(), welcome.os.orEmpty()))
            delay(1_000)
            center.lookAround()
        }
    }

    internal companion object {
        const val SAVE_KEY = "devices.visits"
        const val ID_LENGTH = 10
        const val MOST = 5

        /** How long the two may lose each other: a lift, or a change of networks. */
        const val AWAY_MS = 60_000L

        /** A phone that said it goes to sleep may stay away for a night. */
        const val ASLEEP_MS = 12 * 60 * 60_000L
        const val KNOCK_MS = 3_000L
        const val NOBODY_MS = 20_000L
    }
}
