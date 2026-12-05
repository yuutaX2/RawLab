package com.amano.rawlab

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Size
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val PREFS_NAME = "rawlab_edits"
private const val EXPORT_PREFS_NAME = "rawlab_export"
private const val LIBRARY_PREFS_NAME = "rawlab_library"
private const val WORK_MAX_DIM = 2048
/** Maximum number of entries in the recent-photos list (v0.8). */
private const val RECENT_MAX = 30
/** Maximum number of snapshots in the undo history (v0.8). */
private const val HISTORY_MAX = 50

private data class LoadedImage(
    val base: Bitmap,
    val previewMode: Boolean,
    val infoText: String,
    // Original file bytes, kept so export can re-develop /
    // re-decode at full resolution and copy EXIF from the source.
    val bytes: ByteArray,
    // Parsed DNG info when the source is a DNG, else null.
    val dngInfo: DngInfo?,
    // EXIF orientation of a regular (non-DNG) source file;
    // ORIENTATION_NORMAL when there is none.
    val exifOrientation: Int,
    // Full-resolution source size AFTER orientation is applied.
    // For a preview-mode DNG this is the embedded preview's size,
    // which is the export ceiling for that file.
    val fullWidth: Int,
    val fullHeight: Int,
    val fileName: String,
    // Shooting information for the info dialog (v0.9.1); null
    // when the file carries no EXIF at all.
    val exif: PhotoExif? = null
) {
    // ByteArray in a data class gets reference equality from the
    // generated equals; LoadedImage instances are never compared,
    // so the explicit identity equals/hashCode below only exist to
    // make that intent clear and silence the array-in-data-class
    // warning pattern used elsewhere in this project.
    override fun equals(other: Any?): Boolean = this === other

    override fun hashCode(): Int = System.identityHashCode(this)
}

/** Export dialog settings, persisted between sessions. */
private data class ExportSettings(
    val jpeg: Boolean = true,
    val jpegQuality: Int = 95,
    // Long-edge cap in pixels; 0 means "original size".
    val maxLongEdge: Int = 0,
    // 0 = none, 1 = weak, 2 = standard, 3 = strong.
    val sharpen: Int = 0,
    // Export file name pattern (v0.9.2): 0 = base + "_RawLab_" +
    // seq (the original naming), 1 = base name only, 2 = capture
    // date/time + base, 3 = "RawLab_" + date/time + seq.
    val namePattern: Int = 0,
    // PNG bit depth (v0.18): true writes a 16-bit-per-channel PNG
    // through the 16-bit export pipeline. Only meaningful when
    // jpeg is false.
    val pngDepth16: Boolean = false
)

private fun loadExportSettings(context: Context): ExportSettings {
    val prefs = context.getSharedPreferences(EXPORT_PREFS_NAME, Context.MODE_PRIVATE)
    // "format" is "jpeg", "png" or (v0.18) "png16".
    val format = prefs.getString("format", "jpeg")
    return ExportSettings(
        jpeg = format != "png" && format != "png16",
        pngDepth16 = format == "png16",
        jpegQuality = prefs.getInt("quality", 95).coerceIn(10, 100),
        maxLongEdge = prefs.getInt("maxEdge", 0),
        sharpen = prefs.getInt("sharpen", 0).coerceIn(0, 3),
        namePattern = prefs.getInt("namePattern", 0).coerceIn(0, 3)
    )
}

private fun storeExportSettings(context: Context, settings: ExportSettings) {
    val prefs = context.getSharedPreferences(EXPORT_PREFS_NAME, Context.MODE_PRIVATE)
    prefs.edit()
        .putString(
            "format",
            when {
                settings.jpeg -> "jpeg"
                settings.pngDepth16 -> "png16"
                else -> "png"
            }
        )
        .putInt("quality", settings.jpegQuality)
        .putInt("maxEdge", settings.maxLongEdge)
        .putInt("sharpen", settings.sharpen)
        .putInt("namePattern", settings.namePattern)
        .apply()
}

/** Monotonically increasing export counter, for file names. */
private fun nextExportSeq(context: Context): Int {
    val prefs = context.getSharedPreferences(EXPORT_PREFS_NAME, Context.MODE_PRIVATE)
    val next = prefs.getInt("export_seq", 0) + 1
    prefs.edit().putInt("export_seq", next).apply()
    return next
}

/** The seq the NEXT export will use, without consuming it. */
private fun peekExportSeq(context: Context): Int {
    val prefs = context.getSharedPreferences(EXPORT_PREFS_NAME, Context.MODE_PRIVATE)
    return prefs.getInt("export_seq", 0) + 1
}

/**
 * Export file name for the chosen pattern (v0.9.2). The date /
 * time part comes from the photo's EXIF capture time when the
 * file carries one, and falls back to the export moment.
 * Collisions are left to MediaStore, which renames on insert.
 */
private fun buildExportFileName(
    settings: ExportSettings,
    loaded: LoadedImage,
    seq: Int,
    nowMillis: Long
): String {
    val baseName = loaded.fileName.substringBeforeLast('.', loaded.fileName)
        .replace(Regex("[\\\\/:*?\"<>|]"), "_")
        .ifEmpty { "photo" }
    val extension = if (settings.jpeg) "jpg" else "png"
    val seqText = String.format(Locale.US, "%03d", seq)
    fun dateText(): String {
        val raw = loaded.exif?.dateTimeOriginal
        if (raw != null) {
            // "2026:12:04 01:06:37" -> "20261204_010637"
            val cleaned = raw.trim()
                .replace(":", "")
                .replace(" ", "_")
            if (cleaned.length >= 15) return cleaned
        }
        return SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
            .format(Date(nowMillis))
    }
    val stem = when (settings.namePattern) {
        1 -> baseName
        2 -> dateText() + "_" + baseName
        3 -> "RawLab_" + dateText() + "_" + seqText
        else -> baseName + "_RawLab_" + seqText
    }
    return stem + "." + extension
}

/** Normalized crop rectangle (0..1) in post-rotation image space. */
private data class CropRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

private enum class CropDrag { NONE, MOVE, TL, TR, BL, BR }

/**
 * Geometry of a ContentScale.Fit image inside its box (v0.9,
 * shared by the local-adjustment overlay): the displayed
 * image's offset and size in box pixels, with conversions
 * between box pixels and normalized image coordinates.
 * Normalized results are clamped to 0..1, so a drag that
 * leaves the image area pins to its edge.
 */
private class FitGeometry(
    val offX: Float,
    val offY: Float,
    val dispW: Float,
    val dispH: Float
) {
    fun toNormalized(pos: Offset): Pair<Float, Float> = Pair(
        ((pos.x - offX) / dispW).coerceIn(0f, 1f),
        ((pos.y - offY) / dispH).coerceIn(0f, 1f)
    )

    fun toPx(nx: Float, ny: Float): Offset =
        Offset(offX + nx * dispW, offY + ny * dispH)
}

/** Fit geometry for a [bmpW] x [bmpH] bitmap in a box; null when degenerate. */
private fun fitGeometry(
    bmpW: Int,
    bmpH: Int,
    boxW: Float,
    boxH: Float
): FitGeometry? {
    if (bmpW <= 0 || bmpH <= 0 || boxW <= 0f || boxH <= 0f) return null
    val scale = minOf(boxW / bmpW, boxH / bmpH)
    val dispW = bmpW * scale
    val dispH = bmpH * scale
    return FitGeometry((boxW - dispW) / 2f, (boxH - dispH) / 2f, dispW, dispH)
}

/**
 * Slider categories shown in the bottom tool bar (v0.4.1).
 * "自動" and "切り抜き" in the bar are actions, not categories,
 * so they are not part of this enum. CURVE was added in v0.5,
 * HSL and GRADING in v0.6, DETAIL and LENS in v0.7, LOCAL
 * (部分補正) in v0.9.
 */
private enum class EditCategory {
    LIGHT, COLOR, CURVE, HSL, GRADING, DETAIL, LENS, LOCAL
}

/**
 * Edit-history gesture callbacks (v0.8). EditSlider reports
 * the start and end of a committed gesture (a slider drag, or
 * a double-tap reset) through these, so RawLabScreen can push
 * exactly one history snapshot per committed change instead of
 * one per intermediate drag value. They travel through a
 * CompositionLocal so the ~23 EditSlider call sites in the
 * edit panel need no extra arguments; sliders outside the
 * provider's scope (the export dialog's quality slider) see
 * the no-op default and never touch the history.
 */
private class EditGestureCallbacks(
    val onStart: () -> Unit,
    val onEnd: () -> Unit
)

private val LocalEditGesture = staticCompositionLocalOf {
    EditGestureCallbacks({}, {})
}

/**
 * Display names of the 8 HSL mixer bands (v0.6), in the same
 * order as the hslHue / hslSat / hslLum lists in EditParams and
 * the band centers in ImageProcessor.
 */
private val HSL_BAND_NAMES = listOf(
    "レッド", "オレンジ", "イエロー", "グリーン",
    "アクア", "ブルー", "パープル", "マゼンタ"
)

/** Swatch colour of each HSL mixer band, matching its hue. */
private val HSL_BAND_COLORS = listOf(
    Color(0xFFE53935), Color(0xFFFB8C00), Color(0xFFFDD835),
    Color(0xFF43A047), Color(0xFF00ACC1), Color(0xFF1E88E5),
    Color(0xFF8E24AA), Color(0xFFD81B60)
)

/**
 * Moves one corner of [r] by (dnx, dny) in normalized coordinates,
 * with [corner] as the dragged corner and the opposite corner as
 * the anchor. Enforces the minimum size and the image bounds, and
 * when [aspectPx] (pixel width / pixel height) is set, keeps that
 * aspect ratio by adjusting the vertical edge from the width,
 * falling back to the height when the width-driven size overflows.
 */
private fun resizeCropCorner(
    r: CropRect,
    corner: CropDrag,
    dnx: Float,
    dny: Float,
    minW: Float,
    minH: Float,
    aspectPx: Float?,
    imgW: Int,
    imgH: Int
): CropRect {
    val sx = if (corner == CropDrag.TR || corner == CropDrag.BR) 1f else -1f
    val sy = if (corner == CropDrag.BL || corner == CropDrag.BR) 1f else -1f
    val ax = if (sx > 0f) r.left else r.right
    val ay = if (sy > 0f) r.top else r.bottom
    val startX = if (sx > 0f) r.right else r.left
    val startY = if (sy > 0f) r.bottom else r.top
    var px = (startX + dnx).coerceIn(0f, 1f)
    var py = (startY + dny).coerceIn(0f, 1f)
    // Minimum size, measured away from the anchor.
    if (kotlin.math.abs(px - ax) < minW) px = ax + sx * minW
    if (kotlin.math.abs(py - ay) < minH) py = ay + sy * minH
    px = px.coerceIn(0f, 1f)
    py = py.coerceIn(0f, 1f)
    if (aspectPx != null && aspectPx > 0f && imgW > 0 && imgH > 0) {
        val wNow = kotlin.math.abs(px - ax)
        val hFromW = wNow * imgW / (aspectPx * imgH)
        val targetY = ay + sy * hFromW
        if (targetY in 0f..1f && hFromW >= minH) {
            py = targetY
        } else {
            val maxH = if (sy > 0f) 1f - ay else ay
            val hClamped = kotlin.math.abs(py - ay)
                .coerceIn(minOf(minH, maxH), maxH)
            py = ay + sy * hClamped
            val wFromH = hClamped * aspectPx * imgH / imgW
            val maxW = if (sx > 0f) 1f - ax else ax
            val wClamped = wFromH.coerceIn(minOf(minW, maxW), maxW)
            px = ax + sx * wClamped
            // Re-derive height from the possibly width-clamped size
            // so the aspect survives a corner hitting both edges.
            val hFinal = wClamped * imgW / (aspectPx * imgH)
            if (hFinal <= maxH) py = ay + sy * hFinal
        }
    }
    return CropRect(
        left = minOf(ax, px),
        top = minOf(ay, py),
        right = maxOf(ax, px),
        bottom = maxOf(ay, py)
    )
}

/**
 * Re-fits [r] to the given pixel aspect ratio, keeping its center
 * and shrinking to fit inside the current rectangle first, then
 * inside the image.
 */
private fun fitCropAspect(
    r: CropRect,
    aspectPx: Float,
    imgW: Int,
    imgH: Int
): CropRect {
    if (aspectPx <= 0f || imgW <= 0 || imgH <= 0) return r
    val cx = (r.left + r.right) / 2f
    val cy = (r.top + r.bottom) / 2f
    var w = r.width
    var h = w * imgW / (aspectPx * imgH)
    if (h > r.height) {
        h = r.height
        w = h * aspectPx * imgH / imgW
    }
    if (w > 1f) {
        w = 1f
        h = w * imgW / (aspectPx * imgH)
    }
    if (h > 1f) {
        h = 1f
        w = h * aspectPx * imgH / imgW
    }
    val l = (cx - w / 2f).coerceIn(0f, maxOf(0f, 1f - w))
    val t = (cy - h / 2f).coerceIn(0f, maxOf(0f, 1f - h))
    return CropRect(l, t, l + w, t + h)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = Color(0xFF141518),
                    surface = Color(0xFF1E2023),
                    surfaceVariant = Color(0xFF2A2C30),
                    primary = Color(0xFFD0D3D8),
                    onPrimary = Color(0xFF1A1B1D),
                    onBackground = Color(0xFFE8EAED),
                    onSurface = Color(0xFFE8EAED)
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    RawLabScreen()
                }
            }
        }
    }
}

private fun prefsKey(uriString: String): String {
    val digest = MessageDigest.getInstance("MD5").digest(uriString.toByteArray())
    val sb = StringBuilder()
    for (b in digest) sb.append(String.format("%02x", b))
    return "edit_" + sb.toString()
}

private fun loadStoredParams(context: Context, uriString: String): EditParams {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    return EditParams.fromJson(prefs.getString(prefsKey(uriString), null))
}

private fun storeParams(context: Context, uriString: String, params: EditParams) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val key = prefsKey(uriString)
    val root = JSONObject(params.toJson())
    // The local adjustments (v0.9) live in the same per-photo
    // JSON document, as a "localAdjustments" array outside the
    // EditParams fields, so writing the params must not drop
    // them. (The reverse direction is handled the same way in
    // storeLocalAdjustments, which starts from the stored
    // document and only replaces that one array.)
    try {
        val existing = prefs.getString(key, null)
        if (existing != null) {
            val arr = JSONObject(existing).optJSONArray("localAdjustments")
            if (arr != null) root.put("localAdjustments", arr)
        }
    } catch (e: Exception) {
        // A damaged stored document must not block saving the
        // params themselves.
    }
    prefs.edit().putString(key, root.toString()).apply()
}

/**
 * Edit-settings clipboard (v0.11): one copied EditParams kept
 * in the app preferences, so it survives switching photos and
 * restarting the app. The source file name is kept alongside
 * so the paste status can say where the settings came from.
 * Crop / rotation are stored too but are NOT pasted (the
 * paste handler keeps the target photo's own geometry), and
 * local adjustments and the develop settings (colour matrix,
 * GainMap) are not part of the clipboard at all.
 */
private fun storeCopiedParams(
    context: Context,
    params: EditParams,
    sourceName: String
) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    prefs.edit()
        .putString("clipboard_params", params.toJson())
        .putString("clipboard_source", sourceName)
        .apply()
}

private fun loadCopiedParams(context: Context): EditParams? {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val text = prefs.getString("clipboard_params", null) ?: return null
    return EditParams.fromJson(text)
}

private fun loadCopiedSourceName(context: Context): String {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    return prefs.getString("clipboard_source", "") ?: ""
}

/**
 * Per-photo colour matrix preference (v0.5), stored next to the
 * edit params but NOT inside EditParams: it is a development
 * setting, not a pixel edit, and flipping it re-develops the
 * base image from the RAW data instead of re-running
 * ImageProcessor.apply. Default is ON.
 */
private fun loadStoredColorMatrix(context: Context, uriString: String): Boolean {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    return prefs.getBoolean(prefsKey(uriString) + "_cm", true)
}

private fun storeColorMatrix(context: Context, uriString: String, enabled: Boolean) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    prefs.edit().putBoolean(prefsKey(uriString) + "_cm", enabled).apply()
}

/**
 * Per-photo standard profile preference (v0.13), stored like
 * the colour matrix preference: a development setting, not a
 * pixel edit. Default is ON, so a RAW photo opens with the
 * standard look; turning it off returns to the bare
 * development. Only meaningful for RAW-developed DNGs.
 */
private fun loadStoredProfile(context: Context, uriString: String): Boolean {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    return prefs.getBoolean(prefsKey(uriString) + "_profile", true)
}

private fun storeProfile(context: Context, uriString: String, enabled: Boolean) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    prefs.edit().putBoolean(prefsKey(uriString) + "_profile", enabled).apply()
}

/**
 * Per-photo GainMap lens correction preference (v0.7), stored
 * next to the colour matrix preference for the same reason: it
 * is a development setting, not a pixel edit, and flipping it
 * re-develops the base image from the RAW data. Default is ON,
 * which only has an effect when the file actually carries a
 * GainMap (and a visible one only when its gains differ from
 * 1.0 - the Xperia sample's are all exactly 1.0).
 */
private fun loadStoredGainMap(context: Context, uriString: String): Boolean {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    return prefs.getBoolean(prefsKey(uriString) + "_gm", true)
}

private fun storeGainMap(context: Context, uriString: String, enabled: Boolean) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    prefs.edit().putBoolean(prefsKey(uriString) + "_gm", enabled).apply()
}

/**
 * Per-photo local adjustments (v0.9), stored as a
 * "localAdjustments" array inside the same JSON document as
 * the EditParams (see storeParams for the other direction of
 * the merge). They are deliberately NOT part of EditParams:
 * the undo history snapshots EditParams and presets store
 * EditParams, and local adjustments belong to neither (see
 * LocalAdjust.kt).
 */
private fun loadStoredLocalAdjustments(
    context: Context,
    uriString: String
): List<LocalAdjustment> {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val text = prefs.getString(prefsKey(uriString), null) ?: return emptyList()
    return try {
        localAdjustmentsFromJson(
            JSONObject(text).optJSONArray("localAdjustments")
        )
    } catch (e: Exception) {
        emptyList()
    }
}

private fun storeLocalAdjustments(
    context: Context,
    uriString: String,
    list: List<LocalAdjustment>
) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val key = prefsKey(uriString)
    // Start from the stored document so the EditParams fields
    // survive; only the localAdjustments array is replaced.
    val root = try {
        val existing = prefs.getString(key, null)
        if (existing != null) JSONObject(existing) else JSONObject()
    } catch (e: Exception) {
        JSONObject()
    }
    root.put("localAdjustments", localAdjustmentsToJson(list))
    prefs.edit().putString(key, root.toString()).apply()
}

/**
 * One entry of the recent-photos library (v0.8): the content
 * URI as a string, the display name captured when the photo was
 * opened, and the open time in epoch millis. The URI permission
 * is persisted when the photo is picked (the OpenDocument
 * launcher takes it), so entries stay openable across restarts
 * as long as the file and the grant survive.
 */
private data class RecentEntry(
    val uri: String,
    val name: String,
    val openedAt: Long
)

/** Loads the recent-photos list, newest first. */
private fun loadRecents(context: Context): List<RecentEntry> {
    val prefs = context.getSharedPreferences(
        LIBRARY_PREFS_NAME, Context.MODE_PRIVATE
    )
    val text = prefs.getString("recent_list", null) ?: return emptyList()
    return try {
        val arr = JSONArray(text)
        val out = ArrayList<RecentEntry>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val uri = obj.optString("uri", "")
            if (uri.isEmpty()) continue
            out.add(
                RecentEntry(
                    uri = uri,
                    name = obj.optString("name", "photo"),
                    openedAt = obj.optLong("openedAt", 0L)
                )
            )
        }
        out
    } catch (e: Exception) {
        emptyList()
    }
}

/** Stores the recent-photos list, replacing the previous one. */
private fun storeRecents(context: Context, list: List<RecentEntry>) {
    val arr = JSONArray()
    for (entry in list) {
        val obj = JSONObject()
        obj.put("uri", entry.uri)
        obj.put("name", entry.name)
        obj.put("openedAt", entry.openedAt)
        arr.put(obj)
    }
    val prefs = context.getSharedPreferences(
        LIBRARY_PREFS_NAME, Context.MODE_PRIVATE
    )
    prefs.edit().putString("recent_list", arr.toString()).apply()
}

