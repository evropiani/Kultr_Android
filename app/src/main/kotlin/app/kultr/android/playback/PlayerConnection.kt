package app.kultr.android.playback

import android.content.ComponentName
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.kultr.android.AppGraph
import app.kultr.android.data.StationLibrary
import app.kultr.core.api.Song
import app.kultr.core.connect.OwnPlayer
import app.kultr.core.connect.PlayerPicture
import app.kultr.core.connect.Playing
import app.kultr.core.connect.QueuedSong
import app.kultr.core.connect.RemotePlayer
import app.kultr.core.engine.RepeatMode
import app.kultr.core.karousel.Station
import app.kultr.core.karousel.stationPicks
import app.kultr.core.util.t
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** [karousel]: added by Karousel to keep the music going, not by the user. */
data class QueueEntry(val index: Int, val song: Song, val key: String, val karousel: Boolean = false)

/** The shuffle button's three states: Karousel keeps shuffle as it was. */
enum class ShuffleMode { OFF, SHUFFLE, KAROUSEL }

data class PlayerUiState(
    val connected: Boolean = false,
    val queue: List<QueueEntry> = emptyList(),
    val index: Int = -1,
    val current: Song? = null,
    val isPlaying: Boolean = false,
    val playWhenReady: Boolean = false,
    val buffering: Boolean = false,
    val ended: Boolean = false,
    val shuffle: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val durationMs: Long = 0,
    /** Karousel on the device this phone is the remote control for; null for this phone, where it is a setting. */
    val karousel: Boolean? = null,
) {
    /** Playing, or about to: what the play button shows as a pause. */
    val isActive: Boolean get() = playWhenReady && !ended

    val upNext: List<QueueEntry> get() = if (index < 0) queue else queue.drop(index + 1)
}

/**
 * The UI's side of playback: a MediaController connected to [PlaybackService],
 * turned into a [StateFlow] the screens can collect, plus the handful of
 * commands they need. Commands issued before the connection is up are queued.
 *
 * While this phone is the remote control for another device, [state] and the
 * commands are that device's; its own music pauses and waits ([own]).
 */
class PlayerConnection(private val graph: AppGraph) {
    private val _state = MutableStateFlow(PlayerUiState())

    /** What the screens show: this phone's player, or that of the device it is the remote control for. */
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    /** What this phone itself is doing, also while [state] shows another device. */
    private var ownState = PlayerUiState()

    /** Its queue as the other devices get it, made when one asks. */
    private var ownQueue: List<QueuedSong>? = null

    /** Where the queue came from, when another device handed it over. */
    private var source = ""

    /** The other device's player, while this phone is its remote control. */
    private val remote = MutableStateFlow<RemotePlayer?>(null)

    /** This phone's own music has gone quiet since [remote] took the screens. */
    private var quiet = false

    /** The station and the transitions on screen: this phone's, so none while it controls another device. */
    val stationShown: StateFlow<Station?> = combine(graph.hub.station, remote) { station, remote -> station.takeIf { remote == null } }
        .stateIn(graph.scope, SharingStarted.Eagerly, null)
    val transitionShown: StateFlow<TransitionInfo> = combine(graph.hub.transition, remote) { info, remote -> if (remote == null) info else NO_TRANSITION }
        .stateIn(graph.scope, SharingStarted.Eagerly, NO_TRANSITION)

