package dev.tgprep

import android.graphics.Bitmap
import android.net.Uri
import android.opengl.GLES30
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

private data class ViewRequest(val index: Int, val grade: Grade, val clipping: Boolean, val histogram: Boolean)
private data class Picture(val image: ImageBitmap, val bins: IntArray?, val clean: ImageBitmap)

@Composable
fun ColumnScope.FramePreview(
    uri: Uri, info: SourceInfo, grade: Grade, full: Boolean, toggleFull: () -> Unit,
    clipping: Boolean, histogram: Boolean, onPreview: (Grade, ImageBitmap) -> Unit,
) {
    val context = LocalContext.current
    val optimizer = remember(uri) { Optimizer(context, uri) }
    val positions = remember(info) {
        if (info.durationUs > 0) listOf(5, 25, 50, 75, 95) else listOf(0)
    }
    var index by remember { mutableIntStateOf(0) }
    var before by remember { mutableStateOf(false) }
    val request by rememberUpdatedState(ViewRequest(index, if (before) Grade() else grade, clipping, histogram))
    val publish by rememberUpdatedState(onPreview)
    val thumbnails = remember { mutableStateMapOf<Int, ImageBitmap>() }
    var picture by remember { mutableStateOf<Picture?>(null) }
    var error by remember { mutableStateOf(false) }

    DisposableEffect(optimizer) { onDispose { optimizer.cancelled = true } }
    LaunchedEffect(optimizer) {
        try {
            // EGL must stay on one thread, including across suspensions between slider updates.
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
                withContext(worker) {
                    renderFrames(optimizer, info, positions, { request }, { i, image -> thumbnails[i] = image }) { view, result ->
                        picture = result
                        publish(view.grade, result.clean)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Preview: $e")
            error = true
        }
    }

    fun select(i: Int) {
        if (i in thumbnails && index != i) {
            index = i
            picture = null
        }
    }

    Box(
        Modifier.fillMaxWidth().weight(1f)
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { toggleFull() },
                    onPress = {
                        try {
                            before = true
                            tryAwaitRelease()
                        } finally {
                            before = false
                        }
                    },
                )
            }
            .pointerInput(Unit) {
                var drag = 0f
                detectHorizontalDragGestures(
                    onDragStart = { drag = 0f },
                    onDragEnd = {
                        if (abs(drag) > 36.dp.toPx()) {
                            val available = thumbnails.keys.sorted()
                            val next = available.indexOf(index) + if (drag < 0) 1 else -1
                            available.getOrNull(next)?.let(::select)
                        }
                    },
                ) { _, dx -> drag += dx }
            },
        contentAlignment = Alignment.Center,
    ) {
        val image = picture?.image ?: thumbnails[index]
        when {
            image != null -> Image(image, stringResource(R.string.video_preview), Modifier.fillMaxSize())
            error -> Text(stringResource(R.string.tone_unavailable))
            else -> CircularProgressIndicator()
        }
        if (before) Surface(Modifier.align(Alignment.TopCenter)) { Text(stringResource(R.string.before)) }
        picture?.bins?.let { bins ->
            Canvas(Modifier.align(Alignment.BottomEnd).size(144.dp, 64.dp)) {
                drawRect(Color.Black.copy(alpha = 0.6f))
                val peak = bins.max().coerceAtLeast(1)
                val step = size.width / bins.size
                bins.forEachIndexed { i, count ->
                    val x = (i + 0.5f) * step
                    drawLine(Color.White, Offset(x, size.height), Offset(x, size.height * (1f - count.toFloat() / peak)), step)
                }
            }
        }
    }
    if (!full) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            positions.forEachIndexed { i, percent ->
                val outline = if (i == index) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.small) else Modifier
                Surface(
                    onClick = { select(i) }, enabled = i in thumbnails, shape = MaterialTheme.shapes.small,
                    modifier = Modifier.weight(1f).height(54.dp).then(outline),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        val frame = thumbnails[i]
                        if (frame != null) Image(frame, "$percent%", Modifier.fillMaxSize().padding(3.dp))
                        else Text("$percent%")
                    }
                }
            }
        }
    }
}