/**
 * Records [uriString] as the most recently opened photo: an
 * existing entry for the same URI moves to the front with a
 * fresh timestamp, and the list is capped at [RECENT_MAX].
 * Returns the updated list.
 */
private fun recordRecent(
    context: Context,
    uriString: String,
    name: String
): List<RecentEntry> {
    val entry = RecentEntry(uriString, name, System.currentTimeMillis())
    val next = ArrayList<RecentEntry>()
    next.add(entry)
    for (old in loadRecents(context)) {
        if (old.uri != uriString) next.add(old)
    }
    val capped = next.take(RECENT_MAX)
    storeRecents(context, capped)
    return capped
}

/**
 * Removes one entry from the recent-photos list. Only the list
 * entry goes away: the original file and its saved edit params
 * are left untouched. Returns the updated list.
 */
private fun removeRecent(context: Context, uriString: String): List<RecentEntry> {
    val next = loadRecents(context).filter { it.uri != uriString }
    storeRecents(context, next)
    return next
}

/** Formats a recent entry's open time for the library list. */
private fun formatRecentDate(millis: Long): String {
    if (millis <= 0L) return ""
    return SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.JAPAN)
        .format(Date(millis))
}

/**
 * Best-effort thumbnail for the recent-photos list (v0.8),
 * without any extra library. Three routes, in order:
 * 1. ContentResolver.loadThumbnail (API 29+), which lets the
 *    provider render the thumbnail, DNG included where the
 *    provider supports it.
 * 2. A sampled BitmapFactory decode of the stream, which
 *    covers JPEG / PNG on every API level (minSdk is 26, so
 *    route 1 alone is not enough). EXIF orientation is applied
 *    once, mirroring loadImage.
 * 3. For a DNG the first two routes cannot decode, the
 *    embedded preview extracted by DngParser, orientation
 *    applied, downscaled to thumbnail size.
 * Any failure (permission lost, file gone, undecodable data)
 * returns null so the row can show a placeholder and a note
 * instead of crashing.
 */
private fun loadRecentThumbnail(context: Context, uri: Uri): Bitmap? {
    val resolver = context.contentResolver
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        try {
            val thumb = resolver.loadThumbnail(uri, Size(192, 192), null)
            if (thumb != null) return thumb
        } catch (e: Exception) {
            // Fall through to the manual routes below.
        }
    }
    try {
        val bounds = BitmapFactory.Options()
        bounds.inJustDecodeBounds = true
        resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 192 &&
                bounds.outHeight / (sample * 2) >= 192
            ) {
                sample *= 2
            }
            val opts = BitmapFactory.Options()
            opts.inSampleSize = sample
            val decoded = resolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            }
            if (decoded != null) {
                val orientation = try {
                    resolver.openInputStream(uri)?.use { stream ->
                        ExifInterface(stream).getAttributeInt(
                            ExifInterface.TAG_ORIENTATION,
                            ExifInterface.ORIENTATION_NORMAL
                        )
                    } ?: ExifInterface.ORIENTATION_NORMAL
                } catch (e: Exception) {
                    ExifInterface.ORIENTATION_NORMAL
                }
                return ImageProcessor.downscaleTo(
                    DngParser.applyOrientation(decoded, orientation), 192
                )
            }
        }
    } catch (e: Exception) {
        // Fall through to the DNG preview route below.
    }
    try {
        val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
            ?: return null
        if (!DngParser.isTiff(bytes)) return null
        val info = DngParser.parse(bytes) ?: return null
        val previewBytes = DngParser.extractLargestPreview(bytes, info)
            ?: return null
        val preview = BitmapFactory.decodeByteArray(
            previewBytes, 0, previewBytes.size
        ) ?: return null
        return ImageProcessor.downscaleTo(
            DngParser.applyOrientation(preview, info.orientation), 192
        )
    } catch (e: Exception) {
        return null
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String {
    var name = "photo"
    try {
        context.contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val value = cursor.getString(idx)
                    if (!value.isNullOrEmpty()) name = value
                }
            }
        }
    } catch (e: Exception) {
        // Best-effort only; export falls back to the "photo" base name.
    }
    return name
}

/** Width/height after an orientation value has been applied. */
private fun orientedSize(width: Int, height: Int, orientation: Int): Pair<Int, Int> {
    return if (orientation in 5..8) Pair(height, width) else Pair(width, height)
}

/**
 * Shooting information for a regular (non-DNG) file, read with
 * the framework ExifInterface (v0.9.1). Best-effort: any failure
 * or a file without EXIF simply yields null. Less common tags
 * are looked up by name so this does not depend on which tag
 * constants a given Android version exposes.
 */
private fun photoExifFromBytes(bytes: ByteArray): PhotoExif? {
    return try {
        val exif = ExifInterface(ByteArrayInputStream(bytes))
        fun dbl(tag: String): Double? {
            val v = exif.getAttributeDouble(tag, Double.NaN)
            return if (v.isNaN() || v == 0.0) null else v
        }
        val result = PhotoExif(
            exposureTimeSec = dbl(ExifInterface.TAG_EXPOSURE_TIME),
            fNumber = dbl(ExifInterface.TAG_F_NUMBER),
            iso = exif.getAttributeInt("ISOSpeedRatings", 0)
                .takeIf { it > 0 },
            focalLengthMm = dbl(ExifInterface.TAG_FOCAL_LENGTH),
            exposureBiasEv = exif.getAttributeDouble(
                "ExposureBiasValue", Double.NaN
            ).takeIf { !it.isNaN() },
            dateTimeOriginal = exif.getAttribute(
                ExifInterface.TAG_DATETIME_ORIGINAL
            )?.takeIf { it.isNotBlank() },
            lensModel = exif.getAttribute("LensModel")
                ?.takeIf { it.isNotBlank() }
        )
        if (result.hasAny) result else null
    } catch (e: Exception) {
        null
    }
}

/** "1/125" for fast shutter speeds, "2.5秒" for slow ones. */
private fun formatShutterSpeed(sec: Double): String {
    return if (sec >= 1.0) {
        formatDecimal(sec, 1) + "秒"
    } else if (sec > 0.0) {
        "1/" + (1.0 / sec).roundToInt().coerceAtLeast(1)
    } else {
        "-"
    }
}

/** Decimal without trailing zeros, e.g. 1.9 -> "1.9", 24.0 -> "24". */
private fun formatDecimal(value: Double, maxDigits: Int): String {
    var s = String.format(Locale.US, "%." + maxDigits + "f", value)
    if (s.contains('.')) {
        s = s.trimEnd('0').trimEnd('.')
    }
    return s
}

/** Signed EV text, e.g. 0.0 -> "±0 EV", -0.333 -> "-0.3 EV". */
private fun formatExposureBias(ev: Double): String {
    val rounded = (ev * 10).roundToInt() / 10.0
    return when {
        rounded > 0.0 -> "+" + formatDecimal(rounded, 1) + " EV"
        rounded < 0.0 -> formatDecimal(rounded, 1) + " EV"
        else -> "±0 EV"
    }
}

/** EXIF date/time "2026:12:04 01:06:37" -> "2026/12/04 01:06:37". */
private fun formatExifDateTime(raw: String): String {
    val parts = raw.trim().split(" ", limit = 2)
    val date = parts[0].replace(':', '/')
    return if (parts.size > 1) date + " " + parts[1] else date
}

private fun loadImage(
    context: Context,
    uri: Uri,
    useColorMatrix: Boolean = true,
    useGainMap: Boolean = true
): LoadedImage? {
    val bytes = try {
        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
    } catch (e: Exception) {
        null
    } ?: return null
    val fileName = queryDisplayName(context, uri)

    if (DngParser.isTiff(bytes)) {
        val info = DngParser.parse(bytes)
        if (info != null) {
            val infoText = buildString {
                append(info.make)
                if (info.model.isNotEmpty()) {
                    if (isNotEmpty()) append(" ")
                    append(info.model)
                }
                append("  ")
                append(info.width)
                append(" x ")
                append(info.height)
                append("  Compression=")
                append(info.compression)
            }
            if (info.isUncompressedRaw) {
                val developed = try {
                    DngParser.developUncompressed(
                        bytes, info, WORK_MAX_DIM, useColorMatrix,
                        useGainMap
                    )
                } catch (e: Exception) {
                    null
                }
                if (developed != null) {
                    // developUncompressed returns sensor-orientation
                    // pixels; apply the DNG Orientation tag once.
                    val fullSize = orientedSize(info.width, info.height, info.orientation)
                    return LoadedImage(
                        base = DngParser.applyOrientation(developed, info.orientation),
                        previewMode = false,
                        infoText = infoText,
                        bytes = bytes,
                        dngInfo = info,
                        exifOrientation = ExifInterface.ORIENTATION_NORMAL,
                        fullWidth = fullSize.first,
                        fullHeight = fullSize.second,
                        fileName = fileName,
                        exif = info.exif
                    )
                }
            }
            val previewBytes = DngParser.extractLargestPreview(bytes, info)
            if (previewBytes != null) {
                val preview = BitmapFactory.decodeByteArray(previewBytes, 0, previewBytes.size)
                if (preview != null) {
                    // BitmapFactory does not apply any orientation, and
                    // the embedded preview is stored in the same sensor
                    // orientation as the RAW data, so the DNG
                    // Orientation tag is applied here exactly once.
                    // The preview's own size is the export ceiling for
                    // this file, so remember it before downscaling.
                    val fullSize = orientedSize(
                        preview.width, preview.height, info.orientation
                    )
                    val scaled = ImageProcessor.downscaleTo(preview, WORK_MAX_DIM)
                    return LoadedImage(
                        base = DngParser.applyOrientation(scaled, info.orientation),
                        previewMode = true,
                        infoText = infoText,
                        bytes = bytes,
                        dngInfo = info,
                        exifOrientation = ExifInterface.ORIENTATION_NORMAL,
                        fullWidth = fullSize.first,
                        fullHeight = fullSize.second,
                        fileName = fileName,
                        exif = info.exif
                    )
                }
            }
        }
    }
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
    val infoText = "画像 " + decoded.width + " x " + decoded.height
    // BitmapFactory does not apply EXIF orientation, so read the
    // file's own Orientation tag and apply it exactly once. Files
    // without EXIF (most PNGs) report ORIENTATION_NORMAL and pass
    // through unchanged.
    val exifOrientation = try {
        ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        )
    } catch (e: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }
    val fullSize = orientedSize(decoded.width, decoded.height, exifOrientation)
    val scaled = ImageProcessor.downscaleTo(decoded, WORK_MAX_DIM)
    return LoadedImage(
        base = DngParser.applyOrientation(scaled, exifOrientation),
        previewMode = false,
        infoText = infoText,
        bytes = bytes,
        dngInfo = null,
        exifOrientation = exifOrientation,
        fullWidth = fullSize.first,
        fullHeight = fullSize.second,
        fileName = fileName,
        exif = photoExifFromBytes(bytes)
    )
}

private class BuiltExport(val bitmap: Bitmap, val fellBack: Boolean)

/** What the export button reports back to the UI. */
private class ExportOutcome(
    val ok: Boolean,
    val width: Int,
    val height: Int,
    // The 8-bit build had to fall back to the working size.
    val fellBack: Boolean,
    // A 16-bit PNG was requested / actually written (v0.18).
    val wanted16: Boolean,
    val got16: Boolean
)

/**
 * Decodes a camera-rendered source at its full size with its
 * orientation applied: the largest embedded preview of a DNG
 * (when the DNG has one), otherwise the file itself as a regular
 * image. Null when neither decodes. Shared by the 8-bit and the
 * 16-bit export builds (v0.18).
 */
private fun decodeCameraRenderedFull(loaded: LoadedImage): Bitmap? {
    val info = loaded.dngInfo
    if (info != null) {
        val previewBytes = DngParser.extractLargestPreview(loaded.bytes, info)
        if (previewBytes != null) {
            val preview = BitmapFactory.decodeByteArray(
                previewBytes, 0, previewBytes.size
            )
            if (preview != null) {
                return DngParser.applyOrientation(preview, info.orientation)
            }
        }
    }
    val decoded = BitmapFactory.decodeByteArray(loaded.bytes, 0, loaded.bytes.size)
        ?: return null
    return DngParser.applyOrientation(decoded, loaded.exifOrientation)
}

/**
 * Builds the 16-bit export image (v0.18): an uncompressed DNG is
 * developed straight into 16 bits per channel; any other source
 * (embedded preview, JPEG / PNG) is decoded at full size and
 * expanded to 16 bits. Then HighBitExport.process runs the same
 * stages as buildExportBitmap, all in 16 bits.
 *
 * Returns null when the image cannot be built - most importantly
 * on OutOfMemoryError (6 bytes per pixel on the Java heap) - so
 * the caller can fall back to the 8-bit export and say so.
 */
private fun buildExportImage16(
    loaded: LoadedImage,
    params: EditParams,
    settings: ExportSettings,
    useColorMatrix: Boolean,
    useGainMap: Boolean,
    localAdjustments: List<LocalAdjustment>,
    useProfile: Boolean
): Image16? {
    return try {
        val info = loaded.dngInfo
        var developed: Image16? = null
        if (info != null && info.isUncompressedRaw) {
            val raw16 = DngParser.developFullResolution16(
                loaded.bytes, info,
                useColorMatrix = useColorMatrix,
                useGainMap = useGainMap
            )
            if (raw16 != null) developed = raw16.oriented(info.orientation)
        }
        val rawDeveloped = developed != null
        val source: Image16 = developed ?: run {
            val bmp = decodeCameraRenderedFull(loaded) ?: return null
            Image16.fromBitmap(bmp)
        }
        HighBitExport.process(
            source,
            useProfile && rawDeveloped,
            params,
            localAdjustments,
            settings.maxLongEdge,
            settings.sharpen
        )
    } catch (e: OutOfMemoryError) {
        null
    } catch (e: Exception) {
        null
    }
}

/**
 * Expected output pixel count for the current source, edit params
 * and export settings, without building the image. Mirrors the
 * order ImageProcessor.apply uses: orientation is already baked
 * into fullWidth/fullHeight, then the manual rotation, then the
 * crop, then the export long-edge cap. Used for the file-size
 * estimate in the export dialog.
 */
private fun estimateOutputPixels(
    loaded: LoadedImage,
    params: EditParams,
    settings: ExportSettings
): Long {
    var w = loaded.fullWidth
    var h = loaded.fullHeight
    val rotation = ((params.rotation % 360) + 360) % 360
    if (rotation == 90 || rotation == 270) {
        val tmp = w
        w = h
        h = tmp
    }
    val cropW = (params.cropRight - params.cropLeft).coerceIn(0.01f, 1f)
    val cropH = (params.cropBottom - params.cropTop).coerceIn(0.01f, 1f)
    var outW = (w * cropW).roundToInt().coerceAtLeast(1)
    var outH = (h * cropH).roundToInt().coerceAtLeast(1)
    val longest = maxOf(outW, outH)
    if (settings.maxLongEdge > 0 && longest > settings.maxLongEdge) {
        val scale = settings.maxLongEdge.toDouble() / longest.toDouble()
        outW = (outW * scale).roundToInt().coerceAtLeast(1)
        outH = (outH * scale).roundToInt().coerceAtLeast(1)
    }
    return outW.toLong() * outH.toLong()
}

/**
 * Builds the export bitmap at full resolution:
 * - uncompressed DNG: re-developed at the original size with the
 *   banded developer, then the Orientation tag is applied
 * - preview-mode DNG: the embedded preview decoded at its own
 *   size (its ceiling), Orientation applied
 * - regular image: the original bytes decoded at full size, EXIF
 *   orientation applied
 * Then the edit params (rotation / crop / pixel edits), the
 * long-edge cap, the detail filters (v0.7), the local
 * adjustments (v0.9, masks rebuilt from their normalized
 * geometry at the final size) and output sharpening are
 * applied, in that order, so both spatial steps work on the
 * final size (DetailProcessor scales its radii from the size
 * it is given).
 *
 * Any failure - most importantly OutOfMemoryError on a huge
 * source - falls back to the working-size image ([workingEdited]
 * when available) with the same cap and sharpening, and reports
 * fellBack = true so the UI can say so honestly.
 */
private fun buildExportBitmap(
    loaded: LoadedImage,
    params: EditParams,
    settings: ExportSettings,
    workingEdited: Bitmap?,
    useColorMatrix: Boolean = true,
    useGainMap: Boolean = true,
    localAdjustments: List<LocalAdjustment> = emptyList(),
    useProfile: Boolean = false
): BuiltExport {
    try {
        var full: Bitmap? = null
        var rawDeveloped = false
        val info = loaded.dngInfo
        if (info != null && info.isUncompressedRaw) {
            val developed = DngParser.developFullResolution(
                loaded.bytes, info,
                useColorMatrix = useColorMatrix,
                useGainMap = useGainMap
            )
            if (developed != null) {
                full = DngParser.applyOrientation(developed, info.orientation)
                rawDeveloped = true
            }
        }
        if (full == null) {
            full = decodeCameraRenderedFull(loaded)
        }
        val baseFull = full
            ?: throw IllegalStateException("full-size source could not be decoded")
        // Standard profile (v0.13): only on the RAW-developed
        // path, matching the preview pipeline.
        val profiledFull = if (useProfile && rawDeveloped) {
            ProfileProcessor.apply(baseFull)
        } else {
            baseFull
        }
        var out = ImageProcessor.apply(profiledFull, params)
        if (settings.maxLongEdge > 0) {
            out = ImageProcessor.downscaleTo(out, settings.maxLongEdge)
        }
        // Detail filters (v0.7) run once on the final-size
        // image, then the local adjustments (v0.9) with their
        // masks rebuilt at this size, right before the output
        // sharpening.
        out = DetailProcessor.apply(out, params)
        out = LocalAdjustProcessor.apply(out, localAdjustments)
        if (settings.sharpen > 0) {
            out = ImageProcessor.applyOutputSharpening(out, settings.sharpen)
        }
        return BuiltExport(out, false)
    } catch (e: OutOfMemoryError) {
        // Fall through to the working-size fallback below.
    } catch (e: Exception) {
        // Same fallback: a failed full-size build must not lose the
        // export entirely when a good working-size image exists.
    }
    // workingEdited already carries the detail filters and the
    // local adjustments (the preview pipeline applies both), so
    // only the from-scratch build needs them here - applying
    // them twice would double the sharpening / noise reduction
    // and re-apply every masked adjustment.
    val fallbackBase = if (useProfile &&
        loaded.dngInfo?.isUncompressedRaw == true && !loaded.previewMode
    ) {
        ProfileProcessor.apply(loaded.base)
    } else {
        loaded.base
    }
    var fallback = workingEdited ?: LocalAdjustProcessor.apply(
        DetailProcessor.apply(
            ImageProcessor.apply(fallbackBase, params), params
        ),
        localAdjustments
    )
    if (settings.maxLongEdge > 0) {
        fallback = ImageProcessor.downscaleTo(fallback, settings.maxLongEdge)
    }
    if (settings.sharpen > 0) {
        fallback = ImageProcessor.applyOutputSharpening(fallback, settings.sharpen)
    }
    return BuiltExport(fallback, true)
}

/**
 * Best-effort EXIF copy from the source file to an exported JPEG,
 * through the MediaStore file descriptor opened "rw". Tag names
 * are given as literals so this does not depend on which
 * ExifInterface constants a given Android version exposes.
 * Orientation is rewritten to normal (the rotation is already
 * baked into the pixels) and the pixel dimensions are set to the
 * exported size. Any failure is swallowed on purpose: the image
 * file itself is already written at this point, so a missing EXIF
 * block must not turn a successful export into a failure.
 */
private fun copyExifToExport(
    context: Context,
    target: Uri,
    sourceBytes: ByteArray,
    outWidth: Int,
    outHeight: Int
) {
    try {
        val source = ExifInterface(ByteArrayInputStream(sourceBytes))
        val tags = arrayOf(
            "DateTime", "DateTimeOriginal", "DateTimeDigitized",
            "Make", "Model",
            "FNumber", "ExposureTime", "ISOSpeedRatings",
            "FocalLength", "FocalLengthIn35mmFilm",
            "ExposureProgram", "MeteringMode", "Flash", "WhiteBalance"
        )
        val pfd = context.contentResolver.openFileDescriptor(target, "rw") ?: return
        pfd.use {
            val dest = ExifInterface(it.fileDescriptor)
            for (tag in tags) {
                val value = source.getAttribute(tag)
                if (value != null) dest.setAttribute(tag, value)
            }
            dest.setAttribute("Orientation", "1")
            dest.setAttribute("PixelXDimension", outWidth.toString())
            dest.setAttribute("PixelYDimension", outHeight.toString())
            dest.saveAttributes()
        }
    } catch (e: Exception) {
        // Best-effort only, see the comment above.
    }
}

