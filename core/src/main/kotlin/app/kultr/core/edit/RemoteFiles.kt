package app.kultr.core.edit

import app.kultr.core.api.await
import app.kultr.core.util.t
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchChangedHostKeyException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.SftpProgressMonitor
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.File
import java.io.StringReader
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.xml.parsers.SAXParserFactory

// --------------------------------------------------------------------- SFTP --

/** Trusts the server's key the first time and refuses a different one later. */
private class TrustedKey(private val expected: String?) : HostKeyRepository {
    @Volatile var seen: String? = null
        private set

    @Volatile var changed = false
        private set

    override fun check(host: String?, key: ByteArray?): Int {
        if (key == null) return HostKeyRepository.NOT_INCLUDED
        val text = describe(key)
        seen = text
        if (!expected.isNullOrEmpty() && expected != text) {
            changed = true
            return HostKeyRepository.CHANGED
        }
        return HostKeyRepository.OK
    }

    override fun add(hostkey: HostKey?, ui: UserInfo?) {}
    override fun remove(host: String?, type: String?) {}
    override fun remove(host: String?, type: String?, key: ByteArray?) {}
    override fun getKnownHostsRepositoryID(): String = "kultr"
    override fun getHostKey(): Array<HostKey> = emptyArray()

    /** The trusted key, so the server is asked for the same kind of key as last time. */
    override fun getHostKey(host: String?, type: String?): Array<HostKey> {
        val known = expected?.takeIf { it.isNotEmpty() } ?: return emptyArray()
        val blob = runCatching { Base64.getDecoder().decode(known.substringAfter(' ')) }.getOrNull() ?: return emptyArray()
        val key = runCatching { HostKey(host ?: "", blob) }.getOrNull() ?: return emptyArray()
        return if (type == null || type == key.type) arrayOf(key) else emptyArray()
    }

    companion object {
        /** "type base64", as in an OpenSSH known_hosts line. */
        fun describe(key: ByteArray): String {
            val length = if (key.size >= 4) Bytes.beInt(key, 0, 4) else 0
            val type = if (length in 1..64 && key.size >= 4 + length) String(key, 4, length, Charsets.US_ASCII) else "key"
            return "$type ${Base64.getEncoder().encodeToString(key)}"
        }
    }
}

/** Answers the server's password questions, for servers that ask with keyboard-interactive sign-in. */
private class PasswordAnswers(private val password: String) : UserInfo, UIKeyboardInteractive {
    override fun getPassphrase(): String? = null
    override fun getPassword(): String = password
    override fun promptPassword(message: String?): Boolean = true
    override fun promptPassphrase(message: String?): Boolean = false
    override fun promptYesNo(message: String?): Boolean = false
    override fun showMessage(message: String?) {}
    override fun promptKeyboardInteractive(destination: String?, name: String?, instruction: String?, prompt: Array<out String>?, echo: BooleanArray?): Array<String> =
        Array(prompt?.size ?: 0) { password }
}

