package app.kultr.android.playback

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.media3.session.MediaSession

/**
 * The playback service has to be open to other apps, or the car, the watch
 * and the assistant couldn't find it. But then every app can connect. Media3
 * tells which ones the person or the system trusts with media (System UI,
 * Bluetooth, apps with notification access, Kultr itself); the few below are
 * let in as well when they came with the phone. Nobody else learns what is in
 * the library or what plays.
 */
internal object Visitors {
    private val welcome = setOf(
        // Android Auto, the assistant and Wear OS. Also under <queries> in the manifest.
        "com.google.android.projection.gearhead",
        "com.google.android.googlequicksearchbox",
        "com.google.android.wearable.app",
    )

    fun isWelcome(context: Context, controller: MediaSession.ControllerInfo): Boolean {
        if (controller.isTrusted) return true
        // The name counts only when Android says that the app behind it carries it.
        if (controller.packageName !in welcome || !controller.isPackageNameVerified) return false
        val app = runCatching { context.packageManager.getApplicationInfo(controller.packageName, 0) }.getOrNull() ?: return false
        return app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
    }

    /**
     * Android 8 doesn't say who presses the buttons. Whoever it is got the
     * session from the system, which only gives it to apps it trusts.
     */
    fun isNameless(controller: MediaSession.ControllerInfo): Boolean =
        controller.packageName == MediaSession.ControllerInfo.LEGACY_CONTROLLER_PACKAGE_NAME && controller.uid < 0
}
