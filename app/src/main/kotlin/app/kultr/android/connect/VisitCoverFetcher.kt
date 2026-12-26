package app.kultr.android.connect

import app.kultr.android.KultrApp
import app.kultr.core.connect.Visiting
import coil3.ImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import okio.Buffer

/** Covers of somebody else's music (Konnekt): their addresses only mean something to the device they come from. */
class VisitCoverFetcher(private val visit: String, private val song: String, private val options: Options) : Fetcher {
    override suspend fun fetch(): FetchResult? {
        val picture = KultrApp.graph.devices.center.cover(visit, song) ?: return null
        return SourceFetchResult(ImageSource(Buffer().write(picture), options.fileSystem), "image/jpeg", DataSource.NETWORK)
    }

    class Factory : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            val (visit, song) = Visiting.coverOf(data.toString()) ?: return null
            return VisitCoverFetcher(visit, song, options)
        }
    }
}
