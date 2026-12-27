package app.kultr.android

import android.Manifest
import android.app.SearchManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kultr.android.data.OfflineManager
import app.kultr.android.ui.AnnouncementLayer
import app.kultr.android.ui.KultrAppUi
import app.kultr.android.ui.OpeningLayer
import app.kultr.android.ui.mayMove
import app.kultr.android.ui.rememberAccent
import app.kultr.android.ui.theme.KultrTheme
import app.kultr.android.ui.theme.isDark
import app.kultr.core.connect.ConnectCrypto
import app.kultr.core.settings.StudioStyle
import app.kultr.core.util.t
import kotlinx.coroutines.launch

class KultrActivity : ComponentActivity() {
    /** Bumped whenever something (the media notification) asks for the full player. */
    private var openPlayerRequest by mutableIntStateOf(0)

    /** Bumped when the download notification is tapped. */
    private var openDownloadsRequest by mutableIntStateOf(0)

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val graph = KultrApp.graph
        if (savedInstanceState == null) {
            // Whoever comes for something, by a link or a notification, wants to see that.
            graph.opening.value = intent?.action == Intent.ACTION_MAIN && mayMove(graph) &&
                !intent.getBooleanExtra(EXTRA_OPEN_PLAYER, false) && !intent.getBooleanExtra(OfflineManager.EXTRA_OPEN_DOWNLOADS, false)
            handleIntent(intent)
        }

        setContent {
            val settings by graph.settings.settings.collectAsStateWithLifecycle()
            val player by graph.player.state.collectAsStateWithLifecycle()
            val accent = rememberAccent(player.current?.artworkId, settings)
            val dark = isDark(settings)
            val opening by graph.opening.collectAsStateWithLifecycle()
            val greeting by graph.greeting.collectAsStateWithLifecycle()
            // Not over the opening.
            LaunchedEffect(opening) { if (!opening) askForNotifications() }
            LaunchedEffect(dark) {
                val transparent = Color.TRANSPARENT
                val style = if (dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent)
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            KultrTheme(settings, accent) {
                Box(Modifier.fillMaxSize(), propagateMinConstraints = true) {
                    KultrAppUi(graph, openPlayerRequest, openDownloadsRequest)
                    if (!opening && greeting == null) AnnouncementLayer(app = "Kultr")
                    OpeningLayer(graph, opening, greeting)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        KultrApp.graph.devices.setVisible(true)
    }

    override fun onStop() {
        super.onStop()
        KultrApp.graph.devices.setVisible(false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        if (intent.action != Intent.ACTION_MAIN) KultrApp.graph.opening.value = false
        if (intent.getBooleanExtra(EXTRA_OPEN_PLAYER, false)) openPlayerRequest++
        if (intent.getBooleanExtra(OfflineManager.EXTRA_OPEN_DOWNLOADS, false)) openDownloadsRequest++
        // A Konnekt code or a Kultr Studio style: shown first, used only if asked. Anybody can make such a link.
        if (intent.action == Intent.ACTION_VIEW && intent.data?.scheme == "kultr") {
            val link = intent.dataString.orEmpty()
            val code = ConnectCrypto.readCode(link)
            if (code != null) {
                KultrApp.graph.devices.openCodeEntry(ConnectCrypto.showCode(code.code))
            } else {
                StudioStyle.read(link)?.let { KultrApp.graph.incomingStyle.value = it }
            }
        }
        if (intent.action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) {
            val query = intent.getStringExtra(SearchManager.QUERY).orEmpty().trim()
            KultrApp.graph.scope.launch { playFromSearch(query) }
        }
    }

    /**
     * "Play … on Kultr": an exact artist or album name plays that, otherwise
     * the matching tracks; an empty query shuffles the library.
     */
    private suspend fun playFromSearch(query: String) {
        val library = KultrApp.graph.library
        val songs = if (query.isEmpty()) {
            library.randomSongs(100)
        } else {
            val results = runCatching { library.search(query) }.getOrNull()
            val artist = results?.artists?.firstOrNull { it.name.equals(query, ignoreCase = true) }
            val album = results?.albums?.firstOrNull { it.name.equals(query, ignoreCase = true) }
            when {
                artist != null -> library.songsOfArtistNow(artist.id).shuffled()
                album != null -> library.songsOfAlbumNow(album.id)
                else -> results?.songs.orEmpty()
            }
        }
        if (songs.isEmpty()) {
            KultrApp.graph.messages.show(if (query.isEmpty()) t("Sync your library first.") else t("Nothing found for “%@”.", query))
            return
        }
        KultrApp.graph.player.play(songs.take(200), 0)
        openPlayerRequest++
    }

    /** Download progress needs notifications; ask once, on first launch. */
    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT < 33) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("kultr.ui", MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)) return
        prefs.edit { putBoolean(KEY_ASKED_NOTIFICATIONS, true) }
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    companion object {
        const val EXTRA_OPEN_PLAYER = "kultr.open_player"
        private const val KEY_ASKED_NOTIFICATIONS = "askedNotifications"
    }
}
