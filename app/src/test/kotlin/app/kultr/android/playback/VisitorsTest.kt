package app.kultr.android.playback

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import app.kultr.core.engine.PlayMode
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which apps the playback service answers, and what the covers they get give away. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class VisitorsTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    private class Nothing : SimpleBasePlayer(Looper.getMainLooper()) {
        override fun getState(): State = State.Builder().setAvailableCommands(Player.Commands.EMPTY).build()
    }

    private val session = MediaSession.Builder(context, Nothing()).setId("visitors").build()

    @After
    fun release() = session.release()

    private fun visitor(name: String, trusted: Boolean = false, uid: Int = 10_123, verified: Boolean = true) =
        MediaSession.ControllerInfo.createTestOnlyControllerInfo(name, 1, uid, 0, 0, trusted, Bundle.EMPTY, verified)

    private fun install(name: String, system: Boolean) = shadowOf(context.packageManager).installPackage(
        PackageInfo().apply {
            packageName = name
            applicationInfo = ApplicationInfo().apply {
                packageName = name
                flags = if (system) ApplicationInfo.FLAG_SYSTEM else 0
            }
        },
    )

    private fun answer(visitor: MediaSession.ControllerInfo) =
        BannerButtons.connection(session, visitor, BannerButtons.of(PlayMode.OFF, false), Visitors.isWelcome(context, visitor))

    private val library = SessionCommand(SessionCommand.COMMAND_CODE_LIBRARY_GET_CHILDREN)

    @Test
    fun anyOtherAppIsTurnedAway() {
        assertFalse(answer(visitor("com.example.game")).isAccepted)
        // Not even with a famous name, unless it came with the phone and Android vouches for the name.
        assertFalse(answer(visitor("com.google.android.projection.gearhead")).isAccepted)
        install("com.google.android.projection.gearhead", system = false)
        assertFalse(answer(visitor("com.google.android.projection.gearhead")).isAccepted)
        install("com.google.android.googlequicksearchbox", system = true)
        assertFalse(answer(visitor("com.google.android.googlequicksearchbox", verified = false)).isAccepted)
    }

    @Test
    fun theOnesMusicIsForGetEverything() {
        install("com.google.android.projection.gearhead", system = true)
        for (visitor in listOf(visitor("com.google.android.projection.gearhead"), visitor("com.android.systemui", trusted = true))) {
            val answer = answer(visitor)
            assertTrue(answer.isAccepted)
            assertTrue(answer.availableSessionCommands.contains(library) && answer.availableSessionCommands.contains(BannerButtons.LIKE))
            assertTrue(answer.availablePlayerCommands.contains(Player.COMMAND_PLAY_PAUSE))
        }
    }

    @Test
    fun android8sNamelessButtonsWorkWithoutTheLibrary() {
        val answer = answer(visitor(MediaSession.ControllerInfo.LEGACY_CONTROLLER_PACKAGE_NAME, uid = -1))
        assertTrue(answer.isAccepted)
        assertFalse(answer.availableSessionCommands.contains(library))
        assertTrue(answer.availableSessionCommands.contains(BannerButtons.MODE))
    }

    @Test
    fun coversAreSealed() {
        val uri = Covers.uri(context, "al-1/ü", 300)!!
        assertEquals("content" to "${context.packageName}.covers", uri.scheme to uri.authority)
        assertEquals("al-1/ü" to 300, Covers.read(context, uri))
        assertEquals(uri, Covers.uri(context, "al-1/ü", 300))
        val (size, cover, seal) = uri.pathSegments
        fun made(vararg parts: String) = Uri.Builder().scheme("content").authority(uri.authority).apply { parts.forEach(::appendPath) }.build()
        assertEquals("al-1/ü" to 300, Covers.read(context, made(size, cover, seal)))
        assertNull(Covers.read(context, made(size, "al-2", seal)))
        assertNull(Covers.read(context, made("800", cover, seal)))
        assertNull(Covers.read(context, made(size, cover)))
        assertNull(Covers.read(context, made(size, cover, "")))
        assertNotEquals(uri, Covers.uri(context, "al-2", 300))
        assertNull(Covers.uri(context, null))
        assertEquals("content://media/external/audio/albumart/7", Covers.uri(context, "content://media/external/audio/albumart/7").toString())
    }
}
