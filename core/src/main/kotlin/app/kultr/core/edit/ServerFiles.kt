package app.kultr.core.edit

import app.kultr.core.api.await
import app.kultr.core.util.t
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.Closeable
import java.io.File

/**
 * How Kultr reaches the music files of a server, to save edited songs there:
 * SFTP or WebDAV, with a login of its own (a seedbox's, say). Kept per
 * server on this phone only, never in a settings export; the password is
 * kept apart from this, sealed.
 */
@Serializable
data class FileConnection(
    val kind: Kind = Kind.SFTP,
    /** SFTP: the host name. WebDAV: the whole address of the folder it starts at. */
    val host: String = "",
    val port: Int = 22,
    val username: String = "",
    /** Where the music folder is, as this connection sees it. Empty: Kultr finds it. */
    val musicFolder: String = "",
    /** Learned on the first save: the start of Navidrome's path and what it is on the connection. */
    val serverPrefix: String? = null,
    val remotePrefix: String? = null,
    /** The SFTP server's key, trusted on the first connection and checked on every later one. */
    val hostKey: String? = null,
) {
    enum class Kind(val label: String) { SFTP("SFTP"), WEBDAV("WebDAV") }

    val isComplete: Boolean get() = host.isNotBlank() && username.isNotBlank()

    /** Whether [other] has the same settings, leaving out what Kultr learned by itself. */
    fun sameSettings(other: FileConnection?): Boolean =
        other != null && kind == other.kind && host == other.host && port == other.port && username == other.username && musicFolder == other.musicFolder

    /** "user@host" for showing in Settings. */
    val summary: String
        get() = when {
            !isComplete -> t("Not set up")
            kind == Kind.WEBDAV -> "$username · ${host.toHttpUrlOrNull()?.host ?: host}"
            else -> "$username@$host" + if (port == 22) "" else ":$port"
        }
}

/** A place music files can be written: a server over SFTP or WebDAV, or a folder on this phone. */
interface RemoteFiles : Closeable {
    /** The size of the file at [path], or null when there is none. */
    suspend fun size(path: String): Long?

    /** The names in a folder, and whether each is a folder itself. */
    suspend fun list(path: String): List<Pair<String, Boolean>>

    /** Puts [local] at [path] in place of what is there, safely: a copy goes up first, and is swapped in at the end. */
    suspend fun replace(path: String, local: File, progress: (Double) -> Unit)
}

object RemotePath {
    fun parent(path: String): String {
        val slash = path.lastIndexOf('/')
        if (slash < 0) return ""
        val parent = path.substring(0, slash)
        return if (parent.isEmpty() && path.startsWith("/")) "/" else parent
    }

    fun name(path: String): String = path.substring(path.lastIndexOf('/') + 1)

    fun join(folder: String, name: String): String = when {
        folder.isEmpty() -> name
        folder.endsWith("/") -> folder + name
        else -> "$folder/$name"
    }

    /** A hidden name next to [path] for the copy being uploaded (Navidrome skips names starting with a dot). */
    fun sibling(path: String, suffix: String): String = join(parent(path), ".${name(path)}.$suffix")
}

/**
 * Where a song's file is on the server, from Navidrome's own (non-Subsonic)
 * API, which tells admins the real path. Subsonic only gives a made-up one.
 */
