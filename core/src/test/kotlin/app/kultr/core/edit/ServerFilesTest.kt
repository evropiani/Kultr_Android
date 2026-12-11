package app.kultr.core.edit

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServerPathFinderTest {
    private val location = NavidromeFiles.Location("Artist/Album/01 Song.flac", "/home/user/media/Music", 1234)

    @Test
    fun pathsAreBuiltLikeOnIOS() {
        assertEquals("/a/b", RemotePath.parent("/a/b/c.mp3"))
        assertEquals("/", RemotePath.parent("/c.mp3"))
        assertEquals("", RemotePath.parent("c.mp3"))
        assertEquals("c.mp3", RemotePath.name("/a/b/c.mp3"))
        assertEquals("/a/b/.c.mp3.kultr-upload", RemotePath.sibling("/a/b/c.mp3", "kultr-upload"))
        assertEquals(".c.mp3.kultr-old", RemotePath.sibling("c.mp3", "kultr-old"))
        assertEquals("/home/user/media/Music/Artist/Album/01 Song.flac", location.absolute)
        assertNull(NavidromeFiles.Location("Artist/x.mp3").absolute)
    }

    @Test
    fun candidatesStartWithWhatWasLearned() {
        val learned = FileConnection(host = "h", username = "u", serverPrefix = "/home/user/media/", remotePrefix = "media/")
        val list = ServerPathFinder.candidates(location, learned)
        assertEquals("media/Music/Artist/Album/01 Song.flac", list.first())
        assertTrue("/home/user/media/Music/Artist/Album/01 Song.flac" in list)
        assertTrue("Artist/Album/01 Song.flac" in list)
        assertTrue("Album/01 Song.flac" in list)
        assertFalse("01 Song.flac" in list)
    }

    @Test
    fun musicFolderIsUsedFirstWhenSet() {
        val connection = FileConnection(host = "h", username = "u", musicFolder = "files/Music")
        val list = ServerPathFinder.candidates(location, connection)
        assertEquals("files/Music/Artist/Album/01 Song.flac", list.first())
        assertEquals(list.size, list.toSet().size)
    }

    @Test
    fun learnsBothPrefixes() {
        assertEquals("/home/user/" to "", ServerPathFinder.learn("/home/user/media/Music/A/b.mp3", "media/Music/A/b.mp3"))
        assertEquals("/music/" to "/srv/files/", ServerPathFinder.learn("/music/A/b.mp3", "/srv/files/A/b.mp3"))
        assertEquals("/" to "", ServerPathFinder.learn("/A/b.mp3", "A/b.mp3"))
        assertNull(ServerPathFinder.learn("/A/b.mp3", "/A/c.mp3"))
    }

    @Test
    fun findPicksTheFileWithTheSameSize() = runTest {
        val files = object : RemoteFiles {
            val sizes = mapOf("/home/user/media/Music/Artist/Album/01 Song.flac" to 99L, "Music/Artist/Album/01 Song.flac" to 1234L)
            override suspend fun size(path: String): Long? = sizes[path]
            override suspend fun list(path: String): List<Pair<String, Boolean>> = emptyList()
            override suspend fun replace(path: String, local: File, progress: (Double) -> Unit) = Unit
            override fun close() {}
        }
        val connection = FileConnection(host = "h", username = "u")
        assertEquals("Music/Artist/Album/01 Song.flac", ServerPathFinder.find(location, files, connection, null))
        assertNull(ServerPathFinder.find(location.copy(size = 5), files, connection, null))
    }

    @Test
    fun connectionsKeepNoPasswordAndSummarise() {
        val connection = FileConnection(host = "box.cloud.seedboxes.cc", port = 2222, username = "me")
        val json = Json.encodeToString(FileConnection.serializer(), connection)
        assertFalse(json.contains("password", ignoreCase = true))
        assertEquals(connection, Json.decodeFromString(FileConnection.serializer(), json))
        assertEquals("me@box.cloud.seedboxes.cc:2222", connection.summary)
        assertTrue(connection.sameSettings(connection.copy(hostKey = "x", serverPrefix = "/")))
        assertFalse(connection.sameSettings(connection.copy(port = 22)))
        assertFalse(FileConnection(host = " ", username = "me").isComplete)
        assertEquals("me · dav.example.org", FileConnection(FileConnection.Kind.WEBDAV, "https://dav.example.org/files", username = "me").summary)
    }
}

class RemoteServerTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient()
    private val files = HashMap<String, ByteArray>()
    private val requests = ArrayList<String>()

    private fun multistatus(vararg items: Triple<String, Long?, Boolean>) = buildString {
        append("""<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">""")
        for ((href, length, folder) in items) {
            append("<D:response><D:href>$href</D:href><D:propstat><D:prop>")
            if (length != null) append("<D:getcontentlength>$length</D:getcontentlength>")
            append(if (folder) "<D:resourcetype><D:collection/></D:resourcetype>" else "<D:resourcetype/>")
            append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>")
        }
        append("</D:multistatus>")
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                val path = url.encodedPath
                requests += "${request.method} ${url.pathSegments.joinToString("/")}"
                return when {
                    path == "/auth/login" -> {
                        val body = request.body.readUtf8()
                        if (body.contains("\"password\":\"right\"")) MockResponse().setBody("""{"token":"T","isAdmin":true,"name":"x"}""")
                        else MockResponse().setResponseCode(401)
                    }
                    path.startsWith("/api/song/") -> {
                        if (request.getHeader("X-ND-Authorization") != "Bearer T") MockResponse().setResponseCode(401)
                        else MockResponse().setBody("""{"id":"s 1","path":"Artist/Album/01 Song.flac","libraryId":1,"size":4}""")
                    }
                    path == "/api/library/1" -> MockResponse().setBody("""{"id":1,"path":"/music"}""")
                    request.getHeader("Authorization") != okhttp3.Credentials.basic("me", "pw") -> MockResponse().setResponseCode(401)
                    request.method == "PROPFIND" -> {
                        val name = url.pathSegments.joinToString("/")
                        when {
                            name == "dav/Music" -> MockResponse().setResponseCode(207).setBody(
                                multistatus(Triple("/dav/Music/", null, true), Triple("/dav/Music/A%20B/", null, true), Triple("/dav/Music/x%2By.mp3", 7, false)),
                            )
                            files[name] != null -> MockResponse().setResponseCode(207).setBody(multistatus(Triple("/$name", files[name]!!.size.toLong(), false)))
                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                    request.method == "PUT" -> {
                        files[url.pathSegments.joinToString("/")] = request.body.readByteArray()
                        MockResponse().setResponseCode(201)
                    }
                    request.method == "MOVE" -> {
                        val from = url.pathSegments.joinToString("/")
                        val to = okhttp3.HttpUrl.Builder().scheme("http").host("x").build().resolve(request.getHeader("Destination")!!)!!.pathSegments.joinToString("/")
                        val data = files.remove(from) ?: return MockResponse().setResponseCode(404)
                        files[to] = data
                        MockResponse().setResponseCode(204)
                    }
                    else -> MockResponse().setResponseCode(405)
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun navidromeTellsWhereTheFileIs() = runTest {
        val base = server.url("/").toString()
        assertFailsWith<EditError> { NavidromeFiles(base, "admin", "wrong", http).login() }
        val (token, admin) = NavidromeFiles(base, "admin", "right", http).login()
        assertEquals("T", token)
        assertTrue(admin)
        val location = NavidromeFiles(base, "admin", "right", http).location("s 1", token)!!
        assertEquals("/music/Artist/Album/01 Song.flac", location.absolute)
        assertEquals(4L, location.size)
        assertTrue(requests.any { it == "GET api/song/s 1" })
    }

    @Test
    fun webDAVListsSizesAndSwapsTheFileIn() = runTest {
        val dav = WebDAVFiles(server.url("/dav").toString(), "me", "pw", http)
        assertEquals(listOf("A B" to true, "x+y.mp3" to false), dav.list("Music"))
        files["dav/Music/A B/song.mp3"] = byteArrayOf(1, 2, 3)
        assertEquals(3L, dav.size("Music/A B/song.mp3"))
        assertNull(dav.size("Music/none.mp3"))
        val local = File.createTempFile("kultr", ".mp3")
        local.writeBytes(ByteArray(200_000) { (it % 251).toByte() })
        var reported = 0.0
        dav.replace("Music/A B/song.mp3", local) { reported = it }
        assertEquals(1.0, reported)
        assertEquals(200_000, files["dav/Music/A B/song.mp3"]!!.size)
        assertFalse(files.keys.any { it.contains("kultr-upload") })
        assertTrue(requests.contains("PUT dav/Music/A B/.song.mp3.kultr-upload"))
        local.delete()

        val wrong = WebDAVFiles(server.url("/dav/").toString(), "me", "nope", http)
        assertFailsWith<EditError> { wrong.size("Music/A B/song.mp3") }
        assertFailsWith<EditError> { WebDAVFiles("ftp://example.org", "me", "pw", http) }
    }

    @Test
    fun davAnswersWithOtherPrefixesParse() {
        val xml = """<?xml version="1.0"?><multistatus xmlns="DAV:"><response><href>/a/b.flac</href><propstat><prop>
            <getcontentlength> 42 </getcontentlength><resourcetype/></prop></propstat></response>
            <response><href>/a/</href><propstat><prop><resourcetype><collection/></resourcetype></prop></propstat></response></multistatus>"""
        assertEquals(listOf(DAVParser.Entry("/a/b.flac", 42, false), DAVParser.Entry("/a/", null, true)), DAVParser.parse(xml))
        assertEquals(emptyList(), DAVParser.parse("not xml"))
    }
}