class SftpFiles private constructor(
    private var line: Line,
    /** The server's key as it was presented, to remember after the first connection. */
    val hostKey: String?,
    private val dial: suspend (trustedKey: String?) -> Line,
) : RemoteFiles {
    private class Line(val session: Session, val sftp: ChannelSftp, val key: String?) {
        fun close() {
            runCatching { sftp.disconnect() }
            runCatching { session.disconnect() }
        }
    }

    /** One request at a time: a JSch channel isn't meant to be used from two threads. */
    private val lock = Mutex()

    private suspend fun <T> work(block: ChannelSftp.() -> T): T = lock.withLock { io { line.sftp.block() } }

    /** Opens the connection again, to the same server with the same key. */
    private suspend fun reconnect() = lock.withLock {
        line.close()
        line = dial(hostKey)
    }

    companion object {
        /** [path] as it is. JSch would read "*" and "?" in it as wildcards, and a song can have them in its name. */
        private fun exact(path: String): String = path.replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?")

        private fun changedKey() = EditError(t("The server's key has changed since Kultr last connected. If you didn't change the server, someone may be in between. Forget the key in Settings → Song editing to trust the new one."))

        suspend fun connect(host: String, port: Int, username: String, password: String, trustedKey: String?): SftpFiles {
            val line = dial(host, port, username, password, trustedKey)
            return SftpFiles(line, line.key) { key -> dial(host, port, username, password, key) }
        }

        private suspend fun dial(host: String, port: Int, username: String, password: String, trustedKey: String?): Line = io {
            val check = TrustedKey(trustedKey)
            val jsch = JSch()
            jsch.hostKeyRepository = check
            val session = jsch.getSession(username, host.trim(), port)
            try {
                session.setPassword(password)
                session.userInfo = PasswordAnswers(password)
                session.setConfig("StrictHostKeyChecking", "yes")
                session.setConfig("PreferredAuthentications", "password,keyboard-interactive")
                session.timeout = 60_000
                session.connect(20_000)
                val channel = session.openChannel("sftp") as ChannelSftp
                channel.connect(20_000)
                Line(session, channel, check.seen)
            } catch (error: Exception) {
                runCatching { session.disconnect() }
                if (error is JSchChangedHostKeyException || check.changed) throw changedKey()
                if (error is EditError) throw error
                throw EditError(t("Couldn't sign in to %@ over SFTP: %@. Check the address, port, user name and password.", host, describe(error)))
            }
        }

        fun describe(error: Throwable): String {
            val text = (error as? SftpException)?.message?.takeIf { it.isNotBlank() } ?: error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
            return if (text.length > 120) text.take(120) + "…" else text
        }
    }

    override suspend fun size(path: String): Long? = work {
        val attributes = runCatching { stat(exact(path)) }.getOrNull() ?: return@work null
        if (attributes.isDir) null else attributes.size
    }

    override suspend fun list(path: String): List<Pair<String, Boolean>> = work {
        val entries = ls(exact(path).ifEmpty { "." })
        entries.mapNotNull { entry ->
            val item = entry as? ChannelSftp.LsEntry ?: return@mapNotNull null
            if (item.filename == "." || item.filename == "..") null else item.filename to item.attrs.isDir
        }
    }

    private suspend fun removeQuietly(path: String) {
        runCatching { work { rm(exact(path)) } }
    }

    override suspend fun replace(path: String, local: File, progress: (Double) -> Unit) {
        val upload = RemotePath.sibling(path, "kultr-upload")
        val old = RemotePath.sibling(path, "kultr-old")
        val total = local.length()
        removeQuietly(upload)
        try {
            work {
                local.inputStream().buffered(256 * 1024).use { input ->
                    put(input, exact(upload), object : SftpProgressMonitor {
                        private var sent = 0L
                        override fun init(op: Int, src: String?, dest: String?, max: Long) {}
                        override fun count(count: Long): Boolean {
                            sent += count
                            progress(sent.toDouble() / maxOf(1L, total))
                            return true
                        }

                        override fun end() {}
                    }, ChannelSftp.OVERWRITE)
                }
            }
            val uploaded = size(upload)
            if (uploaded != total) throw EditError(t("The upload didn't arrive whole. Nothing was changed."))
        } catch (error: Exception) {
            removeQuietly(upload)
            if (error is EditError) throw error
            throw EditError(t("Uploading failed: %@. Nothing was changed.", describe(error)))
        }
        // The new file gets the original's permissions, then the swap. From here on it isn't
        // broken off halfway, not even when the editor is closed.
        runCatching { work { chmod(stat(exact(path)).permissions and 0xFFF, exact(upload)) } }
        val swap = FileSwap(swapping, target = path, upload = upload, old = old, bytes = total)
        when (withContext(NonCancellable) { swap.run() }) {
            Swap.DONE -> Unit
            Swap.UNCHANGED -> throw EditError(
                t("The file on the server couldn't be replaced: %@. Is it writable for this user? Nothing was changed.", swap.why?.let(::describe).orEmpty()),
            )
            Swap.UNSURE -> throw SwapUnsureError()
        }
    }

    private val swapping = object : SwapFiles {
        override suspend fun size(path: String): Long? = work {
            try {
                stat(exact(path)).size
            } catch (error: SftpException) {
                if (error.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw error
            }
        }

        override suspend fun rename(from: String, to: String) = work { rename(exact(from), exact(to)) }
        override suspend fun remove(path: String) = work { rm(exact(path)) }
        override suspend fun reconnect() = this@SftpFiles.reconnect()
    }

    override fun close() = line.close()
}

// ------------------------------------------------------------------- WebDAV --

class WebDAVFiles(address: String, username: String, password: String, http: OkHttpClient) : RemoteFiles {
    private val base: HttpUrl
    private val authorization = Credentials.basic(username, password, Charsets.UTF_8)
    private val http = http.newBuilder()
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    init {
        var text = address.trim()
        if (!text.contains("://")) text = "https://$text"
        if (!text.endsWith("/")) text += "/"
        base = text.toHttpUrlOrNull() ?: throw EditError(t("That WebDAV address doesn't look right. It should start with https://."))
    }

    fun url(path: String): HttpUrl {
        if (path.none { it != '/' }) return base
        val builder = base.newBuilder()
        // The base ends with "/": drop its empty last segment before adding the path.
        if (base.pathSegments.lastOrNull() == "") builder.removePathSegment(base.pathSegments.size - 1)
        path.split("/").filter { it.isNotEmpty() }.forEach { builder.addPathSegment(it) }
        return builder.build()
    }

    private fun request(method: String, path: String, body: RequestBody? = null, headers: Map<String, String> = emptyMap()): Request {
        val builder = Request.Builder().url(url(path)).method(method, body).header("Authorization", authorization)
        headers.forEach { (key, value) -> builder.header(key, value) }
        return builder.build()
    }

    private fun check(code: Int): Int {
        if (code == 401 || code == 403) throw EditError(t("The WebDAV server didn't accept the user name and password."))
        return code
    }

    private suspend fun propfind(path: String, depth: Int): List<DAVParser.Entry>? {
        val body = "<?xml version=\"1.0\"?><d:propfind xmlns:d=\"DAV:\"><d:prop><d:getcontentlength/><d:resourcetype/></d:prop></d:propfind>"
            .toRequestBody("application/xml".toMediaType())
        http.newCall(request("PROPFIND", path, body, mapOf("Depth" to depth.toString()))).await().use { response ->
            val status = check(response.code)
            if (status == 404) return null
            if (status != 207 && status != 200) throw EditError(t("The WebDAV server answered %@.", status))
            return DAVParser.parse(response.body.string())
        }
    }

    override suspend fun size(path: String): Long? {
        val entry = propfind(path, 0)?.firstOrNull() ?: return null
        return if (entry.isFolder) null else entry.length
    }

    override suspend fun list(path: String): List<Pair<String, Boolean>> {
        val entries = propfind(path, 1) ?: return emptyList()
        fun clean(url: HttpUrl) = url.pathSegments.filter { it.isNotEmpty() }.joinToString("/")
        val own = clean(url(path))
        return entries.mapNotNull { entry ->
            val itemPath = base.resolve(entry.href)?.let(::clean) ?: return@mapNotNull null
            if (itemPath == own || itemPath.isEmpty()) null else RemotePath.name(itemPath) to entry.isFolder
        }
    }

    override suspend fun replace(path: String, local: File, progress: (Double) -> Unit) {
        val upload = RemotePath.sibling(path, "kultr-upload")
        val body = ProgressBody(local, "application/octet-stream".toMediaType(), progress)
        val status = http.newCall(request("PUT", upload, body)).await().use { check(it.code) }
        if (status !in 200..299) throw EditError(t("Uploading failed (the server answered %@). Nothing was changed.", status))
        withContext(NonCancellable) { swapIn(upload, path) }
    }

    /**
     * WebDAV replaces in one step, but its answer can get lost, and some
     * servers take the old file away first. So look before saying anything.
     */
    private suspend fun swapIn(upload: String, path: String) {
        val move = request("MOVE", upload, null, mapOf("Destination" to url(path).toString(), "Overwrite" to "T"))
        suspend fun moved(): String? {
            val status = http.newCall(move).await().use { check(it.code) }
            return if (status in 200..299) null else t("the server answered %@", status)
        }
        val why = try {
            moved() ?: return
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            SftpFiles.describe(error).trimEnd('.', '!')
        }
        for (attempt in 0 until 3) {
            if (attempt > 0) delay(attempt * 1_500L)
            val changed = try {
                val there = size(path)
                val waiting = size(upload)
                when {
                    there != null && waiting == null -> true
                    there != null -> false
                    // The old file is gone and the new one still waits: finish the job.
                    waiting != null && moved() == null -> true
                    else -> null
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            } ?: continue
            if (changed) return
            runCatching { http.newCall(request("DELETE", upload)).await().close() }
            throw EditError(t("The file on the server couldn't be replaced: %@. Nothing was changed.", why))
        }
        throw SwapUnsureError()
    }

    override fun close() {}

    /** A file sent in pieces, telling how far it got. */
    private class ProgressBody(private val file: File, private val type: MediaType, private val progress: (Double) -> Unit) : RequestBody() {
        override fun contentType(): MediaType = type
        override fun contentLength(): Long = file.length()

        override fun writeTo(sink: BufferedSink) {
            val total = maxOf(1L, file.length())
            var sent = 0L
            val buffer = ByteArray(64 * 1024)
            file.inputStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    sink.write(buffer, 0, read)
                    sent += read
                    progress(sent.toDouble() / total)
                }
            }
        }
    }
}

