package app.kultr.android.ui

import android.net.Uri
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Category
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Sell
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.vector.ImageVector
import app.kultr.android.AppGraph
import app.kultr.android.data.CrateItem
import app.kultr.android.data.MessageKind
import app.kultr.android.ui.components.DragPayload
import app.kultr.android.ui.components.DropAction
import app.kultr.core.api.Album
import app.kultr.core.api.Artist
import app.kultr.core.api.Song
import app.kultr.core.util.t
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The Library's sections, in the order its list shows them. */
enum class LibraryTab(private val english: String, val icon: ImageVector) {
    PLAYLISTS("Playlists", Icons.AutoMirrored.Rounded.QueueMusic),
    CRATES("Crates", Icons.Rounded.Inventory2),
    ARTISTS("Artists", Icons.Rounded.Person),
    ALBUMS("Albums", Icons.Rounded.Album),
    SONGS("Songs", Icons.Rounded.MusicNote),
    GENRES("Genres", Icons.Rounded.Category),
    TAGS("Tags", Icons.Rounded.Sell),
    FAVOURITES("Favourites", Icons.Rounded.Favorite),
    DOWNLOADS("Downloads", Icons.Rounded.DownloadForOffline),
    RADIO("Radio", Icons.Rounded.Radio),
    ;

    val label: String get() = t(english)


    companion object {
        /** Music on the phone has no internet radio, and nothing to download. */
        fun shown(local: Boolean): List<LibraryTab> = if (local) entries.filter { it != RADIO && it != DOWNLOADS } else entries
    }
}

enum class DownloadsPage(private val english: String) {
    NOW("Downloading"), OFFLINE("On this phone"),
    ;

    val label: String get() = t(english)
}

object Routes {
    const val HOME = "home"
    const val LIBRARY = "library"
    const val LIBRARY_SECTION = "library/{tab}"
    const val SEARCH = "search"
    const val SETTINGS = "settings"
    const val ALBUM = "album/{id}"
    const val ARTIST = "artist/{id}"
    const val PLAYLIST = "playlist/{id}"
    const val GENRE = "genre/{name}"
    const val SYNC = "sync"
    const val STATS = "stats"
    const val DOWNLOADS = "downloads?page={page}"
    const val UPDATE = "update"
    const val SHELF = "shelf/{id}"
    const val STATIONS = "stations"
    const val RECAP = "recap"
    const val STUDIO = "studio"
    const val UPDATE_LOG = "updates"
    const val PLANNER = "planner?minutes={minutes}"
    const val CRATE = "crate/{id}"
    const val TAG = "tag/{name}"

    fun library(tab: LibraryTab? = null) = if (tab == null) LIBRARY else "library/${tab.name}"
    fun album(id: String) = "album/${Uri.encode(id)}"
    fun artist(id: String) = "artist/${Uri.encode(id)}"
    fun playlist(id: String) = "playlist/${Uri.encode(id)}"
    fun genre(name: String) = "genre/${Uri.encode(name)}"
    fun shelf(id: String) = "shelf/${Uri.encode(id)}"
    fun crate(id: String) = "crate/${Uri.encode(id)}"
    fun planner(minutes: Int? = null) = if (minutes == null) "planner" else "planner?minutes=$minutes"
    fun tag(name: String) = "tag/${Uri.encode(name)}"
    fun downloads(page: DownloadsPage? = null) = if (page == null) "downloads" else "downloads?page=${page.name}"
}

/** Dialogs that any screen can ask for; the root composable shows them. */
@Stable
class Dialogs {
    var addToPlaylist by mutableStateOf<List<Song>?>(null)
    var rate by mutableStateOf<Song?>(null)
    var sleepTimer by mutableStateOf(false)
    var addToCrate by mutableStateOf<CrateItem?>(null)
}

/**
 * Everything a screen can ask the app to do: navigate, play, change the
 * library. Handed down through [LocalActions] so screens stay small.
 */
