package app.kultr.core.api

import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServerAddressTest {
    @Test
    fun whatAnAddressCanMean() {
        fun of(typed: String) = ServerAddress.candidates(typed)
        assertEquals(listOf("https://music.example.com", "http://music.example.com", "http://music.example.com:4533"), of(" music.example.com/ "))
        assertEquals(listOf("https://10.0.0.2:4533", "http://10.0.0.2:4533"), of("10.0.0.2:4533"))
        assertEquals(listOf("https://nas/music", "http://nas/music", "http://nas:4533/music"), of("nas/music/"))
        assertEquals(listOf("https://music.example.com"), of("HTTPS://music.example.com/app/#/album?x=1"))
        assertEquals(listOf("http://[::1]:4533"), of("http://[::1]:4533"))
        for (typed in listOf("", "my server", "me@example.com", "ftp://example.com", "https://")) assertEquals(emptyList(), of(typed), typed)
        assertEquals("music.example.com/nd", ServerAddress.spoken("https://music.example.com/nd/"))
    }

    @Test
    fun whatAServerSaysAboutItself() {
        val refusal = """{"subsonic-response":{"status":"failed","version":"1.16.1","type":"navidrome","serverVersion":"0.58.0 (9dbe0c18)","error":{"code":10}}}"""
        assertEquals("Navidrome, version 0.58.0", FoundServer.read(refusal, "https://x")?.about)
        assertEquals("Navidrome, version 0.58.0 · not encrypted", FoundServer.read(refusal, "http://x")?.about)
        assertEquals("Subsonic, version 6", FoundServer("https://x", version = "6").about)
        assertEquals("Server", FoundServer.read("""{"subsonic-response":{"status":"failed"}}""", "https://x")?.about)
        assertNull(FoundServer.read("<html>", "https://x"))
        assertNull(FoundServer.read("""{"ok":true}""", "https://x"))
    }

    @Test
    fun findsTheServer(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                    "/music/rest/ping" -> MockResponse.Builder().body("""{"subsonic-response":{"status":"failed","type":"navidrome","serverVersion":"0.58.0"}}""").build()
                    "/page/rest/ping" -> MockResponse.Builder().body("<html>").build()
                    else -> MockResponse.Builder().code(404).build()
                }
            }
            server.start()
            val here = "${server.hostName}:${server.port}"
            val finder = ServerFinder(OkHttpClient())
            assertEquals(FoundServer("http://$here/music", "navidrome", "0.58.0"), finder.find("$here/music/app"))
            suspend fun problem(typed: String) = assertFailsWith<NetworkException> { finder.find(typed) }.message.orEmpty()
            assertEquals("Something answers at “$here/page”, but not a music server.", problem("$here/page"))
            assertEquals("Something answers at “$here”, but not a music server (error 404).", problem(here))
            assertTrue(problem("no-such-host.invalid").startsWith("There’s no server at “no-such-host.invalid”."))
            assertTrue(problem("my server").startsWith("“my server” isn’t an address."))
        }
    }
}
