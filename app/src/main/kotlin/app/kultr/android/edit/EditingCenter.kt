package app.kultr.android.edit

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.edit
import app.kultr.android.AppGraph
import app.kultr.android.data.LocalLibrary
import app.kultr.android.data.SecretBox
import app.kultr.android.data.ServerProfile
import app.kultr.core.api.Album
import app.kultr.core.api.Song
import app.kultr.core.edit.EditError
import app.kultr.core.edit.EditableFormat
import app.kultr.core.edit.FileConnection
import app.kultr.core.edit.NavidromeFiles
import app.kultr.core.edit.RemoteFiles
import app.kultr.core.edit.ServerPathFinder
import app.kultr.core.edit.SftpFiles
import app.kultr.core.edit.SwapUnsureError
import app.kultr.core.edit.WebDAVFiles
import app.kultr.core.sync.SyncMode
import app.kultr.core.util.t
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okhttp3.Request
import java.io.File
import java.util.UUID

/** The songs of one album being edited together. */
data class AlbumEdit(val album: Album, val songs: List<Song>)

/**
 * Song editing: who may edit, where the server's files are reached, and
 * saving an edited song there (the original kept on the phone for a week,
 * then Navidrome asked to scan).
 */
class EditingCenter(private val graph: AppGraph) {
    private val context: Context get() = graph.app
    private val prefs = graph.app.getSharedPreferences("kultr.editing", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val adminSerializer = MapSerializer(String.serializer(), Boolean.serializer())
    private val connectionSerializer = MapSerializer(String.serializer(), FileConnection.serializer())

    val backups = EditBackups(graph.app)

    /** The song being edited, while its editor is open. */
    val song = MutableStateFlow<Song?>(null)

    /** The album whose songs are being edited together. */
    val album = MutableStateFlow<AlbumEdit?>(null)

    /** Settings → Song editing, opened from an editor when something is missing. */
    val setupOpen = MutableStateFlow(false)

    private val _admins = MutableStateFlow(loadAdmins())

    /** Whether each server's account is an admin, as last seen (kept so it is known offline). */
    val admins: StateFlow<Map<String, Boolean>> = _admins.asStateFlow()

    private val _connections = MutableStateFlow(loadConnections())

    /** How each server's files are reached. The passwords are kept apart, sealed. */
    val connections: StateFlow<Map<String, FileConnection>> = _connections.asStateFlow()

    private fun loadAdmins(): Map<String, Boolean> =
        prefs.getString(KEY_ADMINS, null)?.let { runCatching { json.decodeFromString(adminSerializer, it) }.getOrNull() }.orEmpty()

    private fun loadConnections(): Map<String, FileConnection> =
        prefs.getString(KEY_CONNECTIONS, null)?.let { runCatching { json.decodeFromString(connectionSerializer, it) }.getOrNull() }.orEmpty()

    fun start() {
        graph.scope.launch(Dispatchers.IO) {
            backups.purge()
            clearWork()
        }
        graph.scope.launch {
            graph.auth.client.collectLatest { client -> if (client != null) refreshAdmin() }
        }
    }

    /** Asks the server whether this account is an admin. */
    suspend fun refreshAdmin() {
        val profile = graph.auth.active.value ?: return
        val client = graph.auth.client.value ?: return
        if (profile.local) return
        val admin = try {
            client.isAdmin()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return
        }
        val map = _admins.value + (profile.id to admin)
        _admins.value = map
        prefs.edit { putString(KEY_ADMINS, json.encodeToString(adminSerializer, map)) }
    }

    fun isAdmin(profile: ServerProfile? = graph.auth.active.value, admins: Map<String, Boolean> = _admins.value): Boolean =
        profile != null && (profile.local || admins[profile.id] == true)

    /** Whether the Edit entries show for [song]: music on the phone, or any song for a server admin. */
    fun canEdit(song: Song, profile: ServerProfile? = graph.auth.active.value, admins: Map<String, Boolean> = _admins.value): Boolean {
        if (song.isForeign) return false
        val ext = (song.suffix?.takeIf { it.isNotBlank() } ?: song.path?.substringAfterLast('/')?.substringAfterLast('.', "")).orEmpty().lowercase()
        if (ext.isNotEmpty() && ext !in EditableFormat.extensions) return false
        if (LocalLibrary.isLocal(song)) return true
        return profile?.local != true && isAdmin(profile, admins)
    }

    fun canEditAlbum(songs: List<Song>, profile: ServerProfile? = graph.auth.active.value, admins: Map<String, Boolean> = _admins.value): Boolean =
        songs.any { canEdit(it, profile, admins) }

    fun edit(song: Song) {
        if (!canEdit(song)) return
        this.song.value = song
    }

    fun editAlbum(album: Album, songs: List<Song>) {
        if (!canEditAlbum(songs)) return
        this.album.value = AlbumEdit(album, songs.filter { canEdit(it) })
    }

    // -------------------------------------------------------- connection --

    /** The active server's file connection. */
    val connection: FileConnection?
        get() {
            val profile = graph.auth.active.value ?: return null
            if (profile.local) return null
            return _connections.value[profile.id]
        }

    private fun store(profileId: String, connection: FileConnection?) {
        val map = if (connection == null) _connections.value - profileId else _connections.value + (profileId to connection)
        _connections.value = map
        prefs.edit { putString(KEY_CONNECTIONS, json.encodeToString(connectionSerializer, map)) }
    }

    private fun passwordKey(profileId: String) = "password|$profileId"

    private fun password(profileId: String): String? =
        prefs.getString(passwordKey(profileId), null)?.let { SecretBox.decrypt(it) }

    fun hasPassword(profileId: String? = graph.auth.active.value?.id): Boolean =
        profileId != null && prefs.contains(passwordKey(profileId))

    /**
     * Saves the connection. What Kultr learned (the SFTP key, where the music
     * folder is) is kept while the server and folder stay the same.
     */
    fun save(connection: FileConnection, password: String?) {
        val profile = graph.auth.active.value ?: return
        val old = _connections.value[profile.id]
        val sameServer = old != null && old.kind == connection.kind && old.host == connection.host && old.port == connection.port
        val sameFolder = sameServer && old?.username == connection.username && old.musicFolder == connection.musicFolder
        store(
            profile.id,
            connection.copy(
                host = connection.host.trim(),
                username = connection.username.trim(),
                musicFolder = connection.musicFolder.trim(),
                hostKey = if (sameServer) old?.hostKey else null,
                serverPrefix = if (sameFolder) old?.serverPrefix else null,
                remotePrefix = if (sameFolder) old?.remotePrefix else null,
            ),
        )
        if (!password.isNullOrEmpty()) prefs.edit { putString(passwordKey(profile.id), SecretBox.encrypt(password)) }
    }

    fun forgetConnection() {
        val profile = graph.auth.active.value ?: return
        store(profile.id, null)
        prefs.edit { remove(passwordKey(profile.id)) }
    }

    fun forgetHostKey() {
        val profile = graph.auth.active.value ?: return
        val connection = _connections.value[profile.id] ?: return
        store(profile.id, connection.copy(hostKey = null))
    }

    /** A first guess for a new connection: SFTP on the music server's own host (port 2222 on seedboxes.cc). */
    fun suggestion(): FileConnection {
        val host = graph.auth.active.value?.serverUrl?.let { runCatching { Uri.parse(it).host }.getOrNull() }.orEmpty()
        return FileConnection(host = host, port = if (host.endsWith("seedboxes.cc")) 2222 else 22)
    }

    /** Connects to the server's files; remembers the SFTP key the first time. */
    suspend fun openFiles(): Pair<RemoteFiles, FileConnection> {
        val profile = graph.auth.active.value
        val connection = profile?.let { _connections.value[it.id] }
        if (profile == null || connection == null || !connection.isComplete) {
            throw EditError(t("Set up how Kultr reaches your server's music files first (Settings → Song editing)."))
        }
        val password = password(profile.id)
            ?: throw EditError(t("The password for your server's files is missing. Enter it again in Settings → Song editing."))
        return when (connection.kind) {
            FileConnection.Kind.SFTP -> {
                val files = SftpFiles.connect(connection.host, connection.port, connection.username, password, connection.hostKey)
                var current = connection
                if (connection.hostKey == null && files.hostKey != null) {
                    current = connection.copy(hostKey = files.hostKey)
                    store(profile.id, current)
                }
                files to current
            }
            FileConnection.Kind.WEBDAV -> WebDAVFiles(connection.host, connection.username, password, graph.http) to connection
        }
    }

    /** Signs in to the files and looks for a song there; says what was found, for the Test button. */
    suspend fun test(): String = try {
        val (files, _) = openFiles()
        try {
            val sample = graph.library.randomSongs(1).firstOrNull()
            if (sample == null) {
                t("Signed in. Sync your library to check that Kultr finds the songs too.")
            } else {
                val path = locate(sample, files)
                t("Signed in, and found “%@” at %@.", sample.title, path)
            }
        } finally {
            files.close()
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        describe(error)
    }

    // ---------------------------------------------------------- the file --

    private fun workFolder(): File = File(context.cacheDir, "kultr-edit").apply { mkdirs() }

    /** A new file in the editor's work folder, removed when the editor closes or at the next start. */
    fun workFile(prefix: String, extension: String): File = File(workFolder(), "$prefix-${UUID.randomUUID()}.${extension.ifEmpty { "bin" }}")

    /** Clears what an editor left behind (after a crash, say). */
    fun clearWork() {
        workFolder().listFiles()?.forEach { it.delete() }
    }

    /** A copy of the song's original file on this phone, to edit. */
    suspend fun fetchOriginal(song: Song, progress: (Double) -> Unit): File = withContext(Dispatchers.IO) {
        if (LocalLibrary.isLocal(song)) {
            val uri = LocalLibrary.uriOf(song) ?: throw EditError(t("The file isn't in its folder any more."))
            val name = documentName(uri)
            val target = workFile("original", song.suffix?.takeIf { it.isNotBlank() } ?: name?.substringAfterLast('.', "").orEmpty())
            val stream = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
                ?: throw EditError(t("The file isn't in its folder any more."))
            stream.use { input -> target.outputStream().use { input.copyTo(it) } }
            progress(1.0)
            return@withContext target
        }
        val client = graph.auth.client.value ?: throw EditError(t("Kultr isn't connected to the server."))
        val request = Request.Builder().url(client.downloadUrl(song.id)).build()
        graph.http.newCall(request).execute().use { response ->
            // Navidrome says no with a message in place of the file, and calls that a success.
            val type = response.body.contentType()
            if (!response.isSuccessful || type?.subtype?.lowercase() in setOf("json", "xml", "html")) {
                throw EditError(t("The server didn't send the file. Downloads may be switched off for this account."))
            }
            val suggested = response.header("Content-Disposition")?.let { Regex("filename\\*?=\"?(?:UTF-8'')?([^\";]+)").find(it)?.groupValues?.get(1) }
            val ext = song.suffix?.takeIf { it.isNotBlank() }?.lowercase() ?: suggested?.substringAfterLast('.', "")?.lowercase()?.ifEmpty { null } ?: "mp3"
            val target = workFile("original", ext)
            val body = response.body
            val total = body.contentLength().takeIf { it > 0 } ?: song.size ?: -1L
            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    var done = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        done += read
                        if (total > 0) progress((done.toDouble() / total).coerceAtMost(1.0))
                    }
                }
            }
            target
        }
    }

    private fun documentName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    /** Where the song's file is on the file connection; learns the folders the first time. */
    suspend fun locate(song: Song, files: RemoteFiles): String {
        val profile = graph.auth.active.value
        val client = graph.auth.client.value
        val connection = profile?.let { _connections.value[it.id] }
        if (profile == null || client == null || connection == null) throw EditError(t("Kultr isn't signed in to the server."))
        val navidrome = NavidromeFiles(profile.serverUrl, client.credentials.username, client.credentials.password, graph.http)
        val (token, admin) = navidrome.login()
        if (!admin) throw EditError(t("Saving to the server needs a Navidrome admin account."))
        val location = navidrome.location(song.id, token) ?: NavidromeFiles.Location(song.path.orEmpty(), null, song.size)
        val path = if (location.path.isEmpty()) null else ServerPathFinder.find(location, files, connection, song.size)
        if (path == null) {
            throw EditError(
                t(
                    "Kultr couldn't find “%@” in your server's files (Navidrome has it at %@). Set the music folder in Settings → Song editing.",
                    song.title,
                    location.absolute ?: location.path,
                ),
            )
        }
        val absolute = location.absolute
        if (connection.serverPrefix == null && absolute != null) {
            ServerPathFinder.learn(absolute, path)?.let { (server, remote) ->
                store(profile.id, connection.copy(serverPrefix = server, remotePrefix = remote))
            }
        }
        return path
    }

    // ------------------------------------------------------ music on phone --

    /** Whether Kultr may write into the folder [song] is in (folders added before 2.4 were read-only). */
    fun canWriteLocal(song: Song): Boolean {
        val uri = LocalLibrary.uriOf(song)?.toString() ?: return false
        return context.contentResolver.persistedUriPermissions.any { it.isWritePermission && uri.startsWith(it.uri.toString()) }
    }

    /** Writes [edited] over the file at [uri] on this phone. */
    private fun replaceLocal(uri: Uri, edited: File, progress: (Double) -> Unit) {
        val resolver = context.contentResolver
        val stream = listOf("wt", "rwt", "w").firstNotNullOfOrNull { mode -> runCatching { resolver.openOutputStream(uri, mode) }.getOrNull() }
            ?: throw EditError(t("Kultr may only read the folder this song is in. Allow changes in Settings → Song editing, then try again."))
        val total = edited.length().coerceAtLeast(1)
        stream.use { output ->
            edited.inputStream().use { input ->
                val buffer = ByteArray(128 * 1024)
                var done = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    done += read
                    progress(done.toDouble() / total)
                }
            }
        }
        // Some storage keeps the old end of a longer file: check it is exactly the new one.
        val size = runCatching {
            resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
        }.getOrNull()
        if (size != null && size != edited.length()) {
            throw EditError(t("The file on this phone didn't take the new version cleanly. Put the original back in Settings → Song editing."))
        }
    }

    // ------------------------------------------------------------ saving --

    /**
     * Replaces the song's file with [edited]: [original] is kept as a backup
     * first. For a server song, Navidrome is asked to scan afterwards.
     */
    suspend fun save(
        song: Song,
        original: File,
        edited: File,
        files: RemoteFiles?,
        path: String?,
        announce: Boolean = true,
        progress: (Double) -> Unit,
    ) {
        val profile = graph.auth.active.value ?: throw EditError(t("Kultr isn't signed in."))
        if (LocalLibrary.isLocal(song)) {
            val uri = LocalLibrary.uriOf(song) ?: throw EditError(t("The file isn't in its folder any more."))
            if (!canWriteLocal(song)) {
                throw EditError(t("Kultr may only read the folder this song is in. Allow changes in Settings → Song editing, then try again."))
            }
            withContext(Dispatchers.IO) {
                backups.add(original, song, profile.id, uri.toString(), local = true)
                replaceLocal(uri, edited, progress)
            }
            if (announce) afterSave(listOf(song), local = true)
            return
        }
        if (files == null || path == null) throw EditError(t("Kultr isn't connected to your server's files."))
        val backup = withContext(Dispatchers.IO) { backups.add(original, song, profile.id, path, local = false) }
        try {
            files.replace(path, edited, progress)
        } catch (error: SwapUnsureError) {
            // The original may be nowhere else now.
            throw error
        } catch (error: Exception) {
            backups.remove(backup)
            throw error
        }
        if (announce) afterSave(listOf(song), local = false)
    }

    /**
     * Tells Navidrome (or the library on the phone) that files changed, and
     * drops stale copies: once for a whole album, not once per song.
     */
    fun afterSave(songs: List<Song>, local: Boolean) {
        val profileId = graph.auth.active.value?.id
        graph.scope.launch {
            withContext(Dispatchers.IO) { dropCachedAudio(profileId, songs) }
            if (local) {
                graph.sync.start(SyncMode.CHECK, quiet = true)
                return@launch
            }
            val downloadedIds = graph.offline.downloadedIds.value
            val downloaded = songs.filter { it.id in downloadedIds }
            if (downloaded.isNotEmpty()) runCatching { graph.offline.remove(downloaded.map { it.id }) }
            runCatching { graph.auth.client.value?.startScan(fullScan = false) }
            // Give Navidrome a moment to read the files, then bring the library up to date.
            delay(8_000)
            graph.sync.start(SyncMode.CHECK, quiet = true)
            val client = graph.auth.client.value ?: return@launch
            val fresh = downloaded.mapNotNull { runCatching { client.getSong(it.id) }.getOrNull() }
            val label = if (fresh.size == 1) fresh.first().title else fresh.firstOrNull()?.album
            if (fresh.isNotEmpty()) runCatching { graph.offline.download(fresh, label) }
        }
    }

    /** Streamed copies of the songs in the player's cache, which hold the old version. */
    private fun dropCachedAudio(profileId: String?, songs: List<Song>) {
        if (profileId == null) return
        runCatching {
            val cache = graph.mediaCache
            val prefixes = songs.map { "song:$profileId:${it.id}:" }
            cache.keys.toList().filter { key -> prefixes.any { key.startsWith(it) } }.forEach { runCatching { cache.removeResource(it) } }
        }
    }

    /** Puts a backup back where it came from, and forgets it. */
    suspend fun restore(backup: EditBackup) {
        val file = backups.fileFor(backup)
        if (!file.isFile) throw EditError(t("The backup file is gone."))
        val copy = workFile("restore", file.extension)
        withContext(Dispatchers.IO) { file.copyTo(copy, overwrite = true) }
        val song = Song(id = backup.songId, title = backup.title)
        try {
            if (backup.local) {
                withContext(Dispatchers.IO) { replaceLocal(Uri.parse(backup.remotePath), copy) {} }
                backups.remove(backup)
                afterSave(listOf(song), local = true)
                return
            }
            if (backup.profileId != graph.auth.active.value?.id) {
                throw EditError(t("Switch to the server this song is on to put it back."))
            }
            val (files, _) = openFiles()
            try {
                files.replace(backup.remotePath, copy) {}
            } finally {
                files.close()
            }
            backups.remove(backup)
            afterSave(listOf(song), local = false)
        } finally {
            copy.delete()
        }
    }

    companion object {
        private const val KEY_ADMINS = "admins"
        private const val KEY_CONNECTIONS = "connections"

        /** An error as a line for the person: Kultr's own message, or what went wrong underneath. */
        fun describe(error: Throwable): String = when (error) {
            is EditError -> error.message.orEmpty()
            is OutOfMemoryError -> t("This file is too big to edit on this phone.")
            else -> app.kultr.core.api.describeError(error)
        }
    }
}
