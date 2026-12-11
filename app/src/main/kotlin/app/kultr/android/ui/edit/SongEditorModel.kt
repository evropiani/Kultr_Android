package app.kultr.android.ui.edit

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import app.kultr.android.AppGraph
import app.kultr.android.data.LocalLibrary
import app.kultr.android.edit.AudioTools
import app.kultr.android.edit.EditingCenter
import app.kultr.core.api.Song
import app.kultr.core.edit.AudioFileEditor
import app.kultr.core.edit.EditError
import app.kultr.core.edit.EditPlan
import app.kultr.core.edit.RemoteFiles
import app.kultr.core.edit.TagChanges
import app.kultr.core.edit.TagField
import app.kultr.core.edit.TagValues
import app.kultr.core.util.t
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

/** "1:02.3": minutes, seconds and tenths, for the editor's times. */
fun editClock(ms: Long): String {
    val tenths = maxOf(0, ms) / 100
    return "%d:%02d.%d".format(tenths / 600, (tenths / 10) % 60, tenths % 10)
}

/** What the song editor holds: the file, the cut plan, the tags, the preview player, and saving. */
class SongEditorModel(val song: Song, private val graph: AppGraph) {
    sealed interface Stage {
        data class Loading(val text: String, val fraction: Double?) : Stage
        data object Ready : Stage
        data class Saving(val text: String, val fraction: Double?) : Stage
        data class Failed(val message: String) : Stage
    }

    sealed interface Handle {
        data object Start : Handle
        data object End : Handle
        data class CutFrom(val id: String) : Handle
        data class CutTo(val id: String) : Handle
    }

    enum class Tab(private val english: String) {
        SOUND("Sound"), DETAILS("Details");

        val label: String get() = t(english)
    }

    private val editing: EditingCenter get() = graph.editing
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    var stage by mutableStateOf<Stage>(Stage.Loading(t("Getting the file…"), null))
    var tab by mutableStateOf(Tab.SOUND)
    var opened by mutableStateOf<AudioFileEditor.Opened?>(null)
        private set
    var plan by mutableStateOf(EditPlan(0))
    var peaks by mutableStateOf(FloatArray(0))
        private set
    var values by mutableStateOf(TagValues())
        private set
    var edited by mutableStateOf(TagValues())

    /** The handle the fine controls move. */
    var selected by mutableStateOf<Handle>(Handle.Start)
    var zoom by mutableIntStateOf(1)
    var playing by mutableStateOf(false)
        private set
    var playhead by mutableLongStateOf(0L)

    /** Where the file was found on the server, or why it wasn't. */
    var remotePath by mutableStateOf<String?>(null)
        private set
    var locateProblem by mutableStateOf<String?>(null)
        private set

    private var original: File? = null
    private var player: ExoPlayer? = null
    private var ticker: Job? = null
    private var stopAt: Long? = null
    private var files: RemoteFiles? = null

    val isLocal: Boolean get() = LocalLibrary.isLocal(song)
    val canCut: Boolean get() = opened?.canCut == true
    val changes: TagChanges get() = TagChanges.between(values, edited)
    val hasChanges: Boolean get() = plan.changesAudio || !changes.isEmpty
    val isBusy: Boolean get() = stage is Stage.Saving

    private fun extension(file: File): String = file.extension.lowercase()

    // ------------------------------------------------------------ loading --

