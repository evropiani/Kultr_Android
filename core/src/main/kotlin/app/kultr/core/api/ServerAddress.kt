package app.kultr.core.api

import app.kultr.core.util.t
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * What somebody types as their server's address, and where that may lead.
 * The same in Kultr on the web and for iOS.
 */
object ServerAddress {
    /** Navidrome's own port, for an address without one. */
    private const val PORT = 4533

    private val scheme = Regex("^(https?)://+", RegexOption.IGNORE_CASE)

    /** No spaces, nothing that is another kind of address, and a host in front. */
    private val host = Regex("([^\\s/:@]+|\\[[0-9a-f:.]+])(:\\d{1,5})?(/\\S*)?", RegexOption.IGNORE_CASE)

    /**
     * The addresses to try, best first. With a scheme there is only the one;
     * without, https comes first. Copied from the browser, the address of
     * Navidrome's own page leads to the server too.
     */
    fun candidates(typed: String): List<String> {
        var text = typed.trim().substringBefore('?').substringBefore('#').trimEnd('/')
        if (text.endsWith("/app")) text = text.removeSuffix("/app").trimEnd('/')
        val said = scheme.find(text)
        if (said != null) text = text.substring(said.range.last + 1)
        if (!host.matches(text)) return emptyList()
        if (said != null) return listOf("${said.groupValues[1].lowercase()}://$text")
        val name = text.substringBefore('/')
        val rest = text.removePrefix(name)
        return listOf("https://$text", "http://$text") + if (Regex(":\\d+$").containsMatchIn(name)) emptyList() else listOf("http://$name:$PORT$rest")
    }

    /** An address as people say it: without the scheme, and the port only when it was given. */
    fun spoken(url: String): String = url.replace(scheme, "").trimEnd('/')

    /** Whether what is said to [url] can be read on the way there. */
    fun isPlain(url: String): Boolean = url.startsWith("http://", ignoreCase = true)
}

/** A server that answered, before anybody signed in to it. */
data class FoundServer(val url: String, val type: String? = null, val version: String? = null) {
    /** "Navidrome, version 0.58.0" */
    val about: String
        get() {
            // "0.58.0 (9dbe0c18)" is for developers; people know the first part.
            val number = version?.split(' ', '(')?.firstOrNull()?.ifEmpty { null }
            val kind = type?.ifEmpty { null }?.replaceFirstChar { it.uppercase() } ?: if (number == null) t("Server") else "Subsonic"
            val text = if (number == null) kind else t("%@, version %@", kind, number)
            return if (ServerAddress.isPlain(url)) "$text · ${t("not encrypted")}" else text
        }

    companion object {
        /** What a server says about itself while it refuses, or null when this isn't a Subsonic server's answer. */
        fun read(text: String, url: String): FoundServer? = runCatching {
            val body = SubsonicJson.parseToJsonElement(text).jsonObject.getValue("subsonic-response").jsonObject
            fun word(name: String) = (body[name] as? JsonPrimitive)?.contentOrNull
            FoundServer(url, word("type"), word("serverVersion"))
        }.getOrNull()
    }
}

/** Asks for a sign of life. Without a login every Subsonic server refuses, and says what it is while it does. */
class ServerFinder(http: OkHttpClient) {
    private val http = http.newBuilder().callTimeout(PATIENCE_S, TimeUnit.SECONDS).build()

    private class Problem(val text: String, val nobody: Boolean) : Exception(text)

    /** The server at what was typed. Every address it can mean is asked at once, and the best that answers counts. */
    suspend fun find(typed: String): FoundServer {
        val said = typed.trim()
        val addresses = ServerAddress.candidates(typed)
        if (addresses.isEmpty()) throw NetworkException(t("“%@” isn’t an address. It looks like music.example.com or 192.168.1.10:4533.", said))
        return coroutineScope {
            val asked = addresses.map { url ->
                async {
                    try {
                        Result.success(ask(url, ServerAddress.spoken(said)))
                    } catch (problem: Problem) {
                        Result.failure(problem)
                    }
                }
            }
            var worst: Problem? = null
            for (answer in asked) {
                answer.await().fold({
                    coroutineContext.cancelChildren()
                    return@coroutineScope it
                }) { problem ->
                    // "Not a music server" says more than "nobody there".
                    if (worst == null || (worst.nobody && !(problem as Problem).nobody)) worst = problem as Problem
                }
            }
            throw NetworkException(worst?.text ?: t("Network error."))
        }
    }

    private suspend fun ask(url: String, said: String): FoundServer {
        val address = "$url/rest/ping".toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("v", API_VERSION)?.addQueryParameter("c", CLIENT_NAME)?.addQueryParameter("f", "json")?.build()
            ?: throw Problem(t("“%@” isn’t an address. It looks like music.example.com or 192.168.1.10:4533.", said), nobody = false)
        val (code, body) = try {
            val response = http.newCall(Request.Builder().url(address).header("Accept", "application/json").build()).await()
            withContext(Dispatchers.IO) { response.use { it.code to it.peekBody(MOST).string() } }
        } catch (err: CancellationException) {
            throw err
        } catch (err: SSLException) {
            throw Problem(describeError(err), nobody = true)
        } catch (_: IOException) {
            throw Problem(t("There’s no server at “%@”. Check the spelling, and that you’re on the right network.", said), nobody = true)
        }
        return FoundServer.read(body, url)
            ?: throw Problem(if (code < 400) t("Something answers at “%@”, but not a music server.", said) else t("Something answers at “%@”, but not a music server (error %@).", said, code), nobody = false)
    }

    private companion object {
        const val PATIENCE_S = 8L

        /** Somebody's front page doesn't have to be read to its end. */
        const val MOST = 64L * 1024
    }
}
