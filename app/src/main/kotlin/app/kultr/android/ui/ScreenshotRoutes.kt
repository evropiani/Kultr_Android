package app.kultr.android.ui

import app.kultr.android.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Debug builds only: the CI screenshots (.github/screenshots/run.sh) open a
 * page by its route, or "player" for the full player. Release builds ignore it.
 */
object ScreenshotRoutes {
    private val latest = MutableStateFlow<Pair<Long, String>?>(null)
    val requests: StateFlow<Pair<Long, String>?> = latest

    fun open(route: String) {
        if (BuildConfig.DEBUG) latest.value = System.nanoTime() to route
    }
}