/**
 * Writes [bitmap] to Pictures/RawLab via MediaStore, using the
 * export settings for format and JPEG quality. The file name
 * follows the pattern chosen in the export settings (see
 * buildExportFileName); if the name still collides, MediaStore
 * renames it automatically. For JPEG, EXIF is copied back from
 * the source afterwards.
 */
private fun exportImage(
    context: Context,
    bitmap: Bitmap,
    settings: ExportSettings,
    loaded: LoadedImage
): Boolean {
    val name = buildExportFileName(
        settings, loaded, nextExportSeq(context),
        System.currentTimeMillis()
    )
    val values = ContentValues()
    values.put(MediaStore.Images.Media.DISPLAY_NAME, name)
    values.put(
        MediaStore.Images.Media.MIME_TYPE,
        if (settings.jpeg) "image/jpeg" else "image/png"
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/RawLab")
        values.put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        ?: return false
    var ok = false
    try {
        val out = resolver.openOutputStream(uri)
        if (out != null) {
            out.use {
                if (settings.jpeg) {
                    bitmap.compress(
                        Bitmap.CompressFormat.JPEG, settings.jpegQuality, it
                    )
                } else {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            }
            ok = true
        }
    } catch (e: Exception) {
        ok = false
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val done = ContentValues()
        done.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, done, null, null)
    }
    if (!ok) {
        resolver.delete(uri, null, null)
        return false
    }
    if (settings.jpeg) {
        copyExifToExport(context, uri, loaded.bytes, bitmap.width, bitmap.height)
    }
    return true
}

/**
 * Saves [text] as a UTF-8 text file in Download/RawLab (v0.19.2,
 * for the lens information report). Android 10+ only, through
 * MediaStore's Downloads collection; older versions return false
 * and the caller points to 共有 instead.
 */
private fun saveTextToDownloads(context: Context, name: String, text: String): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
    val values = ContentValues()
    values.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
    values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
    values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/RawLab")
    values.put(MediaStore.MediaColumns.IS_PENDING, 1)
    val resolver = context.contentResolver
    val uri = try {
        resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
    } catch (e: Exception) {
        null
    } ?: return false
    var ok = false
    try {
        val out = resolver.openOutputStream(uri)
        if (out != null) {
            out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            ok = true
        }
    } catch (e: Exception) {
        ok = false
    }
    val done = ContentValues()
    done.put(MediaStore.MediaColumns.IS_PENDING, 0)
    try {
        resolver.update(uri, done, null, null)
    } catch (e: Exception) {
        // Best effort; the file is still there.
    }
    if (!ok) {
        try {
            resolver.delete(uri, null, null)
        } catch (e: Exception) {
            // Ignore.
        }
    }
    return ok
}

/**
 * Writes [img] as a 16-bit PNG to Pictures/RawLab (v0.18), with
 * the same naming and MediaStore handling as [exportImage]. The
 * file is written by Png16Writer, as Bitmap.compress cannot write
 * more than 8 bits per channel. No EXIF is copied (PNG exports
 * have never carried EXIF in this app).
 */
private fun exportPng16(
    context: Context,
    img: Image16,
    settings: ExportSettings,
    loaded: LoadedImage
): Boolean {
    val name = buildExportFileName(
        settings, loaded, nextExportSeq(context),
        System.currentTimeMillis()
    )
    val values = ContentValues()
    values.put(MediaStore.Images.Media.DISPLAY_NAME, name)
    values.put(MediaStore.Images.Media.MIME_TYPE, "image/png")
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/RawLab")
        values.put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        ?: return false
    var ok = false
    try {
        val out = resolver.openOutputStream(uri)
        if (out != null) {
            // Buffered: the writer emits many small writes
            // (chunk headers, CRCs) around the 1 MB IDAT blocks.
            java.io.BufferedOutputStream(out, 1 shl 16).use {
                Png16Writer.write(img, it)
            }
            ok = true
        }
    } catch (e: Exception) {
        ok = false
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val done = ContentValues()
        done.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, done, null, null)
    }
    if (!ok) {
        resolver.delete(uri, null, null)
        return false
    }
    return true
}

