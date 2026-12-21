package app.kultr.android.connect

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.edit
import app.kultr.android.AppGraph
import app.kultr.android.data.MessageKind
import app.kultr.android.data.SecretBox
import app.kultr.core.api.Song
import app.kultr.core.connect.DeviceCenter
import app.kultr.core.connect.DevicesHost
import app.kultr.core.connect.DevicesState
import app.kultr.core.connect.LinkedLibrary
import app.kultr.core.connect.OwnPlayer
import app.kultr.core.connect.PlayerPicture
import app.kultr.core.connect.RemotePlayer
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import kotlin.math.max

/**
 * Play on device: what [DeviceCenter] needs from this phone, and when it
 * may be connected. The other devices reach this phone while Kultr is on
 * screen or plays, and for a while after a pause; the rest of the time
 * nothing here runs.
 */
class Devices(private val graph: AppGraph) : DevicesHost {
    private val prefs by lazy { graph.app.getSharedPreferences("kultr.devices", Context.MODE_PRIVATE) }

    val center: DeviceCenter by lazy { DeviceCenter(this, graph.scope) }
    val state: StateFlow<DevicesState> get() = center.state

    /** The list of devices, open over whatever is on screen. */
    val sheetOpen = MutableStateFlow(false)

    // -------------------------------------------------------- waking hours --

    private var started = false
    private var visible = false
    private var pausedAt = Long.MIN_VALUE / 2
    private var bedtime: Job? = null

    /** Called once, when the process starts. Nothing connects before Kultr is opened or plays. */
    fun onAppStart() {
        graph.scope.launch {
            graph.hub.active.collect { active ->
                if (!active && started) pausedAt = SystemClock.elapsedRealtime()
                settle()
            }
        }
    }

    /** Kultr came on screen or left it. */
    fun setVisible(visible: Boolean) {
        this.visible = visible
        if (visible) graph.player.connect()
        settle()
    }

    private fun settle() {
        bedtime?.cancel()
        bedtime = null
        val playing = graph.hub.active.value
        when {
            visible || playing -> {
                wake()
                if (state.value.enabled) graph.player.connect() else if (!visible) graph.player.disconnect()
            }
            !started -> Unit
            !state.value.enabled -> graph.player.disconnect()
            else -> bedtime = graph.scope.launch {
                // Android keeps a paused player alive for ten minutes; a little less is safe to count on.
                delay(max(SOON_MS, pausedAt + AFTER_PAUSE_MS - SystemClock.elapsedRealtime()))
                center.sleep()
                graph.player.disconnect()
            }
        }
    }

    /** Kultr was swiped away with nothing playing: nobody should find it, and nothing should keep its player alive. */
    fun putAway() {
        bedtime?.cancel()
        bedtime = null
        if (started) center.sleep()
        graph.player.disconnect()
    }

    private fun wake() {
        if (!started) {
            started = true
            follow()
        }
        center.wake()
    }

    /** From the first time Kultr is awake: the account, the network and what plays here. */
    private fun follow() {
        val scope = graph.scope
        scope.launch {
            combine(graph.auth.active, graph.auth.client) { profile, client -> profile?.id to client }.distinctUntilChanged().collectLatest {
                // The two change one after the other.
                delay(50)
                center.refreshConnection()
            }
        }
        scope.launch { graph.network.state.drop(1).collect { if (it.online) center.networkChanged() } }
        // The player tells about itself; these belong to the picture too.
        scope.launch {
            combine(graph.settings.settings, graph.hub.station, graph.hub.volume) { settings, station, volume ->
                Triple(settings.karousel, station?.id, volume)
            }.distinctUntilChanged().drop(1).collect { center.playerChanged() }
        }
    }

    /** This phone's player did something. */
    fun playerChanged() {
        if (started) center.playerChanged()
    }

    // ---------------------------------------------------------------- host --

    override val http: OkHttpClient get() = graph.http
    override val os: String get() = "android"
    override val defaultName: String
        get() = runCatching { Settings.Global.getString(graph.app.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
            ?.trim()?.takeIf { it.isNotEmpty() } ?: Build.MODEL
    override val player: OwnPlayer get() = graph.player.own

    override val library: LinkedLibrary?
        get() = graph.auth.active.value?.let { LinkedLibrary(it.id, it.local, graph.auth.client.value) }

    override suspend fun songsByIds(ids: List<String>): List<Song> = graph.library.songsByIds(ids)
    override suspend fun allSongs(): List<Song> = graph.library.allSongs()

    override fun load(key: String): String? = prefs.getString(key, null)
    override fun save(key: String, value: String?) = prefs.edit { if (value == null) remove(key) else putString(key, value) }

    override fun loadSecret(key: String): String? = prefs.getString(SEALED + key, null)?.let(SecretBox::decrypt)
    override fun saveSecret(key: String, value: String?) = save(SEALED + key, value?.let(SecretBox::encrypt))

    override fun control(remote: RemotePlayer?) = graph.player.control(remote)
    override fun show(picture: PlayerPicture) = graph.player.show(picture)

    override fun message(text: String, kind: DevicesHost.Kind) = graph.messages.show(
        text,
        when (kind) {
            DevicesHost.Kind.INFO -> MessageKind.INFO
            DevicesHost.Kind.SUCCESS -> MessageKind.SUCCESS
            DevicesHost.Kind.WARNING -> MessageKind.WARNING
        },
        long = kind == DevicesHost.Kind.WARNING,
    )

    private companion object {
        const val SEALED = "sealed."

        /** Off screen without music: time to come back from another app. */
        const val SOON_MS = 8_000L
        const val AFTER_PAUSE_MS = 9 * 60_000L + 30_000
    }
}
