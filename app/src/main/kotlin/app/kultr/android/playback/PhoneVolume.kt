package app.kultr.android.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import androidx.core.content.ContextCompat
import app.kultr.android.AppGraph
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The phone's own volume for music, 0 to 100: what its volume keys change,
 * and what another device changes over Konnekt. A phone whose volume is fixed
 * (some in cars, and tablets on a dock) gets Kultr's own instead.
 */
class PhoneVolume(private val graph: AppGraph) {
    private val audio = graph.app.getSystemService(AudioManager::class.java)
    private val fixed = audio.isVolumeFixed
    private val steps = max(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
    private val phone = MutableStateFlow(read())

    val percent: StateFlow<Int> = combine(phone, graph.hub.volume) { phone, kultr -> if (fixed) kultr else phone }
        .stateIn(graph.scope, SharingStarted.Eagerly, if (fixed) graph.hub.volume.value else phone.value)

    /** What was asked for last, and the step that made it: 40 stays 40 on a phone with 15 steps. */
    private var asked: Pair<Int, Int>? = null

    init {
        val changes = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                phone.value = read()
            }
        }
        // Not in the SDK by name, but every Android sends it, for the keys as well.
        if (!fixed) ContextCompat.registerReceiver(graph.app, changes, IntentFilter("android.media.VOLUME_CHANGED_ACTION"), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun step() = audio.getStreamVolume(AudioManager.STREAM_MUSIC)

    private fun read(): Int {
        val step = step()
        return asked?.takeIf { it.second == step }?.first ?: (step * 100f / steps).roundToInt()
    }

    fun set(percent: Int) {
        val wanted = percent.coerceIn(0, 100)
        if (fixed) return graph.hub.setVolume(wanted)
        val step = (wanted * steps / 100f).roundToInt().coerceAtLeast(if (wanted > 0) 1 else 0)
        // Refused while "Do not disturb" keeps the music quiet.
        runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, step, 0) }
        if (step() == step) asked = wanted to step
        phone.value = read()
    }
}
