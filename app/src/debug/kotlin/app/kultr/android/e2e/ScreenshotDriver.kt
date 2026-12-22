package app.kultr.android.e2e

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.edit
import app.kultr.android.KultrApp
import app.kultr.android.data.AuthRepository
import app.kultr.android.ui.Routes
import app.kultr.android.ui.ScreenshotRoutes
import app.kultr.core.settings.Crate
import app.kultr.core.sync.SyncMode
import kotlinx.coroutines.launch
import java.io.File

/**
 * The store screenshots, against the made-up library on the demo server
 * (Kultr's scripts/demo). Started with adb by .github/screenshots/run.sh, one
 * step at a time: sign in, make a crate, play or pause an album, open a page.
 * Each step writes files/kultr-shot-done ("ok" or what went wrong).
 */
class ScreenshotDriver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val step = intent.getStringExtra("step") ?: return
        val arg = intent.getStringExtra("arg").orEmpty()
        val graph = KultrApp.graph
        val waiting = goAsync()
        graph.scope.launch {
            val note = runCatching { run(step, arg) }.getOrElse { it.toString() } ?: "ok"
            Log.i("KultrShots", "$step $arg: $note")
            File(graph.app.filesDir, "kultr-shot-done").writeText(note)
            waiting.finish()
        }
    }

    /** What went wrong, or null. */
    private suspend fun run(step: String, arg: String): String? {
        val graph = KultrApp.graph
        return when (step) {
            "signin" -> {
                graph.app.getSharedPreferences("kultr.ui", Context.MODE_PRIVATE).edit { putBoolean("welcomed", true) }
                graph.auth.login(AuthRepository.LoginInput(arg, "demo", "demo")) ?: graph.sync.runNow(SyncMode.FULL, quiet = true)
            }
            "crate" -> {
                val albums = arg.split("|").map { name -> album(name)?.id ?: return "no album $name" }
                graph.crates.save(Crate(id = "late-night", name = "Late night", albums = albums))
                null
            }
            "play" -> {
                val album = album(arg) ?: return "no album $arg"
                graph.player.play(graph.library.songsOfAlbumNow(album.id))
                null
            }
            "pause" -> {
                graph.player.pause()
                null
            }
            "album" -> {
                val album = album(arg) ?: return "no album $arg"
                ScreenshotRoutes.open(Routes.album(album.id))
                null
            }
            "route" -> {
                ScreenshotRoutes.open(arg)
                null
            }
            else -> "unknown step $step"
        }
    }

    private suspend fun album(name: String) =
        KultrApp.graph.library.search(name).albums.firstOrNull { it.name.equals(name, ignoreCase = true) }
}
