package app.kultr.android.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import app.kultr.core.connect.SongTrouble
import app.kultr.core.connect.VisitorSong
import java.io.InterruptedIOException
import kotlin.math.min

/**
 * A song of somebody else's (Konnekt): from its address when that works from
 * here, otherwise piece by piece from the device it is on.
 */
@UnstableApi
class VisitDataSource(private val song: VisitorSong?, private val http: DataSource) : BaseDataSource(true) {
    /** One for each song, because all parts of it have to come the same way: the other device may send it converted. */
    class Factory(private val song: VisitorSong?, private val http: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource() = VisitDataSource(song, http.createDataSource())
    }

    private var address: Uri? = null
    private var direct = false
    private var position = 0L
    private var remaining = 0L

    override fun open(spec: DataSpec): Long = interruptible {
        close()
        val song = song ?: throw SongTrouble("gone")
        transferInitializing(spec)
        song.address()?.let(Uri::parse)?.let { uri ->
            try {
                val length = http.open(spec.buildUpon().setUri(uri).build())
                address = uri
                transferStarted(spec)
                return@interruptible length
            } catch (err: HttpDataSource.HttpDataSourceException) {
                http.close()
                if (err.cause is InterruptedIOException && Thread.currentThread().isInterrupted) throw err
                song.addressFailed()
            }
        }
        val size = song.open()
        if (spec.position > size) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        direct = true
        position = spec.position
        remaining = if (spec.length == C.LENGTH_UNSET.toLong()) size - position else min(spec.length, size - position)
        transferStarted(spec)
        remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = interruptible {
        if (length == 0) return@interruptible 0
        if (address != null) return@interruptible http.read(buffer, offset, length)
        if (remaining <= 0) return@interruptible C.RESULT_END_OF_INPUT
        val count = song!!.read(position, buffer, offset, min(length.toLong(), remaining).toInt())
        if (count < 0) return@interruptible C.RESULT_END_OF_INPUT
        position += count
        remaining -= count
        bytesTransferred(count)
        count
    }

    override fun getUri(): Uri? = address ?: NOWHERE.takeIf { direct }

    override fun close() {
        if (address == null && !direct) return
        if (address != null) http.close()
        address = null
        direct = false
        transferEnded()
    }

    /** The player gives up waiting by interrupting, and wants to hear it like this. */
    private inline fun <T> interruptible(work: () -> T): T = try {
        work()
    } catch (_: InterruptedException) {
        throw InterruptedIOException()
    }

    companion object {
        /** An address for something that has none. */
        val NOWHERE: Uri = Uri.parse("konnekt:song")

        /** The song has already been asked for several times when it can't be had. */
        val patience = object : DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
                if (troubleIn(info.exception) != null) C.TIME_UNSET else super.getRetryDelayMsFor(info)
        }

        fun troubleIn(error: Throwable?): SongTrouble? = generateSequence(error) { it.cause }.filterIsInstance<SongTrouble>().firstOrNull()
    }
}