/** Reads a WebDAV multistatus answer: each item's address, size and whether it is a folder. */
object DAVParser {
    data class Entry(val href: String, val length: Long?, val isFolder: Boolean)

    fun parse(xml: String): List<Entry> {
        val entries = ArrayList<Entry>()
        val factory = SAXParserFactory.newInstance()
        factory.isNamespaceAware = true
        runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        val handler = object : DefaultHandler() {
            var inResponse = false
            var href = ""
            var length: Long? = null
            var folder = false
            val text = StringBuilder()

            private fun name(local: String?, qualified: String?): String =
                (local?.takeIf { it.isNotEmpty() } ?: qualified?.substringAfter(':') ?: "").lowercase()

            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                text.setLength(0)
                when (name(localName, qName)) {
                    "response" -> {
                        inResponse = true
                        href = ""
                        length = null
                        folder = false
                    }
                    "collection" -> if (inResponse) folder = true
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                text.append(ch, start, length)
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                val value = text.toString().trim()
                when (name(localName, qName)) {
                    "href" -> if (inResponse && href.isEmpty()) href = value
                    "getcontentlength" -> if (inResponse) length = value.toLongOrNull()
                    "response" -> {
                        if (inResponse) entries += Entry(href, length, folder)
                        inResponse = false
                    }
                }
                text.setLength(0)
            }
        }
        runCatching { factory.newSAXParser().parse(InputSource(StringReader(xml)), handler) }
        return entries
    }
}