private suspend fun renderFrames(
    optimizer: Optimizer, info: SourceInfo, positions: List<Int>, request: () -> ViewRequest,
    thumb: (Int, ImageBitmap) -> Unit, show: (ViewRequest, Picture) -> Unit,
) {
    val plan = info.plan()
    val scale = minOf(1f, 720f / max(plan.width, plan.height))
    val w = (plan.width * scale).roundToInt().coerceAtLeast(1)
    val h = (plan.height * scale).roundToInt().coerceAtLeast(1)
    val egl = EglCore(null, w, h)
    try {
        val frames = mutableMapOf<Int, Pair<YuvTextures, Renderer>>()
        val pixels = ByteBuffer.allocateDirect(w * h * 4)
        fun draw(index: Int, grade: Grade, divisor: Int): Bitmap {
            val (frame, renderer) = frames.getValue(index)
            val width = (w / divisor).coerceAtLeast(1)
            val height = (h / divisor).coerceAtLeast(1)
            renderer.draw(frame, grade, width, height)
            pixels.clear()
            GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
            renderer.checkError()
            return createBitmap(width, height).apply { copyPixelsFromBuffer(pixels) }
        }

        // Both coroutines use the same EGL thread. Decoder polling yields to preview requests.
        coroutineScope {
            val renderers = mutableMapOf<ColorSetup, Renderer>()
            var loaded by mutableIntStateOf(0)
            launch {
                for ((i, percent) in positions.withIndex()) {
                    ensureActive()
                    val frame = YuvTextures()
                    val target = (info.durationUs * percent / 100 - 500_000L / plan.fps).coerceAtLeast(0L)
                    val color = try {
                        optimizer.previewFrame(info, frame, target)
                    } catch (e: Exception) {
                        ensureActive()
                        if (frames.isNotEmpty()) {
                            Log.w("Skipping preview at $percent%: $e")
                            frame.release()
                            continue
                        }
                        if (target == 0L) throw e
                        optimizer.previewFrame(info, frame, 0)
                    }
                    val renderer = renderers.getOrPut(color) {
                        Renderer(color, info.rotation, frame.width, frame.height, w, h, readback = true)
                    }
                    frames[i] = frame to renderer
                    thumb(i, draw(i, request().grade, 5).asImageBitmap())
                    loaded++
                }
            }
            snapshotFlow { request() to loaded }.collectLatest { (view, count) ->
                if (count == 0) return@collectLatest
                show(view, analyze(draw(view.index, view.grade, 1), view))
                // Give the large preview priority while a slider is moving.
                delay(80)
                for (i in frames.keys.toList()) {
                    yield()
                    thumb(i, draw(i, view.grade, 5).asImageBitmap())
                }
            }
        }
    } finally {
        egl.release()
    }
}

// Analysis is applied only to the preview bitmap, never to the encoder surface.
private fun analyze(bitmap: Bitmap, view: ViewRequest): Picture {
    val clean = bitmap.asImageBitmap()
    val bins = if (view.histogram) IntArray(64) else null
    if (bins != null || view.clipping) {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        pixels.forEachIndexed { i, rgb ->
            val y = (54 * (rgb shr 16 and 255) + 183 * (rgb shr 8 and 255) + 19 * (rgb and 255)) shr 8
            if (bins != null) bins[y / 4]++
            if (view.clipping) {
                if (y >= 253) pixels[i] = android.graphics.Color.RED
                if (y <= 2) pixels[i] = android.graphics.Color.BLUE
            }
        }
        if (view.clipping) {
            val overlay = createBitmap(bitmap.width, bitmap.height)
            overlay.setPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return Picture(overlay.asImageBitmap(), bins, clean)
        }
    }
    return Picture(clean, bins, clean)
}
