package app.kultr.android.ui.edit

import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kultr.android.KultrApp
import app.kultr.android.data.LocalFolder
import app.kultr.android.edit.EditBackup
import app.kultr.android.edit.EditBackups
import app.kultr.android.edit.EditingCenter
import app.kultr.android.ui.components.ConfirmDialog
import app.kultr.android.ui.components.Pill
import app.kultr.android.ui.components.Segmented
import app.kultr.android.ui.theme.Kultr
import app.kultr.core.edit.FileConnection
import app.kultr.core.util.Format
import app.kultr.core.util.t
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * Settings → Song editing: how Kultr reaches the server's music files to
 * save edited songs (Navidrome can't write them itself), and the originals
 * kept on this phone for a week. For music on the phone: which folders
 * Kultr may change.
 */
@Composable
fun EditingSettings(modifier: Modifier = Modifier) {
    val graph = KultrApp.graph
    val active by graph.auth.active.collectAsStateWithLifecycle()
    Column(modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (active?.local == true) FolderAccess() else ConnectionForm()
        Originals()
    }
}

/** Settings → Song editing over an editor, opened when something it needs is missing. */
@Composable
fun EditingSetupOverlay(onDone: () -> Unit) {
    BackHandler { onDone() }
    EditorFrame(
        title = t("Song editing"),
        onCancel = onDone,
        cancelEnabled = true,
        saveEnabled = true,
        onSave = onDone,
        saveLabel = t("Done"),
        cancelLabel = t("Back"),
    ) {
        EditingSettings(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp))
    }
}

@Composable
private fun Footnote(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = Kultr.colors.ink3)
}

@Composable
private fun Heading(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = Kultr.colors.ink2, modifier = Modifier.padding(top = 4.dp))
}

// ------------------------------------------------------------- connection --

@Composable
private fun ConnectionForm() {
    val graph = KultrApp.graph
    val editing = graph.editing
    val colors = Kultr.colors
    val scope = rememberCoroutineScope()
    val connections by editing.connections.collectAsStateWithLifecycle()
    val active by graph.auth.active.collectAsStateWithLifecycle()
    val saved = active?.let { connections[it.id] }
    var draft by remember(active?.id) { mutableStateOf(saved ?: editing.suggestion()) }
    var portText by remember(active?.id) { mutableStateOf(draft.port.toString()) }
    var password by remember(active?.id) { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var result by remember(active?.id) { mutableStateOf<String?>(null) }
    var confirmRemove by remember { mutableStateOf(false) }
    val hasPassword = remember(active?.id, connections) { editing.hasPassword() }

    fun test() {
        testing = true
        result = null
        scope.launch {
            result = try {
                editing.test()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                EditingCenter.describe(error)
            }
            testing = false
        }
    }

    Heading(t("Your server's music files"))
    Segmented(
        FileConnection.Kind.entries.map { it to it.label },
        draft.kind,
        { draft = draft.copy(kind = it) },
    )
    if (draft.kind == FileConnection.Kind.SFTP) {
        Field(t("Server"), draft.host, placeholder = "name.example.com", keyboard = KeyboardType.Uri) { draft = draft.copy(host = it.trim()) }
        Field(t("Port"), portText, placeholder = "22", keyboard = KeyboardType.Number) { text ->
            portText = text.filter { it.isDigit() }.take(5)
            portText.toIntOrNull()?.let { draft = draft.copy(port = it) }
        }
    } else {
        Field(t("Address"), draft.host, placeholder = "https://example.com/files/", keyboard = KeyboardType.Uri) { draft = draft.copy(host = it.trim()) }
    }
    Field(t("User"), draft.username, placeholder = t("Login name")) { draft = draft.copy(username = it) }
    OutlinedTextField(
        value = password,
        onValueChange = { password = it },
        label = { Text(t("Password")) },
        placeholder = { Text(if (hasPassword) t("Saved") else t("Password")) },
        singleLine = true,
        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            IconButton(onClick = { showPassword = !showPassword }) {
                Icon(if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, contentDescription = if (showPassword) t("Hide password") else t("Show password"))
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
    Field(t("Music folder"), draft.musicFolder, placeholder = t("Kultr finds it")) { draft = draft.copy(musicFolder = it) }
    Footnote(
        t("Navidrome doesn't change music files itself, so Kultr saves edited songs straight into the music folder with this login (your seedbox's SFTP or WebDAV login, for example) and then asks Navidrome to scan. The login stays on this phone, the password sealed, and never goes into a settings export."),
    )
    val canSave = draft.isComplete && draft.port in 1..65535 && (password.isNotEmpty() || (hasPassword && !draft.sameSettings(saved)))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Pill(
            if (saved == null) t("Save and test") else t("Save changes and test"),
            accent = true,
            enabled = canSave,
            onClick = {
                editing.save(draft, password)
                password = ""
                draft = editing.connection ?: draft
                test()
            },
        )
        Pill(t("Test"), enabled = saved?.isComplete == true && !testing, onClick = { test() })
        if (testing) CircularProgressIndicator(color = colors.accent, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
    }
    result?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.ink2) }
    Footnote(t("The test signs in and looks for one of your songs in the music folder."))
    if (saved != null) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (saved.hostKey != null) Pill(t("Forget the server's key"), onClick = { editing.forgetHostKey() })
            Pill(t("Remove the connection"), onClick = { confirmRemove = true })
        }
        if (saved.hostKey != null) {
            Footnote(t("Kultr trusts the SFTP server's key from the first connection and stops if it ever changes. Forget it only when you know the server got a new key."))
        }
    }
    if (confirmRemove) {
        ConfirmDialog(
            title = t("Remove the connection?"),
            body = t("Kultr forgets the login and can't save edited songs to the server until it is set up again."),
            confirm = t("Remove"),
            onConfirm = {
                editing.forgetConnection()
                draft = editing.suggestion()
                portText = draft.port.toString()
                password = ""
                result = null
            },
            onDismiss = { confirmRemove = false },
        )
    }
}

