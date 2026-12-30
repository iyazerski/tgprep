package dev.tgprep

import android.content.SharedPreferences
import android.net.Uri
import android.text.format.Formatter
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.math.roundToInt

@Composable
fun ToneEditor(uri: Uri, info: SourceInfo, prefs: SharedPreferences, dismiss: () -> Unit, apply: (ImageBitmap?) -> Unit) {
    val original = remember { Appearance.load(prefs) }
    var draft by remember { mutableStateOf(original) }
    var preview by remember { mutableStateOf<Pair<Grade, ImageBitmap>?>(null) }
    var section by remember { mutableIntStateOf(R.string.light) }
    var full by remember { mutableStateOf(false) }
    var clipping by remember { mutableStateOf(false) }
    var histogram by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    val grade = draft.grade

    Dialog(onDismissRequest = { if (full) full = false else dismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(horizontal = 12.dp)) {
                if (!full) Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
                    Text(stringResource(R.string.compare_hint), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                    Button(onClick = {
                        draft.save(prefs)
                        apply(preview?.takeIf { it.first == grade }?.second)
                    }) { Text(stringResource(android.R.string.ok)) }
                }
                FramePreview(uri, info, grade, full, { full = !full }, clipping, histogram) { value, image ->
                    preview = value to image
                }
                if (!full) Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    ChipRow {
                        draft.grades.keys.forEach { id ->
                            FilterChip(draft.selected == id, { draft = draft.copy(selected = id) }, { Text(presetLabel(id)) })
                        }
                    }
                    ChipRow {
                        listOf(R.string.light, R.string.color, R.string.advanced).forEach { label ->
                            FilterChip(section == label, { section = label }, { Text(stringResource(label)) })
                        }
                    }
                    Control.entries.filter { control ->
                        control.section == section && (info.transfer == Transfer.HLG || control !in listOf(Control.White, Control.Knee))
                    }.forEach { control ->
                        key(control) {
                            Adjustment(control, grade[control], draft.defaults[control]) { draft = draft.update(draft.grade.change(control, it)) }
                        }
                    }
                    ChipRow {
                        FilterChip(clipping, { clipping = !clipping }, { Text(stringResource(R.string.clipping)) })
                        FilterChip(histogram, { histogram = !histogram }, { Text(stringResource(R.string.histogram)) })
                    }
                    if (clipping) Text(stringResource(R.string.clip_hint), style = MaterialTheme.typography.bodySmall)
                    ChipRow {
                        TextButton(onClick = { draft = draft.update(draft.defaults) }) { Text(stringResource(R.string.tone_reset)) }
                        TextButton(onClick = { naming = true }) { Text(stringResource(R.string.save_preset)) }
                        if (draft.selected.startsWith("custom:")) {
                            TextButton(onClick = {
                                draft = Appearance(Preset.Soft.name, draft.grades - draft.selected)
                            }) { Text(stringResource(R.string.delete_preset)) }
                        }
                    }
                }
            }
        }
        if (naming) {
            var name by remember { mutableStateOf("") }
            val id = "custom:${name.trim()}"
            val labels = draft.grades.keys.map { presetLabel(it) }
            AlertDialog(
                onDismissRequest = { naming = false },
                title = { Text(stringResource(R.string.save_preset)) },
                text = { OutlinedTextField(name, { name = it.take(32) }, singleLine = true, label = { Text(stringResource(R.string.preset_name)) }) },
                confirmButton = {
                    TextButton(enabled = name.isNotBlank() && labels.none { it.equals(name.trim(), true) }, onClick = {
                        // Saving a copy shouldn't overwrite the look it was based on.
                        val source = original.grades[draft.selected] ?: grade
                        draft = Appearance(id, draft.update(source).grades + (id to grade))
                        naming = false
                    }) { Text(stringResource(android.R.string.ok)) }
                },
                dismissButton = { TextButton(onClick = { naming = false }) { Text(stringResource(R.string.cancel)) } },
            )
        }
    }
}

@Composable
private fun ChipRow(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp), Alignment.CenterVertically, content)
}

@Composable
private fun Adjustment(control: Control, value: Int, default: Int, update: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(control.label), Modifier.weight(1f))
        Text(when (control) {
            Control.White, Control.Knee -> "$value%"
            Control.Exposure -> "${value / 10f} EV"
            else -> value.toString()
        })
        IconButton(onClick = { update(default) }, enabled = value != default) {
            Symbol(R.drawable.sym_refresh, description = stringResource(R.string.reset_control, stringResource(control.label)))
        }
    }
    val state = rememberSliderState(value.toFloat(), 0, control.range.first.toFloat()..control.range.last.toFloat())
    SideEffect { state.value = value.toFloat() }
    Slider(state = state, onValueChange = { update(it.roundToInt()) }, onValueChangeFinished = {})
}

@Composable
fun QualityEditor(info: SourceInfo, initial: OutputSettings, dismiss: () -> Unit, apply: (OutputSettings) -> Unit) {
    var draft by remember { mutableStateOf(initial) }
    val context = LocalContext.current
    val plan = info.plan(draft)
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.output_quality)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Quality.entries.forEach { quality ->
                    FilterChip(quality == draft.quality, { draft = draft.copy(quality = quality) },
                        { Text(stringResource(quality.label)) }, Modifier.fillMaxWidth())
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.limit_fps), Modifier.weight(1f))
                    Switch(draft.cap30, { draft = draft.copy(cap30 = it) })
                }
                Text("${plan.width} × ${plan.height} · ${plan.fps} fps · ${plan.bitrate / 1000} kb/s")
                if (info.durationUs > 0) {
                    val bytes = ((plan.bitrate.toLong() + info.audioBitrate) * (info.durationUs / 1e6) / 8).toLong()
                    Text(stringResource(R.string.estimated_size, Formatter.formatShortFileSize(context, bytes)))
                }
            }
        },
        confirmButton = { TextButton(onClick = { apply(draft) }) { Text(stringResource(android.R.string.ok)) } },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
