package app.kultr.core.api

/**
 * Where in [current] (the playlist as the server has it now) the entry at
 * [index] of [shown] is, both as song ids. A playlist can hold a song several
 * times, so it is the same copy of it, counted from the start. Null when it
 * is gone already.
 */
fun playlistIndex(shown: List<String>, index: Int, current: List<String>): Int? {
    val id = shown.getOrNull(index) ?: return null
    var copy = shown.take(index).count { it == id }
    return current.indexOfFirst { it == id && copy-- == 0 }.takeIf { it >= 0 }
}

/**
 * Removes the entry at [index] of the playlist as it is [shown]. Subsonic
 * removes by position, and the playlist may have changed on another device
 * since it was read, or hold songs this phone doesn't know, so the position
 * is looked up in the server's own list.
 */
suspend fun SubsonicClient.removeFromPlaylist(playlistId: String, shown: List<String>, index: Int) {
    val current = getPlaylist(playlistId)?.entry.orEmpty().map { it.id }
    playlistIndex(shown, index, current)?.let { updatePlaylist(playlistId, songIndexToRemove = listOf(it)) }
}
