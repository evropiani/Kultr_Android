package app.kultr.core.edit

import app.kultr.core.util.t
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** What putting an uploaded file in the place of the one on the server came to. */
enum class Swap { DONE, UNCHANGED, UNSURE }

/** The connection dropped mid-swap and the server can't be asked how it ended: the copy of the original has to stay. */
class SwapUnsureError : EditError(
    t("The connection dropped while the file was being replaced, and the server can't be reached to see how it ended. The original is kept: once the server answers again, check the song, and put the original back under Settings → Song editing if it's missing."),
)

/** The few things [FileSwap] needs from a server. */
interface SwapFiles {
    /** Null only for a file that isn't there; throws when that can't be told. */
    suspend fun size(path: String): Long?
    suspend fun rename(from: String, to: String)
    suspend fun remove(path: String)

    /** Opens a new connection in place of the one that may be gone. */
    suspend fun reconnect()
}

/**
 * Putting an uploaded file in the place of the one on the server, for servers
 * that can't do it in one step (SFTP).
 *
 * The original steps aside, the new file takes its name, then the original
 * goes. When anything fails on the way, the files on the server are looked at
 * (over a new connection if that one is gone) and the swap is undone, or found
 * to be done. [Swap.UNCHANGED] is only said when the original is seen in its
 * place, never on a guess: the copy of the original Kultr keeps is deleted on it.
 */
class FileSwap(
    private val files: SwapFiles,
    private val target: String,
    private val upload: String,
    private val old: String,
    /** The size of the new file. */
    private val bytes: Long,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    /** Why it didn't go through at first, for the message. */
    var why: Exception? = null
        private set

    suspend fun run(): Swap {
        try {
            // A song being put back may be missing there: then nothing steps aside,
            // and what an earlier, broken-off swap left as "old" stays until the end.
            if (files.size(target) != null) {
                quietly { files.remove(old) }
                files.rename(target, old)
            }
            files.rename(upload, target)
            quietly { files.remove(old) }
            return Swap.DONE
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            why = error
        }
        for (attempt in 0 until 3) {
            quietly {
                if (attempt > 0) {
                    pause(attempt * 1_500L)
                    files.reconnect()
                }
                settle()
            }?.let { return it }
            // The server can't be asked right now: once more, over a new connection.
        }
        return Swap.UNSURE
    }

    private suspend fun settle(): Swap? {
        var there = files.size(target)
        val aside = files.size(old)
        val waiting = files.size(upload)
        // Every step went through, only the answer got lost.
        if (there == bytes && waiting == null) {
            quietly { files.remove(old) }
            return Swap.DONE
        }
        if (there == null && aside != null) {
            quietly { files.rename(old, target) }
            there = files.size(target)
        } else if (there == null && waiting != null) {
            // Nothing was there before (a song being put back): finish the job.
            files.rename(upload, target)
            return Swap.DONE
        }
        if (there == null) return null
        if (waiting != null) quietly { files.remove(upload) }
        return Swap.UNCHANGED
    }

    private suspend fun <T> quietly(block: suspend () -> T): T? = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }
}
