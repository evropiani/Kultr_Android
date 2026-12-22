package app.kultr.core.local

import app.kultr.core.api.Album
import app.kultr.core.api.Artist
import app.kultr.core.api.Genre
import app.kultr.core.api.Song

/**
 * Whether the file [document] may lie in one of the folders that couldn't be
 * read this time ([unreadable]), all of them document ids below [root]. The
 * phone's own storage makes them from paths ("primary:Music/Album/a.mp3"). In
 * storage that numbers its documents nothing can be told, so it may.
 */
fun mayBeHidden(document: String, unreadable: Collection<String>, root: String): Boolean = unreadable.any { folder ->
    folder == root || document.startsWith("$folder/") || !folder.startsWith(root) || !document.startsWith(root)
}

/**
 * This catalogue with [songs] a scan couldn't look at this time, as they were
 * before: a folder that can't be read for once isn't empty, and its songs'
 * favourites, ratings and play counts exist nowhere else. [album] and
 * [artist] give what was known about those that have no other songs.
 */
fun LocalCatalog.keeping(songs: List<Song>, album: (String) -> Album?, artist: (String) -> Artist?): LocalCatalog {
    if (songs.isEmpty()) return this
    val all = this.songs + songs
    val byAlbum = all.groupBy { it.albumId.orEmpty() }
    val touched = songs.mapTo(HashSet()) { it.albumId.orEmpty() }
    val here = albums.mapTo(HashSet()) { it.id }
    val everyAlbum = (albums + touched.filter { it !in here }.mapNotNull(album)).map { entry ->
        if (entry.id !in touched) return@map entry
        val own = byAlbum[entry.id].orEmpty()
        entry.copy(songCount = own.size, duration = own.sumOf { it.duration ?: 0 })
    }
    val known = artists.mapTo(HashSet()) { it.id }
    val everyArtist = artists + everyAlbum.mapNotNull { it.artistId }.distinct().filter { it !in known }.mapNotNull(artist)
    val genres = all.filter { it.genre != null }.groupBy { it.genre.orEmpty() }.map { (name, inGenre) ->
        Genre(value = name, songCount = inGenre.size, albumCount = inGenre.mapNotNull { it.albumId }.distinct().size)
    }.sortedByDescending { it.songCount }
    return LocalCatalog(all, everyAlbum, everyArtist, genres)
}
