package app.kultr.android.ui.edit

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.ZoomIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kultr.android.AppGraph
import app.kultr.android.edit.AudioTools
import app.kultr.android.ui.components.Pill
import app.kultr.android.ui.components.Segmented
import app.kultr.android.ui.edit.SongEditorModel.Handle
import app.kultr.android.ui.edit.SongEditorModel.Stage
import app.kultr.android.ui.theme.Kultr
import app.kultr.core.api.Song
import app.kultr.core.edit.CoverArt
import app.kultr.core.edit.TagField
import app.kultr.core.util.t
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Editing one song: trim its start and end, cut sections out, change its
 * details and cover, then save it over the original (which stays on the
 * phone for a week).
 */
@Composable
fun SongEditorScreen(song: Song, graph: AppGraph, onClose: () -> Unit) {
    val model = remember(song.id) { SongEditorModel(song, graph) }
    var confirmDiscard by remember { mutableStateOf(false) }
    val setupOpen by graph.editing.setupOpen.collectAsStateWithLifecycle()
    LaunchedEffect(model) { model.load() }
    DisposableEffect(model) { onDispose { model.close() } }

    fun cancel() {
        if (model.hasChanges && !model.isBusy) confirmDiscard = true else if (!model.isBusy) onClose()
    }
    BackHandler(enabled = !setupOpen) { cancel() }

    EditorFrame(
        title = song.title,
        onCancel = ::cancel,
        cancelEnabled = !model.isBusy,
        saveEnabled = model.stage == Stage.Ready && model.hasChanges,
        onSave = { model.save(onDone = onClose) },
    ) {
        when (val stage = model.stage) {
            is Stage.Loading -> EditorProgress(stage.text, stage.fraction, Modifier.fillMaxSize())
            is Stage.Failed -> if (model.opened == null) {
                Column(
                    Modifier.fillMaxSize().padding(28.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(Icons.Rounded.Warning, contentDescription = null, tint = Kultr.colors.warning, modifier = Modifier.size(34.dp))
                    Text(stage.message, color = Kultr.colors.ink2, textAlign = TextAlign.Center)
                    Pill(t("Close"), onClick = onClose)
                }
            } else {
                Editor(model, graph)
            }
            else -> Editor(model, graph)
        }
        when (val stage = model.stage) {
            is Stage.Saving -> Scrim { EditorProgress(stage.text, stage.fraction, Modifier.width(260.dp).height(170.dp)) }
            is Stage.Failed -> if (model.opened != null) {
                Scrim {
                    Column(
                        Modifier.widthIn(max = 320.dp).padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(Icons.Rounded.Warning, contentDescription = null, tint = Kultr.colors.warning, modifier = Modifier.size(28.dp))
                        Text(stage.message, color = Kultr.colors.ink, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                        Pill(t("OK"), accent = true, onClick = { model.dismissError() })
                    }
                }
            }
            else -> Unit
        }
    }
    if (setupOpen) {
        EditingSetupOverlay(onDone = {
            graph.editing.setupOpen.value = false
            model.recheck()
        })
    }
    if (confirmDiscard) DiscardDialog(onDiscard = onClose, onDismiss = { confirmDiscard = false })
}

/** The editors' page: a bar with Cancel, the title and Save, over the page colour. */
@Composable
internal fun EditorFrame(
    title: String,
    onCancel: () -> Unit,
    cancelEnabled: Boolean,
    saveEnabled: Boolean,
    onSave: () -> Unit,
    saveLabel: String = t("Save"),
    cancelLabel: String = t("Cancel"),
    content: @Composable () -> Unit,
) {
    val colors = Kultr.colors
    Box(Modifier.fillMaxSize().background(colors.background).blockTouches()) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onCancel, enabled = cancelEnabled) { Text(cancelLabel) }
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onSave, enabled = saveEnabled) { Text(saveLabel, fontWeight = FontWeight.SemiBold) }
            }
            Box(Modifier.weight(1f)) { content() }
        }
    }
}

