package app.kultr.core.connect

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Covers of songs from the other device of a visit. They are asked for
 * through the visit's room, small, one after the other, and once per album.
 * On the devices' one thread.
 */
internal class VisitCovers(private val ask: (visit: String, song: String) -> Boolean) {
    private class Question(val visit: String, val song: String) {
        val answer = CompletableDeferred<ByteArray?>()
    }

    /** What is here, by visit and song; null while there is none. */
    private val known = HashMap<Pair<String, String>, ByteArray?>()
    private val turn = Mutex()
    private var asked: Question? = null
    private var askedAt = 0L

    suspend fun get(visit: String, song: String): ByteArray? {
        val key = visit to song
        if (key in known) return known[key]
        return turn.withLock {
            if (key in known) return known[key]
            // The messenger lets three messages a second through for long; the rest is for the player.
            delay((askedAt + PAUSE_MS - time()).coerceAtLeast(0))
            val question = Question(visit, song)
            asked = question
            // The device is away: asked for again when it is drawn the next time.
            if (!ask(visit, song)) return null
            askedAt = time()
            withTimeoutOrNull(ANSWER_MS) { question.answer.await() }.also { known[key] = it }
        }
    }

    fun heard(visit: String, song: String, picture: ByteArray?) {
        asked?.takeIf { it.visit == visit && it.song == song }?.answer?.complete(picture)
    }

    fun drop(visit: String) {
        known.keys.removeAll { it.first == visit }
        asked?.takeIf { it.visit == visit }?.answer?.complete(null)
    }

    private fun time() = System.nanoTime() / 1_000_000

    companion object {
        /** How large they are, at most, in pixels. */
        const val SIDE = 320
        private const val PAUSE_MS = 500L
        private const val ANSWER_MS = 6_000L
    }
}
