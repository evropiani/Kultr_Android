package app.kultr.core.sync

import app.kultr.core.api.Credentials
import app.kultr.core.api.Song
import app.kultr.core.api.SubsonicClient
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Test
import kotlin.test.assertEquals

class StraysTest {
    @Test
    fun theNewEntryOfTheSameSong() {
        val downloads = listOf(
            Song("old", title = "Blue  Sky", artist = "Demo", album = "Days"),
            Song("bare", title = "Intro"),
            Song("none", title = "Gone", artist = "Demo"),
        )
        val library = listOf(
            Song("n1", title = "Blue Sky", artist = "demo", album = "Best of"),
            Song("n2", title = "blue sky!", artist = "Demo", album = "Days"),
            Song("n3", title = "Blue Sky", artist = "Someone else", album = "Days"),
            Song("n4", title = "Intro", artist = "Demo"),
        )
        // On the same album first; a title without an artist says too little.
        assertEquals(mapOf("old" to "n2"), newerCopies(downloads, library).mapValues { it.value.id })
        assertEquals(mapOf("old" to "n1"), newerCopies(downloads, library.take(1)).mapValues { it.value.id })
    }

    @Test
    fun onlyTheAlbumTellsWhetherASongIsStillThere() = runTest {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl!!
                    fun ok(body: String) = MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1",$body}}""")
                    return when (url.pathSegments.last()) {
                        // The server keeps the entry of a file that is gone.
                        "getSong" -> when (val id = url.queryParameter("id")) {
                            "here", "gone" -> ok(""""song":{"id":"$id","title":"T","albumId":"al"}""")
                            else -> MockResponse().setBody("""{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":70,"message":"not found"}}}""")
                        }
                        else -> ok(""""album":{"id":"al","name":"A","song":[{"id":"here","title":"T","albumId":"al"}]}""")
                    }
                }
            }
            server.start()
            val client = SubsonicClient(Credentials(server.url("/").toString(), "u", "p"), OkHttpClient())
            assertEquals(listOf("here"), client.findAgain(listOf("gone", "unknown", "here")).map { it.id })
        }
    }
}