@Composable
internal fun DiscardDialog(onDiscard: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(t("Discard your changes?")) },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                onDiscard()
            }) { Text(t("Discard changes"), color = Kultr.colors.danger) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(t("Keep editing")) } },
    )
}

/** A spinner or a progress bar with a line of text. */
@Composable
internal fun EditorProgress(text: String, fraction: Double?, modifier: Modifier = Modifier) {
    Column(
        modifier.padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (fraction != null) {
            LinearProgressIndicator(progress = { fraction.toFloat().coerceIn(0f, 1f) }, color = Kultr.colors.accent, modifier = Modifier.widthIn(max = 200.dp).fillMaxWidth())
        } else {
            CircularProgressIndicator(color = Kultr.colors.accent, strokeWidth = 3.dp, modifier = Modifier.size(36.dp))
        }
        Text(text, style = MaterialTheme.typography.bodyMedium, color = Kultr.colors.ink2, textAlign = TextAlign.Center)
    }
}

/** Keeps taps from reaching what is underneath. */
internal fun Modifier.blockTouches(): Modifier = pointerInput(Unit) { detectTapGestures { } }

/** A dimmed page with a card in the middle, for progress and errors over the editor. */
@Composable
internal fun Scrim(content: @Composable () -> Unit) {
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.25f)).blockTouches(),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.clip(RoundedCornerShape(20.dp)).background(Kultr.colors.elevated)) { content() }
    }
}

@Composable
private fun Editor(model: SongEditorModel, graph: AppGraph) {
    Column(Modifier.fillMaxSize()) {
        Segmented(
            SongEditorModel.Tab.entries.map { it to it.label },
            model.tab,
            { model.tab = it },
            Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
        )
        model.locateProblem?.let { problem ->
            ProblemBanner(problem) {
                if (model.isLocal || graph.editing.connection?.isComplete != true) graph.editing.setupOpen.value = true else model.recheck()
            }
        }
        when (model.tab) {
            SongEditorModel.Tab.SOUND -> SoundTab(model)
            SongEditorModel.Tab.DETAILS -> DetailsTab(model)
        }
    }
}

@Composable
internal fun ProblemBanner(text: String, onClick: () -> Unit) {
    val colors = Kultr.colors
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.warning.copy(alpha = 0.14f))
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Icons.Rounded.Warning, contentDescription = null, tint = colors.warning, modifier = Modifier.size(20.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = colors.ink, modifier = Modifier.weight(1f))
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = colors.ink3)
    }
}

// ----------------------------------------------------------------- sound --

@Composable
private fun SoundTab(model: SongEditorModel) {
    val colors = Kultr.colors
    val plan = model.plan
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        if (!model.canCut) {
            Text(t("This file's sound can't be cut, only its details changed."), style = MaterialTheme.typography.bodyMedium, color = colors.ink2)
            return@Column
        }
        WaveformEditor(model)
        Row(verticalAlignment = Alignment.CenterVertically) {
            TimeLabel(t("Start"), editClock(plan.start), model.selected == Handle.Start) { model.selected = Handle.Start }
            Spacer(Modifier.weight(1f))
            TimeLabel(t("New length"), editClock(plan.resultMs), false) {}
            Spacer(Modifier.weight(1f))
            TimeLabel(t("End"), editClock(plan.end), model.selected == Handle.End) { model.selected = Handle.End }
        }
        Transport(model)
        FineControls(model)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
            Pill(t("Start here"), onClick = { model.move(Handle.Start, model.playhead); model.selected = Handle.Start })
            Pill(t("End here"), onClick = { model.move(Handle.End, model.playhead); model.selected = Handle.End })
            Pill(t("Cut"), icon = Icons.Rounded.ContentCut, onClick = { model.addCut() })
        }
        if (plan.cuts.isNotEmpty()) CutList(model)
        Text(
            t("Cuts keep the original quality: MP3 and M4A files are cut at the nearest frame (a few hundredths of a second, Apple Lossless about a tenth), FLAC, WAV and AIFF to the sample."),
            style = MaterialTheme.typography.bodySmall,
            color = colors.ink3,
        )
    }
}

