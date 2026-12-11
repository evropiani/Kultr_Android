package app.kultr.android.ui.edit

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kultr.android.AppGraph
import app.kultr.android.data.LocalLibrary
import app.kultr.android.edit.AlbumEdit
import app.kultr.android.edit.EditingCenter
import app.kultr.android.ui.theme.Kultr
import app.kultr.core.api.Song
import app.kultr.core.edit.AudioFileEditor
import app.kultr.core.edit.CoverArt
import app.kultr.core.edit.RemoteFiles
import app.kultr.core.edit.TagChanges
import app.kultr.core.edit.TagField
import app.kultr.core.edit.TagValues
import app.kultr.core.util.t
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * Changes the album's details in every one of its songs at once: album,
 * album artist, year, genre and cover. Only the fields that were changed
 * are written; each song keeps its own title, artist and number.
 */
class AlbumEditorModel(edit: AlbumEdit, private val graph: AppGraph) {
    sealed interface Stage {
        data object Ready : Stage
        data class Saving(val text: String, val fraction: Double) : Stage
        data object Done : Stage
        data class Failed(val message: String) : Stage
    }

    val album = edit.album
    val songs = edit.songs
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val editing: EditingCenter get() = graph.editing

    var stage by mutableStateOf<Stage>(Stage.Ready)
    var initial by mutableStateOf(TagValues())
        private set
    var edited by mutableStateOf(TagValues())
    var coverLoading by mutableStateOf(false)
        private set
    var problem by mutableStateOf<String?>(null)
        private set

    /** Per song: null when saved, the reason when it couldn't be. */
    val outcomes = mutableStateMapOf<String, String?>()

    init {
        val first = songs.firstOrNull()
        val values = TagValues(
            mapOf(
                TagField.ALBUM to album.name,
                TagField.ALBUM_ARTIST to (album.artist ?: first?.artist).orEmpty(),
                TagField.YEAR to (album.year ?: first?.year)?.toString().orEmpty(),
                TagField.GENRE to (album.genre ?: first?.genre).orEmpty(),
            ),
        )
        initial = values
        edited = values
    }

    val isLocal: Boolean get() = songs.firstOrNull()?.let(LocalLibrary::isLocal) == true
    val changes: TagChanges get() = TagChanges.between(initial, edited)
    val isBusy: Boolean get() = stage is Stage.Saving
    val failures: Int get() = outcomes.values.count { it != null }

    /** The cover as the server shows it, so the form starts with what is there. */
    fun load() {
        recheck()
        val client = graph.auth.client.value ?: return
        val url = client.coverArtUrl(album.coverArt ?: songs.firstOrNull()?.coverArt) ?: return
        scope.launch {
            coverLoading = true
            val art = withContext(Dispatchers.IO) {
                runCatching {
                    graph.http.newCall(Request.Builder().url(url).build()).execute().use { response ->
                        if (!response.isSuccessful) return@use null
                        val bytes = response.body.bytes()
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        if (bounds.outWidth > 0) CoverArt(bytes) else null
                    }
                }.getOrNull()
            }
            coverLoading = false
            if (art != null) {
                if (edited.cover == initial.cover) edited = edited.copy(cover = art)
                initial = initial.copy(cover = art)
            }
        }
    }

    fun recheck() {
        problem = when {
            isLocal && songs.any { !editing.canWriteLocal(it) } -> t("Kultr may only read the folder these songs are in. Tap to allow changes.")
            !isLocal && editing.connection?.isComplete != true -> t("Set up how Kultr reaches your server's music files to save there.")
            else -> null
        }
    }

    fun close() {
        scope.cancel()
    }

    /** Writes the changes into every song, one after another, then rescans once. */
    fun save(onDone: () -> Unit) {
        val changes = changes
        if (changes.isEmpty || isBusy) return
        recheck()
        if (problem != null) {
            editing.setupOpen.value = true
            return
        }
        scope.launch {
            var files: RemoteFiles? = null
            if (!isLocal) {
                stage = Stage.Saving(t("Connecting to your server's files…"), 0.0)
                try {
                    files = editing.openFiles().first
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    stage = Stage.Failed(EditingCenter.describe(error))
                    return@launch
                }
            }
            // Trying again only redoes the songs that didn't make it.
            val todo = songs.filter { !(outcomes.containsKey(it.id) && outcomes[it.id] == null) }
            todo.forEach { outcomes.remove(it.id) }
            val saved = ArrayList<Song>()
            val count = todo.size.toDouble()
            todo.forEachIndexed { index, song ->
                val base = index / count
                val text = t("Song %@ of %@: %@", index + 1, todo.size, song.title)
                stage = Stage.Saving(text, base)
                var original: java.io.File? = null
                var output: java.io.File? = null
                try {
                    val path = files?.let { editing.locate(song, it) }
                    val file = editing.fetchOriginal(song) { fraction ->
                        scope.launch { if (stage is Stage.Saving) stage = Stage.Saving(text, base + fraction * 0.7 / count) }
                    }
                    original = file
                    val target = editing.workFile("edited", file.extension)
                    output = target
                    withContext(Dispatchers.Default) {
                        val rendered = AudioFileEditor.render(file.readBytes(), file.extension.lowercase(), null, changes)
                        AudioFileEditor.open(rendered, file.extension.lowercase())
                        target.writeBytes(rendered)
                    }
                    editing.save(song, file, target, files, path, announce = false) {}
                    saved += song
                    outcomes[song.id] = null
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    outcomes[song.id] = EditingCenter.describe(error)
                }
                original?.delete()
                output?.delete()
            }
            files?.let { open -> withContext(Dispatchers.IO) { runCatching { open.close() } } }
            if (saved.isNotEmpty()) editing.afterSave(saved, isLocal)
            if (failures == 0) {
                val total = outcomes.size
                graph.messages.success(if (isLocal) t("Saved %@ songs.", total) else t("Saved %@ songs. Navidrome is picking up the changes.", total))
                onDone()
            } else {
                stage = Stage.Done
            }
        }
    }
}