@Composable
private fun RawLabScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var currentUri by remember { mutableStateOf<Uri?>(null) }
    var loaded by remember { mutableStateOf<LoadedImage?>(null) }
    var edited by remember { mutableStateOf<Bitmap?>(null) }
    var params by remember { mutableStateOf(EditParams()) }
    var loading by remember { mutableStateOf(false) }
    var showBefore by remember { mutableStateOf(false) }
    // Pinch zoom of the editing preview (v0.10). The offset is a
    // graphicsLayer translation in box pixels; both reset when
    // the photo changes or the local-adjustment editor opens
    // (its drags own the photo there).
    var zoomScale by remember { mutableStateOf(1f) }
    var zoomOffset by remember { mutableStateOf(Offset.Zero) }
    var status by remember { mutableStateOf("") }
    var histogram by remember { mutableStateOf<Array<IntArray>?>(null) }
    // Crop mode: edits a draft rectangle/rotation first and only
    // writes them into params on "完了", so "キャンセル" can restore
    // the state from before the mode was entered.
    var cropMode by remember { mutableStateOf(false) }
    val draftRect = remember { mutableStateOf(CropRect(0f, 0f, 1f, 1f)) }
    var draftRotation by remember { mutableStateOf(0) }
    val cropAspect = remember { mutableStateOf<Float?>(null) }
    var cropBase by remember { mutableStateOf<Bitmap?>(null) }
    var imageBoxSize by remember { mutableStateOf(IntSize.Zero) }
    // Bottom tool bar category (v0.4.1): only the selected
    // category's sliders are shown above the bar.
    var editCategory by remember { mutableStateOf(EditCategory.LIGHT) }
    // HSL mixer (v0.6): which of the 8 bands the three sliders
    // below the chip row edit, and which grading range
    // (0 = shadows, 1 = midtones, 2 = highlights) is selected.
    var hslBand by remember { mutableStateOf(0) }
    var gradeRange by remember { mutableStateOf(0) }
    // Colour matrix conversion for DNG development (v0.5),
    // stored per photo; flipping it re-develops the base image.
    var useColorMatrix by remember { mutableStateOf(true) }
    // GainMap lens correction for DNG development (v0.7), also
    // stored per photo and also a re-development setting.
    var useGainMap by remember { mutableStateOf(true) }
    // Standard import profile (v0.13), stored per photo. The
    // profiled copy of the base image is cached here; null
    // means "show the bare base" (profile off, or not a
    // RAW-developed photo).
    var useProfile by remember { mutableStateOf(true) }
    var profiledBase by remember { mutableStateOf<Bitmap?>(null) }
    // Export dialog: settings are persisted, the dialog is shown
    // first and the actual export runs only after "書き出す".
    var exportSettings by remember { mutableStateOf(loadExportSettings(context)) }
    var showExportDialog by remember { mutableStateOf(false) }
    var showInfoDialog by remember { mutableStateOf(false) }
    // Lens information probe (v0.19.2, development tool): the
    // about dialog opened from the version label, the busy flag
    // and the finished text report.
    var showAboutDialog by remember { mutableStateOf(false) }
    var lensProbeBusy by remember { mutableStateOf(false) }
    var lensReport by remember { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var estimatedSizeText by remember { mutableStateOf("―") }
    // Recent-photos library (v0.8), shown on the start screen
    // while no photo is open.
    var recents by remember { mutableStateOf(loadRecents(context)) }
    // Edit history (v0.8): in-memory snapshot stacks for the
    // currently open photo only. undoStack holds the params as
    // they were BEFORE each committed change, newest last.
    var undoStack by remember { mutableStateOf<List<EditParams>>(emptyList()) }
    var redoStack by remember { mutableStateOf<List<EditParams>>(emptyList()) }
    // Params snapshot taken when a slider gesture starts; it
    // becomes the undo entry when the gesture ends with a
    // different value (see beginEdit / endEdit below).
    var gestureSnapshot by remember { mutableStateOf<EditParams?>(null) }
    // True while a slider drag is in progress (v0.14.2). The
    // edit pipeline renders from a half-resolution base during
    // a drag so the preview tracks the finger, then re-renders
    // at full working resolution when the drag ends.
    var gestureActive by remember { mutableStateOf(false) }
    var fastBase by remember { mutableStateOf<Bitmap?>(null) }
    // Preset dialog (v0.8) and its save-name dialog.
    var showPresetDialog by remember { mutableStateOf(false) }
    var showPresetNameDialog by remember { mutableStateOf(false) }
    var presetNameInput by remember { mutableStateOf("") }
    var userPresets by remember { mutableStateOf(loadUserPresets(context)) }
    // Local adjustments (v0.9): the open photo's masked
    // adjustments, the selected one's id, the mask-overlay
    // toggle and its rendered bitmap, and the brush stroke
    // currently being drawn (committed into the selected brush
    // adjustment when the drag ends). Local adjustments are
    // stored per photo like the params but outside EditParams,
    // so the undo history and presets never see them.
    var localAdjustments by remember {
        mutableStateOf<List<LocalAdjustment>>(emptyList())
    }
    var selectedLocalId by remember { mutableStateOf<Long?>(null) }
    var showLocalMask by remember { mutableStateOf(false) }
    var localMaskBitmap by remember { mutableStateOf<Bitmap?>(null) }
    val brushStrokeDraft = remember {
        mutableStateOf<List<Pair<Float, Float>>>(emptyList())
    }

    /** Pushes the current params onto the undo stack. */
    fun pushHistory() {
        undoStack = (undoStack + params).takeLast(HISTORY_MAX)
        redoStack = emptyList()
    }

    /**
     * Applies [next] as one committed edit: the pre-change
     * params go onto the undo stack and the redo stack clears.
     * Used by the discrete operations (auto correction, preset
     * apply, full reset, crop confirm). A no-change call records
     * nothing.
     */
    fun applyCommitted(next: EditParams) {
        if (next == params) return
        pushHistory()
        params = next
    }

    // Auto corrections (v0.19): what the last auto tone / auto
    // white balance decided, shown next to their buttons, and a
    // busy flag so a second tap cannot start a parallel run.
    var autoToneNote by remember { mutableStateOf("") }
    var autoWbNote by remember { mutableStateOf("") }
    var autoBusy by remember { mutableStateOf(false) }

    /**
     * Runs auto tone and / or auto white balance (AutoAdjust) on
     * the unedited working image framed by the current crop, and
     * applies the result as ONE undo step. White balance runs
     * first so the tone is judged on the corrected colours; auto
     * tone alone keeps the current white balance. Only the
     * sliders the corrections own change (tone: exposure,
     * contrast, highlights, shadows, whites, blacks, vibrance,
     * saturation, clarity, and dehaze for hazy scenes; WB: temperature and
     * tint); everything else stays as edited.
     */
    fun runAuto(tone: Boolean, wb: Boolean) {
        val base = profiledBase ?: loaded?.base ?: return
        if (autoBusy) return
        val startParams = params
        autoBusy = true
        status = "自動補正中..."
        scope.launch {
            val result = withContext(Dispatchers.Default) {
                try {
                    val sample = AutoAdjust.sampleFor(base, startParams)
                    val wbRes = if (wb) AutoAdjust.autoWhiteBalance(sample) else null
                    val temp = wbRes?.temperature ?: startParams.temperature
                    val tnt = wbRes?.tint ?: startParams.tint
                    val toneRes = if (tone) AutoAdjust.autoTone(sample, temp, tnt) else null
                    Pair(wbRes, toneRes)
                } catch (e: Exception) {
                    null
                }
            }
            autoBusy = false
            if (result == null) {
                status = "自動補正に失敗しました"
                return@launch
            }
            val wbRes = result.first
            val toneRes = result.second
            var next = params
            if (wbRes != null) next = wbRes.applyTo(next)
            if (toneRes != null) next = toneRes.applyTo(next)
            applyCommitted(next)
            // The full decision is shown at the top of the ライト /
            // カラー panels; the status line stays short so the
            // photo area does not jump.
            if (toneRes != null) {
                autoToneNote = toneRes.scene + "と判断：" + toneRes.actions
            }
            if (wbRes != null) autoWbNote = wbRes.note
            status = if (toneRes != null) {
                "自動補正を適用：" + toneRes.scene + "と判断"
            } else {
                "自動WBを適用：" + (wbRes?.note ?: "")
            }
        }
    }

    /**
     * Slider gesture boundaries, wired to EditSlider through
     * LocalEditGesture. beginEdit only remembers the pre-drag
     * params; endEdit turns them into an undo entry if the
     * value actually changed, so a drag that ends where it
     * started (or a reset of an already-default slider) leaves
     * no history entry.
     */
    fun beginEdit() {
        if (gestureSnapshot == null) gestureSnapshot = params
        gestureActive = true
    }

    fun endEdit() {
        gestureActive = false
        val snap = gestureSnapshot ?: return
        gestureSnapshot = null
        if (snap != params) {
            undoStack = (undoStack + snap).takeLast(HISTORY_MAX)
            redoStack = emptyList()
        }
    }

    fun undoEdit() {
        val prev = undoStack.lastOrNull() ?: return
        redoStack = redoStack + params
        undoStack = undoStack.dropLast(1)
        params = prev
        status = "元に戻しました"
    }

    fun redoEdit() {
        val next = redoStack.lastOrNull() ?: return
        undoStack = (undoStack + params).takeLast(HISTORY_MAX)
        redoStack = redoStack.dropLast(1)
        params = next
        status = "やり直しました"
    }

    /** Adds a fresh local adjustment of [type] and selects it. */
    fun addLocalAdjustment(type: LocalAdjustType) {
        val newId = (localAdjustments.maxOfOrNull { it.id } ?: 0L) + 1L
        localAdjustments = localAdjustments +
            LocalAdjustment(id = newId, type = type)
        selectedLocalId = newId
    }

    /** Replaces the selected local adjustment via [transform]. */
    fun updateSelectedLocal(transform: (LocalAdjustment) -> LocalAdjustment) {
        val id = selectedLocalId ?: return
        localAdjustments = localAdjustments.map {
            if (it.id == id) transform(it) else it
        }
    }

    /** Display name of a local adjustment: type label + ordinal. */
    fun localDisplayName(target: LocalAdjustment): String {
        val label = when (target.type) {
            LocalAdjustType.BRUSH -> "ブラシ"
            LocalAdjustType.LINEAR -> "線形グラデーション"
            LocalAdjustType.RADIAL -> "放射グラデーション"
        }
        var ordinal = 0
        for (adj in localAdjustments) {
            if (adj.type == target.type) ordinal++
            if (adj.id == target.id) break
        }
        return label + " " + ordinal
    }

    /**
     * Back to the start screen (the recent-photos library).
     * Saved edit params stay in storage, so reopening the photo
     * restores them; only the in-memory state is cleared.
     */
    fun closePhoto() {
        currentUri = null
        loaded = null
        edited = null
        histogram = null
        params = EditParams()
        undoStack = emptyList()
        redoStack = emptyList()
        gestureSnapshot = null
        autoToneNote = ""
        autoWbNote = ""
        cropMode = false
        localAdjustments = emptyList()
        selectedLocalId = null
        showLocalMask = false
        localMaskBitmap = null
        brushStrokeDraft.value = emptyList()
        status = ""
    }

    // Lens information probe (v0.19.2). The report is built off
    // the main thread; the CAMERA permission is asked first
    // because Android 10+ only shows apps holding it the lens
    // distortion / intrinsics keys. A refusal still produces a
    // (partial) report.
    fun runLensProbe(granted: Boolean) {
        lensProbeBusy = true
        scope.launch {
            val text = withContext(Dispatchers.Default) {
                try {
                    LensInfoProbe.report(context, granted)
                } catch (e: Exception) {
                    "レンズ情報の取得に失敗しました: " + e.toString()
                }
            }
            lensProbeBusy = false
            lensReport = text
        }
    }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        runLensProbe(granted)
    }
    fun startLensProbe() {
        if (lensProbeBusy) return
        val granted = context.checkSelfPermission(android.Manifest.permission.CAMERA) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) {
            runLensProbe(true)
        } else {
            cameraPermissionLauncher.launch(android.Manifest.permission.CAMERA)
        }
    }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (e: Exception) {
                // Permission persistence is best-effort.
            }
            // Record the open in the recent-photos library
            // (v0.8). Done even if the load below fails, so a
            // broken entry stays visible and removable there.
            scope.launch {
                recents = withContext(Dispatchers.IO) {
                    recordRecent(
                        context, uri.toString(),
                        queryDisplayName(context, uri)
                    )
                }
            }
            currentUri = uri
        }
    }

    LaunchedEffect(currentUri) {
        val uri = currentUri ?: return@LaunchedEffect
        cropMode = false
        zoomScale = 1f
        zoomOffset = Offset.Zero
        // The edit history belongs to one photo; switching
        // photos starts it over (v0.8).
        undoStack = emptyList()
        redoStack = emptyList()
        gestureSnapshot = null
        autoToneNote = ""
        autoWbNote = ""
        loading = true
        status = "読み込み中..."
        params = loadStoredParams(context, uri.toString())
        localAdjustments = loadStoredLocalAdjustments(context, uri.toString())
        selectedLocalId = null
        showLocalMask = false
        localMaskBitmap = null
        brushStrokeDraft.value = emptyList()
        val cmSetting = loadStoredColorMatrix(context, uri.toString())
        useColorMatrix = cmSetting
        val gmSetting = loadStoredGainMap(context, uri.toString())
        useGainMap = gmSetting
        useProfile = loadStoredProfile(context, uri.toString())
        profiledBase = null
        fastBase = null
        gestureActive = false
        val result = withContext(Dispatchers.IO) {
            loadImage(context, uri, cmSetting, gmSetting)
        }
        loaded = result
        edited = result?.base
        loading = false
        status = if (result == null) {
            "読み込めませんでした"
        } else if (result.previewMode) {
            "このDNGはプレビュー表示です（RAW現像は未対応の圧縮形式）"
        } else {
            "読み込みました"
        }
    }

    // The local-adjustment editor owns the photo drags, so the
    // zoom is reset (and unavailable) while it is open (v0.10).
    LaunchedEffect(editCategory) {
        if (editCategory == EditCategory.LOCAL) {
            zoomScale = 1f
            zoomOffset = Offset.Zero
        }
    }

    // Standard profile (v0.13): keep a profiled copy of the
    // base image whenever the profile is on for a RAW-developed
    // photo. The edit pipeline below then works on the
    // profiled base, so the profile is the starting point of
    // every edit (and of the before/after comparison's "after"
    // side), never an edit itself.
    LaunchedEffect(loaded, useProfile) {
        val ld = loaded
        val available = ld != null &&
            ld.dngInfo?.isUncompressedRaw == true && !ld.previewMode
        // Copy the base into a local val: the smart cast on ld
        // does not reach inside the withContext lambda.
        val baseCopy = if (available) ld?.base else null
        profiledBase = if (useProfile && baseCopy != null) {
            withContext(Dispatchers.Default) {
                ProfileProcessor.apply(baseCopy)
            }
        } else {
            null
        }
    }

    // Half-resolution copy of the effective base for
    // interactive rendering (v0.14.2), rebuilt whenever the
    // photo or the profile state changes.
    LaunchedEffect(loaded, profiledBase) {
        val base = profiledBase ?: loaded?.base
        fastBase = if (base != null) {
            withContext(Dispatchers.Default) {
                ImageProcessor.downscaleTo(base, 768)
            }
        } else {
            null
        }
    }

    LaunchedEffect(params, loaded, localAdjustments, profiledBase, gestureActive, fastBase) {
        val fullBase = profiledBase ?: loaded?.base ?: return@LaunchedEffect
        if (params.isDefault() && localAdjustments.isEmpty()) {
            edited = fullBase
            return@LaunchedEffect
        }
        // During a slider drag, render from the smaller proxy
        // base with no debounce at all, and let the processors
        // abort a superseded render cooperatively (v0.15), so
        // the preview tracks the finger in near real time. The
        // full-resolution render follows when the drag ends
        // (gestureActive flips back to false and this effect
        // re-runs). Discrete changes keep a short debounce to
        // coalesce rapid taps.
        val fast = fastBase
        val base = if (gestureActive && fast != null && fast !== fullBase) {
            fast
        } else {
            delay(60)
            fullBase
        }
        // Pixel edits first, then the spatial detail filters
        // (v0.7), then the local adjustments (v0.9). Both later
        // stages return their input unchanged when inactive -
        // DetailProcessor when all four detail values are 0,
        // LocalAdjustProcessor when no adjustment is effective -
        // so this costs nothing for photos without those edits.
        // (When the params are default but local adjustments
        // exist, ImageProcessor.apply is a bit-exact no-op, so
        // running the full chain is still correct.)
        val out = withContext(Dispatchers.Default) {
            // Cooperative cancellation (v0.15): when a newer
            // edit arrives, this render's processors abort at
            // their next check instead of burning CPU on a
            // stale value.
            val activeCheck: () -> Boolean = { coroutineContext.isActive }
            LocalAdjustProcessor.apply(
                DetailProcessor.apply(
                    ImageProcessor.apply(base, params, activeCheck),
                    params,
                    activeCheck
                ),
                localAdjustments,
                activeCheck
            )
        }
        edited = out
    }

    LaunchedEffect(params, currentUri) {
        val uri = currentUri ?: return@LaunchedEffect
        delay(500)
        storeParams(context, uri.toString(), params)
    }

    LaunchedEffect(localAdjustments, currentUri) {
        val uri = currentUri ?: return@LaunchedEffect
        delay(500)
        storeLocalAdjustments(context, uri.toString(), localAdjustments)
    }

    // Mask overlay bitmap for the 部分補正 category (v0.9):
    // rendered small (256 px wide) from the selected
    // adjustment's normalized geometry whenever the toggle is
    // on and the selection or the image changes.
    LaunchedEffect(showLocalMask, selectedLocalId, localAdjustments, edited) {
        if (!showLocalMask) {
            localMaskBitmap = null
            return@LaunchedEffect
        }
        val adj = localAdjustments.firstOrNull { it.id == selectedLocalId }
        val ed = edited
        if (adj == null || ed == null) {
            localMaskBitmap = null
            return@LaunchedEffect
        }
        localMaskBitmap = withContext(Dispatchers.Default) {
            LocalAdjustProcessor.buildMaskBitmap(adj, ed.width, ed.height, 256)
        }
    }

    // In crop mode the displayed image is the rotated, pixel-edited
    // but NOT yet cropped bitmap: the crop overlay coordinates are
    // normalized against this image, matching apply()'s order
    // (rotation first, then crop in the rotated space).
    LaunchedEffect(cropMode, draftRotation, loaded) {
        if (!cropMode) {
            cropBase = null
            return@LaunchedEffect
        }
        val base = loaded?.base ?: return@LaunchedEffect
        val uncropped = params.copy(
            cropLeft = 0f,
            cropTop = 0f,
            cropRight = 1f,
            cropBottom = 1f,
            rotation = draftRotation
        )
        cropBase = withContext(Dispatchers.Default) {
            ImageProcessor.apply(base, uncropped)
        }
    }

    LaunchedEffect(edited) {
        val bmp = edited ?: return@LaunchedEffect
        histogram = withContext(Dispatchers.Default) { ImageProcessor.histogram(bmp) }
    }

    // Estimated output file size for the export dialog: compress
    // the working image at the chosen quality and scale the result
    // by the ratio of expected output pixels to working pixels.
    // JPEG only; PNG shows "―".
    LaunchedEffect(showExportDialog, exportSettings, edited, loaded, params) {
        if (!showExportDialog) return@LaunchedEffect
        val ld = loaded ?: return@LaunchedEffect
        val ed = edited ?: return@LaunchedEffect
        if (!exportSettings.jpeg) {
            estimatedSizeText = "―"
            return@LaunchedEffect
        }
        estimatedSizeText = withContext(Dispatchers.IO) {
            try {
                val baos = ByteArrayOutputStream()
                ed.compress(Bitmap.CompressFormat.JPEG, exportSettings.jpegQuality, baos)
                val targetPixels = estimateOutputPixels(ld, params, exportSettings)
                val workPixels = ed.width.toLong() * ed.height.toLong()
                val estBytes = if (workPixels > 0) {
                    baos.size().toDouble() * targetPixels.toDouble() / workPixels.toDouble()
                } else {
                    baos.size().toDouble()
                }
                if (estBytes >= 1024.0 * 1024.0) {
                    String.format("約 %.1f MB（目安）", estBytes / (1024.0 * 1024.0))
                } else {
                    String.format("約 %.0f KB（目安）", estBytes / 1024.0)
                }
            } catch (e: Exception) {
                "―"
            }
        }
    }

    // "Before" is the unedited starting point: the profiled
    // base when the standard profile is on (v0.13), the bare
    // base otherwise.
    val displayed = if (showBefore) {
        profiledBase ?: loaded?.base
    } else {
        edited
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            // Keep the bottom category bar clear of the system
            // navigation bar. In the legacy (non edge-to-edge)
            // window mode the decor already consumes these
            // insets, so this is a no-op there and only takes
            // effect if the window ever goes edge-to-edge.
            .windowInsetsPadding(WindowInsets.navigationBars)
            .background(Color(0xFF141518))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = "RawLab", fontSize = 20.sp, color = Color(0xFFE8EAED))
            Spacer(modifier = Modifier.width(8.dp))
            // Tapping the version opens the about dialog with the
            // development tools (v0.19.2).
            Text(
                text = "v0.19.2",
                fontSize = 12.sp,
                color = Color(0xFF9AA0A6),
                modifier = Modifier
                    .clickable { showAboutDialog = true }
                    .padding(vertical = 6.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            HistoryButton(
                redo = false,
                enabled = loaded != null && !cropMode && !loading &&
                    undoStack.isNotEmpty(),
                onClick = { undoEdit() }
            )
            HistoryButton(
                redo = true,
                enabled = loaded != null && !cropMode && !loading &&
                    redoStack.isNotEmpty(),
                onClick = { redoEdit() }
            )
            Spacer(modifier = Modifier.weight(1f))
            // Only 開く and the primary 書き出し live on the top
            // row (v0.17.1): with 情報 / 閉じる / リセット also
            // here, the row overflowed on narrow screens and
            // the export button was pushed off-screen entirely.
            // The secondary actions moved to the sub row below.
            TextButton(
                onClick = { launcher.launch(arrayOf("image/*", "application/octet-stream")) },
                enabled = !cropMode,
                contentPadding = PaddingValues(horizontal = 8.dp)
            ) {
                Text("開く", maxLines = 1)
            }
            FilledTonalButton(
                onClick = { showExportDialog = true },
                enabled = edited != null && !cropMode && !exporting
            ) {
                Text("書き出し", maxLines = 1)
            }
        }
        if (loaded != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = { showInfoDialog = true },
                    enabled = !cropMode,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) {
                    Text("情報", fontSize = 12.sp, maxLines = 1)
                }
                TextButton(
                    onClick = { closePhoto() },
                    enabled = !cropMode,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) {
                    Text("閉じる", fontSize = 12.sp, maxLines = 1)
                }
                Spacer(modifier = Modifier.weight(1f))
                TextButton(
                    onClick = { applyCommitted(EditParams()) },
                    enabled = !cropMode,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) {
                    Text("リセット", fontSize = 12.sp, maxLines = 1)
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(Color(0xFF2A2C30))
        )
        if (loaded != null) {
            Text(
                text = loaded?.infoText ?: "",
                fontSize = 11.sp,
                color = Color(0xFF9AA0A6),
                modifier = Modifier.padding(horizontal = 12.dp)
            )
        }
        if (status.isNotEmpty()) {
            Text(
                text = status,
                fontSize = 11.sp,
                color = Color(0xFF9AA0A6),
                modifier = Modifier.padding(horizontal = 12.dp)
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF0B0C0D))
                .onSizeChanged { imageBoxSize = it },
            contentAlignment = Alignment.Center
        ) {
            when {
                loading -> CircularProgressIndicator(color = Color(0xFFD0D3D8))
                cropMode && cropBase != null -> {
                    val cb = cropBase!!
                    Image(
                        bitmap = cb.asImageBitmap(),
                        contentDescription = "切り抜き中の画像",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                    // Geometry of the Fit-displayed image inside this
                    // Box, needed to map between screen pixels and
                    // normalized image coordinates.
                    val boxW = imageBoxSize.width.toFloat()
                    val boxH = imageBoxSize.height.toFloat()
                    val fitScale = if (boxW > 0f && boxH > 0f) {
                        minOf(boxW / cb.width, boxH / cb.height)
                    } else {
                        0f
                    }
                    val dispW = cb.width * fitScale
                    val dispH = cb.height * fitScale
                    val offX = (boxW - dispW) / 2f
                    val offY = (boxH - dispH) / 2f
                    if (fitScale > 0f) {
                        Canvas(
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(cb, imageBoxSize) {
                                    var dragMode = CropDrag.NONE
                                    detectDragGestures(
                                        onDragStart = { start ->
                                            val r = draftRect.value
                                            val handlePx = 28.dp.toPx()
                                            val corners = listOf(
                                                CropDrag.TL to Offset(
                                                    offX + r.left * dispW,
                                                    offY + r.top * dispH
                                                ),
                                                CropDrag.TR to Offset(
                                                    offX + r.right * dispW,
                                                    offY + r.top * dispH
                                                ),
                                                CropDrag.BL to Offset(
                                                    offX + r.left * dispW,
                                                    offY + r.bottom * dispH
                                                ),
                                                CropDrag.BR to Offset(
                                                    offX + r.right * dispW,
                                                    offY + r.bottom * dispH
                                                )
                                            )
                                            val hit = corners.firstOrNull { pair ->
                                                kotlin.math.abs(start.x - pair.second.x) <= handlePx &&
                                                    kotlin.math.abs(start.y - pair.second.y) <= handlePx
                                            }
                                            dragMode = when {
                                                hit != null -> hit.first
                                                start.x >= offX + r.left * dispW &&
                                                    start.x <= offX + r.right * dispW &&
                                                    start.y >= offY + r.top * dispH &&
                                                    start.y <= offY + r.bottom * dispH ->
                                                    CropDrag.MOVE
                                                else -> CropDrag.NONE
                                            }
                                        },
                                        onDrag = { change, dragAmount ->
                                            if (dragMode == CropDrag.NONE) {
                                                return@detectDragGestures
                                            }
                                            change.consume()
                                            val r = draftRect.value
                                            // Minimum size: about 10%
                                            // of the short side, in
                                            // normalized units.
                                            val minW = 0.1f * minOf(1f, dispH / dispW)
                                            val minH = 0.1f * minOf(1f, dispW / dispH)
                                            val dnx = dragAmount.x / dispW
                                            val dny = dragAmount.y / dispH
                                            draftRect.value = when (dragMode) {
                                                CropDrag.MOVE -> {
                                                    val dx = dnx.coerceIn(
                                                        -r.left, 1f - r.right
                                                    )
                                                    val dy = dny.coerceIn(
                                                        -r.top, 1f - r.bottom
                                                    )
                                                    CropRect(
                                                        r.left + dx, r.top + dy,
                                                        r.right + dx, r.bottom + dy
                                                    )
                                                }
                                                CropDrag.NONE -> r
                                                else -> resizeCropCorner(
                                                    r, dragMode, dnx, dny,
                                                    minW, minH,
                                                    cropAspect.value,
                                                    cb.width, cb.height
                                                )
                                            }
                                        },
                                        onDragEnd = { dragMode = CropDrag.NONE },
                                        onDragCancel = { dragMode = CropDrag.NONE }
                                    )
                                }
                        ) {
                            val r = draftRect.value
                            val x0 = offX + r.left * dispW
                            val y0 = offY + r.top * dispH
                            val x1 = offX + r.right * dispW
                            val y1 = offY + r.bottom * dispH
                            val dim = Color(0x99000000)
                            // Dim everything inside the displayed
                            // image but outside the crop rectangle.
                            drawRect(
                                color = dim,
                                topLeft = Offset(offX, offY),
                                size = androidx.compose.ui.geometry.Size(dispW, y0 - offY)
                            )
                            drawRect(
                                color = dim,
                                topLeft = Offset(offX, y1),
                                size = androidx.compose.ui.geometry.Size(dispW, offY + dispH - y1)
                            )
                            drawRect(
                                color = dim,
                                topLeft = Offset(offX, y0),
                                size = androidx.compose.ui.geometry.Size(x0 - offX, y1 - y0)
                            )
                            drawRect(
                                color = dim,
                                topLeft = Offset(x1, y0),
                                size = androidx.compose.ui.geometry.Size(offX + dispW - x1, y1 - y0)
                            )
                            drawRect(
                                color = Color.White,
                                topLeft = Offset(x0, y0),
                                size = androidx.compose.ui.geometry.Size(x1 - x0, y1 - y0),
                                style = Stroke(width = 2.dp.toPx())
                            )
                            // Corner handles: filled squares.
                            val handleSize = 14.dp.toPx()
                            val handleColor = Color.White
                            for (cx in listOf(x0, x1)) {
                                for (cy in listOf(y0, y1)) {
                                    drawRect(
                                        color = handleColor,
                                        topLeft = Offset(
                                            cx - handleSize / 2f,
                                            cy - handleSize / 2f
                                        ),
                                        size = androidx.compose.ui.geometry.Size(
                                            handleSize, handleSize
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
                displayed != null -> {
                    // In the 部分補正 category the photo drag is
                    // the local-adjustment editor (v0.9), so the
                    // long-press before/after gesture is not
                    // installed there - the overlay below takes
                    // the drags instead.
                    Image(
                        bitmap = displayed.asImageBitmap(),
                        contentDescription = "編集中の画像",
                        contentScale = ContentScale.Fit,
                        modifier = if (editCategory == EditCategory.LOCAL) {
                            Modifier.fillMaxSize()
                        } else {
                            Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    scaleX = zoomScale
                                    scaleY = zoomScale
                                    translationX = zoomOffset.x
                                    translationY = zoomOffset.y
                                }
                                .pointerInput(loaded) {
                                    detectTapGestures(
                                        onPress = {
                                            // The before image appears
                                            // only for a deliberate hold:
                                            // if the press ends (or is
                                            // cancelled by a pinch or
                                            // pan, whose moves the
                                            // transform detector
                                            // consumes) within 120 ms,
                                            // nothing happens. Only a
                                            // press still held after
                                            // the timeout shows it.
                                            val quick = withTimeoutOrNull(120L) {
                                                tryAwaitRelease()
                                            }
                                            if (quick == null) {
                                                showBefore = true
                                                tryAwaitRelease()
                                                showBefore = false
                                            }
                                        },
                                        onDoubleTap = { tap ->
                                            if (zoomScale > 1.01f) {
                                                zoomScale = 1f
                                                zoomOffset = Offset.Zero
                                            } else {
                                                val target = 2.5f
                                                val center = Offset(
                                                    size.width / 2f,
                                                    size.height / 2f
                                                )
                                                var off = (center - tap) *
                                                    (target - 1f)
                                                val maxX = (target - 1f) *
                                                    size.width / 2f
                                                val maxY = (target - 1f) *
                                                    size.height / 2f
                                                off = Offset(
                                                    off.x.coerceIn(-maxX, maxX),
                                                    off.y.coerceIn(-maxY, maxY)
                                                )
                                                zoomScale = target
                                                zoomOffset = off
                                            }
                                        }
                                    )
                                }
                                .pointerInput(loaded) {
                                    detectTransformGestures { centroid, pan, zoom, _ ->
                                        val oldScale = zoomScale
                                        val newScale = (oldScale * zoom)
                                            .coerceIn(1f, 5f)
                                        if (newScale <= 1f) {
                                            zoomScale = 1f
                                            zoomOffset = Offset.Zero
                                        } else {
                                            val center = Offset(
                                                size.width / 2f,
                                                size.height / 2f
                                            )
                                            var off = zoomOffset + pan +
                                                (centroid - center - zoomOffset) *
                                                (1f - newScale / oldScale)
                                            val maxX = (newScale - 1f) *
                                                size.width / 2f
                                            val maxY = (newScale - 1f) *
                                                size.height / 2f
                                            off = Offset(
                                                off.x.coerceIn(-maxX, maxX),
                                                off.y.coerceIn(-maxY, maxY)
                                            )
                                            zoomScale = newScale
                                            zoomOffset = off
                                        }
                                    }
                                }
                        }
                    )
                    if (loaded?.previewMode == true) {
                        Surface(
                            color = Color(0xCC2A2C30),
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(8.dp)
                        ) {
                            Text(
                                text = "プレビュー表示中",
                                fontSize = 12.sp,
                                color = Color(0xFFFFD54F),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                    if (showBefore) {
                        Surface(
                            color = Color(0xCC2A2C30),
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(8.dp)
                        ) {
                            Text(
                                text = "編集前",
                                fontSize = 12.sp,
                                color = Color(0xFFE8EAED),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                    if (editCategory == EditCategory.LOCAL) {
                        // Local adjustment overlay (v0.9): the
                        // optional red mask of the selected
                        // adjustment, plus a Canvas that draws its
                        // geometry and takes the drags - brush
                        // strokes are drawn, gradient handles are
                        // dragged. Coordinates are normalized
                        // against the displayed (edited) bitmap,
                        // matching the processor's mask space.
                        val dispBmp = displayed
                        val maskBmp = localMaskBitmap
                        if (showLocalMask && maskBmp != null) {
                            Image(
                                bitmap = maskBmp.asImageBitmap(),
                                contentDescription = "マスク表示",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                        Canvas(
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(selectedLocalId) {
                                    // dragHandle: 0 = start /
                                    // center, 1 = end / right
                                    // edge, 2 = bottom edge
                                    // (radial), 3 = linear
                                    // midpoint (moves both ends).
                                    var dragHandle = -1
                                    detectDragGestures(
                                        onDragStart = { start ->
                                            dragHandle = -1
                                            val adj = localAdjustments
                                                .firstOrNull {
                                                    it.id == selectedLocalId
                                                }
                                            val bmp = edited
                                            if (adj != null && bmp != null) {
                                                val geo = fitGeometry(
                                                    bmp.width, bmp.height,
                                                    size.width.toFloat(),
                                                    size.height.toFloat()
                                                )
                                                if (geo != null) {
                                                    val threshold = 32.dp.toPx()
                                                    when (adj.type) {
                                                        LocalAdjustType.BRUSH -> {
                                                            brushStrokeDraft.value =
                                                                listOf(
                                                                    geo.toNormalized(start)
                                                                )
                                                        }
                                                        LocalAdjustType.LINEAR -> {
                                                            val startPx = geo.toPx(
                                                                adj.startX, adj.startY
                                                            )
                                                            val endPx = geo.toPx(
                                                                adj.endX, adj.endY
                                                            )
                                                            val midPx = geo.toPx(
                                                                (adj.startX + adj.endX) / 2f,
                                                                (adj.startY + adj.endY) / 2f
                                                            )
                                                            dragHandle = when {
                                                                (start - startPx)
                                                                    .getDistance() <=
                                                                    threshold -> 0
                                                                (start - endPx)
                                                                    .getDistance() <=
                                                                    threshold -> 1
                                                                (start - midPx)
                                                                    .getDistance() <=
                                                                    threshold -> 3
                                                                else -> -1
                                                            }
                                                        }
                                                        LocalAdjustType.RADIAL -> {
                                                            val centerPx = geo.toPx(
                                                                adj.centerX, adj.centerY
                                                            )
                                                            val rightPx = geo.toPx(
                                                                adj.centerX + adj.radiusX,
                                                                adj.centerY
                                                            )
                                                            val bottomPx = geo.toPx(
                                                                adj.centerX,
                                                                adj.centerY + adj.radiusY
                                                            )
                                                            dragHandle = when {
                                                                (start - centerPx)
                                                                    .getDistance() <=
                                                                    threshold -> 0
                                                                (start - rightPx)
                                                                    .getDistance() <=
                                                                    threshold -> 1
                                                                (start - bottomPx)
                                                                    .getDistance() <=
                                                                    threshold -> 2
                                                                else -> -1
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        },
                                        onDrag = { change, dragAmount ->
                                            val adj = localAdjustments
                                                .firstOrNull {
                                                    it.id == selectedLocalId
                                                }
                                            val bmp = edited
                                            if (adj != null && bmp != null) {
                                                val geo = fitGeometry(
                                                    bmp.width, bmp.height,
                                                    size.width.toFloat(),
                                                    size.height.toFloat()
                                                )
                                                if (geo != null) {
                                                    when (adj.type) {
                                                        LocalAdjustType.BRUSH -> {
                                                            change.consume()
                                                            val n = geo
                                                                .toNormalized(
                                                                    change.position
                                                                )
                                                            val draft =
                                                                brushStrokeDraft.value
                                                            val last =
                                                                draft.lastOrNull()
                                                            if (last == null) {
                                                                brushStrokeDraft.value =
                                                                    listOf(n)
                                                            } else {
                                                                val dx =
                                                                    n.first - last.first
                                                                val dy =
                                                                    n.second - last.second
                                                                if (dx * dx + dy * dy >=
                                                                    0.0025f * 0.0025f
                                                                ) {
                                                                    brushStrokeDraft.value =
                                                                        draft + n
                                                                }
                                                            }
                                                        }
                                                        LocalAdjustType.LINEAR -> {
                                                            if (dragHandle >= 0) {
                                                                change.consume()
                                                                val n = geo
                                                                    .toNormalized(
                                                                        change.position
                                                                    )
                                                                when (dragHandle) {
                                                                    0 -> updateSelectedLocal {
                                                                        it.copy(
                                                                            startX = n.first,
                                                                            startY = n.second
                                                                        )
                                                                    }
                                                                    1 -> updateSelectedLocal {
                                                                        it.copy(
                                                                            endX = n.first,
                                                                            endY = n.second
                                                                        )
                                                                    }
                                                                    else -> {
                                                                        val dnx =
                                                                            dragAmount.x /
                                                                                geo.dispW
                                                                        val dny =
                                                                            dragAmount.y /
                                                                                geo.dispH
                                                                        updateSelectedLocal {
                                                                            it.copy(
                                                                                startX = (it.startX + dnx)
                                                                                    .coerceIn(0f, 1f),
                                                                                startY = (it.startY + dny)
                                                                                    .coerceIn(0f, 1f),
                                                                                endX = (it.endX + dnx)
                                                                                    .coerceIn(0f, 1f),
                                                                                endY = (it.endY + dny)
                                                                                    .coerceIn(0f, 1f)
                                                                            )
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                        }
                                                        LocalAdjustType.RADIAL -> {
                                                            if (dragHandle >= 0) {
                                                                change.consume()
                                                                val n = geo
                                                                    .toNormalized(
                                                                        change.position
                                                                    )
                                                                when (dragHandle) {
                                                                    0 -> updateSelectedLocal {
                                                                        it.copy(
                                                                            centerX = n.first,
                                                                            centerY = n.second
                                                                        )
                                                                    }
                                                                    1 -> updateSelectedLocal {
                                                                        it.copy(
                                                                            radiusX = kotlin.math
                                                                                .abs(
                                                                                    n.first -
                                                                                        it.centerX
                                                                                )
                                                                                .coerceIn(
                                                                                    0.03f, 1.5f
                                                                                )
                                                                        )
                                                                    }
                                                                    else -> updateSelectedLocal {
                                                                        it.copy(
                                                                            radiusY = kotlin.math
                                                                                .abs(
                                                                                    n.second -
                                                                                        it.centerY
                                                                                )
                                                                                .coerceIn(
                                                                                    0.03f, 1.5f
                                                                                )
                                                                        )
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        },
                                        onDragEnd = {
                                            val draft = brushStrokeDraft.value
                                            if (draft.isNotEmpty()) {
                                                val adj = localAdjustments
                                                    .firstOrNull {
                                                        it.id == selectedLocalId
                                                    }
                                                if (adj != null &&
                                                    adj.type ==
                                                    LocalAdjustType.BRUSH
                                                ) {
                                                    updateSelectedLocal {
                                                        it.copy(
                                                            strokes = it.strokes +
                                                                listOf(draft)
                                                        )
                                                    }
                                                }
                                                brushStrokeDraft.value =
                                                    emptyList()
                                            }
                                            dragHandle = -1
                                        },
                                        onDragCancel = {
                                            brushStrokeDraft.value = emptyList()
                                            dragHandle = -1
                                        }
                                    )
                                }
                        ) {
                            val adj = localAdjustments.firstOrNull {
                                it.id == selectedLocalId
                            }
                            if (adj != null) {
                                val geo = fitGeometry(
                                    dispBmp.width, dispBmp.height,
                                    size.width, size.height
                                )
                                if (geo != null) {
                                    val handleColor = Color.White
                                    when (adj.type) {
                                        LocalAdjustType.BRUSH -> {
                                            val radiusPx = adj.brushSize *
                                                minOf(geo.dispW, geo.dispH)
                                            val strokesToDraw =
                                                adj.strokes.map { it to 0.45f } +
                                                    listOf(
                                                        brushStrokeDraft.value to 0.85f
                                                    )
                                            for ((stroke, alpha) in strokesToDraw) {
                                                if (stroke.isEmpty()) continue
                                                val col = handleColor.copy(
                                                    alpha = alpha
                                                )
                                                if (stroke.size == 1) {
                                                    drawCircle(
                                                        color = col,
                                                        radius = radiusPx,
                                                        center = geo.toPx(
                                                            stroke[0].first,
                                                            stroke[0].second
                                                        )
                                                    )
                                                } else {
                                                    for (i in 0 until
                                                        stroke.size - 1) {
                                                        drawLine(
                                                            color = col,
                                                            start = geo.toPx(
                                                                stroke[i].first,
                                                                stroke[i].second
                                                            ),
                                                            end = geo.toPx(
                                                                stroke[i + 1].first,
                                                                stroke[i + 1].second
                                                            ),
                                                            strokeWidth = radiusPx * 2f,
                                                            cap = StrokeCap.Round
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                        LocalAdjustType.LINEAR -> {
                                            val startPx = geo.toPx(
                                                adj.startX, adj.startY
                                            )
                                            val endPx = geo.toPx(
                                                adj.endX, adj.endY
                                            )
                                            drawLine(
                                                color = handleColor.copy(
                                                    alpha = 0.9f
                                                ),
                                                start = startPx,
                                                end = endPx,
                                                strokeWidth = 2.dp.toPx()
                                            )
                                            val hr = 9.dp.toPx()
                                            for (hp in listOf(startPx, endPx)) {
                                                drawCircle(
                                                    color = handleColor,
                                                    radius = hr,
                                                    center = hp
                                                )
                                                drawCircle(
                                                    color = Color(0xFF1A1B1D),
                                                    radius = hr,
                                                    center = hp,
                                                    style = Stroke(
                                                        width = 1.5.dp.toPx()
                                                    )
                                                )
                                            }
                                            drawCircle(
                                                color = handleColor.copy(
                                                    alpha = 0.8f
                                                ),
                                                radius = 4.5.dp.toPx(),
                                                center = geo.toPx(
                                                    (adj.startX + adj.endX) / 2f,
                                                    (adj.startY + adj.endY) / 2f
                                                )
                                            )
                                        }
                                        LocalAdjustType.RADIAL -> {
                                            val cxPx = geo.offX +
                                                adj.centerX * geo.dispW
                                            val cyPx = geo.offY +
                                                adj.centerY * geo.dispH
                                            val rxPx = adj.radiusX * geo.dispW
                                            val ryPx = adj.radiusY * geo.dispH
                                            drawOval(
                                                color = handleColor.copy(
                                                    alpha = 0.9f
                                                ),
                                                topLeft = Offset(
                                                    cxPx - rxPx, cyPx - ryPx
                                                ),
                                                size = androidx.compose.ui.geometry
                                                    .Size(rxPx * 2f, ryPx * 2f),
                                                style = Stroke(
                                                    width = 2.dp.toPx()
                                                )
                                            )
                                            val hr = 9.dp.toPx()
                                            drawCircle(
                                                color = handleColor,
                                                radius = hr,
                                                center = Offset(cxPx, cyPx)
                                            )
                                            drawCircle(
                                                color = Color(0xFF1A1B1D),
                                                radius = hr,
                                                center = Offset(cxPx, cyPx),
                                                style = Stroke(
                                                    width = 1.5.dp.toPx()
                                                )
                                            )
                                            val er = 6.dp.toPx()
                                            drawCircle(
                                                color = handleColor,
                                                radius = er,
                                                center = Offset(cxPx + rxPx, cyPx)
                                            )
                                            drawCircle(
                                                color = handleColor,
                                                radius = er,
                                                center = Offset(cxPx, cyPx + ryPx)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    // Histogram overlay (v0.14): drawn over the
                    // photo's bottom-end corner on a translucent
                    // card instead of taking a strip of layout
                    // space under the photo.
                    val histOverlay = histogram
                    if (histOverlay != null) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(8.dp)
                                .background(
                                    Color(0xB3141517),
                                    RoundedCornerShape(8.dp)
                                )
                                .padding(horizontal = 6.dp, vertical = 4.dp)
                        ) {
                            HistogramView(
                                bins = histOverlay,
                                modifier = Modifier
                                    .width(148.dp)
                                    .height(52.dp)
                            )
                        }
                    }
                }
                else -> {
                    if (recents.isEmpty()) {
                        Text(
                            text = "「開く」から DNG / JPEG / PNG を選んでください",
                            color = Color(0xFF9AA0A6),
                            fontSize = 14.sp
                        )
                    } else {
                        // Recent-photos library (v0.8): tapping a
                        // row reopens the photo (its saved edits
                        // are restored by the usual per-photo
                        // storage); the delete button removes
                        // only the list entry.
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = "最近開いた写真",
                                fontSize = 13.sp,
                                color = Color(0xFF9AA0A6)
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            for (entry in recents) {
                                RecentRow(
                                    entry = entry,
                                    onOpen = {
                                        scope.launch {
                                            recents =
                                                withContext(Dispatchers.IO) {
                                                    recordRecent(
                                                        context, entry.uri,
                                                        entry.name
                                                    )
                                                }
                                        }
                                        currentUri = Uri.parse(entry.uri)
                                    },
                                    onRemove = {
                                        scope.launch {
                                            recents =
                                                withContext(Dispatchers.IO) {
                                                    removeRecent(
                                                        context, entry.uri
                                                    )
                                                }
                                        }
                                    }
                                )
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "「開く」から新しい写真も選べます",
                                fontSize = 11.sp,
                                color = Color(0xFF9AA0A6)
                            )
                        }
                    }
                }
            }
        }

        if (cropMode) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(272.dp)
                    .background(Color(0xFF1E2023))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Text(
                    text = "切り抜き：四隅を引いて大きさ、内側を引いて移動",
                    fontSize = 12.sp,
                    color = Color(0xFF9AA0A6)
                )
                Spacer(modifier = Modifier.height(8.dp))
                val cbForChips = cropBase
                val aspectOptions: List<Pair<String, Float?>> = listOf(
                    "自由" to null,
                    "元画像" to (
                        if (cbForChips != null && cbForChips.height > 0) {
                            cbForChips.width.toFloat() / cbForChips.height.toFloat()
                        } else {
                            null
                        }
                        ),
                    "1:1" to 1f,
                    "4:3" to (4f / 3f),
                    "3:2" to (3f / 2f),
                    "16:9" to (16f / 9f)
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                ) {
                    for ((label, aspect) in aspectOptions) {
                        val selected = if (aspect == null) {
                            cropAspect.value == null
                        } else {
                            cropAspect.value == aspect
                        }
                        Surface(
                            color = if (selected) {
                                Color(0xFFD0D3D8)
                            } else {
                                Color(0xFF2A2C30)
                            },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .padding(end = 8.dp)
                                .clickable {
                                    cropAspect.value = aspect
                                    val cbNow = cropBase
                                    if (aspect != null && cbNow != null) {
                                        draftRect.value = fitCropAspect(
                                            draftRect.value, aspect,
                                            cbNow.width, cbNow.height
                                        )
                                    }
                                }
                        ) {
                            Text(
                                text = label,
                                fontSize = 13.sp,
                                color = if (selected) {
                                    Color(0xFF1A1B1D)
                                } else {
                                    Color(0xFFE8EAED)
                                },
                                modifier = Modifier.padding(
                                    horizontal = 12.dp, vertical = 6.dp
                                )
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton(
                        onClick = { draftRotation = (draftRotation + 90) % 360 }
                    ) {
                        Text("回転 90°")
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(
                        onClick = {
                            draftRect.value = CropRect(0f, 0f, 1f, 1f)
                            cropAspect.value = null
                        }
                    ) {
                        Text("リセット")
                    }
                }
                Spacer(modifier = Modifier.weight(1f))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { cropMode = false }) {
                        Text("キャンセル")
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    FilledTonalButton(
                        onClick = {
                            val r = draftRect.value
                            applyCommitted(
                                params.copy(
                                    cropLeft = r.left,
                                    cropTop = r.top,
                                    cropRight = r.right,
                                    cropBottom = r.bottom,
                                    rotation = draftRotation
                                )
                            )
                            cropMode = false
                        }
                    ) {
                        Text("完了")
                    }
                }
            }
        } else {
        // The edit-history gesture callbacks (v0.8) are only
        // provided inside this panel, so an EditSlider elsewhere
        // (the export dialog's quality slider) never records
        // history.
        CompositionLocalProvider(
            LocalEditGesture provides EditGestureCallbacks(
                onStart = { beginEdit() },
                onEnd = { endEdit() }
            )
        ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(216.dp)
                .background(Color(0xFF1E2023))
                .padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            // The scroll viewport is exactly 4 slider rows tall
            // (4 x 44.dp = 176.dp) and the hint block below it is
            // a fixed 32.dp, so a row is never sliced in half at
            // rest or at the end of the scroll: in v0.4.1 the
            // 208.dp area with ~52.dp rows left the 4th row
            // (シャドウ) half hidden behind the category bar.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(176.dp)
                    .verticalScroll(rememberScrollState())
            ) {
            when (editCategory) {
                EditCategory.LIGHT -> {
                    AutoRow(
                        label = "自動トーン",
                        note = autoToneNote.ifEmpty {
                            "明るさ・白黒レベル・コントラスト・明瞭度などを場面に合わせて自動調整"
                        },
                        busy = autoBusy
                    ) {
                        runAuto(tone = true, wb = false)
                    }
                    EditSlider(
                        "露出", params.exposure, -3f, 3f, "%.2f",
                        onReset = { params = params.copy(exposure = 0f) }
                    ) {
                        params = params.copy(exposure = it)
                    }
                    EditSlider(
                        "コントラスト", params.contrast, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(contrast = 0f) }
                    ) {
                        params = params.copy(contrast = it)
                    }
                    EditSlider(
                        "ハイライト", params.highlights, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(highlights = 0f) }
                    ) {
                        params = params.copy(highlights = it)
                    }
                    EditSlider(
                        "シャドウ", params.shadows, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(shadows = 0f) }
                    ) {
                        params = params.copy(shadows = it)
                    }
                    EditSlider(
                        "白レベル", params.whites, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(whites = 0f) }
                    ) {
                        params = params.copy(whites = it)
                    }
                    EditSlider(
                        "黒レベル", params.blacks, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(blacks = 0f) }
                    ) {
                        params = params.copy(blacks = it)
                    }
                    // Dehaze (v0.9): a per-pixel approximation in
                    // ImageProcessor (dark-point stretch plus a
                    // saturation coupling for positive values, a
                    // lift toward hazy gray for negative ones).
                    EditSlider(
                        "かすみ除去", params.dehaze, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(dehaze = 0f) }
                    ) {
                        params = params.copy(dehaze = it)
                    }
                }
                EditCategory.COLOR -> {
                    AutoRow(
                        label = "自動WB",
                        note = autoWbNote.ifEmpty {
                            "白・グレーの部分から色温度と色かぶりを自動調整"
                        },
                        busy = autoBusy
                    ) {
                        runAuto(tone = false, wb = true)
                    }
                    EditSlider(
                        "色温度", params.temperature, -100f, 100f, "%.0f",
                        dotStart = Color(0xFF5B8DEF), dotEnd = Color(0xFFFFC93C),
                        onReset = { params = params.copy(temperature = 0f) }
                    ) {
                        params = params.copy(temperature = it)
                    }
                    EditSlider(
                        "色かぶり補正", params.tint, -100f, 100f, "%.0f",
                        dotStart = Color(0xFF66BB6A), dotEnd = Color(0xFFD63384),
                        onReset = { params = params.copy(tint = 0f) }
                    ) {
                        params = params.copy(tint = it)
                    }
                    EditSlider(
                        "彩度", params.saturation, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(saturation = 0f) }
                    ) {
                        params = params.copy(saturation = it)
                    }
                    EditSlider(
                        "自然な彩度", params.vibrance, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(vibrance = 0f) }
                    ) {
                        params = params.copy(vibrance = it)
                    }
                    // Colour matrix conversion (v0.5). This is a
                    // development setting, not a pixel edit: the
                    // switch is only live for a DNG that was
                    // developed from RAW data, and flipping it
                    // re-develops the base image from the original
                    // bytes with the new setting.
                    val cmLoaded = loaded
                    val cmAvailable = cmLoaded != null &&
                        cmLoaded.dngInfo?.isUncompressedRaw == true &&
                        !cmLoaded.previewMode
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "カラーマトリクス",
                            fontSize = 13.sp,
                            color = Color(0xFFE8EAED),
                            modifier = Modifier.width(92.dp)
                        )
                        Switch(
                            checked = useColorMatrix,
                            enabled = cmAvailable,
                            onCheckedChange = { checked ->
                                useColorMatrix = checked
                                currentUri?.let {
                                    storeColorMatrix(
                                        context, it.toString(), checked
                                    )
                                }
                                val ld = loaded
                                val info = ld?.dngInfo
                                if (ld != null && info != null &&
                                    info.isUncompressedRaw && !ld.previewMode
                                ) {
                                    scope.launch {
                                        status = "再現像中..."
                                        val newBase =
                                            withContext(Dispatchers.Default) {
                                                try {
                                                    val dev = DngParser
                                                        .developUncompressed(
                                                            ld.bytes, info,
                                                            WORK_MAX_DIM, checked,
                                                            useGainMap
                                                        )
                                                    if (dev != null) {
                                                        DngParser.applyOrientation(
                                                            dev, info.orientation
                                                        )
                                                    } else {
                                                        null
                                                    }
                                                } catch (e: Exception) {
                                                    null
                                                }
                                            }
                                        if (newBase != null) {
                                            loaded = ld.copy(base = newBase)
                                            status = if (checked) {
                                                "カラーマトリクス変換ONで再現像しました"
                                            } else {
                                                "カラーマトリクス変換OFFで再現像しました"
                                            }
                                        } else {
                                            status = "再現像に失敗しました"
                                        }
                                    }
                                }
                            }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (useColorMatrix) "ON" else "OFF",
                            fontSize = 12.sp,
                            color = Color(0xFF9AA0A6)
                        )
                    }
                    if (cmLoaded != null && !cmAvailable) {
                        Text(
                            text = "カラーマトリクス変換はDNGのRAW現像時のみ有効です" +
                                "（プレビュー表示・JPEG/PNGでは使えません）",
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            color = Color(0xFF9AA0A6),
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                    // Standard import profile (v0.13): the default
                    // look applied to the RAW development before
                    // any edit. A development setting like the
                    // colour matrix switch, stored per photo.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "標準プロファイル",
                            fontSize = 13.sp,
                            color = Color(0xFFE8EAED),
                            modifier = Modifier.width(92.dp)
                        )
                        Switch(
                            checked = useProfile,
                            enabled = cmAvailable,
                            onCheckedChange = { checked ->
                                useProfile = checked
                                currentUri?.let {
                                    storeProfile(
                                        context, it.toString(), checked
                                    )
                                }
                                status = if (checked) {
                                    "標準プロファイルをONにしました"
                                } else {
                                    "標準プロファイルをOFFにしました"
                                }
                            }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (useProfile) "ON" else "OFF",
                            fontSize = 12.sp,
                            color = Color(0xFF9AA0A6)
                        )
                    }
                    if (cmLoaded != null && !cmAvailable) {
                        Text(
                            text = "標準プロファイルはDNGのRAW現像時のみ有効です" +
                                "（プレビュー表示・JPEG/PNGはカメラ側の" +
                                "画作りが済んでいるため使いません）",
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            color = Color(0xFF9AA0A6),
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                }
                EditCategory.CURVE -> {
                    EditSlider(
                        "ハイライト", params.curveHighlights, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(curveHighlights = 0f) }
                    ) {
                        params = params.copy(curveHighlights = it)
                    }
                    EditSlider(
                        "ライト", params.curveLights, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(curveLights = 0f) }
                    ) {
                        params = params.copy(curveLights = it)
                    }
                    EditSlider(
                        "ダーク", params.curveDarks, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(curveDarks = 0f) }
                    ) {
                        params = params.copy(curveDarks = it)
                    }
                    EditSlider(
                        "シャドウ", params.curveShadows, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(curveShadows = 0f) }
                    ) {
                        params = params.copy(curveShadows = it)
                    }
                }
                EditCategory.HSL -> {
                    // Band chips on top; the three sliders below
                    // edit only the selected band. The chip row
                    // (~36.dp) plus three 44.dp rows fit the fixed
                    // 176.dp scroll viewport exactly.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(36.dp)
                            .horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        for (i in 0 until 8) {
                            HslBandChip(
                                name = HSL_BAND_NAMES[i],
                                swatch = HSL_BAND_COLORS[i],
                                selected = hslBand == i,
                                onClick = { hslBand = i }
                            )
                        }
                    }
                    EditSlider(
                        "色相", params.hslHue.getOrElse(hslBand) { 0f },
                        -100f, 100f, "%.0f",
                        onReset = { params = params.withHslHue(hslBand, 0f) }
                    ) {
                        params = params.withHslHue(hslBand, it)
                    }
                    EditSlider(
                        "彩度", params.hslSat.getOrElse(hslBand) { 0f },
                        -100f, 100f, "%.0f",
                        onReset = { params = params.withHslSat(hslBand, 0f) }
                    ) {
                        params = params.withHslSat(hslBand, it)
                    }
                    EditSlider(
                        "輝度", params.hslLum.getOrElse(hslBand) { 0f },
                        -100f, 100f, "%.0f",
                        onReset = { params = params.withHslLum(hslBand, 0f) }
                    ) {
                        params = params.withHslLum(hslBand, it)
                    }
                }
                EditCategory.GRADING -> {
                    // Range chips on top; the two sliders below
                    // edit the selected range's hue / saturation.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(36.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ExportChip("シャドウ", gradeRange == 0) { gradeRange = 0 }
                        ExportChip("中間調", gradeRange == 1) { gradeRange = 1 }
                        ExportChip("ハイライト", gradeRange == 2) { gradeRange = 2 }
                    }
                    val gradeHueNow = when (gradeRange) {
                        0 -> params.gradeShadowHue
                        1 -> params.gradeMidHue
                        else -> params.gradeHighHue
                    }
                    val gradeSatNow = when (gradeRange) {
                        0 -> params.gradeShadowSat
                        1 -> params.gradeMidSat
                        else -> params.gradeHighSat
                    }
                    EditSlider(
                        "色相", gradeHueNow, 0f, 360f, "%.0f",
                        dotEnd = Color(
                            android.graphics.Color.HSVToColor(
                                floatArrayOf(gradeHueNow, 1f, 1f)
                            )
                        ),
                        onReset = {
                            params = when (gradeRange) {
                                0 -> params.copy(gradeShadowHue = 0f)
                                1 -> params.copy(gradeMidHue = 0f)
                                else -> params.copy(gradeHighHue = 0f)
                            }
                        }
                    ) { v ->
                        params = when (gradeRange) {
                            0 -> params.copy(gradeShadowHue = v)
                            1 -> params.copy(gradeMidHue = v)
                            else -> params.copy(gradeHighHue = v)
                        }
                    }
                    EditSlider(
                        "彩度", gradeSatNow, 0f, 100f, "%.0f",
                        onReset = {
                            params = when (gradeRange) {
                                0 -> params.copy(gradeShadowSat = 0f)
                                1 -> params.copy(gradeMidSat = 0f)
                                else -> params.copy(gradeHighSat = 0f)
                            }
                        }
                    ) { v ->
                        params = when (gradeRange) {
                            0 -> params.copy(gradeShadowSat = v)
                            1 -> params.copy(gradeMidSat = v)
                            else -> params.copy(gradeHighSat = v)
                        }
                    }
                    Text(
                        text = "選んだ範囲の明るさの画素へ、指定した色相の色を" +
                            "彩度の量だけ寄せます（彩度0で無効）",
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        color = Color(0xFF9AA0A6),
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                }
                EditCategory.DETAIL -> {
                    // Spatial filters (v0.7, clarity added in
                    // v0.9), applied by DetailProcessor after the
                    // pixel edits, in the order colour NR -> luma
                    // NR -> clarity -> sharpen there regardless of
                    // this display order.
                    TextButton(
                        onClick = {
                            val base = loaded?.base
                            if (base != null) {
                                scope.launch {
                                    val est = withContext(Dispatchers.Default) {
                                        DetailProcessor.estimateColorNoise(base)
                                    }
                                    if (est.suggested <= 0f) {
                                        status = "目立つカラーノイズは" +
                                            "検出されませんでした"
                                    } else {
                                        applyCommitted(
                                            params.copy(
                                                detailNoiseColor = est.suggested,
                                                detailNoiseLuma = maxOf(
                                                    params.detailNoiseLuma,
                                                    est.suggested * 0.4f
                                                )
                                            )
                                        )
                                        status = String.format(
                                            "カラーノイズを検出（σ %.1f）→ " +
                                                "カラーノイズ低減 %.0f に" +
                                                "設定しました",
                                            est.sigma, est.suggested
                                        )
                                    }
                                }
                            }
                        }
                    ) {
                        Text("カラーノイズを自動で取る")
                    }
                    EditSlider(
                        "明瞭度", params.clarity, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(clarity = 0f) }
                    ) {
                        params = params.copy(clarity = it)
                    }
                    EditSlider(
                        "シャープネス", params.detailSharpen, 0f, 100f, "%.0f",
                        onReset = { params = params.copy(detailSharpen = 0f) }
                    ) {
                        params = params.copy(detailSharpen = it)
                    }
                    EditSlider(
                        "輝度ノイズ低減", params.detailNoiseLuma, 0f, 100f, "%.0f",
                        onReset = { params = params.copy(detailNoiseLuma = 0f) }
                    ) {
                        params = params.copy(detailNoiseLuma = it)
                    }
                    EditSlider(
                        "カラーノイズ低減", params.detailNoiseColor, 0f, 100f, "%.0f",
                        onReset = { params = params.copy(detailNoiseColor = 0f) }
                    ) {
                        params = params.copy(detailNoiseColor = it)
                    }
                    Text(
                        text = "ノイズ低減は色のムラ（カラー）と明るさのザラつき" +
                            "（輝度）を別々に抑えます。輝度側は輪郭を残すよう" +
                            "に効きます。カラー側は暗い部分に強く、色の濃い" +
                            "部分には弱く効くので、被写体の色は残ります。" +
                            "「カラーノイズを自動で取る」は写真からノイズの" +
                            "量を測って強さを決めます。明瞭度は中間調だけの" +
                            "局所コントラストで、マイナスで柔らかくなります",
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        color = Color(0xFF9AA0A6),
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                }
                EditCategory.LENS -> {
                    // GainMap lens correction (v0.7). Like the
                    // colour matrix switch, this is a development
                    // setting: only live for a DNG developed from
                    // RAW data, and flipping it re-develops the
                    // base image from the original bytes.
                    val gmLoaded = loaded
                    val gmInfo = gmLoaded?.dngInfo
                    val gmDeveloped = gmLoaded != null &&
                        gmInfo?.isUncompressedRaw == true &&
                        !gmLoaded.previewMode
                    val gmAvailable = gmDeveloped &&
                        gmInfo?.hasGainMap == true
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "レンズ補正",
                            fontSize = 13.sp,
                            color = Color(0xFFE8EAED),
                            modifier = Modifier.width(92.dp)
                        )
                        Switch(
                            checked = useGainMap,
                            enabled = gmAvailable,
                            onCheckedChange = { checked ->
                                useGainMap = checked
                                currentUri?.let {
                                    storeGainMap(
                                        context, it.toString(), checked
                                    )
                                }
                                val ld = loaded
                                val info = ld?.dngInfo
                                if (ld != null && info != null &&
                                    info.isUncompressedRaw && !ld.previewMode
                                ) {
                                    scope.launch {
                                        status = "再現像中..."
                                        val newBase =
                                            withContext(Dispatchers.Default) {
                                                try {
                                                    val dev = DngParser
                                                        .developUncompressed(
                                                            ld.bytes, info,
                                                            WORK_MAX_DIM,
                                                            useColorMatrix,
                                                            checked
                                                        )
                                                    if (dev != null) {
                                                        DngParser.applyOrientation(
                                                            dev, info.orientation
                                                        )
                                                    } else {
                                                        null
                                                    }
                                                } catch (e: Exception) {
                                                    null
                                                }
                                            }
                                        if (newBase != null) {
                                            loaded = ld.copy(base = newBase)
                                            status = if (checked) {
                                                "レンズ補正（GainMap）ONで再現像しました"
                                            } else {
                                                "レンズ補正（GainMap）OFFで再現像しました"
                                            }
                                        } else {
                                            status = "再現像に失敗しました"
                                        }
                                    }
                                }
                            }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (useGainMap) "ON" else "OFF",
                            fontSize = 12.sp,
                            color = Color(0xFF9AA0A6)
                        )
                    }
                    if (gmLoaded != null) {
                        Text(
                            text = when {
                                !gmDeveloped ->
                                    "レンズ補正（GainMap）はDNGのRAW現像時のみ" +
                                        "有効です（プレビュー表示・JPEG/PNGでは" +
                                        "使えません）"
                                gmInfo?.hasGainMap != true ->
                                    "この写真にはGainMapが含まれていません"
                                gmInfo?.gainMapIsIdentity == true ->
                                    "この写真のGainMapは補正なし（全て1.0）の" +
                                        "ため、ON/OFFで見た目は変わりません"
                                else ->
                                    "GainMapによる周辺光量補正が使えます"
                            },
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            color = Color(0xFF9AA0A6),
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                    // Manual vignette: an ordinary pixel edit,
                    // available for every image, not just DNG.
                    EditSlider(
                        "周辺光量", params.vignette, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(vignette = 0f) }
                    ) {
                        params = params.copy(vignette = it)
                    }
                    // Chromatic aberration + distortion (v0.17).
                    // The DNG carries no lens profile, so the CA
                    // values are estimated from the photo itself
                    // and can be fine-tuned with the sliders.
                    TextButton(
                        onClick = {
                            val base = profiledBase ?: loaded?.base
                            if (base != null) {
                                scope.launch {
                                    val est = withContext(Dispatchers.Default) {
                                        LensCorrector.estimateCa(base)
                                    }
                                    if (est == null) {
                                        status = "色収差を測れる輪郭が" +
                                            "見つかりませんでした"
                                    } else {
                                        applyCommitted(
                                            params.copy(
                                                caRed = est.first,
                                                caBlue = est.second
                                            )
                                        )
                                        status = String.format(
                                            "色収差を自動補正しました" +
                                                "（赤 %.0f / 青 %.0f）",
                                            est.first, est.second
                                        )
                                    }
                                }
                            }
                        }
                    ) {
                        Text("色収差を自動補正")
                    }
                    EditSlider(
                        "色収差（赤）", params.caRed, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(caRed = 0f) }
                    ) {
                        params = params.copy(caRed = it)
                    }
                    EditSlider(
                        "色収差（青）", params.caBlue, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(caBlue = 0f) }
                    ) {
                        params = params.copy(caBlue = it)
                    }
                    EditSlider(
                        "歪曲", params.distortion, -100f, 100f, "%.0f",
                        onReset = { params = params.copy(distortion = 0f) }
                    ) {
                        params = params.copy(distortion = it)
                    }
                    Text(
                        text = "色収差は周辺の色づき（フリンジ）を、" +
                            "歪曲は直線の曲がりを補正します。歪曲は" +
                            "プラスで樽型、マイナスで糸巻き型の補正に" +
                            "なります。どちらも切り抜きより前に適用" +
                            "されます",
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        color = Color(0xFF9AA0A6),
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                }
                EditCategory.LOCAL -> {
                    // Local adjustments (v0.9). The geometry is
                    // edited by dragging on the photo (see the
                    // overlay in the image area); this panel adds
                    // and selects adjustments and edits the
                    // selected one's values. The EditSliders here
                    // write to the adjustment list, not to params,
                    // so the gesture callbacks around the panel
                    // simply find no params change and record no
                    // history - local adjustments are outside the
                    // undo history by design.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(36.dp)
                            .horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ExportChip("+ ブラシ", false) {
                            addLocalAdjustment(LocalAdjustType.BRUSH)
                        }
                        ExportChip("+ 線形", false) {
                            addLocalAdjustment(LocalAdjustType.LINEAR)
                        }
                        ExportChip("+ 放射", false) {
                            addLocalAdjustment(LocalAdjustType.RADIAL)
                        }
                    }
                    if (localAdjustments.isEmpty()) {
                        Text(
                            text = "上のボタンで部分補正を追加します。" +
                                "ブラシは写真をなぞって描き、線形／放射は" +
                                "写真上のハンドルを引いて位置を決めます",
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            color = Color(0xFF9AA0A6),
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                    for (adj in localAdjustments) {
                        LocalAdjustRow(
                            name = localDisplayName(adj),
                            selected = adj.id == selectedLocalId,
                            onSelect = { selectedLocalId = adj.id },
                            onDelete = {
                                localAdjustments =
                                    localAdjustments.filter { it.id != adj.id }
                                if (selectedLocalId == adj.id) {
                                    selectedLocalId = null
                                }
                            }
                        )
                    }
                    val sel = localAdjustments.firstOrNull {
                        it.id == selectedLocalId
                    }
                    if (sel != null) {
                        if (sel.type == LocalAdjustType.BRUSH) {
                            EditSlider(
                                "ブラシサイズ",
                                sel.brushSize.coerceIn(0.01f, 0.30f) * 100f,
                                1f, 30f, "%.0f",
                                onReset = {
                                    updateSelectedLocal {
                                        it.copy(brushSize = 0.08f)
                                    }
                                }
                            ) { v ->
                                updateSelectedLocal {
                                    it.copy(brushSize = v / 100f)
                                }
                            }
                        }
                        if (sel.type == LocalAdjustType.RADIAL) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(36.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                ExportChip("内側", !sel.invert) {
                                    updateSelectedLocal {
                                        it.copy(invert = false)
                                    }
                                }
                                ExportChip("外側", sel.invert) {
                                    updateSelectedLocal {
                                        it.copy(invert = true)
                                    }
                                }
                                Text(
                                    text = "補正する側",
                                    fontSize = 11.sp,
                                    color = Color(0xFF9AA0A6)
                                )
                            }
                        }
                        EditSlider(
                            "露出", sel.values.exposure, -3f, 3f, "%.2f",
                            onReset = {
                                updateSelectedLocal {
                                    it.copy(
                                        values = it.values.copy(exposure = 0f)
                                    )
                                }
                            }
                        ) { v ->
                            updateSelectedLocal {
                                it.copy(values = it.values.copy(exposure = v))
                            }
                        }
                        EditSlider(
                            "コントラスト", sel.values.contrast,
                            -100f, 100f, "%.0f",
                            onReset = {
                                updateSelectedLocal {
                                    it.copy(
                                        values = it.values.copy(contrast = 0f)
                                    )
                                }
                            }
                        ) { v ->
                            updateSelectedLocal {
                                it.copy(values = it.values.copy(contrast = v))
                            }
                        }
                        EditSlider(
                            "ハイライト", sel.values.highlights,
                            -100f, 100f, "%.0f",
                            onReset = {
                                updateSelectedLocal {
                                    it.copy(
                                        values = it.values.copy(highlights = 0f)
                                    )
                                }
                            }
                        ) { v ->
                            updateSelectedLocal {
                                it.copy(values = it.values.copy(highlights = v))
                            }
                        }
                        EditSlider(
                            "シャドウ", sel.values.shadows,
                            -100f, 100f, "%.0f",
                            onReset = {
                                updateSelectedLocal {
                                    it.copy(
                                        values = it.values.copy(shadows = 0f)
                                    )
                                }
                            }
                        ) { v ->
                            updateSelectedLocal {
                                it.copy(values = it.values.copy(shadows = v))
                            }
                        }
                        EditSlider(
                            "彩度", sel.values.saturation,
                            -100f, 100f, "%.0f",
                            onReset = {
                                updateSelectedLocal {
                                    it.copy(
                                        values = it.values.copy(saturation = 0f)
                                    )
                                }
                            }
                        ) { v ->
                            updateSelectedLocal {
                                it.copy(values = it.values.copy(saturation = v))
                            }
                        }
                        EditSlider(
                            "色温度", sel.values.temperature,
                            -100f, 100f, "%.0f",
                            onReset = {
                                updateSelectedLocal {
                                    it.copy(
                                        values = it.values.copy(temperature = 0f)
                                    )
                                }
                            }
                        ) { v ->
                            updateSelectedLocal {
                                it.copy(values = it.values.copy(temperature = v))
                            }
                        }
                        EditSlider(
                            "フェザー", sel.feather, 0f, 100f, "%.0f",
                            onReset = {
                                updateSelectedLocal {
                                    it.copy(feather = 50f)
                                }
                            }
                        ) { v ->
                            updateSelectedLocal { it.copy(feather = v) }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "マスク表示",
                                fontSize = 13.sp,
                                color = Color(0xFFE8EAED),
                                modifier = Modifier.width(92.dp)
                            )
                            Switch(
                                checked = showLocalMask,
                                onCheckedChange = { showLocalMask = it }
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (showLocalMask) "ON" else "OFF",
                                fontSize = 12.sp,
                                color = Color(0xFF9AA0A6)
                            )
                        }
                        Text(
                            text = when (sel.type) {
                                LocalAdjustType.BRUSH ->
                                    "写真をなぞると、その軌跡の内側だけに" +
                                        "補正が効きます"
                                LocalAdjustType.LINEAR ->
                                    "写真上の両端のハンドルで向きと幅を、" +
                                        "中央の点で位置を動かします"
                                LocalAdjustType.RADIAL ->
                                    "写真上の中央のハンドルで移動、右と下の" +
                                        "点で大きさを変えます"
                            },
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            color = Color(0xFF9AA0A6),
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                }
            }
            }
            Column(modifier = Modifier.height(32.dp)) {
                Text(
                    text = "バーをダブルタップすると、その項目だけ初期値に戻ります",
                    fontSize = 11.sp,
                    lineHeight = 13.sp,
                    maxLines = 1,
                    color = Color(0xFF9AA0A6),
                    modifier = Modifier.padding(top = 3.dp)
                )
                Text(
                    text = if (editCategory == EditCategory.LOCAL) {
                        "部分補正の選択中は、写真をドラッグして編集します"
                    } else {
                        "長押しで編集前、ピンチ／ダブルタップで拡大できます"
                    },
                    fontSize = 11.sp,
                    lineHeight = 13.sp,
                    maxLines = 1,
                    color = Color(0xFF9AA0A6)
                )
            }
        }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .background(Color(0xFF191A1C))
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CategoryBarItem(
                label = "自動",
                selected = false,
                onClick = {
                    // One tap = auto tone only, keeping the as-shot
                    // white balance like Lightroom's Auto (v0.19.1;
                    // v0.19 also ran auto WB here, which cooled
                    // warm daylight scenes). Auto WB has its own
                    // button at the top of the カラー panel.
                    if (loaded != null) {
                        runAuto(tone = true, wb = false)
                        editCategory = EditCategory.LIGHT
                    }
                }
            ) { tint ->
                // Sparkle: a four-point star.
                val cx = size.width / 2f
                val cy = size.height / 2f
                val r = size.width * 0.44f
                val ir = r * 0.30f
                val path = Path()
                path.moveTo(cx, cy - r)
                path.lineTo(cx + ir, cy - ir)
                path.lineTo(cx + r, cy)
                path.lineTo(cx + ir, cy + ir)
                path.lineTo(cx, cy + r)
                path.lineTo(cx - ir, cy + ir)
                path.lineTo(cx - r, cy)
                path.lineTo(cx - ir, cy - ir)
                path.close()
                drawPath(path, color = tint)
            }
            CategoryBarItem(
                label = "ライト",
                selected = editCategory == EditCategory.LIGHT,
                onClick = { editCategory = EditCategory.LIGHT }
            ) { tint ->
                // Sun: a circle with eight rays.
                val cx = size.width / 2f
                val cy = size.height / 2f
                drawCircle(
                    color = tint,
                    radius = size.width * 0.19f,
                    center = Offset(cx, cy),
                    style = Stroke(width = 1.8.dp.toPx())
                )
                for (i in 0 until 8) {
                    val a = i * PI / 4.0
                    val r1 = size.width * 0.29f
                    val r2 = size.width * 0.42f
                    drawLine(
                        color = tint,
                        start = Offset(
                            cx + (cos(a) * r1).toFloat(),
                            cy + (sin(a) * r1).toFloat()
                        ),
                        end = Offset(
                            cx + (cos(a) * r2).toFloat(),
                            cy + (sin(a) * r2).toFloat()
                        ),
                        strokeWidth = 1.8.dp.toPx()
                    )
                }
            }
            CategoryBarItem(
                label = "カラー",
                selected = editCategory == EditCategory.COLOR,
                onClick = { editCategory = EditCategory.COLOR }
            ) { tint ->
                // Three overlapping circles (color mixing).
                val rad = size.width * 0.23f
                val stroke = Stroke(width = 1.8.dp.toPx())
                drawCircle(
                    color = tint, radius = rad,
                    center = Offset(size.width * 0.36f, size.height * 0.36f),
                    style = stroke
                )
                drawCircle(
                    color = tint, radius = rad,
                    center = Offset(size.width * 0.64f, size.height * 0.36f),
                    style = stroke
                )
                drawCircle(
                    color = tint, radius = rad,
                    center = Offset(size.width * 0.5f, size.height * 0.62f),
                    style = stroke
                )
            }
            CategoryBarItem(
                label = "カーブ",
                selected = editCategory == EditCategory.CURVE,
                onClick = { editCategory = EditCategory.CURVE }
            ) { tint ->
                // Tone curve glyph: a faint diagonal reference
                // line with an S-curve over it.
                drawLine(
                    color = tint.copy(alpha = 0.45f),
                    start = Offset(size.width * 0.14f, size.height * 0.86f),
                    end = Offset(size.width * 0.86f, size.height * 0.14f),
                    strokeWidth = 1.2.dp.toPx()
                )
                val path = Path()
                path.moveTo(size.width * 0.14f, size.height * 0.86f)
                path.cubicTo(
                    size.width * 0.45f, size.height * 0.86f,
                    size.width * 0.55f, size.height * 0.14f,
                    size.width * 0.86f, size.height * 0.14f
                )
                drawPath(
                    path, color = tint,
                    style = Stroke(width = 1.8.dp.toPx())
                )
            }
            CategoryBarItem(
                label = "HSL",
                selected = editCategory == EditCategory.HSL,
                onClick = { editCategory = EditCategory.HSL }
            ) { tint ->
                // Hue wheel: six coloured arc segments around a
                // small centre circle. The segments use real hue
                // colours (this glyph is the one place the bar
                // shows colour), the centre keeps the bar tint.
                val strokeW = 3.2.dp.toPx()
                val inset = strokeW / 2f + 1f
                val arcSize = androidx.compose.ui.geometry.Size(
                    size.width - inset * 2, size.height - inset * 2
                )
                for (seg in 0 until 6) {
                    drawArc(
                        color = Color.hsv(seg * 60f, 0.75f, 0.92f),
                        startAngle = seg * 60f - 90f,
                        sweepAngle = 60f,
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = arcSize,
                        style = Stroke(width = strokeW)
                    )
                }
                drawCircle(
                    color = tint,
                    radius = size.width * 0.10f,
                    center = Offset(size.width / 2f, size.height / 2f)
                )
            }
            CategoryBarItem(
                label = "グレーディング",
                selected = editCategory == EditCategory.GRADING,
                onClick = { editCategory = EditCategory.GRADING }
            ) { tint ->
                // Grading wheel: a circle split into three
                // sectors by lines from the centre.
                val cx = size.width / 2f
                val cy = size.height / 2f
                val rad = size.width * 0.40f
                drawCircle(
                    color = tint,
                    radius = rad,
                    center = Offset(cx, cy),
                    style = Stroke(width = 1.8.dp.toPx())
                )
                for (i in 0 until 3) {
                    val a = -PI / 2.0 + i * 2.0 * PI / 3.0
                    drawLine(
                        color = tint,
                        start = Offset(cx, cy),
                        end = Offset(
                            cx + (cos(a) * rad).toFloat(),
                            cy + (sin(a) * rad).toFloat()
                        ),
                        strokeWidth = 1.8.dp.toPx()
                    )
                }
                drawCircle(
                    color = tint,
                    radius = size.width * 0.06f,
                    center = Offset(cx, cy)
                )
            }
            CategoryBarItem(
                label = "ディテール",
                selected = editCategory == EditCategory.DETAIL,
                onClick = { editCategory = EditCategory.DETAIL }
            ) { tint ->
                // Sharpness glyph: a diamond (fine detail) with
                // a filled centre point.
                val cx = size.width / 2f
                val cy = size.height / 2f
                val r = size.width * 0.40f
                val path = Path()
                path.moveTo(cx, cy - r)
                path.lineTo(cx + r, cy)
                path.lineTo(cx, cy + r)
                path.lineTo(cx - r, cy)
                path.close()
                drawPath(
                    path, color = tint,
                    style = Stroke(width = 1.8.dp.toPx())
                )
                drawCircle(
                    color = tint,
                    radius = size.width * 0.07f,
                    center = Offset(cx, cy)
                )
            }
            CategoryBarItem(
                label = "レンズ",
                selected = editCategory == EditCategory.LENS,
                onClick = { editCategory = EditCategory.LENS }
            ) { tint ->
                // Lens glyph: two concentric circles.
                val cx = size.width / 2f
                val cy = size.height / 2f
                val stroke = Stroke(width = 1.8.dp.toPx())
                drawCircle(
                    color = tint,
                    radius = size.width * 0.40f,
                    center = Offset(cx, cy),
                    style = stroke
                )
                drawCircle(
                    color = tint,
                    radius = size.width * 0.19f,
                    center = Offset(cx, cy),
                    style = stroke
                )
            }
            CategoryBarItem(
                label = "部分補正",
                selected = editCategory == EditCategory.LOCAL,
                onClick = { editCategory = EditCategory.LOCAL }
            ) { tint ->
                // Local adjustment glyph: a radial-gradient
                // circle with a brush stroke crossing it.
                val cx = size.width * 0.60f
                val cy = size.height * 0.40f
                drawCircle(
                    color = tint,
                    radius = size.width * 0.26f,
                    center = Offset(cx, cy),
                    style = Stroke(width = 1.8.dp.toPx())
                )
                drawCircle(
                    color = tint,
                    radius = size.width * 0.07f,
                    center = Offset(cx, cy)
                )
                drawLine(
                    color = tint,
                    start = Offset(size.width * 0.14f, size.height * 0.86f),
                    end = Offset(size.width * 0.42f, size.height * 0.58f),
                    strokeWidth = 3.2.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawCircle(
                    color = tint,
                    radius = size.width * 0.08f,
                    center = Offset(size.width * 0.14f, size.height * 0.86f)
                )
            }
            CategoryBarItem(
                label = "切り抜き",
                selected = false,
                onClick = {
                    if (loaded != null) {
                        draftRect.value = CropRect(
                            params.cropLeft, params.cropTop,
                            params.cropRight, params.cropBottom
                        )
                        draftRotation = params.rotation
                        cropAspect.value = null
                        cropMode = true
                    }
                }
            ) { tint ->
                // Two overlapping squares (crop glyph).
                val stroke = Stroke(width = 1.8.dp.toPx())
                val sq = size.width * 0.52f
                drawRect(
                    color = tint,
                    topLeft = Offset(size.width * 0.12f, size.height * 0.12f),
                    size = androidx.compose.ui.geometry.Size(sq, sq),
                    style = stroke
                )
                drawRect(
                    color = tint,
                    topLeft = Offset(size.width * 0.36f, size.height * 0.36f),
                    size = androidx.compose.ui.geometry.Size(sq, sq),
                    style = stroke
                )
            }
            CategoryBarItem(
                label = "プリセット",
                selected = false,
                onClick = {
                    if (loaded != null) {
                        userPresets = loadUserPresets(context)
                        showPresetDialog = true
                    } else {
                        status = "写真を開いてからプリセットを使えます"
                    }
                }
            ) { tint ->
                // Preset glyph: three slider tracks with a knob
                // on each, at different positions.
                val knobX = listOf(0.38f, 0.64f, 0.46f)
                for (row in 0 until 3) {
                    val y = size.height * (0.26f + row * 0.24f)
                    drawLine(
                        color = tint,
                        start = Offset(size.width * 0.14f, y),
                        end = Offset(size.width * 0.86f, y),
                        strokeWidth = 1.8.dp.toPx()
                    )
                    drawCircle(
                        color = tint,
                        radius = size.width * 0.09f,
                        center = Offset(size.width * knobX[row], y)
                    )
                }
            }
            CategoryBarItem(
                label = "コピー",
                selected = false,
                onClick = {
                    val ld = loaded
                    if (ld != null) {
                        storeCopiedParams(context, params, ld.fileName)
                        status = "編集設定をコピーしました" +
                            "（切り抜き・回転・部分補正は除きます）"
                    } else {
                        status = "写真を開いてからコピーできます"
                    }
                }
            ) { tint ->
                // Copy glyph: two overlapping rectangles.
                val stroke = Stroke(width = 1.8.dp.toPx())
                drawRect(
                    color = tint,
                    topLeft = Offset(size.width * 0.30f, size.height * 0.14f),
                    size = androidx.compose.ui.geometry.Size(
                        size.width * 0.52f, size.height * 0.60f
                    ),
                    style = stroke
                )
                drawRect(
                    color = tint,
                    topLeft = Offset(size.width * 0.16f, size.height * 0.28f),
                    size = androidx.compose.ui.geometry.Size(
                        size.width * 0.52f, size.height * 0.60f
                    ),
                    style = stroke
                )
            }
            CategoryBarItem(
                label = "貼付",
                selected = false,
                onClick = {
                    val copied = loadCopiedParams(context)
                    if (loaded == null) {
                        status = "写真を開いてから貼り付けできます"
                    } else if (copied == null) {
                        status = "先に写真の編集設定をコピーしてください"
                    } else {
                        // The target photo keeps its own crop and
                        // rotation; everything else is replaced.
                        applyCommitted(
                            copied.copy(
                                cropLeft = params.cropLeft,
                                cropTop = params.cropTop,
                                cropRight = params.cropRight,
                                cropBottom = params.cropBottom,
                                rotation = params.rotation
                            )
                        )
                        val srcName = loadCopiedSourceName(context)
                        status = if (srcName.isNotEmpty()) {
                            "編集設定を貼り付けました（" + srcName + "）"
                        } else {
                            "編集設定を貼り付けました"
                        }
                    }
                }
            ) { tint ->
                // Paste glyph: a clipboard with a clip on top.
                val stroke = Stroke(width = 1.8.dp.toPx())
                drawRect(
                    color = tint,
                    topLeft = Offset(size.width * 0.24f, size.height * 0.18f),
                    size = androidx.compose.ui.geometry.Size(
                        size.width * 0.52f, size.height * 0.68f
                    ),
                    style = stroke
                )
                drawRect(
                    color = tint,
                    topLeft = Offset(size.width * 0.38f, size.height * 0.10f),
                    size = androidx.compose.ui.geometry.Size(
                        size.width * 0.24f, size.height * 0.16f
                    ),
                    style = stroke
                )
            }
        }
        }

        if (showAboutDialog) {
            AlertDialog(
                onDismissRequest = { showAboutDialog = false },
                title = { Text("RawLab v0.19.2") },
                text = {
                    Column {
                        Text(
                            text = "開発用ツール",
                            fontSize = 14.sp,
                            color = Color(0xFFE8EAED)
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "レンズ情報を調べる：この端末の各カメラ（レンズ）について、" +
                                "Androidに登録されている歪曲・光学中心・周辺減光などの補正情報を" +
                                "一覧にします。カメラの権限を求められます（撮影はしません）。",
                            fontSize = 12.sp,
                            color = Color(0xFF9AA0A6)
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showAboutDialog = false
                            startLensProbe()
                        },
                        enabled = !lensProbeBusy
                    ) {
                        Text(if (lensProbeBusy) "調べています…" else "レンズ情報を調べる")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showAboutDialog = false }) {
                        Text("閉じる")
                    }
                }
            )
        }

        val reportNow = lensReport
        if (reportNow != null) {
            AlertDialog(
                onDismissRequest = { lensReport = null },
                title = { Text("レンズ情報") },
                text = {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            text = reportNow,
                            fontSize = 10.sp,
                            lineHeight = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Color(0xFFE8EAED)
                        )
                    }
                },
                confirmButton = {
                    Row {
                        TextButton(
                            onClick = {
                                val send = Intent(Intent.ACTION_SEND)
                                send.setType("text/plain")
                                send.putExtra(Intent.EXTRA_TEXT, reportNow)
                                send.putExtra(Intent.EXTRA_SUBJECT, "RawLab レンズ情報")
                                try {
                                    context.startActivity(
                                        Intent.createChooser(send, "レンズ情報を送る")
                                    )
                                } catch (e: Exception) {
                                    status = "共有できるアプリが見つかりませんでした"
                                }
                            }
                        ) {
                            Text("共有")
                        }
                        TextButton(
                            onClick = {
                                val ok = saveTextToDownloads(
                                    context,
                                    "RawLab_lensinfo_" + System.currentTimeMillis() + ".txt",
                                    reportNow
                                )
                                status = if (ok) {
                                    "レンズ情報を Download/RawLab に保存しました"
                                } else {
                                    "レンズ情報を保存できませんでした（「共有」をお使いください）"
                                }
                                Toast.makeText(context, status, Toast.LENGTH_SHORT).show()
                            }
                        ) {
                            Text("保存")
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { lensReport = null }) {
                        Text("閉じる")
                    }
                }
            )
        }

        if (showInfoDialog && loaded != null) {
            val info = loaded!!
            val ex = info.exif
            AlertDialog(
                onDismissRequest = { showInfoDialog = false },
                title = { Text("撮影情報") },
                text = {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        @Composable
                        fun infoRow(label: String, value: String) {
                            Row {
                                Text(
                                    text = label,
                                    fontSize = 13.sp,
                                    color = Color(0xFF9AA0A6),
                                    modifier = Modifier.width(96.dp)
                                )
                                Text(text = value, fontSize = 13.sp)
                            }
                        }
                        if (info.fileName.isNotEmpty()) {
                            infoRow("ファイル名", info.fileName)
                        }
                        infoRow(
                            "画像サイズ",
                            "" + info.fullWidth + " x " + info.fullHeight
                        )
                        if (info.previewMode) {
                            infoRow("表示", "埋め込みプレビュー")
                        }
                        if (ex != null) {
                            ex.dateTimeOriginal?.let {
                                infoRow("撮影日時", formatExifDateTime(it))
                            }
                            ex.exposureTimeSec?.let {
                                infoRow(
                                    "シャッター速度",
                                    formatShutterSpeed(it)
                                )
                            }
                            ex.fNumber?.let {
                                infoRow("絞り", "F" + formatDecimal(it, 1))
                            }
                            ex.iso?.let { infoRow("ISO", "" + it) }
                            ex.focalLengthMm?.let {
                                infoRow(
                                    "焦点距離",
                                    formatDecimal(it, 2) + " mm"
                                )
                            }
                            ex.exposureBiasEv?.let {
                                infoRow("露出補正", formatExposureBias(it))
                            }
                            ex.lensModel?.takeIf { it.isNotEmpty() }?.let {
                                infoRow("レンズ", it)
                            }
                        } else {
                            Text(
                                text = "このファイルに撮影情報（EXIF）は" +
                                    "含まれていません",
                                fontSize = 13.sp,
                                color = Color(0xFF9AA0A6)
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showInfoDialog = false }) {
                        Text("閉じる")
                    }
                }
            )
        }

        if (showExportDialog) {
            val settingsNow = exportSettings
            AlertDialog(
                onDismissRequest = { showExportDialog = false },
                title = { Text("書き出し設定") },
                text = {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            text = "形式",
                            fontSize = 12.sp,
                            color = Color(0xFF9AA0A6)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Row {
                            ExportChip("JPEG", settingsNow.jpeg) {
                                val next = settingsNow.copy(jpeg = true)
                                exportSettings = next
                                storeExportSettings(context, next)
                            }
                            ExportChip(
                                "PNG",
                                !settingsNow.jpeg && !settingsNow.pngDepth16
                            ) {
                                val next = settingsNow.copy(
                                    jpeg = false,
                                    pngDepth16 = false
                                )
                                exportSettings = next
                                storeExportSettings(context, next)
                            }
                            ExportChip(
                                "PNG 16bit",
                                !settingsNow.jpeg && settingsNow.pngDepth16
                            ) {
                                val next = settingsNow.copy(
                                    jpeg = false,
                                    pngDepth16 = true
                                )
                                exportSettings = next
                                storeExportSettings(context, next)
                            }
                        }
                        if (settingsNow.jpeg) {
                            Spacer(modifier = Modifier.height(8.dp))
                            EditSlider(
                                "JPEG品質",
                                settingsNow.jpegQuality.toFloat(),
                                10f, 100f, "%.0f",
                                onReset = {
                                    val next = settingsNow.copy(jpegQuality = 95)
                                    exportSettings = next
                                    storeExportSettings(context, next)
                                }
                            ) {
                                val next = settingsNow.copy(
                                    jpegQuality = it.roundToInt().coerceIn(10, 100)
                                )
                                exportSettings = next
                                storeExportSettings(context, next)
                            }
                            Text(
                                text = "推定ファイルサイズ: " + estimatedSizeText,
                                fontSize = 11.sp,
                                color = Color(0xFF9AA0A6)
                            )
                        } else if (settingsNow.pngDepth16) {
                            Spacer(modifier = Modifier.height(8.dp))
                            // 16-bit PNG size (v0.18): photographic
                            // 16-bit data compresses poorly, about
                            // 3.5 to 5.5 bytes per pixel, so the
                            // range comes from the pixel count.
                            val ldSize = loaded
                            val sizeText = if (ldSize != null) {
                                val px = estimateOutputPixels(ldSize, params, settingsNow)
                                String.format(
                                    Locale.US, "約 %.0f〜%.0f MB（目安）",
                                    px * 3.5 / 1048576.0, px * 5.5 / 1048576.0
                                )
                            } else {
                                "―"
                            }
                            Text(
                                text = "推定ファイルサイズ: " + sizeText,
                                fontSize = 11.sp,
                                color = Color(0xFF9AA0A6)
                            )
                            Text(
                                text = "現像から書き出しまで全工程を16bitで処理します。" +
                                    "無圧縮DNGで最も効果があり、JPEGや埋め込み" +
                                    "プレビューが元の場合は元データが8bitのため" +
                                    "効果は限られます。撮影情報（EXIF）は付きません",
                                fontSize = 11.sp,
                                color = Color(0xFF9AA0A6)
                            )
                        } else {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "推定ファイルサイズ: ―（PNGは可逆圧縮のため目安を出しません）",
                                fontSize = 11.sp,
                                color = Color(0xFF9AA0A6)
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "解像度（長辺）",
                            fontSize = 12.sp,
                            color = Color(0xFF9AA0A6)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState())
                        ) {
                            val edgeOptions: List<Pair<String, Int>> = listOf(
                                "元サイズ" to 0,
                                "3840" to 3840,
                                "2048" to 2048,
                                "1024" to 1024
                            )
                            for ((label, edge) in edgeOptions) {
                                ExportChip(label, settingsNow.maxLongEdge == edge) {
                                    val next = settingsNow.copy(maxLongEdge = edge)
                                    exportSettings = next
                                    storeExportSettings(context, next)
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "出力シャープニング",
                            fontSize = 12.sp,
                            color = Color(0xFF9AA0A6)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Row {
                            val sharpOptions: List<Pair<String, Int>> = listOf(
                                "なし" to 0,
                                "弱" to 1,
                                "標準" to 2,
                                "強" to 3
                            )
                            for ((label, level) in sharpOptions) {
                                ExportChip(label, settingsNow.sharpen == level) {
                                    val next = settingsNow.copy(sharpen = level)
                                    exportSettings = next
                                    storeExportSettings(context, next)
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "ファイル名",
                            fontSize = 12.sp,
                            color = Color(0xFF9AA0A6)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState())
                        ) {
                            val nameOptions: List<Pair<String, Int>> = listOf(
                                "名前＋連番" to 0,
                                "元の名前のみ" to 1,
                                "撮影日時＋名前" to 2,
                                "日時＋連番" to 3
                            )
                            for ((label, pattern) in nameOptions) {
                                ExportChip(
                                    label,
                                    settingsNow.namePattern == pattern
                                ) {
                                    val next = settingsNow.copy(
                                        namePattern = pattern
                                    )
                                    exportSettings = next
                                    storeExportSettings(context, next)
                                }
                            }
                        }
                        val ldForName = loaded
                        if (ldForName != null) {
                            Text(
                                text = "例: " + buildExportFileName(
                                    settingsNow, ldForName,
                                    peekExportSeq(context),
                                    System.currentTimeMillis()
                                ),
                                fontSize = 11.sp,
                                color = Color(0xFF9AA0A6)
                            )
                        }
                        val ld = loaded
                        if (ld != null && ld.previewMode) {
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = "この写真はプレビュー表示中のため、書き出しは" +
                                    "プレビュー画像の実サイズ（" + ld.fullWidth +
                                    " x " + ld.fullHeight + "）が上限です",
                                fontSize = 11.sp,
                                color = Color(0xFFFFD54F)
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "色空間: sRGB（固定）",
                            fontSize = 11.sp,
                            color = Color(0xFF9AA0A6)
                        )
                        Text(
                            text = "保存先: Pictures/RawLab",
                            fontSize = 11.sp,
                            color = Color(0xFF9AA0A6)
                        )
                    }
                },
                confirmButton = {
                    FilledTonalButton(
                        onClick = {
                            val ld = loaded
                            if (ld != null) {
                                showExportDialog = false
                                exporting = true
                                status = "書き出し中..."
                                val settingsSnapshot = exportSettings
                                val paramsSnapshot = params
                                val workingSnapshot = edited
                                val colorMatrixSnapshot = useColorMatrix
                                val gainMapSnapshot = useGainMap
                                val localSnapshot = localAdjustments
                                val profileSnapshot = useProfile &&
                                    ld.dngInfo?.isUncompressedRaw == true &&
                                    !ld.previewMode
                                scope.launch {
                                    val wants16 = !settingsSnapshot.jpeg &&
                                        settingsSnapshot.pngDepth16
                                    val result = withContext(Dispatchers.IO) {
                                        try {
                                            // 16-bit PNG (v0.18) first;
                                            // when it cannot be built
                                            // (memory), fall through to
                                            // the 8-bit PNG below.
                                            val img16 = if (wants16) {
                                                buildExportImage16(
                                                    ld, paramsSnapshot,
                                                    settingsSnapshot,
                                                    colorMatrixSnapshot,
                                                    gainMapSnapshot,
                                                    localSnapshot,
                                                    profileSnapshot
                                                )
                                            } else {
                                                null
                                            }
                                            if (img16 != null) {
                                                val ok16 = exportPng16(
                                                    context, img16,
                                                    settingsSnapshot, ld
                                                )
                                                ExportOutcome(
                                                    ok16, img16.width,
                                                    img16.height, false,
                                                    wanted16 = true,
                                                    got16 = true
                                                )
                                            } else {
                                                val built = buildExportBitmap(
                                                    ld, paramsSnapshot,
                                                    settingsSnapshot, workingSnapshot,
                                                    colorMatrixSnapshot,
                                                    gainMapSnapshot,
                                                    localSnapshot,
                                                    profileSnapshot
                                                )
                                                val ok = exportImage(
                                                    context, built.bitmap,
                                                    settingsSnapshot, ld
                                                )
                                                ExportOutcome(
                                                    ok, built.bitmap.width,
                                                    built.bitmap.height,
                                                    built.fellBack,
                                                    wanted16 = wants16,
                                                    got16 = false
                                                )
                                            }
                                        } catch (e: Exception) {
                                            ExportOutcome(
                                                false, 0, 0, false,
                                                wanted16 = wants16,
                                                got16 = false
                                            )
                                        }
                                    }
                                    exporting = false
                                    val sizeText = "（" + result.width + " x " +
                                        result.height + "）"
                                    status = when {
                                        !result.ok -> "保存に失敗しました"
                                        result.wanted16 && !result.got16 ->
                                            "16bit処理に必要なメモリが足りなかったため、" +
                                                (if (result.fellBack) "縮小した" else "") +
                                                "8bit PNGで書き出しました" + sizeText
                                        result.got16 ->
                                            "16bit PNGで Pictures/RawLab に保存しました" +
                                                sizeText
                                        result.fellBack ->
                                            "フル解像度で処理できなかったため、" +
                                                "縮小して書き出しました" + sizeText
                                        else ->
                                            "Pictures/RawLab に保存しました" + sizeText
                                    }
                                    Toast.makeText(
                                        context,
                                        if (result.ok) {
                                            "Pictures/RawLab に保存しました"
                                        } else {
                                            "保存に失敗しました"
                                        },
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        }
                    ) {
                        Text("書き出す")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showExportDialog = false }) {
                        Text("キャンセル")
                    }
                }
            )
        }

        if (showPresetDialog) {
            AlertDialog(
                onDismissRequest = { showPresetDialog = false },
                title = { Text("プリセット") },
                text = {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            text = "タップすると、そのプリセットの編集内容" +
                                "（切り抜き・回転を含む）で現在の編集を置き換え" +
                                "ます。カラーマトリクス変換とレンズ補正" +
                                "（GainMap）のON/OFFは現像設定のため、プリ" +
                                "セットには含まれません",
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            color = Color(0xFF9AA0A6)
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "組み込み",
                            fontSize = 12.sp,
                            color = Color(0xFF9AA0A6)
                        )
                        for (preset in BUILTIN_PRESETS) {
                            PresetRow(
                                name = preset.name,
                                onApply = {
                                    applyCommitted(preset.params)
                                    showPresetDialog = false
                                    status = "プリセット「" + preset.name +
                                        "」を適用しました"
                                },
                                onDelete = null
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "自分のプリセット",
                            fontSize = 12.sp,
                            color = Color(0xFF9AA0A6)
                        )
                        if (userPresets.isEmpty()) {
                            Text(
                                text = "まだ保存したプリセットはありません",
                                fontSize = 11.sp,
                                color = Color(0xFF9AA0A6),
                                modifier = Modifier.padding(vertical = 6.dp)
                            )
                        }
                        for (preset in userPresets) {
                            PresetRow(
                                name = preset.name,
                                onApply = {
                                    applyCommitted(preset.params)
                                    showPresetDialog = false
                                    status = "プリセット「" + preset.name +
                                        "」を適用しました"
                                },
                                onDelete = {
                                    userPresets = deleteUserPreset(
                                        context, preset.name
                                    )
                                }
                            )
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        FilledTonalButton(
                            onClick = {
                                presetNameInput = ""
                                showPresetNameDialog = true
                            }
                        ) {
                            Text("現在の編集をプリセットとして保存")
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = { showPresetDialog = false }) {
                        Text("閉じる")
                    }
                }
            )
        }

        if (showPresetNameDialog) {
            AlertDialog(
                onDismissRequest = { showPresetNameDialog = false },
                title = { Text("プリセットを保存") },
                text = {
                    Column {
                        OutlinedTextField(
                            value = presetNameInput,
                            onValueChange = { presetNameInput = it },
                            label = { Text("名前") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "同じ名前の自分のプリセットがある場合は" +
                                "上書きします",
                            fontSize = 11.sp,
                            color = Color(0xFF9AA0A6)
                        )
                    }
                },
                confirmButton = {
                    FilledTonalButton(
                        onClick = {
                            val name = presetNameInput.trim()
                            if (name.isNotEmpty()) {
                                userPresets = saveUserPreset(
                                    context, name, params
                                )
                                showPresetNameDialog = false
                                status = "プリセット「" + name +
                                    "」を保存しました"
                            }
                        },
                        enabled = presetNameInput.isNotBlank()
                    ) {
                        Text("保存")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showPresetNameDialog = false }) {
                        Text("キャンセル")
                    }
                }
            )
        }

        if (exporting) {
            AlertDialog(
                onDismissRequest = {},
                title = { Text("書き出し中…") },
                text = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(color = Color(0xFFD0D3D8))
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = "フル解像度で処理しているため、" +
                                "時間がかかる場合があります",
                            fontSize = 13.sp
                        )
                    }
                },
                confirmButton = {}
            )
        }
    }
}

/**
 * Undo / redo button for the top bar (v0.8): a curved arrow
 * drawn on a Canvas (arc plus a two-line arrowhead at the
 * arc's start). [redo] mirrors the glyph. The arrowhead angle
 * math uses the drawArc convention (0 degrees = east, positive
 * angles clockwise with y down): the undo head sits at 200
 * degrees (upper left) with the tip pointing down-left, the
 * redo head at 340 degrees (upper right) pointing down-right,
 * and each arc sweeps 280 degrees the other way around.
 */
@Composable
private fun HistoryButton(
    redo: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val tint = if (enabled) Color(0xFFD0D3D8) else Color(0xFF55585E)
    Box(
        modifier = Modifier
            .size(36.dp)
            .clickable(enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(20.dp)) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val r = size.width * 0.33f
            val headDeg = if (redo) 340.0 else 200.0
            val sweep = if (redo) -280f else 280f
            drawArc(
                color = tint,
                startAngle = headDeg.toFloat(),
                sweepAngle = sweep,
                useCenter = false,
                topLeft = Offset(cx - r, cy - r),
                size = androidx.compose.ui.geometry.Size(r * 2f, r * 2f),
                style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round)
            )
            val headRad = headDeg * PI / 180.0
            val tip = Offset(
                cx + (r * cos(headRad)).toFloat(),
                cy + (r * sin(headRad)).toFloat()
            )
            val sign = if (redo) -1.0 else 1.0
            val dirX = sign * sin(headRad)
            val dirY = -sign * cos(headRad)
            val wingLen = size.width * 0.30f
            for (wingSign in listOf(1.0, -1.0)) {
                val a = wingSign * 140.0 * PI / 180.0
                val wx = dirX * cos(a) - dirY * sin(a)
                val wy = dirX * sin(a) + dirY * cos(a)
                drawLine(
                    color = tint,
                    start = tip,
                    end = Offset(
                        tip.x + (wingLen * wx).toFloat(),
                        tip.y + (wingLen * wy).toFloat()
                    ),
                    strokeWidth = 1.8.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
        }
    }
}

/**
 * One row of the recent-photos library (v0.8): thumbnail,
 * display name, open date, and a delete button that removes
 * only the list entry. The thumbnail loads asynchronously;
 * while it loads, and when it cannot be produced at all (the
 * file moved / was deleted, or the URI permission is gone), a
 * neutral placeholder shows instead, with a short note in the
 * failure case so a dead entry is recognisable before opening
 * it. Opening a dead entry also fails gracefully through the
 * usual load path's status message.
 */
@Composable
private fun RecentRow(
    entry: RecentEntry,
    onOpen: () -> Unit,
    onRemove: () -> Unit
) {
    val context = LocalContext.current
    var thumb by remember(entry.uri) { mutableStateOf<Bitmap?>(null) }
    var thumbFailed by remember(entry.uri) { mutableStateOf(false) }
    LaunchedEffect(entry.uri) {
        val result = withContext(Dispatchers.IO) {
            loadRecentThumbnail(context, Uri.parse(entry.uri))
        }
        if (result != null) {
            thumb = result
        } else {
            thumbFailed = true
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .background(Color(0xFF1E2023), RoundedCornerShape(12.dp))
            .clickable { onOpen() }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val currentThumb = thumb
        if (currentThumb != null) {
            Image(
                bitmap = currentThumb.asImageBitmap(),
                contentDescription = entry.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(8.dp))
            )
        } else {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .background(
                        Color(0xFF2A2C30),
                        RoundedCornerShape(8.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (thumbFailed) "!" else "…",
                    fontSize = 14.sp,
                    color = Color(0xFF9AA0A6)
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.name,
                fontSize = 13.sp,
                color = Color(0xFFE8EAED),
                maxLines = 1
            )
            val dateText = formatRecentDate(entry.openedAt)
            if (dateText.isNotEmpty()) {
                Text(
                    text = dateText,
                    fontSize = 11.sp,
                    color = Color(0xFF9AA0A6)
                )
            }
            if (thumbFailed) {
                Text(
                    text = "サムネイルを表示できません（ファイルの移動・" +
                        "削除、または権限切れの可能性があります）",
                    fontSize = 11.sp,
                    lineHeight = 13.sp,
                    color = Color(0xFFFFD54F)
                )
            }
        }
        TextButton(onClick = onRemove) {
            Text("削除")
        }
    }
}

/**
 * One row of the preset dialog (v0.8): tapping the row applies
 * the preset; user presets additionally get a delete button
 * (built-ins pass a null [onDelete] and cannot be deleted).
 */
@Composable
private fun PresetRow(
    name: String,
    onApply: () -> Unit,
    onDelete: (() -> Unit)?
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onApply() }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = name,
            fontSize = 14.sp,
            color = Color(0xFFE8EAED),
            modifier = Modifier.weight(1f)
        )
        if (onDelete != null) {
            TextButton(onClick = onDelete) {
                Text("削除")
            }
        }
    }
}

/**
 * One row of the local adjustment list in the 部分補正 panel
 * (v0.9): tapping selects the adjustment (its sliders and its
 * on-photo handles become active), the delete button removes
 * it. The selected row gets the same neutral highlight as the
 * rest of the app.
 */
@Composable
private fun LocalAdjustRow(
    name: String,
    selected: Boolean,
    onSelect: () -> Unit,
    onDelete: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (selected) Color(0xFF2F3237) else Color.Transparent,
                RoundedCornerShape(8.dp)
            )
            .clickable { onSelect() }
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = name,
            fontSize = 13.sp,
            color = Color(0xFFE8EAED),
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = onDelete) {
            Text("削除")
        }
    }
}

/**
 * One band chip of the HSL mixer panel (v0.6): a colour swatch
 * dot in the band's own hue plus its name. The selected chip
 * uses the same neutral highlight as the rest of the app; only
 * the dot carries colour.
 */
@Composable
private fun HslBandChip(
    name: String,
    swatch: Color,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        color = if (selected) Color(0xFFD0D3D8) else Color(0xFF2A2C30),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .padding(end = 8.dp)
            .clickable { onClick() }
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(11.dp)
                    .background(swatch, CircleShape)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = name,
                fontSize = 12.sp,
                color = if (selected) {
                    Color(0xFF1A1B1D)
                } else {
                    Color(0xFFE8EAED)
                }
            )
        }
    }
}

/** Selectable chip used by the export settings dialog. */
/**
 * One row at the top of the ライト / カラー panels (v0.19): an
 * auto-correction button in the neutral chip style, and next to
 * it what the last run decided (or what the button does, before
 * it has been used on this photo). Same 44.dp height as a slider
 * row, so the panel's 4-row viewport stays aligned.
 */
@Composable
private fun AutoRow(label: String, note: String, busy: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            color = Color(0xFF2A2C30),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.clickable(enabled = !busy) { onClick() }
        ) {
            Text(
                text = if (busy) "処理中…" else label,
                fontSize = 13.sp,
                maxLines = 1,
                color = Color(0xFFE8EAED),
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = note,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            maxLines = 2,
            color = Color(0xFF9AA0A6)
        )
    }
}

@Composable
private fun ExportChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        color = if (selected) Color(0xFFD0D3D8) else Color(0xFF2A2C30),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .padding(end = 8.dp)
            .clickable { onClick() }
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            color = if (selected) Color(0xFF1A1B1D) else Color(0xFFE8EAED),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun EditSlider(
    label: String,
    value: Float,
    min: Float,
    max: Float,
    format: String,
    dotStart: Color? = null,
    dotEnd: Color? = null,
    onReset: () -> Unit = {},
    onChange: (Float) -> Unit
) {
    // Double-tap reset works on the label / value text (via
    // detectTapGestures) and, since v0.4.2, on the slider bar
    // itself. The bar uses an observe-only pointerInput in the
    // Initial pass: it never consumes an event, so drags reach
    // the Slider exactly as before. A double tap does make the
    // thumb jump to the tapped position first (the Slider's own
    // tap behaviour), but the reset fires on the second tap's
    // release and writes the default value back immediately
    // afterwards, so the final value is the default.
    // rememberUpdatedState keeps both handlers pointed at the
    // latest onReset lambda even though the pointerInputs are
    // keyed only by the label.
    val currentOnReset by rememberUpdatedState(onReset)
    // Edit history (v0.8): the gesture callbacks arrive through
    // LocalEditGesture (provided only around the edit panel).
    // A drag reports onStart on its first value change and
    // onEnd from onValueChangeFinished, so the history gets one
    // snapshot per committed drag, never one per intermediate
    // value. A double-tap reset is bracketed the same way.
    val gesture = LocalEditGesture.current
    val currentGesture by rememberUpdatedState(gesture)
    var gestureActive by remember { mutableStateOf(false) }
    val resetTap = Modifier.pointerInput(label) {
        detectTapGestures(
            onDoubleTap = {
                currentGesture.onStart()
                currentOnReset()
                currentGesture.onEnd()
            }
        )
    }
    val sliderResetObserver = Modifier.pointerInput(label) {
        var lastTapUpMillis = 0L
        awaitPointerEventScope {
            while (true) {
                val downEvent = awaitPointerEvent(PointerEventPass.Initial)
                val downChange = downEvent.changes.firstOrNull() ?: continue
                if (!downChange.changedToDownIgnoreConsumed()) continue
                val downPosition = downChange.position
                val downTime = downChange.uptimeMillis
                var upTime = -1L
                var cancelled = false
                while (upTime < 0L && !cancelled) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull()
                    if (change == null) {
                        cancelled = true
                    } else if (
                        (change.position - downPosition).getDistance() >
                        viewConfiguration.touchSlop
                    ) {
                        // Moved too far: this is a drag, not a tap.
                        cancelled = true
                    } else if (change.changedToUpIgnoreConsumed()) {
                        upTime = change.uptimeMillis
                    }
                }
                if (cancelled || upTime < 0L || upTime - downTime > 300L) {
                    lastTapUpMillis = 0L
                    continue
                }
                if (lastTapUpMillis != 0L && downTime - lastTapUpMillis <= 300L) {
                    currentGesture.onStart()
                    currentOnReset()
                    currentGesture.onEnd()
                    lastTapUpMillis = 0L
                } else {
                    lastTapUpMillis = upTime
                }
            }
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            color = Color(0xFFE8EAED),
            modifier = Modifier
                .width(92.dp)
                .then(resetTap)
        )
        if (dotStart != null) {
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .background(dotStart, CircleShape)
            )
            Spacer(modifier = Modifier.width(5.dp))
        }
        Slider(
            value = value,
            onValueChange = { v ->
                if (!gestureActive) {
                    gestureActive = true
                    gesture.onStart()
                }
                onChange(v)
            },
            onValueChangeFinished = {
                if (gestureActive) {
                    gestureActive = false
                    gesture.onEnd()
                }
            },
            valueRange = min..max,
            colors = SliderDefaults.colors(
                thumbColor = Color(0xFFD0D3D8),
                activeTrackColor = Color(0xFF8A8F98),
                inactiveTrackColor = Color(0xFF3A3D42)
            ),
            modifier = Modifier
                .weight(1f)
                .height(44.dp)
                .then(sliderResetObserver)
        )
        if (dotEnd != null) {
            Spacer(modifier = Modifier.width(5.dp))
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .background(dotEnd, CircleShape)
            )
        }
        Text(
            text = String.format(format, value),
            fontSize = 12.sp,
            color = Color(0xFFE8EAED),
            textAlign = TextAlign.Center,
            modifier = Modifier
                .width(52.dp)
                .background(Color(0xFF2A2C30), RoundedCornerShape(6.dp))
                .padding(vertical = 3.dp)
                .then(resetTap)
        )
    }
}

/**
 * One item of the bottom category tool bar (v0.4.1): a geometric
 * icon drawn on a Canvas plus a label. The icon is drawn by
 * [drawIcon] in the given tint; the selected item gets the same
 * neutral light-gray highlight the app's chips use, never a
 * brand color.
 */
@Composable
private fun CategoryBarItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    drawIcon: DrawScope.(Color) -> Unit
) {
    val tint = if (selected) Color(0xFF1A1B1D) else Color(0xFFB8BBC0)
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .padding(horizontal = 4.dp)
            .background(
                if (selected) Color(0xFFD0D3D8) else Color.Transparent,
                RoundedCornerShape(12.dp)
            )
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 2.dp)
    ) {
        Canvas(modifier = Modifier.size(24.dp)) {
            drawIcon(tint)
        }
        Spacer(modifier = Modifier.height(2.dp))
        Text(text = label, fontSize = 11.sp, color = tint)
    }
}

@Composable
private fun HistogramView(bins: Array<IntArray>, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        var maxCount = 1
        for (ch in bins) {
            for (v in ch) {
                if (v > maxCount) maxCount = v
            }
        }
        val colors = arrayOf(
            Color(255, 80, 80, 160),
            Color(80, 220, 100, 160),
            Color(90, 130, 255, 160)
        )
        val stepX = size.width / 256f
        for (c in 0 until 3) {
            for (i in 0 until 256) {
                val frac = kotlin.math.sqrt(bins[c][i].toDouble() / maxCount).toFloat()
                if (frac <= 0f) continue
                val x = i * stepX
                drawLine(
                    color = colors[c],
                    start = Offset(x, size.height),
                    end = Offset(x, size.height - frac * size.height),
                    strokeWidth = stepX + 0.5f
                )
            }
        }
    }
}