@Stable
class AppActions(
    val graph: AppGraph,
    private val scope: CoroutineScope,
    val navigate: (String) -> Unit,
    val back: () -> Unit,
    val openPlayer: () -> Unit,
    val dialogs: Dialogs,
) {
    private val player get() = graph.player
    private val messages get() = graph.messages

    fun openAlbum(id: String?) {
        if (!id.isNullOrEmpty()) navigate(Routes.album(id))
    }

    fun openArtist(id: String?) {
        if (!id.isNullOrEmpty()) navigate(Routes.artist(id))
    }

    fun openPlaylist(id: String) = navigate(Routes.playlist(id))
    fun openGenre(name: String) = navigate(Routes.genre(name))
    fun openLibrary(tab: LibraryTab) = navigate(Routes.library(tab))
    fun openDownloads(page: DownloadsPage = DownloadsPage.NOW) = navigate(Routes.downloads(page))
    fun openUpdate() = navigate(Routes.UPDATE)
    fun openCrate(id: String) = navigate(Routes.crate(id))
    fun openTag(name: String) = navigate(Routes.tag(name))

    fun addToCrate(item: CrateItem) {
        dialogs.addToCrate = item
    }

    fun play(songs: List<Song>, startIndex: Int = 0) = player.play(songs, startIndex, shuffle = false)

    fun shuffle(songs: List<Song>) {
        if (songs.isEmpty()) return
        player.play(songs.shuffled(), 0, shuffle = true)
    }

    fun playNext(songs: List<Song>) = player.playNext(songs)
    fun enqueue(songs: List<Song>) = player.enqueue(songs)

    fun addToPlaylist(songs: List<Song>) {
        if (songs.isNotEmpty()) dialogs.addToPlaylist = songs
    }

    fun rate(song: Song) {
        dialogs.rate = song
    }

    private fun report(error: String?, success: String? = null) {
        if (error != null) messages.error(error) else if (success != null) messages.show(success, MessageKind.SUCCESS)
    }

    /**
     * Favourite states as last set here, by "kind:id". A heart shows this from
     * the moment it is tapped, whichever copy of the track (or album, or
     * artist) it is drawn from, so a second tap always undoes the first. If
     * the server refuses, the entry goes and the heart shows the stored state.
     */
    val favourites = MutableStateFlow<Map<String, Boolean>>(emptyMap())

    private suspend fun favourite(keys: List<String>, starred: Boolean, send: suspend () -> String?): String? {
        favourites.update { current -> current + keys.associateWith { starred } }
        val error = send()
        // A later tap may have changed its mind already; only undo our own entries.
        if (error != null) favourites.update { current -> current - keys.filter { current[it] == starred }.toSet() }
        return error
    }

    fun setFavourite(song: Song, starred: Boolean) = scope.launch {
        report(favourite(listOf(songKey(song.id)), starred) { graph.library.setStarred(song, starred) }, if (starred) t("Added to favourites") else null)
    }

    fun setFavourite(songs: List<Song>, starred: Boolean) = scope.launch {
        report(
            favourite(songs.map { songKey(it.id) }, starred) { graph.library.setStarred(songs, starred) },
            if (starred) t("Added %@ to favourites", songs.size) else t("Removed %@ from favourites", songs.size),
        )
    }

    fun setAlbumFavourite(album: Album, starred: Boolean) = scope.launch {
        report(
            favourite(listOf(albumKey(album.id)), starred) { graph.library.setAlbumStarred(album, starred) },
            if (starred) t("Added “%@” to favourites", album.name) else null,
        )
    }

    fun setArtistFavourite(artist: Artist, starred: Boolean) = scope.launch {
        report(
            favourite(listOf(artistKey(artist.id)), starred) { graph.library.setArtistStarred(artist, starred) },
            if (starred) t("Added “%@” to favourites", artist.name) else null,
        )
    }

    fun setRating(song: Song, rating: Int) = scope.launch {
        report(graph.library.setRating(song, rating), if (rating > 0) t("Rated %@ ★", rating) else t("Rating cleared"))
    }

    fun download(songs: List<Song>, label: String? = null) = scope.launch { graph.offline.download(songs, label) }

    fun removeDownloads(songs: List<Song>) = scope.launch {
        val removed = graph.offline.remove(songs.map { it.id })
        messages.show(if (removed > 0) t(if (removed == 1) "Removed %@ download." else "Removed %@ downloads.", removed) else t("Nothing to remove."))
    }

    /** Start a flowing set from [seed] (or a random track), continued by InjeKt. */
    fun startInjektSet(seed: Song? = null) = scope.launch {
        val start = seed ?: graph.library.randomSongs(1).firstOrNull()
        if (start == null) {
            messages.show(t("Sync your library first."))
            return@launch
        }
        val rest = app.kultr.android.playback.AutoQueue(graph).build(start, emptyList(), count = 24)
        player.play(listOf(start) + rest, 0)
        openPlayer()
    }

    /** Something dragged onto the drop zone: resolve it to tracks and do what the target says. */
    fun drop(payload: DragPayload, action: DropAction) = scope.launch {
        val songs = try {
            payload.resolve().filter { !it.isForeign }
        } catch (err: Exception) {
            if (err is kotlinx.coroutines.CancellationException) throw err
            messages.error(t("Could not load “%@”: %@", payload.label, app.kultr.core.api.describeError(err)))
            return@launch
        }
        if (songs.isEmpty()) {
            messages.show(t("“%@” has no tracks here yet.", payload.label))
            return@launch
        }
        when (action) {
            DropAction.PLAY_NEXT -> playNext(songs)
            DropAction.QUEUE -> enqueue(songs)
            DropAction.FAVOURITE -> {
                val shown = favourites.value
                val missing = songs.filter { !(shown[songKey(it.id)] ?: it.isStarred) }
                if (missing.isEmpty()) {
                    messages.show(t("Already in your favourites."))
                } else {
                    report(
                        favourite(missing.map { songKey(it.id) }, true) { graph.library.setStarred(missing, true) },
                        t(if (missing.size == 1) "Favourited %@ track" else "Favourited %@ tracks", missing.size),
                    )
                }
            }
            DropAction.DOWNLOAD -> graph.offline.download(songs, payload.label)
            DropAction.REMOVE -> {
                val removed = graph.offline.remove(songs.map { it.id })
                messages.show(if (removed > 0) t(if (removed == 1) "Removed %@ download." else "Removed %@ downloads.", removed) else t("Nothing from “%@” was downloaded.", payload.label))
            }
        }
    }

    fun launch(block: suspend CoroutineScope.() -> Unit) = scope.launch(block = block)
}

val LocalActions = staticCompositionLocalOf<AppActions> { error("AppActions not provided") }

private fun songKey(id: String) = "song:$id"
private fun albumKey(id: String) = "album:$id"
private fun artistKey(id: String) = "artist:$id"

/** Whether [song]'s heart is filled: as last tapped here, else as stored. */
@Composable
fun starredShown(song: Song): Boolean {
    val overrides by LocalActions.current.favourites.collectAsState()
    return overrides[songKey(song.id)] ?: song.isStarred
}

@Composable
fun starredShown(album: Album): Boolean {
    val overrides by LocalActions.current.favourites.collectAsState()
    return overrides[albumKey(album.id)] ?: album.isStarred
}

@Composable
fun starredShown(artist: Artist): Boolean {
    val overrides by LocalActions.current.favourites.collectAsState()
    return overrides[artistKey(artist.id)] ?: artist.isStarred
}