@Composable
fun AlbumEditorScreen(edit: AlbumEdit, graph: AppGraph, onClose: () -> Unit) {
    val model = remember(edit.album.id) { AlbumEditorModel(edit, graph) }
    val colors = Kultr.colors
    var confirmDiscard by remember { mutableStateOf(false) }
    var reason by remember { mutableStateOf<String?>(null) }
    val setupOpen by graph.editing.setupOpen.collectAsStateWithLifecycle()
    LaunchedEffect(model) { model.load() }
    DisposableEffect(model) { onDispose { model.close() } }

    val done = model.stage == AlbumEditorModel.Stage.Done
    fun cancel() {
        if (model.isBusy) return
        if (!done && !model.changes.isEmpty) confirmDiscard = true else onClose()
    }
    BackHandler(enabled = !setupOpen) { cancel() }

    EditorFrame(
        title = model.album.name,
        onCancel = ::cancel,
        cancelEnabled = !model.isBusy,
        saveEnabled = !model.isBusy && !model.changes.isEmpty,
        onSave = { model.save(onDone = onClose) },
        saveLabel = if (done) t("Try again") else t("Save"),
        cancelLabel = if (done) t("Close") else t("Cancel"),
    ) {
        Column(Modifier.fillMaxSize()) {
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                model.problem?.let { problem ->
                    Box(Modifier.padding(bottom = 4.dp)) { ProblemBanner(problem) { graph.editing.setupOpen.value = true } }
                }
                CoverEditor(
                    model.edited.cover,
                    onChange = { model.edited = model.edited.copy(cover = it) },
                    placeholder = if (model.coverLoading) t("Loading the cover…") else t("No cover"),
                )
                Text(
                    t("A new cover goes into every song's file. A cover.jpg in the album's folder isn't changed."),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.ink3,
                )
                TagField.albumFields.forEach { field ->
                    TagInput(field, model.edited[field]) { model.edited = model.edited.with(field, it) }
                }
                Text(songsNote(model), style = MaterialTheme.typography.bodySmall, color = colors.ink3)
                Text(t("Songs"), style = MaterialTheme.typography.titleSmall, color = colors.ink2, modifier = Modifier.padding(top = 8.dp))
                model.songs.forEach { song ->
                    val outcome = model.outcomes[song.id]
                    val known = model.outcomes.containsKey(song.id)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable(enabled = outcome != null) { reason = outcome }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(song.track?.toString() ?: "–", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = colors.ink3, modifier = Modifier.width(24.dp))
                        Text(song.title, color = colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        when {
                            known && outcome == null -> Icon(Icons.Rounded.CheckCircle, contentDescription = t("Saved"), tint = colors.accent, modifier = Modifier.size(20.dp))
                            outcome != null -> Icon(Icons.Rounded.Warning, contentDescription = t("Couldn't be saved: %@", outcome), tint = colors.warning, modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }
            when (val stage = model.stage) {
                is AlbumEditorModel.Stage.Saving -> Column(Modifier.fillMaxWidth().background(colors.elevated).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LinearProgressIndicator(progress = { stage.fraction.toFloat().coerceIn(0f, 1f) }, color = colors.accent, modifier = Modifier.fillMaxWidth())
                    Text(stage.text, style = MaterialTheme.typography.bodySmall, color = colors.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                is AlbumEditorModel.Stage.Failed -> Row(Modifier.fillMaxWidth().background(colors.elevated).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stage.message, style = MaterialTheme.typography.bodySmall, color = colors.ink, modifier = Modifier.weight(1f))
                    TextButton(onClick = { model.stage = AlbumEditorModel.Stage.Ready }) { Text(t("OK")) }
                }
                AlbumEditorModel.Stage.Done -> Text(
                    t("%@ of %@ songs couldn't be saved; the others are done. Tap the warning sign next to a song to see why.", model.failures, model.songs.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.ink,
                    modifier = Modifier.fillMaxWidth().background(colors.elevated).padding(16.dp),
                )
                AlbumEditorModel.Stage.Ready -> Unit
            }
        }
    }
    if (setupOpen) {
        EditingSetupOverlay(onDone = {
            graph.editing.setupOpen.value = false
            model.recheck()
        })
    }
    if (confirmDiscard) DiscardDialog(onDiscard = onClose, onDismiss = { confirmDiscard = false })
    reason?.let { text ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { reason = null },
            title = { Text(t("Couldn't be saved")) },
            text = { Text(text) },
            confirmButton = { TextButton(onClick = { reason = null }) { Text(t("OK")) } },
        )
    }
}

private fun songsNote(model: AlbumEditorModel): String {
    val total = model.album.songCount ?: model.songs.size
    val note = t("Only the fields you change are written, into all %@ songs.", model.songs.size)
    if (total <= model.songs.size) return note
    return note + " " + t("%@ of its songs are in a format Kultr can't write (Ogg or Opus) and stay as they are.", total - model.songs.size)
}
