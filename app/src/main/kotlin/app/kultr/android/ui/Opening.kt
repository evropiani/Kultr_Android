package app.kultr.android.ui

import android.animation.ValueAnimator
import android.graphics.drawable.Animatable as MovingDrawable
import android.widget.ImageView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.viewinterop.AndroidView
import app.kultr.android.AppGraph
import app.kultr.android.R
import app.kultr.android.ui.theme.Kultr
import app.kultr.android.ui.theme.LocalReduceMotion
import app.kultr.core.api.AlbumListType
import app.kultr.core.util.t
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.toBitmap
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** The K of the logo as one line, on the icon's own canvas, where it takes up 596 points around (512, 512). The same as in drawable/opening.xml. */
private const val K_LINE =
    "M257.8,693.5L257.8,330.5A81.9,81.9 0,0,1 339.7,248.6A81.9,81.9 0,0,1 421.6,330.5L421.6,397.1A35.9,35.9 0,0,0 482.8,422.5L637.4,267.9" +
        "A75.4,75.4 0,0,1 744.1,267.9A75.4,75.4 0,0,1 744.1,374.5L632,486.6A35.9,35.9 0,0,0 632,537.4L744.1,649.5A75.4,75.4 0,0,1 744.1,756.1" +
        "A75.4,75.4 0,0,1 637.4,756.1L482.8,601.5A35.9,35.9 0,0,0 421.6,626.9L421.6,693.5A81.9,81.9 0,0,1 339.7,775.4A81.9,81.9 0,0,1 257.8,693.5Z"

/** The K in the accent, standing still. */
@Composable
fun KMark(size: Dp, modifier: Modifier = Modifier) {
    val path = remember { PathParser().parsePathString(K_LINE).toPath() }
    val colour = Kultr.colors.accent
    Canvas(modifier.size(size)) {
        val scale = this.size.minDimension / 596
        withTransform({
            scale(scale, scale, pivot = androidx.compose.ui.geometry.Offset.Zero)
            translate(-214f, -214f)
        }) { drawPath(path, colour, style = Stroke(49f, cap = StrokeCap.Round, join = StrokeJoin.Round)) }
    }
}

/** Whether things may move: neither Kultr's own setting nor Android's says no. */
fun mayMove(graph: AppGraph): Boolean = !graph.settings.current.reduceMotion && ValueAnimator.areAnimatorsEnabled()

/** Waits until the opening and the welcome are over: a page that opens now would come up over them. */
suspend fun settled(graph: AppGraph) {
    combine(graph.opening, graph.greeting) { opening, greeting -> !opening && greeting == null }.first { it }
}

/** The opening and the welcome, over everything. */
@Composable
fun OpeningLayer(graph: AppGraph, opening: Boolean, greeting: String?) {
    // Keeps the name while it fades out.
    var name by remember { mutableStateOf("") }
    if (greeting != null) name = greeting
    AnimatedVisibility(visible = greeting != null, enter = fadeIn(tween(200)), exit = fadeOut(tween(350))) {
        Greeting(graph, name) { graph.greeting.value = null }
    }
    if (opening) Opening { graph.opening.value = false }
}

/**
 * What a fresh start of Kultr opens with: a line that draws the K, rests a
 * moment and makes way for the app, 1.5 seconds in all. A tap skips it. Not
 * shown when Kultr comes back from the background, nor with Reduce motion.
 *
 * Android's render thread draws the line, so it stays smooth while Kultr is
 * busy starting.
 */
@Composable
private fun Opening(onDone: () -> Unit) {
    val done by rememberUpdatedState(onDone)
    val leaving = remember { Animatable(0f) }
    var over by remember { mutableStateOf(false) }
    var line by remember { mutableStateOf<ImageView?>(null) }
    LaunchedEffect(line) {
        val drawing = line?.drawable as? MovingDrawable ?: return@LaunchedEffect
        // Once it is on the screen.
        withFrameNanos { }
        withFrameNanos { }
        drawing.start()
        delay(DRAW_MS + REST_MS)
        over = true
    }
    LaunchedEffect(over) {
        if (!over) return@LaunchedEffect
        leaving.animateTo(1f, tween(LEAVE_MS, easing = FastOutLinearInEasing))
        done()
    }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                alpha = 1 - leaving.value
                scaleX = 1 + 0.12f * leaving.value
                scaleY = scaleX
            }
            .background(Kultr.colors.background)
            .then(if (over) Modifier else Modifier.pointerInput(Unit) { detectTapGestures { over = true } })
            .clearAndSetSemantics { },
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(
            factory = { context -> ImageView(context).apply { setImageResource(R.drawable.opening) } },
            update = { line = it },
            modifier = Modifier.size(min(220.dp, min(maxWidth, maxHeight) * 0.4f)),
        )
    }
}

