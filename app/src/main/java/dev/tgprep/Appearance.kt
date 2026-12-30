package dev.tgprep

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.core.content.edit

enum class Control(val label: Int, val section: Int, val range: IntRange = -100..100, val neutral: Int = 0) {
    Exposure(R.string.exposure, R.string.light, -20..20),
    Contrast(R.string.contrast, R.string.light),
    Highlights(R.string.highlights, R.string.light),
    Shadows(R.string.shadows, R.string.light),
    BlackPoint(R.string.black_point, R.string.light),
    Temperature(R.string.temperature, R.string.color),
    Tint(R.string.tint, R.string.color),
    Saturation(R.string.saturation, R.string.color),
    Vibrance(R.string.vibrance, R.string.color),
    Sharpness(R.string.sharpness, R.string.advanced, 0..100),
    White(R.string.tone_white, R.string.advanced, 35..90, 55),
    Knee(R.string.tone_knee, R.string.advanced, 25..85, 55),
}

data class Grade(val values: Map<Control, Int> = emptyMap()) {
    operator fun get(control: Control) = values[control] ?: control.neutral
    fun change(control: Control, value: Int) = Grade(values + (control to value.coerceIn(control.range)))
}

enum class Preset(val label: Int, val defaults: Grade) {
    Soft(R.string.tone_soft, Grade()),
    Classic(R.string.tone_classic, Grade(mapOf(Control.White to 62))),
    Bright(R.string.tone_bright, Grade(mapOf(Control.White to 75, Control.Knee to 65))),
    Natural(R.string.natural, Grade(mapOf(Control.White to 60, Control.Vibrance to 6))),
    Vivid(R.string.vivid, Grade(mapOf(Control.Contrast to 18, Control.Vibrance to 35, Control.Saturation to 10))),
    Cinematic(R.string.cinematic, Grade(mapOf(Control.Contrast to 22, Control.Highlights to -25, Control.Saturation to -14))),
    Portrait(R.string.portrait, Grade(mapOf(Control.Temperature to 12, Control.Shadows to 18, Control.Contrast to -10))),
    Night(R.string.night, Grade(mapOf(Control.Shadows to 40, Control.Highlights to -30, Control.Exposure to 2))),
}

@Composable
fun presetLabel(id: String): String {
    val preset = Preset.entries.firstOrNull { it.name == id }
    return if (preset == null) id.removePrefix("custom:") else stringResource(preset.label)
}

data class Appearance(val selected: String, val grades: Map<String, Grade>) {
    val grade get() = grades.getValue(selected)
    val defaults get() = Preset.entries.firstOrNull { it.name == selected }?.defaults ?: Grade()
    fun update(value: Grade) = copy(grades = grades + (selected to value))

    fun save(prefs: SharedPreferences) = prefs.edit {
        putString("hlg.preset", selected)
        val custom = grades.keys.filter { it.startsWith("custom:") }.toSet()
        for (removed in prefs.getStringSet("customPresets", emptySet()).orEmpty() - custom) {
            Control.entries.forEach { remove(key(removed, it)) }
        }
        putStringSet("customPresets", custom)
        grades.forEach { (id, grade) ->
            Control.entries.forEach { putInt(key(id, it), grade[it]) }
        }
    }

    companion object {
        private fun key(id: String, control: Control) = "hlg.$id.${control.name.lowercase()}"

        fun load(prefs: SharedPreferences): Appearance {
            val presets = Preset.entries.associate { it.name to it.defaults } +
                prefs.getStringSet("customPresets", emptySet()).orEmpty().sorted().associateWith { Grade() }
            val selected = prefs.getString("hlg.preset", null)?.takeIf { it in presets } ?: Preset.Soft.name
            return Appearance(selected, presets.mapValues { (id, defaults) ->
                Grade(Control.entries.associateWith { prefs.getInt(key(id, it), defaults[it]).coerceIn(it.range) })
            })
        }
    }
}

enum class Quality(val label: Int, val bitsPerPixel: Float) {
    Compact(R.string.compact, 0.08f),
    Balanced(R.string.balanced, 0.13f),
    High(R.string.high, 0.18f),
    Maximum(R.string.maximum, 0.26f),
}

data class OutputSettings(val quality: Quality = Quality.High, val cap30: Boolean = false) {
    fun save(prefs: SharedPreferences) = prefs.edit {
        putString("quality", quality.name)
        putBoolean("cap30", cap30)
    }

    companion object {
        fun load(prefs: SharedPreferences) = OutputSettings(
            Quality.entries.firstOrNull { it.name == prefs.getString("quality", null) } ?: Quality.High,
            prefs.getBoolean("cap30", false),
        )
    }
}
