package app.kultr.core.connect

import app.kultr.core.api.ServerAddress
import app.kultr.core.connect.DevicesHost.Kind
import app.kultr.core.util.t
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What the screens know of signing in with a code, on either side. */
data class LoginState(
    /** On the new device: the code on the screen, or null while there is none. */
    val code: String? = null,
    /** The device that typed it in, once there is one. */
    val from: String? = null,
    /** The address of the server it is signing in to, once the login has come. */
    val server: String? = null,
    /** Why that login didn't work. */
    val failed: String? = null,
    val over: Over? = null,

    /** On the one that is signed in: a code was typed in, and the device that shows it hasn't answered yet. */
    val looking: Boolean = false,
    /** The new device that shows it. */
    val found: NewDevice? = null,
    /** The login is on its way there. */
    val giving: Boolean = false,
) {
    enum class Over {
        /** The person at the other device said no. */
        REFUSED, OLD,
    }

    data class NewDevice(val name: String, val os: String)
}

/**
 * Signing a new device in with a code. The new one shows it, a Kultr that is
 * signed in types it in, and after its person has said yes the login goes
 * over, locked with a key only the two of them have. Konnekt doesn't have to
 * be on for it; only its messenger is used. docs/KONNEKT.md in the Kultr
 * repository has the details.
 *
 * Everything here happens on [scope]'s one thread.
 */