@Composable
private fun TimeLabel(title: String, value: String, selected: Boolean, onClick: () -> Unit) {
    Column(Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, style = MaterialTheme.typography.labelMedium, color = if (selected) Kultr.colors.accent else Kultr.colors.ink3)
        Text(value, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace, color = Kultr.colors.ink)
    }
}

@Composable
private fun Transport(model: SongEditorModel) {
    val colors = Kultr.colors
    val haptics = LocalHapticFeedback.current
    var zoomMenu by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        IconButton(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                model.togglePreview()
            },
            modifier = Modifier.size(56.dp).clip(CircleShape).background(colors.accent),
        ) {
            Icon(
                if (model.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                contentDescription = if (model.playing) t("Pause") else t("Play the edit"),
                tint = colors.onAccent,
                modifier = Modifier.size(28.dp),
            )
        }
        Column(Modifier.weight(1f)) {
            Text(editClock(model.playhead), style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, color = colors.ink)
            Text(t("in the edit: %@", editClock(model.plan.resultPosition(model.playhead))), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, color = colors.ink3)
        }
        Pill(t("Hear it"), icon = Icons.Rounded.Hearing, onClick = { model.previewAround() })
        Box {
            Pill("${model.zoom}×", icon = Icons.Rounded.ZoomIn, onClick = { zoomMenu = true })
            DropdownMenu(expanded = zoomMenu, onDismissRequest = { zoomMenu = false }) {
                listOf(1, 2, 4, 8, 16).forEach { level ->
                    DropdownMenuItem(text = { Text("$level×") }, onClick = { zoomMenu = false; model.zoom = level })
                }
            }
        }
    }
}

/** Moves the selected handle in small steps, for exact cuts. */
@Composable
private fun FineControls(model: SongEditorModel) {
    val colors = Kultr.colors
    val haptics = LocalHapticFeedback.current
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colors.sand).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        model.selectedCutId?.let { id ->
            Segmented(
                listOf<Pair<Handle, String>>(Handle.CutFrom(id) to t("Cut starts"), Handle.CutTo(id) to t("Cut ends")),
                model.selected,
                { model.selected = it },
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(Modifier.weight(1f)) {
                val title = when (model.selected) {
                    Handle.Start -> t("Start")
                    Handle.End -> t("End")
                    is Handle.CutFrom -> t("Cut starts")
                    is Handle.CutTo -> t("Cut ends")
                }
                Text(title, style = MaterialTheme.typography.labelMedium, color = colors.ink3)
                Text(editClock(model.position(model.selected)), style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, color = colors.accent)
            }
            listOf("−1 s" to -1_000L, "−0.1" to -100L, "+0.1" to 100L, "+1 s" to 1_000L).forEach { (label, ms) ->
                Box(
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.background.copy(alpha = 0.6f))
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            model.nudge(model.selected, ms)
                        }
                        .heightIn(min = 36.dp)
                        .widthIn(min = 44.dp)
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, style = MaterialTheme.typography.labelLarge, fontFamily = FontFamily.Monospace, color = colors.accent)
                }
            }
        }
    }
}

