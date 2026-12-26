package app.kultr.android.connect

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.kultr.android.KultrActivity
import app.kultr.android.KultrApp
import app.kultr.android.R
import app.kultr.core.util.t

/**
 * Keeps Kultr awake while a shared device gets its music straight from this
 * phone (Konnekt): without it, Android would put Kultr to sleep a moment
 * after another app is opened, and the music there would stop after the song.
 */
class SharingService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val name = KultrApp.graph.devices.state.value.visits.firstOrNull { it.serving }?.peer?.name
        val started = runCatching {
            ServiceCompat.startForeground(this, ID, notification(name.orEmpty()), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        }.isSuccess
        running = this
        if (name == null || !started) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = null
    }

    private fun notification(name: String): Notification = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_stat_kultr)
        .setContentTitle(t("Konnekt"))
        .setContentText(t("%@ is playing music from this phone.", name))
        .setOngoing(true)
        .setContentIntent(
            PendingIntent.getActivity(this, 1, Intent(this, KultrActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE),
        )
        .build()

    companion object {
        const val CHANNEL = "konnekt"
        private const val ID = 41

        /** Only possible while Kultr is on screen, or just was. */
        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, SharingService::class.java)) }
                .onFailure { Log.i("Kultr", "Can't stay awake for sharing", it) }
        }

        /** One that is only just starting stops by itself when nobody gets music from here any more. */
        fun stop() {
            running?.stopSelf()
        }

        private var running: SharingService? = null
    }
}