class LoginCodes internal constructor(
    private val center: DeviceCenter,
    private val host: DevicesHost,
    private val scope: CoroutineScope,
    private val messenger: String,
) {
    private val _state = MutableStateFlow(LoginState())
    val state: StateFlow<LoginState> = _state.asStateFlow()

    /** One end of a room a code opened; both number their messages. */
    private class End(val door: ConnectCrypto.Link) {
        val keys = ConnectCrypto.newKeys()
        val pub = ConnectCrypto.publicText(keys)
        val lock = ConnectLock.link(door.room, door.key)
        private val session = ConnectCrypto.newSession()
        private var count = 0
        var line: MessengerLine? = null

        fun seal(message: ConnectMessage): String = lock.seal(message.copy(s = session, n = ++count))

        fun say(message: ConnectMessage, to: String? = null) {
            line?.send(seal(message), to)
        }
    }

    /** Opens a code's door. It takes a moment on purpose, so not on the scope's thread. */
    private suspend fun open(code: String): End = withContext(Dispatchers.Default) { End(ConnectCrypto.linkOfCode(code, CodeKind.LOGIN)) }

    private fun End.connect(heard: (from: String, message: ConnectMessage) -> Unit) {
        line = MessengerLine(host.http, messenger, door.room, scope, object : MessengerLine.Events {
            override fun onMessage(from: String, message: String) {
                lock.read(message)?.let { heard(from, it) }
            }
        })
    }

    /** Closes the line, in a moment when something was just said or an answer may still follow. */
    private fun End.hangUp(ms: Long) {
        val old = line ?: return
        if (ms == 0L) old.close() else scope.after(ms) { old.close() }
    }

    /** Back in Kultr: the system may have cut the lines meanwhile. */
    internal fun wake() {
        showing?.end?.line?.resume()
        search?.end?.line?.resume()
    }

    // ------------------------------------------------------ the new device --

    private class Giver(val pub: String, val welcome: String, val secret: ByteArray)

    private class Showing {
        var end: End? = null

        /** The first device that knocked. Anybody else is too late: a code is for one. */
        var giver: Giver? = null

        /** Whether its login worked. It asks again until it hears, and the login is tried once. */
        var used: Deferred<String?>? = null
        var timer: Job? = null
    }

    private var showing: Showing? = null

    /** Shows a code. [use] tries the login that comes for it and says what went wrong, or null. */
    fun show(use: suspend (PassedLogin) -> String?) {
        hide()
        val code = ConnectCrypto.newCode(CodeKind.LOGIN)
        val mine = Showing()
        showing = mine
        _state.update { it.copy(code = code) }
        scope.launch {
            val end = open(code)
            if (showing !== mine) return@launch
            mine.end = end
            end.connect { from, message ->
                if (showing !== mine) return@connect
                when (message.k) {
                    "knock" -> knocked(message, from, mine, end)
                    "login" -> if (message.to == end.pub) given(message, from, mine, end, use)
                }
            }
            mine.timer = scope.after(DeviceCenter.CODE_MS) { over(LoginState.Over.OLD) }
        }
    }

    private fun knocked(message: ConnectMessage, from: String, mine: Showing, end: End) {
        val pub = message.pub ?: return
        if (message.id == center.id) return
        if (mine.giver == null) {
            val secret = runCatching { ConnectCrypto.loginSecret(end.keys, pub, giver = pub, taker = end.pub, door = end.door.key) }.getOrNull() ?: return
            mine.giver = Giver(pub, end.seal(center.introduction("welcome", end.pub).copy(to = pub)), secret)
            _state.update { it.copy(from = message.name.orEmpty().take(DeviceCenter.NAME_LENGTH)) }
            // From here on it is up to the person there, however long that takes.
            mine.timer?.cancel()
        }
        mine.giver?.takeIf { it.pub == pub }?.let { end.line?.send(it.welcome, from) }
    }

    private fun given(message: ConnectMessage, from: String, mine: Showing, end: End, use: suspend (PassedLogin) -> String?) {
        val giver = mine.giver ?: return
        val box = message.box ?: return over(LoginState.Over.REFUSED)
        val login = ConnectCrypto.openLogin(box, giver.secret, end.door.room)?.let(PassedLogin::read) ?: return
        val used = mine.used ?: scope.async {
            _state.update { it.copy(server = ServerAddress.spoken(login.url)) }
            use(login).also { wrong -> if (wrong != null && showing === mine) _state.update { it.copy(failed = wrong) } }
        }.also { mine.used = it }
        // Signed in, the page with the code is gone, but the line waits a little.
        scope.launch { end.say(ConnectMessage("used", to = giver.pub, ok = used.await() == null), from) }
    }

    private fun over(how: LoginState.Over) {
        hide()
        _state.update { it.copy(over = how) }
    }

    fun hide() {
        val old = showing
        showing = null
        old?.timer?.cancel()
        // The answer may still be on its way.
        old?.end?.hangUp(5_000)
        _state.update { it.copy(code = null, from = null, server = null, failed = null, over = null) }
    }

    // -------------------------------------------- the one that is signed in --

    private class Search {
        var end: End? = null

        /** The kind of message waited for, and where the one that comes goes. */
        var wanted: String? = null
        var answer = CompletableDeferred<ConnectMessage>()
        var welcome: ConnectMessage? = null
    }

    private var search: Search? = null

    /** Looks for the device that shows [code]; [LoginState.found] is it, and the person is told when none answers. */
    fun look(code: String) {
        leave()
        if (search != null) return
        val mine = Search()
        search = mine
        _state.update { it.copy(looking = true) }
        scope.launch {
            val end = open(code)
            if (search !== mine) return@launch
            mine.end = end
            end.connect { _, message -> if (message.to == end.pub && message.k == mine.wanted) mine.answer.complete(message) }
            val welcome = wait("welcome", center.introduction("knock", end.pub), mine, end, NOBODY_MS)
            if (search !== mine) {
                // Closed here in the meantime: the device over there shouldn't go on waiting.
                if (welcome != null) refuse(welcome, end) else end.hangUp(0)
                return@launch
            }
            _state.update { it.copy(looking = false) }
            if (welcome == null) {
                leave()
                host.message(t("No device answered to this code. Check it, and that the other device still shows it."), Kind.WARNING)
                return@launch
            }
            mine.welcome = welcome
            _state.update { it.copy(found = LoginState.NewDevice(welcome.name.orEmpty().take(DeviceCenter.NAME_LENGTH), welcome.os.orEmpty())) }
        }
    }

    /**
     * Hands [login] over, after the person said yes. [server] is what the
     * person calls the server; how it went is said to the person.
     */
    fun give(login: PassedLogin, server: String) {
        val mine = search ?: return
        val end = mine.end ?: return
        val device = state.value.found ?: return
        val theirs = mine.welcome?.pub ?: return
        if (state.value.giving) return
        _state.update { it.copy(giving = true) }
        scope.launch {
            val answer = runCatching { ConnectCrypto.loginSecret(end.keys, theirs, giver = end.pub, taker = theirs, door = end.door.key) }.getOrNull()?.let { secret ->
                val box = ConnectCrypto.sealLogin(login.toJson(), secret, end.door.room)
                wait("used", ConnectMessage("login", to = theirs, box = box), mine, end, USED_MS)
            }
            if (search === mine) search = null
            _state.update { it.copy(giving = false, found = null) }
            end.hangUp(1_000)
            when (answer?.ok) {
                true -> host.message(t("“%@” is signed in.", device.name), Kind.SUCCESS)
                false -> host.message(t("“%@” got your login, but couldn’t sign in to %@ with it.", device.name, server), Kind.WARNING)
                null -> host.message(t("“%@” doesn’t answer any more.", device.name), Kind.WARNING)
            }
        }
    }

    /** Stops looking. A device that was found is told no, unless the login is on its way to it. */
    fun leave() {
        val mine = search ?: return
        if (state.value.giving) return
        search = null
        _state.update { it.copy(looking = false, found = null) }
        val end = mine.end ?: return
        val welcome = mine.welcome
        // While it is still being looked for, the search itself hangs up.
        if (welcome != null) refuse(welcome, end) else if (mine.wanted == null) end.hangUp(0)
    }

    private fun refuse(welcome: ConnectMessage, end: End) {
        end.say(ConnectMessage("login", to = welcome.pub))
        end.hangUp(1_000)
    }

    /** Says [message] until [kind] is the answer, or [patience] has run out: at once when connected, then every three seconds. */
    private suspend fun wait(kind: String, message: ConnectMessage, mine: Search, end: End, patience: Long): ConnectMessage? {
        mine.answer = CompletableDeferred()
        mine.wanted = kind
        val speaking = scope.launch {
            while (true) {
                while (end.line?.isOpen != true) delay(100)
                end.say(message)
                delay(REPEAT_MS)
            }
        }
        return try {
            withTimeoutOrNull(patience) { mine.answer.await() }
        } finally {
            speaking.cancel()
            mine.wanted = null
        }
    }

    private companion object {
        const val REPEAT_MS = 3_000L
        const val NOBODY_MS = 20_000L

        /** Reaching the server from the new device may take a while. */
        const val USED_MS = 45_000L
    }
}