@Composable
private fun Field(label: String, value: String, placeholder: String? = null, keyboard: KeyboardType = KeyboardType.Text, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth(),
    )
}

// ---------------------------------------------------------- phone folders --

/** Music on the phone: Kultr needs leave to change the files in each folder. */
@Composable
private fun FolderAccess() {
    val graph = KultrApp.graph
    val colors = Kultr.colors
    val folders by graph.local.folders.collectAsStateWithLifecycle()
    // Re-read the grants whenever a folder is picked again.
    var version by remember { mutableIntStateOf(0) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val folder = graph.local.addFolder(uri)
            if (folder == null || !graph.local.canWrite(folder)) graph.messages.error(t("Kultr was not allowed to change that folder."))
            version++
        }
    }
    Heading(t("Folders on this phone"))
    folders.forEach { folder ->
        val writable = remember(folder.uri, version) { graph.local.canWrite(folder) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Folder, contentDescription = null, tint = colors.accent, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(folder.name, color = colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (writable) t("Kultr can save edits here") else t("Kultr may only read it"), style = MaterialTheme.typography.bodySmall, color = colors.ink3)
            }
            if (!writable) TextButton(onClick = { runCatching { launcher.launch(initialUri(folder)) } }) { Text(t("Allow changes")) }
        }
    }
    Footnote(t("To save an edited song, Kultr needs leave to change its folder. Folders added before version 2.4 were only allowed to be read: tap Allow changes and pick the same folder again."))
}

private fun initialUri(folder: LocalFolder): android.net.Uri? = runCatching {
    val tree = folder.uri.toUri()
    DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
}.getOrNull()

// -------------------------------------------------------------- originals --

@Composable
private fun Originals() {
    val graph = KultrApp.graph
    val editing = graph.editing
    val colors = Kultr.colors
    val scope = rememberCoroutineScope()
    val items by editing.backups.items.collectAsStateWithLifecycle()
    var restoreTarget by remember { mutableStateOf<EditBackup?>(null) }
    var restoring by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }

    Heading(t("Originals on this phone"))
    if (items.isEmpty()) Text(t("None right now."), color = colors.ink3, style = MaterialTheme.typography.bodyMedium)
    items.forEach { backup ->
        var menu by remember(backup.id) { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(backup.title, color = colors.ink, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(backup.artist, Format.bytes(backup.size), t("kept until %@", DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(backup.expiry))))
                        .joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (restoring == backup.id) {
                CircularProgressIndicator(color = colors.accent, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
            } else {
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, contentDescription = t("Options for %@", backup.title), tint = colors.ink3) }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text(t("Put the original back")) },
                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.Undo, null) },
                            onClick = { menu = false; restoreTarget = backup },
                        )
                        DropdownMenuItem(
                            text = { Text(t("Delete it now"), color = colors.danger) },
                            leadingIcon = { Icon(Icons.Rounded.Delete, null, tint = colors.danger) },
                            onClick = { menu = false; editing.backups.remove(backup) },
                        )
                    }
                }
            }
        }
    }
    problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.danger) }
    Footnote(t("Before a song is saved over, Kultr keeps its original here for %@ days and then deletes it. Put one back if an edit went wrong.", EditBackups.KEEP_DAYS))
    restoreTarget?.let { backup ->
        ConfirmDialog(
            title = t("Put the original back?"),
            body = t("“%@” goes back to how it was before the edit; the edited version is replaced.", backup.title),
            confirm = t("Put it back"),
            onConfirm = {
                restoring = backup.id
                problem = null
                scope.launch {
                    try {
                        editing.restore(backup)
                        graph.messages.success(t("Put back “%@”.", backup.title))
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Throwable) {
                        problem = EditingCenter.describe(error)
                    }
                    restoring = null
                }
            },
            onDismiss = { restoreTarget = null },
        )
    }
}
