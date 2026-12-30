package dev.tgprep

import android.content.SharedPreferences
import android.net.Uri
import android.opengl.GLES30
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.edit
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

data class HlgTone(val white: Int = 55, val knee: Int = 55)

private const val SELECTED = "hlg.preset"

enum class Preset(val label: Int, val defaults: HlgTone) {
    Soft(R.string.tone_soft, HlgTone()),
    Classic(R.string.tone_classic, HlgTone(62, 55)),
    Bright(R.string.tone_bright, HlgTone(75, 65));

    fun load(prefs: SharedPreferences) = HlgTone(
        prefs.getInt("hlg.$name.white", defaults.white),
        prefs.getInt("hlg.$name.knee", defaults.knee),
    )

    companion object {
        fun selected(prefs: SharedPreferences) = entries.firstOrNull { it.name == prefs.getString(SELECTED, null) } ?: Soft
    }
}

@Composable
fun ToneEditor(uri: Uri, info: SourceInfo, prefs: SharedPreferences, dismiss: () -> Unit, apply: (ImageBitmap?) -> Unit) {
    var selected by remember { mutableStateOf(Preset.selected(prefs)) }
    var settings by remember { mutableStateOf(Preset.entries.associateWith { it.load(prefs) }) }
    val tone = settings.getValue(selected)
    val latest by rememberUpdatedState(tone)
    var preview by remember { mutableStateOf<Pair<HlgTone, ImageBitmap>?>(null) }
    var failed by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val optimizer = remember { Optimizer(context, uri) }
    DisposableEffect(optimizer) { onDispose { optimizer.cancelled = true } }
    LaunchedEffect(optimizer) {
        try {
            // EGL must stay on one thread even while waiting for the next slider change.
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
                withContext(worker) {
                    renderPreview(optimizer, info, { latest }) { value, image -> preview = value to image }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("HLG preview: $e")
            failed = true
        }
    }

    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
                    Spacer(Modifier.weight(1f))
                    Button(onClick = {
                        prefs.edit {
                            putString(SELECTED, selected.name)
                            settings.forEach { (preset, value) ->
                                putInt("hlg.${preset.name}.white", value.white)
                                putInt("hlg.${preset.name}.knee", value.knee)
                            }
                        }
                        apply(preview?.takeIf { it.first == tone }?.second)
                    }) { Text(stringResource(android.R.string.ok)) }
                }
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    val image = preview?.second
                    when {
                        failed -> Text(stringResource(R.string.tone_unavailable))
                        image != null -> Image(image, stringResource(R.string.video_preview), Modifier.fillMaxSize())
                        else -> CircularProgressIndicator()
                    }
                }
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Preset.entries.forEach { preset ->
                            FilterChip(selected == preset, { selected = preset }, { Text(stringResource(preset.label)) })
                        }
                    }
                    ToneSlider(R.string.tone_white, tone.white, 35..90) { settings = settings + (selected to tone.copy(white = it)) }
                    ToneSlider(R.string.tone_knee, tone.knee, 25..85) { settings = settings + (selected to tone.copy(knee = it)) }
                    TextButton(onClick = { settings = settings + (selected to selected.defaults) }) {
                        Text(stringResource(R.string.tone_reset))
                    }
                }
            }
        }
    }
}

@Composable
private fun ToneSlider(label: Int, value: Int, range: IntRange, update: (Int) -> Unit) {
    Row {
        Text(stringResource(label), Modifier.weight(1f))
        Text("$value%")
    }
    val state = rememberSliderState(value.toFloat(), 0, range.first.toFloat()..range.last.toFloat())
    SideEffect { state.value = value.toFloat() }
    Slider(state = state, onValueChange = { update(it.roundToInt()) }, onValueChangeFinished = {})
}

private suspend fun renderPreview(optimizer: Optimizer, info: SourceInfo, tone: () -> HlgTone, show: (HlgTone, ImageBitmap) -> Unit) {
    val plan = optimizer.plan(info)
    val scale = minOf(1f, 720f / max(plan.width, plan.height))
    val w = (plan.width * scale).roundToInt().coerceAtLeast(1)
    val h = (plan.height * scale).roundToInt().coerceAtLeast(1)
    val egl = EglCore(null, w, h)
    try {
        val frame = YuvTextures()
        val color = optimizer.firstFrame(info, frame)
        check(color.transfer == Transfer.HLG)
        // glReadPixels starts at the bottom, so invert the quad for bitmap row order.
        val renderer = Renderer(color, info.rotation, info.width, info.height, w, h, readback = true)
        val pixels = ByteBuffer.allocateDirect(w * h * 4)
        snapshotFlow(tone).conflate().collect { value ->
            renderer.draw(frame, value)
            pixels.clear()
            GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
            renderer.checkError()
            val bitmap = createBitmap(w, h)
            bitmap.copyPixelsFromBuffer(pixels)
            show(value, bitmap.asImageBitmap())
        }
    } finally {
        // The unshared context owns all preview textures and the shader program.
        egl.release()
    }
}
