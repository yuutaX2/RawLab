package com.amano.rawlab

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Named edit presets (v0.8). A preset is a whole [EditParams]
 * value - crop and rotation included - stored by name. The
 * per-photo development settings (colour matrix conversion and
 * GainMap lens correction ON/OFF) are NOT part of a preset:
 * they live outside EditParams on purpose, because flipping
 * them re-develops the base image instead of re-running the
 * pixel edits.
 *
 * Built-in presets are constants below and cannot be deleted.
 * User presets are kept as JSON in SharedPreferences; each one
 * embeds the EditParams JSON text, so a preset saved by an
 * older version keeps loading as EditParams gains new fields
 * (EditParams.fromJson defaults whatever is missing).
 */
data class NamedPreset(
    val name: String,
    val params: EditParams,
    val builtin: Boolean
)

private const val PRESETS_PREFS_NAME = "rawlab_presets"
private const val USER_PRESETS_KEY = "user_presets"

/**
 * Built-in presets. Every value stays inside the slider ranges
 * of EditParams, and each one only uses effects the existing
 * pipeline already implements:
 * - モノクロ relies on saturation -100 making the saturation
 *   stage's amount exactly 0 (every channel collapses to the
 *   luminance), with vibrance 0 and all grading saturations 0
 *   so nothing downstream can reintroduce colour. The HSL
 *   mixer is multiplicative on saturation, so it cannot bring
 *   colour back either.
 * - 夕景 warms the white balance and uses colour grading to
 *   push the shadows slightly blue while the highlights get a
 *   weak warm tint.
 */
val BUILTIN_PRESETS: List<NamedPreset> = listOf(
    NamedPreset(
        "鮮やか",
        EditParams(
            contrast = 25f,
            highlights = -10f,
            shadows = 10f,
            whites = 10f,
            blacks = -10f,
            saturation = 35f,
            vibrance = 20f
        ),
        builtin = true
    ),
    NamedPreset(
        "ソフト",
        EditParams(
            contrast = -25f,
            highlights = -20f,
            shadows = 35f,
            whites = -15f,
            blacks = 15f,
            saturation = -10f
        ),
        builtin = true
    ),
    NamedPreset(
        "モノクロ",
        EditParams(
            contrast = 15f,
            whites = 10f,
            blacks = -10f,
            saturation = -100f
        ),
        builtin = true
    ),
    NamedPreset(
        "夕景",
        EditParams(
            highlights = -20f,
            shadows = 10f,
            temperature = 35f,
            tint = 10f,
            saturation = 15f,
            vibrance = 20f,
            gradeShadowHue = 230f,
            gradeShadowSat = 25f,
            gradeHighHue = 40f,
            gradeHighSat = 20f
        ),
        builtin = true
    )
)

/**
 * Loads the user-saved presets. A damaged store (bad JSON, a
 * broken entry) degrades to fewer / no presets instead of
 * failing: entries without a usable name are skipped, and the
 * params of a broken entry fall back to EditParams defaults
 * through EditParams.fromJson.
 */
fun loadUserPresets(context: Context): List<NamedPreset> {
    val prefs = context.getSharedPreferences(
        PRESETS_PREFS_NAME, Context.MODE_PRIVATE
    )
    val text = prefs.getString(USER_PRESETS_KEY, null) ?: return emptyList()
    return try {
        val arr = JSONArray(text)
        val out = ArrayList<NamedPreset>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val name = obj.optString("name", "")
            if (name.isEmpty()) continue
            val paramsText = obj.optJSONObject("params")?.toString()
            out.add(
                NamedPreset(
                    name = name,
                    params = EditParams.fromJson(paramsText),
                    builtin = false
                )
            )
        }
        out
    } catch (e: Exception) {
        emptyList()
    }
}

/** Stores the user presets, replacing the previous list. */
fun storeUserPresets(context: Context, presets: List<NamedPreset>) {
    val arr = JSONArray()
    for (preset in presets) {
        if (preset.builtin) continue
        val obj = JSONObject()
        obj.put("name", preset.name)
        obj.put("params", JSONObject(preset.params.toJson()))
        arr.put(obj)
    }
    val prefs = context.getSharedPreferences(
        PRESETS_PREFS_NAME, Context.MODE_PRIVATE
    )
    prefs.edit().putString(USER_PRESETS_KEY, arr.toString()).apply()
}

/**
 * Saves [params] as a user preset called [name]. A user preset
 * with the same name is overwritten in place; a name that only
 * matches a built-in preset is allowed (the two lists are shown
 * separately, and built-ins can never be overwritten). Returns
 * the updated user preset list.
 */
fun saveUserPreset(
    context: Context,
    name: String,
    params: EditParams
): List<NamedPreset> {
    val current = loadUserPresets(context)
    val next = ArrayList<NamedPreset>()
    var replaced = false
    for (preset in current) {
        if (preset.name == name) {
            next.add(NamedPreset(name, params, builtin = false))
            replaced = true
        } else {
            next.add(preset)
        }
    }
    if (!replaced) {
        next.add(NamedPreset(name, params, builtin = false))
    }
    storeUserPresets(context, next)
    return next
}

/** Deletes the user preset called [name]; returns the new list. */
fun deleteUserPreset(context: Context, name: String): List<NamedPreset> {
    val next = loadUserPresets(context).filter { it.name != name }
    storeUserPresets(context, next)
    return next
}