    private var future: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val pending = ArrayDeque<(MediaController) -> Unit>()

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            publish(player)
        }
    }

    fun connect() {
        if (future != null) return
        val context = graph.app
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val f = MediaController.Builder(context, token).buildAsync()
        future = f
        f.addListener(
            {
                // Let go of before it was up.
                if (future !== f) return@addListener
                val c = runCatching { f.get() }.getOrNull()
                if (c == null) {
                    future = null
                    return@addListener
                }
                controller = c
                c.addListener(listener)
                publish(c)
                while (pending.isNotEmpty()) pending.removeFirst().invoke(c)
            },
            ContextCompat.getMainExecutor(context),
        )
    }

    fun disconnect() {
        controller?.removeListener(listener)
        future?.let { MediaController.releaseFuture(it) }
        future = null
        controller = null
        showOwn(PlayerUiState())
    }

    private fun showOwn(state: PlayerUiState) {
        ownState = state
        ownQueue = null
        if (remote.value == null) _state.value = state
    }

    private fun withController(action: (MediaController) -> Unit) {
        val c = controller
        if (c != null) {
            action(c)
        } else {
            pending.addLast(action)
            connect()
        }
    }

    private fun publish(player: Player) {
        val timeline = player.currentTimeline
        val window = Timeline.Window()
        val queue = ArrayList<QueueEntry>(timeline.windowCount)
        for (i in 0 until timeline.windowCount) {
            timeline.getWindow(i, window)
            val song = MediaItems.songOf(window.mediaItem) ?: continue
            queue += QueueEntry(i, song, "$i:${song.id}", MediaItems.isKarousel(window.mediaItem))
        }
        val index = if (timeline.isEmpty) -1 else player.currentMediaItemIndex
        val current = player.currentMediaItem?.let { MediaItems.songOf(it) }
        val now = PlayerUiState(
            connected = true,
            queue = queue,
            index = index,
            current = current,
            isPlaying = player.isPlaying,
            playWhenReady = player.playWhenReady,
            buffering = player.playbackState == Player.STATE_BUFFERING,
            ended = player.playbackState == Player.STATE_ENDED,
            shuffle = player.shuffleModeEnabled,
            repeatMode = player.repeatMode,
            durationMs = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }
                ?: ((current?.duration ?: 0) * 1000L),
        )
        showOwn(now)
        if (remote.value != null) {
            // Play on the notification, the widget or a headset means this phone's music.
            if (!now.isActive) quiet = true else if (quiet) graph.devices.center.letGo()
        }
        graph.devices.playerChanged()
    }

    /** Current position; read it on a timer, it is not part of [state]. */
    fun positionMs(): Long = remote.value?.positionMs ?: own.positionMs

    private fun items(songs: List<Song>): List<MediaItem> = songs.map { MediaItems.from(it) }

    // ------------------------------------------------------------ commands --

    fun play(songs: List<Song>, startIndex: Int = 0, shuffle: Boolean = false) {
        if (songs.isEmpty()) return
        val index = startIndex.coerceIn(0, songs.size - 1)
        remote.value?.let { return it.start(songs, index, "") }
        start(songs, index, shuffle, "")
    }

    private fun start(songs: List<Song>, index: Int, shuffle: Boolean, source: String) = withController { c ->
        this.source = source
        if (c.shuffleModeEnabled != shuffle) c.shuffleModeEnabled = shuffle
        c.setMediaItems(items(songs), index, 0)
        c.prepare()
        c.play()
    }

    /** Start, switch to or end a station, once the playback service is up. */
    fun station(request: StationRequest) {
        val station = when (request) {
            is StationRequest.Play -> request.station
            is StationRequest.Switch -> request.station
            StationRequest.End -> null
        }
        when {
            remote.value == null -> withController { graph.hub.request(request) }
            station != null -> graph.scope.launch { stationThere(station) }
        }
    }

    /** A station lives on this phone; the other device gets a good stretch of it. */
    private suspend fun stationThere(station: Station) {
        val pool = graph.stations.pool(station)
        val first = pool.filter { it.second != null }.randomOrNull() ?: pool.randomOrNull()
        if (first == null) {
            graph.messages.show(StationLibrary.emptyMessage(station))
            return
        }
        val mix = withContext(Dispatchers.Default) { stationPicks(pool, first.second, emptySet(), setOf(first.first.id), STATION_THERE) }
        remote.value?.start(listOf(first.first) + mix, 0, station.title)
        graph.messages.show(t("Station: %@", station.title))
    }

    fun playNext(songs: List<Song>) {
        if (songs.isEmpty()) return
        add(songs, next = true)
        graph.messages.show(if (songs.size == 1) t("“%@” plays next", songs[0].title) else t("%@ tracks play next", songs.size))
    }

    fun enqueue(songs: List<Song>) {
        if (songs.isEmpty()) return
        add(songs, next = false)
        graph.messages.show(if (songs.size == 1) t("Added “%@” to the queue", songs[0].title) else t("Added %@ tracks to the queue", songs.size))
    }

    private fun add(songs: List<Song>, next: Boolean) = remote.value?.add(songs, next) ?: own.add(songs, next)

    fun toggle() = remote.value?.toggle() ?: withController { c -> if (c.playWhenReady && c.playbackState != Player.STATE_ENDED) c.pause() else resume(c) }

    private fun resume(c: MediaController) {
        if (c.playbackState == Player.STATE_ENDED) c.seekToDefaultPosition(0)
        if (c.playbackState == Player.STATE_IDLE) c.prepare()
        c.play()
    }

    /** Pauses this phone's own music, for when something else plays here (the song editor's preview). */
    fun pause() {
        controller?.pause()
    }

    fun next() = remote.value?.next() ?: own.next()

    fun previous() = remote.value?.previous() ?: own.previous()

    /** Fade into the next track now, over a whole crossfade, instead of skipping. */
    fun mixNow() = remote.value?.mix() ?: own.mix()

    fun seekTo(positionMs: Long) = remote.value?.seekTo(positionMs) ?: own.seekTo(positionMs)

    fun jumpTo(index: Int) = remote.value?.jumpTo(index) ?: own.jumpTo(index)

    fun move(from: Int, to: Int) = remote.value?.move(from, to) ?: own.move(from, to)

    fun remove(index: Int) = remote.value?.remove(index) ?: own.remove(index)

    /** Drop everything after the current track. */
    fun clearUpcoming() = remote.value?.clearUpcoming() ?: own.clearUpcoming()

    private fun setShuffle(enabled: Boolean) = withController { it.shuffleModeEnabled = enabled }

    /** [karousel] is this phone's setting; another device's player brings its own. */
    fun shuffleMode(state: PlayerUiState = this.state.value, karousel: Boolean = graph.settings.current.karousel): ShuffleMode = when {
        state.karousel ?: karousel -> ShuffleMode.KAROUSEL
        state.shuffle -> ShuffleMode.SHUFFLE
        else -> ShuffleMode.OFF
    }

    /**
     * The shuffle button: off → shuffle → Karousel → off. Karousel keeps shuffle
     * as it was and turns repeat off, since a repeating queue never runs out.
     */
    fun cycleShuffle(): ShuffleMode {
        val next = when (shuffleMode()) {
            ShuffleMode.OFF -> ShuffleMode.SHUFFLE
            ShuffleMode.SHUFFLE -> ShuffleMode.KAROUSEL
            ShuffleMode.KAROUSEL -> ShuffleMode.OFF
        }
        remote.value?.let {
            it.cycleShuffle()
            return next
        }
        when (next) {
            ShuffleMode.SHUFFLE -> setShuffle(true)
            ShuffleMode.KAROUSEL -> {
                withController { if (it.repeatMode != Player.REPEAT_MODE_OFF) it.repeatMode = Player.REPEAT_MODE_OFF }
                graph.settings.update { it.copy(karousel = true) }
            }
            ShuffleMode.OFF -> {
                graph.settings.update { it.copy(karousel = false) }
                setShuffle(false)
            }
        }
        return next
    }

    fun cycleRepeat() = remote.value?.cycleRepeat() ?: own.cycleRepeat()

    /** This phone's own music, whatever the screens show. */
    fun stop() = withController { c ->
        c.pause()
        c.clearMediaItems()
    }

    // ------------------------------------------------------- other devices --

    /**
     * From now on the screens show [player] and the buttons go to it; this
     * phone's own music pauses and waits, queue and place included. Null
     * brings it back.
     */
    fun control(player: RemotePlayer?) {
        if (player != null && remote.value == null) {
            quiet = !ownState.isActive
            controller?.pause()
        }
        remote.value = player
        if (player == null) _state.value = ownState
    }

    /** What the other device plays. */
    fun show(theirs: PlayerPicture) {
        if (remote.value == null) return
        _state.value = PlayerUiState(
            connected = true,
            queue = theirs.queue.mapIndexed { i, entry -> QueueEntry(i, entry.song, "$i:${entry.song.id}", entry.karousel) },
            index = theirs.index,
            current = theirs.current,
            isPlaying = theirs.playing == Playing.PLAYING,
            playWhenReady = theirs.playing.isActive,
            buffering = theirs.playing == Playing.LOADING,
            shuffle = theirs.shuffle,
            repeatMode = theirs.repeat.media3,
            durationMs = theirs.durationMs,
            karousel = theirs.karousel,
        )
    }

    /** This phone's own player, whatever its screens show: what the other devices see and control. */
    val own: OwnPlayer = object : OwnPlayer {
        override val picture: PlayerPicture
            get() {
                val state = ownState
                return PlayerPicture(
                    playing = when {
                        state.queue.isEmpty() -> Playing.IDLE
                        !state.isActive -> Playing.PAUSED
                        state.isPlaying -> Playing.PLAYING
                        state.buffering -> Playing.LOADING
                        else -> Playing.PAUSED
                    },
                    queue = ownQueue ?: state.queue.map { QueuedSong(it.song, it.karousel) }.also { ownQueue = it },
                    index = state.index,
                    durationMs = state.durationMs,
                    shuffle = state.shuffle,
                    // A station is an endless mix, whatever Karousel is set to.
                    karousel = graph.settings.current.karousel || graph.hub.station.value != null,
                    repeat = when (state.repeatMode) {
                        Player.REPEAT_MODE_ONE -> RepeatMode.ONE
                        Player.REPEAT_MODE_ALL -> RepeatMode.ALL
                        else -> RepeatMode.OFF
                    },
                    source = graph.hub.station.value?.title ?: source,
                )
            }

        override val positionMs: Long get() = controller?.currentPosition ?: 0L

        /** A Cast receiver has its own. */
        override val volume: Int?
            get() = graph.volume.percent.value.takeIf { controller?.deviceInfo?.playbackType != DeviceInfo.PLAYBACK_TYPE_REMOTE }

        override fun setVolume(percent: Int) = graph.volume.set(percent)

        override fun play() = withController { resume(it) }
        override fun pause() = withController { it.pause() }
        override fun next() = withController { it.seekToNext() }
        override fun previous() = withController { it.seekToPrevious() }
        override fun mix() = graph.hub.mixNow()
        override fun seekTo(positionMs: Long) = withController { it.seekTo(positionMs) }

        override fun jumpTo(index: Int) = withController { c ->
            c.seekTo(index, 0)
            c.play()
        }

        override fun move(from: Int, to: Int) = withController { it.moveMediaItem(from, to) }
        override fun remove(index: Int) = withController { it.removeMediaItem(index) }

        override fun clearUpcoming() = withController { c ->
            val start = c.currentMediaItemIndex + 1
            if (start < c.mediaItemCount) c.removeMediaItems(start, c.mediaItemCount)
        }

        override fun cycleShuffle() {
            this@PlayerConnection.cycleShuffle()
        }

        override fun cycleRepeat() = withController { c ->
            c.repeatMode = when (c.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
        }

        override fun add(songs: List<Song>, next: Boolean) = withController { c ->
            when {
                c.mediaItemCount == 0 -> {
                    c.setMediaItems(items(songs))
                    c.prepare()
                    c.play()
                }
                next -> c.addMediaItems(c.currentMediaItemIndex + 1, items(songs))
                else -> c.addMediaItems(items(songs))
            }
        }

        override fun start(songs: List<Song>, index: Int, source: String) {
            this@PlayerConnection.start(songs, index, shuffle = false, source = source)
        }

        override fun takeOver(queue: List<QueuedSong>, index: Int, positionMs: Long, play: Boolean, source: String, repeat: RepeatMode) {
            if (queue.isEmpty()) return
            withController { c ->
                this@PlayerConnection.source = source
                if (!play) c.pause()
                if (c.shuffleModeEnabled) c.shuffleModeEnabled = false
                c.repeatMode = repeat.media3
                c.setMediaItems(queue.map { MediaItems.from(it.song, it.karousel) }, index.coerceIn(0, queue.size - 1), positionMs)
                if (play) {
                    c.prepare()
                    c.play()
                }
            }
        }

        override fun dropVisit(visit: String) {
            // Nothing was ever played here.
            if (future == null) return
            withController { c ->
                val places = (0 until c.mediaItemCount).filter { MediaItems.songOf(c.getMediaItemAt(it))?.kultrVisit?.visit == visit }
                if (c.currentMediaItemIndex in places) c.pause()
                places.asReversed().forEach(c::removeMediaItem)
            }
        }

        override suspend fun settled(): Boolean {
            repeat(SETTLE_TRIES) {
                // Not connected yet: what was asked for is still to come.
                controller?.let { c ->
                    if (!c.playWhenReady || c.mediaItemCount == 0) return false
                    if (c.playbackState == Player.STATE_READY) return true
                }
                delay(100)
            }
            return false
        }
    }

    private companion object {
        /** 20 seconds, in tenths. */
        const val SETTLE_TRIES = 200

        /** Songs of a station for another device. */
        const val STATION_THERE = 40

        val NO_TRANSITION = TransitionInfo(null, null, null)

        val RepeatMode.media3: Int
            get() = when (this) {
                RepeatMode.OFF -> Player.REPEAT_MODE_OFF
                RepeatMode.ALL -> Player.REPEAT_MODE_ALL
                RepeatMode.ONE -> Player.REPEAT_MODE_ONE
            }
    }
}
