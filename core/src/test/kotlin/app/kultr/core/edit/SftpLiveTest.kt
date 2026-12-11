package app.kultr.core.edit

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Saves over a real SFTP server. Only runs with KULTR_SFTP_TEST set to
 * "host:port:user:password:folder", where folder holds "Artist/Album/01 Song.flac".
 */
class SftpLiveTest {
    private val setting = System.getenv("KULTR_SFTP_TEST")

    @Test
    fun replacesAFileAndChecksTheKey() = runBlocking {
        assumeTrue(setting != null)
        val (host, port, user, password, folder) = setting!!.split(":")
        val path = "$folder/Artist/Album/01 Song.flac"
        val first = SftpFiles.connect(host, port.toInt(), user, password, null)
        val key = assertNotNull(first.hostKey)
        first.close()

        val files = SftpFiles.connect(host, port.toInt(), user, password, key)
        try {
            assertTrue(("Artist" to true) in files.list(folder))
            val local = File.createTempFile("kultr", ".flac")
            local.writeBytes(ByteArray(3_000_000) { (it * 7).toByte() })
            var last = 0.0
            files.replace(path, local) { last = it }
            assertEquals(1.0, last)
            assertEquals(3_000_000L, files.size(path))
            assertEquals(listOf("01 Song.flac"), files.list("$folder/Artist/Album").map { it.first })
            local.delete()
        } finally {
            files.close()
        }

        val other = "ssh-rsa " + java.util.Base64.getEncoder().encodeToString(byteArrayOf(0, 0, 0, 7) + "ssh-rsa".toByteArray() + ByteArray(20))
        val changed = assertFailsWith<EditError> { SftpFiles.connect(host, port.toInt(), user, password, other) }
        assertTrue(changed.message!!.contains("key has changed"))
        assertFailsWith<EditError> { SftpFiles.connect(host, port.toInt(), user, "wrong", key) }
        Unit
    }
}