@Composable
private fun CutList(model: SongEditorModel) {
    val colors = Kultr.colors
    val cuts = model.plan.cuts.sortedBy { it.from }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(t("Cut out"), style = MaterialTheme.typography.titleSmall, color = colors.ink2, modifier = Modifier.weight(1f))
            TextButton(onClick = { model.resetCuts() }) { Text(t("Undo all"), color = colors.danger) }
        }
        cuts.forEachIndexed { index, cut ->
            val selected = model.selectedCutId == cut.id
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (selected) colors.danger.copy(alpha = 0.14f) else colors.sand)
                    .clickable { model.selected = Handle.CutFrom(cut.id) }
                    .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Rounded.ContentCut, contentDescription = null, tint = colors.danger, modifier = Modifier.size(18.dp))
                Text("${editClock(cut.from)} – ${editClock(cut.to)}", fontFamily = FontFamily.Monospace, color = colors.ink)
                Text("%.1f s".format(cut.length / 1000.0), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = colors.ink3, modifier = Modifier.weight(1f))
                IconButton(onClick = { model.removeCut(cut.id) }) {
                    Icon(Icons.Rounded.Delete, contentDescription = t("Remove cut %@", index + 1), tint = colors.danger)
                }
            }
        }
    }
}

// --------------------------------------------------------------- details --

@Composable
private fun DetailsTab(model: SongEditorModel) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CoverEditor(model.edited.cover, onChange = { model.edited = model.edited.copy(cover = it) })
        Spacer(Modifier.height(4.dp))
        listOf(TagField.TITLE, TagField.ARTIST, TagField.ALBUM, TagField.ALBUM_ARTIST, TagField.TRACK, TagField.DISC, TagField.YEAR, TagField.GENRE).forEach { field ->
            TagInput(field, model.edited[field]) { model.setField(field, it) }
        }
        OutlinedTextField(
            value = model.edited[TagField.LYRICS],
            onValueChange = { model.setField(TagField.LYRICS, it) },
            label = { Text(TagField.LYRICS.label) },
            minLines = 6,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(t("Only what you change is written; everything else in the file stays as it was."), style = MaterialTheme.typography.bodySmall, color = Kultr.colors.ink3)
    }
}

@Composable
internal fun TagInput(field: TagField, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(field.label) },
        singleLine = true,
        keyboardOptions = if (field == TagField.TRACK || field == TagField.DISC) {
            KeyboardOptions(keyboardType = KeyboardType.Number)
        } else if (field == TagField.YEAR) {
            KeyboardOptions(keyboardType = KeyboardType.Number)
        } else {
            KeyboardOptions.Default
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

/** The cover inside the file: a photo or file to use instead, or none. */
@Composable
internal fun CoverEditor(cover: CoverArt?, onChange: (CoverArt?) -> Unit, placeholder: String = t("No cover in the file")) {
    val colors = Kultr.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var problem by remember { mutableStateOf<String?>(null) }
    val image = remember(cover) { cover?.let { runCatching { BitmapFactory.decodeByteArray(it.data, 0, it.data.size)?.asImageBitmap() }.getOrNull() } }

    fun use(uri: android.net.Uri?) {
        if (uri == null) return
        scope.launch {
            val prepared = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() }?.let(AudioTools::prepareCover) }.getOrNull()
            }
            if (prepared == null) {
                problem = t("That picture couldn't be read.")
            } else {
                problem = null
                onChange(prepared)
            }
        }
    }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { use(it) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { use(it) }

    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(96.dp).clip(RoundedCornerShape(12.dp)).background(colors.sand), contentAlignment = Alignment.Center) {
            if (image != null) {
                Image(image, contentDescription = t("Cover"), contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else {
                Icon(Icons.Rounded.Image, contentDescription = null, tint = colors.ink3, modifier = Modifier.size(28.dp))
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Pill(t("Choose a photo"), icon = Icons.Rounded.PhotoLibrary, onClick = {
                photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            })
            Pill(t("Choose a file"), icon = Icons.Rounded.Folder, onClick = { runCatching { files.launch("image/*") } })
            if (cover != null) {
                TextButton(onClick = { onChange(null) }) {
                    Icon(Icons.Rounded.Close, contentDescription = null, tint = colors.danger, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(t("Remove"), color = colors.danger)
                }
            } else {
                Text(placeholder, style = MaterialTheme.typography.bodySmall, color = colors.ink3)
            }
            problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.danger) }
        }
    }
}