    fun load() {
        scope.launch {
            try {
                val file = editing.fetchOriginal(song) { fraction ->
                    scope.launch { stage = Stage.Loading(t("Getting the file…"), fraction) }
                }
                original = file
                stage = Stage.Loading(t("Reading it…"), null)
                val (opened, peaks) = withContext(Dispatchers.Default) {
                    val bytes = file.readBytes()
                    val opened = AudioFileEditor.open(bytes, extension(file))
                    opened to AudioTools.peaks(file, bytes, opened.format, opened.durationMs, 720)
                }
                this@SongEditorModel.opened = opened
                this@SongEditorModel.peaks = peaks
                plan = EditPlan(opened.durationMs)
                values = opened.values
                edited = opened.values
                if (!opened.canCut) tab = Tab.DETAILS
                player = ExoPlayer.Builder(graph.app).build().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
                    setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                    prepare()
                }
                stage = Stage.Ready
                if (!isLocal) findOnServer()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                stage = Stage.Failed(EditingCenter.describe(error))
            }
        }
    }

    /** Connects to the server's files and finds the song there, so a problem shows before any editing. */
    suspend fun findOnServer() {
        if (isLocal) {
            locateProblem = if (editing.canWriteLocal(song)) null else t("Kultr may only read the folder this song is in. Tap to allow changes.")
            return
        }
        if (editing.connection?.isComplete != true) {
            locateProblem = t("Set up how Kultr reaches your server's music files to save there.")
            return
        }
        try {
            val current = files ?: editing.openFiles().first.also { files = it }
            remotePath = editing.locate(song, current)
            locateProblem = null
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            locateProblem = EditingCenter.describe(error)
        }
    }

    fun recheck() {
        scope.launch { findOnServer() }
    }

    fun close() {
        stopPreview()
        player?.release()
        player = null
        original?.delete()
        original = null
        files?.let { open -> graph.scope.launch(Dispatchers.IO) { runCatching { open.close() } } }
        files = null
        scope.cancel()
    }

    // ------------------------------------------------------------ preview --

    fun togglePreview() {
        if (playing) stopPreview() else startPreview(playhead)
    }

    /** Plays the edit from [ms], skipping what is cut, until [until] or the end. */
    fun startPreview(ms: Long, until: Long? = null) {
        val player = player ?: return
        val start = plan.playable(ms) ?: return
        graph.player.pause()
        player.seekTo(start)
        playhead = start
        stopAt = until
        player.play()
        playing = true
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                delay(33)
                tick()
            }
        }
    }

    /** About three seconds either side of the selected handle, as the edit will sound. */
    fun previewAround() {
        val at = position(selected)
        val back = if (plan.kept.isEmpty()) at else maxOf(0, at - 3_000)
        startPreview(back, minOf(plan.durationMs, at + 3_000))
    }

    private fun tick() {
        val player = player ?: return
        if (!playing) return
        val now = player.currentPosition
        val limit = stopAt
        if (limit != null && now >= limit) return stopPreview()
        if (!player.playWhenReady || player.playbackState == androidx.media3.common.Player.STATE_ENDED) return stopPreview()
        if (plan.isRemoved(now)) {
            val next = plan.playable(now) ?: return stopPreview()
            player.seekTo(next)
            playhead = next
        } else {
            playhead = now
        }
    }

    fun stopPreview() {
        ticker?.cancel()
        ticker = null
        player?.pause()
        playing = false
        stopAt = null
    }

    fun seek(ms: Long) {
        playhead = ms.coerceIn(0, plan.durationMs)
        if (playing) startPreview(playhead)
    }

    // ------------------------------------------------------------ editing --

    fun position(handle: Handle): Long = when (handle) {
        Handle.Start -> plan.start
        Handle.End -> plan.end
        is Handle.CutFrom -> plan.cuts.firstOrNull { it.id == handle.id }?.from ?: 0
        is Handle.CutTo -> plan.cuts.firstOrNull { it.id == handle.id }?.to ?: 0
    }

    fun move(handle: Handle, ms: Long) {
        plan = when (handle) {
            Handle.Start -> plan.withStart(ms)
            Handle.End -> plan.withEnd(ms)
            is Handle.CutFrom -> plan.movingCut(handle.id, from = ms)
            is Handle.CutTo -> plan.movingCut(handle.id, to = ms)
        }
    }

    fun nudge(handle: Handle, ms: Long) = move(handle, position(handle) + ms)

    fun addCut() {
        val length = maxOf(EditPlan.MINIMUM_CUT_MS, minOf(5_000, plan.durationMs / 10))
        val (next, id) = plan.addingCut(playhead, length)
        plan = next
        selected = Handle.CutFrom(id)
    }

    fun removeCut(id: String) {
        plan = plan.removingCut(id)
        if (selectedCutId == id) selected = Handle.Start
    }

    fun resetCuts() {
        plan = plan.reset()
        selected = Handle.Start
    }

    val selectedCutId: String?
        get() = when (val handle = selected) {
            is Handle.CutFrom -> handle.id
            is Handle.CutTo -> handle.id
            else -> null
        }

    fun setField(field: TagField, value: String) {
        edited = edited.with(field, value)
    }

    // ------------------------------------------------------------- saving --

    /** Renders, checks and saves the edit; [onDone] runs when it is saved. */
    fun save(onDone: () -> Unit) {
        val original = original ?: return
        if (opened == null || isBusy) return
        stopPreview()
        if (plan.changesAudio && !plan.isValid) {
            stage = Stage.Failed(t("At least a second of the song has to stay."))
            return
        }
        scope.launch {
            if (!isLocal) {
                if (editing.connection?.isComplete != true) {
                    editing.setupOpen.value = true
                    return@launch
                }
                if (remotePath == null) {
                    stage = Stage.Saving(t("Finding the file on the server…"), null)
                    findOnServer()
                    if (remotePath == null) {
                        stage = Stage.Ready
                        return@launch
                    }
                }
            } else if (!editing.canWriteLocal(song)) {
                editing.setupOpen.value = true
                return@launch
            }
            val kept = if (plan.changesAudio) plan.kept else null
            val changes = changes
            val output = editing.workFile("edited", extension(original))
            try {
                stage = Stage.Saving(if (kept == null) t("Writing the details…") else t("Cutting at full quality…"), null)
                withContext(Dispatchers.Default) {
                    val rendered = AudioFileEditor.render(original.readBytes(), extension(original), kept, changes)
                    output.writeBytes(rendered)
                    // A last look before anything leaves the phone: it opens, and it is as long as planned.
                    val check = AudioFileEditor.open(rendered, extension(original))
                    if (kept != null) {
                        val expected = kept.sumOf { it.length }
                        val played = AudioTools.playbackMs(output) ?: check.durationMs
                        if (abs(played - expected) > maxOf(400, expected / 50)) {
                            throw EditError(t("The cut came out %@ long instead of %@, so Kultr didn't save it.", editClock(played), editClock(expected)))
                        }
                    }
                }
                val savingText = if (isLocal) t("Saving…") else t("Uploading to the server…")
                stage = Stage.Saving(savingText, 0.0)
                editing.save(song, original, output, files, remotePath) { fraction ->
                    scope.launch { if (stage is Stage.Saving) stage = Stage.Saving(savingText, fraction) }
                }
                val title = edited[TagField.TITLE].ifBlank { song.title }
                graph.messages.success(if (isLocal) t("Saved “%@”.", title) else t("Saved. Navidrome is picking up the change."))
                onDone()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                stage = Stage.Failed(EditingCenter.describe(error))
            } finally {
                output.delete()
            }
        }
    }

    /** Back to editing after an error. */
    fun dismissError() {
        stage = if (opened == null) Stage.Failed(t("The file couldn't be opened.")) else Stage.Ready
    }
}
