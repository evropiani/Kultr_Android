package app.kultr.android.e2e

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.core.content.edit
import app.kultr.android.KultrActivity
import app.kultr.android.KultrApp
import app.kultr.android.data.AuthRepository
import app.kultr.android.ui.player.DevicesSettings
import app.kultr.android.ui.theme.DEFAULT_ACCENT
import app.kultr.android.ui.theme.Kultr
import app.kultr.android.ui.theme.KultrTheme
import app.kultr.core.connect.DevicePhase
import app.kultr.core.connect.Playing
import app.kultr.core.sync.SyncMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * Play on device, both ways, with the pretend laptop in .github/e2e/peer.mjs:
 * lets it in, is controlled by it, then controls it and takes the music back.
 * The laptop checks what it hears; this checks the phone. Started with adb by
 * .github/e2e/run.sh, which it talks to through files named kultr-ready-….
 */
class PlayOnDeviceTest : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val server = intent.getStringExtra("server")
        val graph = KultrApp.graph
        val waiting = goAsync()
        graph.scope.launch {
            if (server != null) {
                graph.app.registerActivityLifecycleCallbacks(Screens)
                // Signed in before the first screen, so there is no welcome.
                graph.app.getSharedPreferences("kultr.ui", Context.MODE_PRIVATE).edit { putBoolean("welcomed", true) }
                val error = graph.auth.login(AuthRepository.LoginInput(server, "demo", "demo")) ?: graph.sync.runNow(SyncMode.FULL, quiet = true)
                mark("signed-in", error ?: "ok")
                waiting.finish()
            } else {
                waiting.finish()
                mark("connect", runCatching { run() }.getOrElse { it.stackTraceToString() } ?: "ok")
            }
        }
    }

    private suspend fun wait(seconds: Int, check: () -> Boolean): Boolean {
        repeat(seconds * 10) {
            if (check()) return true
            delay(100)
        }
        return check()
    }

    private fun file(name: String) = File(KultrApp.graph.app.filesDir, "kultr-ready-$name")

    private fun mark(name: String, note: String) {
        Log.i("KultrTest", "$name: $note")
        file(name).writeText(note)
    }

    /** Stays on this screen until the script has its picture and takes the marker away. */
    private suspend fun picture(name: String) {
        delay(1_500)
        mark(name, "ok")
        wait(30) { !file(name).exists() }
    }

    /** Says what went wrong, or null. */
    private suspend fun run(): String? {
        val graph = KultrApp.graph
        val app = graph.app
        val devices = graph.devices
        val center = devices.center
        val player = graph.player
        val state = { devices.state.value }
        val shown = { player.state.value }
        val own = { player.own.picture }

        center.setEnabled(true)
        if (!wait(30) { state().phase == DevicePhase.READY }) return "not connected: ${state().phase}"
        if (!wait(60) { state().requests.isNotEmpty() }) return "nobody asked"
        val laptop = state().requests.first().id
        picture("ask")
        center.answer(state().requests.first().q, allow = true)
        if (!wait(20) { state().devices.any { it.id == laptop } }) return "the laptop didn't come in"

        // Being controlled: the laptop turns the volume down, and up again when it is done.
        if (!wait(120) { graph.hub.volume.value == 40 } || !wait(60) { graph.hub.volume.value == 100 }) return "the laptop didn't finish"
        if (own().playing != Playing.PLAYING || own().queue.size != 5) return "not playing what the laptop asked for: ${own().playing}, ${own().queue.size}"

        // Controlling.
        devices.sheetOpen.value = true
        picture("sheet")
        devices.sheetOpen.value = false
        center.playOn(laptop)
        if (!wait(20) { state().controlling == laptop && shown().isPlaying }) return "the music didn't move"
        if (!wait(3) { !own().playing.isActive }) return "still playing here as well"
        val ids = shown().queue.map { it.song.id }
        if (ids != listOf("s1", "s2", "s3", "s5", "s4") || shown().index != 2) return "wrong queue: $ids at ${shown().index}"
        openPlayer(app)
        picture("player")
        player.toggle()
        if (!wait(10) { !shown().isActive }) return "didn't pause"
        player.toggle()
        if (!wait(10) { shown().isPlaying }) return "didn't play"
        player.next()
        if (!wait(10) { shown().index == 3 }) return "didn't skip"
        player.seekTo(30_000)
        if (!wait(10) { player.positionMs() in 30_000..40_000 }) return "didn't jump: ${player.positionMs()}"
        center.setVolume(55)
        delay(1_000)
        player.remove(4)
        if (!wait(10) { shown().queue.size == 4 }) return "didn't remove a song"
        Screens.current?.onBackPressedDispatcher?.onBackPressed()
        player.play(graph.library.songsOfAlbumNow("al2"), startIndex = 2)
        if (!wait(10) { shown().current?.id == "s9" && shown().queue.size == 6 }) return "didn't start other music: ${shown().queue.map { it.song.id }}"
        picture("mini")
        Screens.current?.startActivity(Intent(app, DevicesSettingsActivity::class.java))
        picture("settings")
        (Screens.current as? DevicesSettingsActivity)?.finish()

        // And back.
        center.playHere()
        if (!wait(20) { state().controlling == null && shown().isPlaying && shown().current?.id == "s9" }) return "the music didn't come back"
        delay(2_000)

        // Off screen the others still reach this phone: while it plays, and for a while after a pause.
        Screens.current?.moveTaskToBack(true)
        if (!wait(5) { Screens.current == null }) return "didn't go off screen"
        delay(12_000)
        if (state().phase != DevicePhase.READY || !shown().isPlaying) return "went to sleep while playing: ${state().phase}"
        player.toggle()
        delay(12_000)
        if (state().phase != DevicePhase.READY || shown().isActive) return "went to sleep right after a pause: ${state().phase}"
        return null
    }

    private fun openPlayer(app: Application) {
        val from = Screens.current ?: return
        from.startActivity(Intent(app, KultrActivity::class.java).putExtra(KultrActivity.EXTRA_OPEN_PLAYER, true).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    /** The activity on screen. */
    private object Screens : Application.ActivityLifecycleCallbacks {
        var current: ComponentActivity? = null

        override fun onActivityResumed(activity: Activity) {
            current = activity as? ComponentActivity
        }

        override fun onActivityPaused(activity: Activity) {
            if (current === activity) current = null
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}

/** Settings → Play on device on its own, for a picture. */
class DevicesSettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            KultrTheme(KultrApp.graph.settings.current, DEFAULT_ACCENT) {
                Column(Modifier.fillMaxSize().background(Kultr.colors.background).systemBarsPadding().verticalScroll(rememberScrollState())) {
                    DevicesSettings()
                }
            }
        }
    }
}
