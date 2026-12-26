package app.kultr.core.connect

import app.kultr.core.api.Song
import app.kultr.core.api.SubsonicClient
import app.kultr.core.engine.RepeatMode
import okhttp3.OkHttpClient
import java.io.File

/** The library in use: a server's, or the music on the device itself ([client] is null then, and while signed out of it). */
class LinkedLibrary(val id: String, val local: Boolean, val client: SubsonicClient?)

data class QueuedSong(val song: Song, val karousel: Boolean = false)

enum class Playing(val word: String) {
    PLAYING("playing"), PAUSED("paused"), LOADING("loading"), IDLE("idle"),
    ;

    /** Playing, or about to. */
    val isActive: Boolean get() = this == PLAYING || this == LOADING

    companion object {
        fun of(word: String?): Playing = entries.firstOrNull { it.word == word } ?: PAUSED
    }
}

/** What a player is doing, this device's own or the one it controls. */
data class PlayerPicture(
    val playing: Playing = Playing.IDLE,
    val queue: List<QueuedSong> = emptyList(),
    val index: Int = -1,
    val durationMs: Long = 0,
    val shuffle: Boolean = false,
    val karousel: Boolean = false,
    val repeat: RepeatMode = RepeatMode.OFF,
    /** Where the queue came from: an album's or a station's name. */
    val source: String = "",
) {
    val current: Song? get() = queue.getOrNull(index)?.song
}

/** This device's own player, whatever its screens show. */
interface OwnPlayer {
    val picture: PlayerPicture
    val positionMs: Long

    /** The device's own volume, 0 to 100, or null when it can't be changed (on a Cast receiver). */
    val volume: Int?

    fun setVolume(percent: Int)
    fun play()
    fun pause()
    fun next()
    fun previous()

    /** Fade into the next track now. */
    fun mix()
    fun seekTo(positionMs: Long)
    fun jumpTo(index: Int)
    fun move(from: Int, to: Int)
    fun remove(index: Int)
    fun clearUpcoming()
    fun cycleShuffle()
    fun cycleRepeat()
    fun add(songs: List<Song>, next: Boolean)

    /** Plays [songs], as if picked here. */
    fun start(songs: List<Song>, index: Int, source: String)

    /** Takes a queue over as it is: order, place and all. */
    fun takeOver(queue: List<QueuedSong>, index: Int, positionMs: Long, play: Boolean, source: String, repeat: RepeatMode)

    /** Takes the songs of [visit] out of the queue: it is over, and so is what plays of it. */
    fun dropVisit(visit: String)

    /** Waits until music that was just started is heard. False when it isn't after a while. */
    suspend fun settled(): Boolean
}

/** What [DeviceCenter] needs from the app around it. */
interface DevicesHost {
    val http: OkHttpClient

    /** `android`, the way the others tell what kind of device this is. */
    val os: String

    /** The phone's own name, until the person gives it another. */
    val defaultName: String
    val player: OwnPlayer

    /** Null when signed out. */
    val library: LinkedLibrary?

    /** WebRTC, or null where it isn't there. */
    val direct: DirectConnections?

    /** A folder of its own for songs of other devices while they play. */
    val folder: File

    /** The kinds of file the player here can play, by their endings. */
    val formats: List<String>

    /** The bitrate the person allows for streaming, or 0 for the files as they are. */
    val streamLimit: Int

    /** [song]'s own file when it is on this device, downloaded or not from a server at all; else null. */
    suspend fun fileOf(song: Song): SongSource?

    /** [song]'s cover as a JPEG of at most [side] pixels, or null when there is none. */
    suspend fun smallCover(song: Song, side: Int): ByteArray?

    suspend fun songsByIds(ids: List<String>): List<Song>
    suspend fun allSongs(): List<Song>

    fun load(key: String): String?
    fun save(key: String, value: String?)

    /** The same for what nobody else may read: kept sealed, and never in a settings export. */
    fun loadSecret(key: String): String?
    fun saveSecret(key: String, value: String?)

    /**
     * From now on the screens show [remote]'s player and the buttons go to
     * it; the own music pauses and waits. Null brings it back.
     */
    fun control(remote: RemotePlayer?)

    /** What the other device plays, for the screens. */
    fun show(picture: PlayerPicture)

    fun message(text: String, kind: Kind = Kind.INFO)

    enum class Kind { INFO, SUCCESS, WARNING }
}

/** The player on another device, while this one is its remote control. */
interface RemotePlayer {
    val positionMs: Long

    fun toggle()
    fun resume()
    fun pause()
    fun next()
    fun previous()
    fun mix()
    fun seekTo(positionMs: Long)
    fun jumpTo(index: Int)
    fun move(from: Int, to: Int)
    fun remove(index: Int)
    fun clearUpcoming()
    fun cycleShuffle()
    fun cycleRepeat()
    fun start(songs: List<Song>, index: Int, source: String)
    fun add(songs: List<Song>, next: Boolean)
}
