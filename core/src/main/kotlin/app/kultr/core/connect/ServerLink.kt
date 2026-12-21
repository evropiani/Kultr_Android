package app.kultr.core.connect

import app.kultr.core.api.Playlist
import app.kultr.core.api.SubsonicClient
import java.io.IOException

/**
 * How devices signed in to one Navidrome account find each other: a private,
 * empty playlist in that account whose comment names the group's room and
 * the key for asking to be let in. It never holds the group's secret, which
 * only a linked device can hand over. Kultr doesn't show it among the
 * playlists ([SubsonicClient.getPlaylists] leaves it out).
 */
class ServerLink private constructor(val playlistId: String, val room: String, val key: ByteArray, private val created: String) {
    companion object {
        const val MARK = "kultr-link:"
        const val PLAYLIST_NAME = "Kultr devices"
        private val comment = Regex("${MARK}1:([\\w-]{43}):([\\w-]{43})")

        fun of(playlist: Playlist, account: String): ServerLink? {
            // A Navidrome admin is shown everyone's playlists, this one's included.
            if (!playlist.owner.isNullOrEmpty() && !playlist.owner.equals(account, ignoreCase = true)) return null
            val (room, key) = comment.matchEntire(playlist.comment.orEmpty())?.destructured ?: return null
            return ServerLink(playlist.id, room, ConnectCrypto.bytes(key) ?: return null, playlist.created.orEmpty())
        }

        fun commentFor(room: String, key: ByteArray): String = "${MARK}1:$room:${ConnectCrypto.base64url(key)}"

        /** The account's links, oldest first; the first one counts. */
        fun allIn(playlists: List<Playlist>, account: String): List<ServerLink> =
            playlists.mapNotNull { of(it, account) }.sortedWith(compareBy({ it.created }, { it.playlistId }))
    }
}

suspend fun SubsonicClient.findLinks(): List<ServerLink> = ServerLink.allIn(getEveryPlaylist(), credentials.username)

suspend fun SubsonicClient.writeLink(room: String, key: ByteArray, playlistId: String? = null) {
    val id = playlistId
        ?: createPlaylist(ServerLink.PLAYLIST_NAME)?.id
        // Older servers don't say what they made.
        ?: getEveryPlaylist().firstOrNull { it.name == ServerLink.PLAYLIST_NAME && it.comment.isNullOrEmpty() }?.id
        ?: throw IOException("The server did not make the playlist")
    updatePlaylist(id, comment = ServerLink.commentFor(room, key), isPublic = false)
}
