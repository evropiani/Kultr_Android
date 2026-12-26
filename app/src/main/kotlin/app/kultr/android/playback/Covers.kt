package app.kultr.android.playback

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Base64
import androidx.core.content.edit
import androidx.core.net.toFile
import app.kultr.android.KultrApp
import app.kultr.android.data.LocalLibrary
import app.kultr.core.connect.Visiting
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Covers for whoever shows what Kultr plays: the player banner, the car, a
 * watch. The server's own address for a cover carries the login, so it never
 * leaves the app; they get an address of [CoverProvider] instead. Every
 * address is sealed with a secret of this installation: an app that wasn't
 * given one can't make one up to look through the library.
 */
object Covers {
    private const val SIZE = 512
    private const val SEAL_LETTERS = 32

    fun uri(context: Context, coverId: String?, size: Int = SIZE): Uri? = when {
        coverId.isNullOrEmpty() -> null
        // A picture among the phone's own media.
        coverId.startsWith("content://") -> Uri.parse(coverId)
        else -> Uri.Builder()
            .scheme("content")
            .authority("${context.packageName}.covers")
            .appendPath(size.toString())
            .appendPath(coverId)
            .appendPath(seal(context, coverId, size))
            .build()
    }

    /** The cover and size an address stands for, or null when Kultr didn't make it. */
    fun read(context: Context, uri: Uri): Pair<String, Int>? {
        val (size, coverId, seal) = uri.pathSegments.takeIf { it.size == 3 } ?: return null
        val pixels = size.toIntOrNull() ?: return null
        val right = MessageDigest.isEqual(seal(context, coverId, pixels).toByteArray(), seal.toByteArray())
        return if (right) coverId to pixels else null
    }

    private fun seal(context: Context, coverId: String, size: Int): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret(context), "HmacSHA256")) }
        return mac.doFinal("$size/$coverId".toByteArray()).joinToString("") { "%02x".format(it) }.take(SEAL_LETTERS)
    }

    private var known: ByteArray? = null

    @Synchronized
    private fun secret(context: Context): ByteArray {
        known?.let { return it }
        val prefs = context.getSharedPreferences("covers", Context.MODE_PRIVATE)
        val secret = prefs.getString("secret", null)?.let { Base64.decode(it, Base64.NO_WRAP) }
            ?: ByteArray(32).also { made ->
                SecureRandom().nextBytes(made)
                prefs.edit { putString("secret", Base64.encodeToString(made, Base64.NO_WRAP)) }
            }
        known = secret
        return secret
    }
}

/** Hands out the covers behind the addresses [Covers] makes, and nothing else. */
class CoverProvider : ContentProvider() {
    override fun onCreate() = true

    override fun getType(uri: Uri): String = "image/*"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val context = context ?: throw FileNotFoundException()
        val (coverId, size) = Covers.read(context, uri) ?: throw FileNotFoundException("Not a cover")
        if (mode != "r") throw FileNotFoundException("Covers can only be read")
        if (coverId.startsWith("file:")) return ParcelFileDescriptor.open(Uri.parse(coverId).toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
        Visiting.coverOf(coverId)?.let { (visit, song) -> return fromVisitor(context, visit, song) ?: throw FileNotFoundException("No cover") }
        val url = LocalLibrary.artwork(coverId, size, KultrApp.graph.auth.client.value) ?: throw FileNotFoundException("Signed out")
        return fromServer(context, url) ?: throw FileNotFoundException("No cover")
    }

    /** Through the image loader's cache on disk, which the rest of Kultr fills and reads too. */
    private fun fromServer(context: Context, url: String): ParcelFileDescriptor? {
        val loader = SingletonImageLoader.get(context)
        fun cached() = loader.diskCache?.openSnapshot(url)?.use {
            // An open file stays readable, also when the cache throws it out.
            ParcelFileDescriptor.open(it.data.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
        }
        cached()?.let { return it }
        val request = ImageRequest.Builder(context)
            .data(url)
            .diskCacheKey(url)
            .memoryCachePolicy(CachePolicy.DISABLED)
            .size(48)
            .build()
        val loaded = runBlocking { withTimeoutOrNull(WAIT_MS) { loader.execute(request) } } is SuccessResult
        return if (loaded) cached() else null
    }

    /** A shared device's (Konnekt), which sends it now or never. */
    private fun fromVisitor(context: Context, visit: String, song: String): ParcelFileDescriptor? {
        val picture = runBlocking { withTimeoutOrNull(WAIT_MS) { KultrApp.graph.devices.center.cover(visit, song) } } ?: return null
        val file = File.createTempFile("cover", null, context.cacheDir)
        return try {
            file.writeBytes(picture)
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } finally {
            // An open file stays readable.
            file.delete()
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0

    private companion object {
        const val WAIT_MS = 15_000L
    }
}
