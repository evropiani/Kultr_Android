package app.kultr.core.edit

import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Replacing a song's file with the connection dropping at every step, before and after the step went through. */
class FileSwapTest {
    /** A server whose connection drops at call [dropAt], for [downFor] tries to get back in. */
    private class Server(
        val files: MutableMap<String, String>,
        private val dropAt: Int = Int.MAX_VALUE,
        private val applied: Boolean = false,
        private var downFor: Int = 0,
        private val refused: Boolean = false,
    ) : SwapFiles {
        var calls = 0
        private var up = true

        private fun <T> run(work: () -> T): T {
            if (!up) throw IOException("not connected")
            if (++calls == dropAt) {
                up = false
                if (applied) work()
                throw IOException("dropped")
            }
            return work()
        }

        override suspend fun size(path: String): Long? = run { files[path]?.length?.toLong() }

        override suspend fun rename(from: String, to: String) = run {
            if (refused && from == UPLOAD) throw IOException("permission denied")
            if (from !in files || to in files) throw IOException("no such file")
            files[to] = files.remove(from)!!
        }

        override suspend fun remove(path: String) = run {
            files.remove(path) ?: throw IOException("no such file")
            Unit
        }

        override suspend fun reconnect() {
            if (downFor-- > 0) throw IOException("unreachable")
            up = true
        }
    }

    private fun swap(server: Server) = runBlocking { FileSwap(server, TARGET, UPLOAD, OLD, 5) {}.run() }

    private fun fresh() = mutableMapOf(TARGET to "ORIGINAL", UPLOAD to "fresh")

    @Test
    fun aDroppedConnectionEndsDoneOrUndone() {
        val plain = Server(fresh())
        assertEquals(Swap.DONE, swap(plain))
        assertEquals(mapOf(TARGET to "fresh"), plain.files.toMap())
        for (applied in listOf(false, true)) {
            for (step in 1..plain.calls) {
                val server = Server(fresh(), step, applied)
                val expected = when (swap(server)) {
                    Swap.DONE -> "fresh"
                    Swap.UNCHANGED -> "ORIGINAL"
                    Swap.UNSURE -> null
                }
                assertEquals(expected, server.files[TARGET], "step $step, applied $applied")
                assertNull(server.files[UPLOAD], "step $step, applied $applied")
            }
        }
    }

    @Test
    fun aServerThatStaysAwayIsNeverCalledUnchanged() {
        val steps = Server(fresh()).also { swap(it) }.calls
        for (applied in listOf(false, true)) {
            for (step in 1..steps) {
                val server = Server(fresh(), step, applied, downFor = 99)
                val end = swap(server)
                assertNotEquals(Swap.UNCHANGED, end)
                if (end == Swap.DONE) assertEquals("fresh", server.files[TARGET])
            }
        }
    }

    @Test
    fun aRefusedRenameIsUndone() {
        val server = Server(fresh(), refused = true)
        assertEquals(Swap.UNCHANGED, swap(server))
        assertEquals("ORIGINAL", server.files[TARGET])
    }

    @Test
    fun aMissingSongCanBePutBack() {
        val server = Server(mutableMapOf(OLD to "ORIGINAL", UPLOAD to "fresh"))
        assertEquals(Swap.DONE, swap(server))
        assertEquals("fresh", server.files[TARGET])
        assertTrue(UPLOAD !in server.files)
    }

    private companion object {
        const val TARGET = "/m/song.mp3"
        const val UPLOAD = "/m/.song.mp3.kultr-upload"
        const val OLD = "/m/.song.mp3.kultr-old"
    }
}