private const val DRAW_MS = 950L
private const val REST_MS = 350L
private const val LEAVE_MS = 200

/** "Welcome, Mia", with covers from the library that was just opened. */
@Composable
private fun Greeting(graph: AppGraph, name: String, onDone: () -> Unit) {
    val still = LocalReduceMotion.current
    val context = LocalContext.current
    val done by rememberUpdatedState(onDone)
    var covers by remember { mutableStateOf(emptyList<ImageBitmap>()) }
    var shown by remember { mutableStateOf(false) }
    var named by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        named = true
        val began = System.nanoTime()
        covers = loadCovers(graph, context)
        // One frame without them, so they fade in rather than being there.
        withFrameNanos { }
        withFrameNanos { }
        shown = true
        val left = MOST_MS - (System.nanoTime() - began) / 1_000_000
        delay(left.coerceIn(0, STAY_MS))
        done()
    }
    val text by animateFloatAsState(if (named) 1f else 0f, if (still) snap() else tween(500, easing = LinearOutSlowInEasing), label = "name")
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Kultr.colors.background)
            .clickable(remember { MutableInteractionSource() }, indication = null, onClickLabel = t("Continue"), onClick = done)
            .systemBarsPadding(),
        contentAlignment = Alignment.Center,
    ) {
        val width = min(maxWidth - 48.dp, 460.dp)
        val side = (width - GAP * (ROW - 1)) / ROW
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(28.dp)) {
            // Its room is there from the start, so the name doesn't jump. It goes to
            // the middle when there is nothing to show.
            val room by animateDpAsState(if (shown && covers.isEmpty()) 0.dp else side * 2 + GAP, if (still) snap() else tween(350), label = "room")
            Column(
                Modifier.height(room).clearAndSetSemantics { },
                verticalArrangement = Arrangement.spacedBy(GAP, Alignment.Bottom),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                covers.chunked(ROW).forEachIndexed { row, images ->
                    Row(horizontalArrangement = Arrangement.spacedBy(GAP)) {
                        images.forEachIndexed { column, image ->
                            val part by animateFloatAsState(
                                if (shown) 1f else 0f,
                                if (still) snap() else tween(500, delayMillis = (row * ROW + column) * 70, easing = LinearOutSlowInEasing),
                                label = "cover",
                            )
                            Image(
                                image,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(side)
                                    .graphicsLayer {
                                        alpha = part
                                        scaleX = 0.86f + 0.14f * part
                                        scaleY = scaleX
                                    }
                                    .clip(RoundedCornerShape(Kultr.radii.xs)),
                            )
                        }
                    }
                }
            }
            Text(
                t("Welcome, %@", name),
                style = MaterialTheme.typography.headlineLarge,
                color = Kultr.colors.ink,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).graphicsLayer {
                    alpha = text
                    translationY = (1 - text) * 10.dp.toPx()
                },
            )
        }
    }
}

/** Two full rows of covers or one, never a row with gaps. Fewer than a row stand in the middle. */
private suspend fun loadCovers(graph: AppGraph, context: android.content.Context): List<ImageBitmap> {
    val client = graph.auth.client.value ?: return emptyList()
    val arrived = java.util.concurrent.ConcurrentSkipListMap<Int, ImageBitmap>()
    // A slow server doesn't keep anybody waiting.
    withTimeoutOrNull(PATIENCE_MS) {
        val albums = runCatching { client.getAlbumList2(AlbumListType.RANDOM, size = ROW * 4) }.getOrNull().orEmpty()
        val urls = albums.mapNotNull { client.coverArtUrl(it.coverArt, 400) }.take(ROW * 2)
        coroutineScope {
            urls.mapIndexed { index, url ->
                async {
                    val request = ImageRequest.Builder(context).data(url).size(400).build()
                    val image = (SingletonImageLoader.get(context).execute(request) as? SuccessResult)?.image
                    if (image != null) arrived[index] = image.toBitmap().asImageBitmap()
                }
            }.awaitAll()
        }
    }
    return arrived.values.toList().let { if (it.size < ROW) it else it.take(it.size / ROW * ROW) }
}

private const val ROW = 4
private val GAP = 10.dp

/** Long enough to read and to see the covers arrive; a tap is faster. */
private const val STAY_MS = 2_600L
private const val MOST_MS = 4_500L
private const val PATIENCE_MS = 2_500L