class NavidromeFiles(
    private val serverUrl: String,
    private val username: String,
    private val password: String,
    private val http: OkHttpClient,
) {
    data class Location(
        /** The path Navidrome uses, and the library folder it is in (when Navidrome says). */
        val path: String,
        val libraryPath: String? = null,
        val size: Long? = null,
    ) {
        /** The path from the root of the server's disk, when it can be told. */
        val absolute: String?
            get() {
                if (path.startsWith("/")) return path
                val library = libraryPath?.takeIf { it.isNotEmpty() } ?: return null
                return RemotePath.join(library, path)
            }
    }

    private val json = Json { ignoreUnknownKeys = true }

    private fun url(path: String): String = serverUrl.trimEnd('/') + path

    /** Signs in to Navidrome's own API; returns the token and whether the account is an admin. */
    suspend fun login(): Pair<String, Boolean> {
        val body = buildJsonObject {
            put("username", username)
            put("password", password)
        }.toString().toRequestBody("application/json".toMediaType())
        val request = runCatching { Request.Builder().url(url("/auth/login")).post(body).build() }
            .getOrElse { throw EditError(t("The server address doesn't look right.")) }
        val refused = EditError(t("Navidrome didn't let Kultr ask where the file is. Editing needs a Navidrome admin account."))
        http.newCall(request).await().use { response ->
            if (!response.isSuccessful) throw refused
            val root = runCatching { json.parseToJsonElement(response.body.string()).jsonObject }.getOrNull() ?: throw refused
            val token = (root["token"] as? JsonPrimitive)?.content ?: throw refused
            return token to ((root["isAdmin"] as? JsonPrimitive)?.booleanOrNull ?: false)
        }
    }

    private suspend fun get(path: String, token: String): JsonObject? {
        val request = runCatching { Request.Builder().url(url(path)).header("X-ND-Authorization", "Bearer $token").build() }.getOrNull() ?: return null
        http.newCall(request).await().use { response ->
            if (!response.isSuccessful) return null
            return runCatching { json.parseToJsonElement(response.body.string()).jsonObject }.getOrNull()
        }
    }

    private fun number(value: Any?): Long? = (value as? JsonPrimitive)?.let { it.longOrNull ?: it.content.toLongOrNull() }

    suspend fun location(songId: String, token: String): Location? {
        val encoded = java.net.URLEncoder.encode(songId, "UTF-8").replace("+", "%20")
        val song = get("/api/song/$encoded", token) ?: return null
        val path = (song["path"] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() } ?: return null
        var location = Location(path, (song["libraryPath"] as? JsonPrimitive)?.content, number(song["size"]))
        if (location.absolute == null) {
            val library = number(song["libraryId"])
            if (library != null) {
                val found = runCatching { get("/api/library/$library", token) }.getOrNull()
                location = location.copy(libraryPath = (found?.get("path") as? JsonPrimitive)?.content)
            }
        }
        return location
    }
}

/**
 * Finds a song's file on the file connection: the path Navidrome gave,
 * as it is, below the music folder that was set, or with leading folders
 * taken away until a file of the same size turns up there.
 */
object ServerPathFinder {
    /** The places to look, best first. */
    fun candidates(location: NavidromeFiles.Location, connection: FileConnection): List<String> {
        val result = ArrayList<String>()
        fun add(path: String) {
            val clean = path.replace("//", "/")
            if (clean.isNotEmpty() && clean !in result) result += clean
        }
        val absolute = location.absolute
        val server = connection.serverPrefix
        val remote = connection.remotePrefix
        if (absolute != null && server != null && remote != null && absolute.startsWith(server)) {
            add(remote + absolute.substring(server.length))
        }
        val folder = connection.musicFolder.trim()
        if (folder.isNotEmpty()) {
            val library = location.libraryPath
            if (library != null && location.path.startsWith(library)) {
                add(RemotePath.join(folder, location.path.substring(library.length).trim('/')))
            } else if (!location.path.startsWith("/")) {
                add(RemotePath.join(folder, location.path))
            }
        }
        val full = absolute ?: location.path
        if (full.startsWith("/")) add(full)
        // Without leading folders, down to "artist/album/file".
        val parts = full.split("/").filter { it.isNotEmpty() }
        if (parts.size > 1) {
            for (drop in 0 until parts.size - 1) {
                val rest = parts.drop(drop).joinToString("/")
                add(rest)
                if (folder.isNotEmpty()) add(RemotePath.join(folder, rest))
            }
        }
        return result
    }

    /** The part of both paths before what they share at the end, to use for the next songs. */
    fun learn(serverPath: String, remotePath: String): Pair<String, String>? {
        val server = serverPath.split("/")
        val remote = remotePath.split("/")
        var shared = 0
        while (shared < minOf(server.size, remote.size) && server[server.size - 1 - shared] == remote[remote.size - 1 - shared]) shared++
        if (shared < 1) return null
        fun prefix(parts: List<String>, path: String): String {
            val joined = parts.dropLast(shared).joinToString("/")
            if (joined.isEmpty()) return if (path.startsWith("/")) "/" else ""
            return "$joined/"
        }
        return prefix(server, serverPath) to prefix(remote, remotePath)
    }

    /** The path of the song's file on the connection, or null when no file there is the same size. */
    suspend fun find(location: NavidromeFiles.Location, files: RemoteFiles, connection: FileConnection, expectedSize: Long?): String? {
        val size = location.size ?: expectedSize
        for (candidate in candidates(location, connection).take(24)) {
            val found = runCatching { files.size(candidate) }.getOrNull() ?: continue
            if (size == null || found == size) return candidate
        }
        return null
    }
}

/** Runs blocking file work off the main thread. */
internal suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }
