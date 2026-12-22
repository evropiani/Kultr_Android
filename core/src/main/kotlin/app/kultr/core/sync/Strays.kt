package app.kultr.core.sync

import app.kultr.core.api.Song
import app.kultr.core.api.SubsonicClient
import app.kultr.core.api.SubsonicException
import kotlinx.coroutines.CancellationException
import java.text.Normalizer
import java.util.Locale

/*
 * Downloads without a song in the library.
 *
 * Navidrome gives a song a new id when its file moved or its tags changed in
 * a way it doesn't recognise, and drops the ones whose files are gone. The
 * library follows with the next sync; the download stays, because deleting
 * someone's file for them is not Kultr's call.
 */

private val SEPARATORS = Regex("[^\\p{L}\\p{N}]+")

private fun plain(text: String?): String =
    Normalizer.normalize(text.orEmpty(), Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace(SEPARATORS, " ").trim()

/** The same song in the [library] under another id, for each of these downloads that has one, by the download's id. */
fun newerCopies(downloads: List<Song>, library: List<Song>): Map<String, Song> {
    val wanted = downloads.mapTo(HashSet()) { plain(it.title) }.apply { remove("") }
    if (wanted.isEmpty()) return emptyMap()
    val byTitle = library.groupBy { plain(it.title) }.filterKeys { it in wanted }
    val found = HashMap<String, Song>()
    for (download in downloads) {
        val artist = plain(download.artist)
        // Without an artist a title says too little: "Intro" is on a hundred albums.
        if (artist.isEmpty()) continue
        val same = byTitle[plain(download.title)].orEmpty().filter { plain(it.artist) == artist && it.id != download.id }
        (same.firstOrNull { plain(it.album) == plain(download.album) } ?: same.firstOrNull())?.let { found[download.id] = it }
    }
    return found
}

/**
 * Asks the server about songs the library doesn't have, in case only the
 * library is behind, and gives back the ones it has. A song's own entry isn't
 * enough to go by: Navidrome keeps it for files that are gone, only the album
 * leaves it out.
 */
suspend fun SubsonicClient.findAgain(ids: List<String>): List<Song> {
    val found = ArrayList<Song>()
    val albums = HashMap<String, List<Song>>()
    for (id in ids) {
        try {
            val albumId = getSong(id)?.albumId ?: continue
            val songs = albums[albumId] ?: getAlbum(albumId)?.song.orEmpty().also { albums[albumId] = it }
            songs.firstOrNull { it.id == id }?.let(found::add)
        } catch (err: CancellationException) {
            throw err
        } catch (_: SubsonicException) {
            // "Not found" is the answer that was expected.
        } catch (_: Exception) {
            // Without a server there is nothing more to ask.
            break
        }
    }
    return found
}
