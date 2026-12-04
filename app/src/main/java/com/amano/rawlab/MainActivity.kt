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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PREFS_NAME = "rawlab_edits"
private const val EXPORT_PREFS_NAME = "rawlab_export"
private const val WORK_MAX_DIM = 2048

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
    val fileName: String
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
    val sharpen: Int = 0
)

private fun loadExportSettings(context: Context): ExportSettings {
    val prefs = context.getSharedPreferences(EXPORT_PREFS_NAME, Context.MODE_PRIVATE)
    return ExportSettings(
        jpeg = prefs.getString("format", "jpeg") != "png",
        jpegQuality = prefs.getInt("quality", 95).coerceIn(10, 100),
        maxLongEdge = prefs.getInt("maxEdge", 0),
        sharpen = prefs.getInt("sharpen", 0).coerceIn(0, 3)
    )
}

private fun storeExportSettings(context: Context, settings: ExportSettings) {
    val prefs = context.getSharedPreferences(EXPORT_PREFS_NAME, Context.MODE_PRIVATE)
    prefs.edit()
        .putString("format", if (settings.jpeg) "jpeg" else "png")
        .putInt("quality", settings.jpegQuality)
        .putInt("maxEdge", settings.maxLongEdge)
        .putInt("sharpen", settings.sharpen)
        .apply()
}

/** Monotonically increasing export counter, for file names. */
private fun nextExportSeq(context: Context): Int {
    val prefs = context.getSharedPreferences(EXPORT_PREFS_NAME, Context.MODE_PRIVATE)
    val next = prefs.getInt("export_seq", 0) + 1
    prefs.edit().putInt("export_seq", next).apply()
    return next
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
 * Slider categories shown in the bottom tool bar (v0.4.1).
 * "自動" and "切り抜き" in the bar are actions, not categories,
 * so they are not part of this enum. CURVE was added in v0.5,
 * HSL and GRADING in v0.6, DETAIL and LENS in v0.7.
 */
private enum class EditCategory { LIGHT, COLOR, CURVE, HSL, GRADING, DETAIL, LENS }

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
    prefs.edit().putString(prefsKey(uriString), params.toJson()).apply()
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
                        fileName = fileName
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
                        fileName = fileName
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
        fileName = fileName
    )
}

private class BuiltExport(val bitmap: Bitmap, val fellBack: Boolean)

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
 * long-edge cap, the detail filters (v0.7) and output sharpening
 * are applied, in that order, so both spatial-filter steps work
 * on the final size (DetailProcessor scales its radii from the
 * size it is given).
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
    useGainMap: Boolean = true
): BuiltExport {
    try {
        var full: Bitmap? = null
        val info = loaded.dngInfo
        if (info != null && info.isUncompressedRaw) {
            val developed = DngParser.developFullResolution(
                loaded.bytes, info,
                useColorMatrix = useColorMatrix,
                useGainMap = useGainMap
            )
            if (developed != null) {
                full = DngParser.applyOrientation(developed, info.orientation)
            }
        }
        if (full == null && info != null) {
            val previewBytes = DngParser.extractLargestPreview(loaded.bytes, info)
            if (previewBytes != null) {
                val preview = BitmapFactory.decodeByteArray(
                    previewBytes, 0, previewBytes.size
                )
                if (preview != null) {
                    full = DngParser.applyOrientation(preview, info.orientation)
                }
            }
        }
        if (full == null) {
            val decoded = BitmapFactory.decodeByteArray(loaded.bytes, 0, loaded.bytes.size)
            if (decoded != null) {
                full = DngParser.applyOrientation(decoded, loaded.exifOrientation)
            }
        }
        val baseFull = full
            ?: throw IllegalStateException("full-size source could not be decoded")
        var out = ImageProcessor.apply(baseFull, params)
        if (settings.maxLongEdge > 0) {
            out = ImageProcessor.downscaleTo(out, settings.maxLongEdge)
        }
        // Detail filters (v0.7) run once on the final-size
        // image, right before the output sharpening.
        out = DetailProcessor.apply(out, params)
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
    // workingEdited already carries the detail filters (the
    // preview pipeline applies them), so only the from-scratch
    // build needs them here - applying them twice would double
    // the sharpening / noise reduction.
    var fallback = workingEdited ?: DetailProcessor.apply(
        ImageProcessor.apply(loaded.base, params), params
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
 * export settings for format and JPEG quality. The file name is
 * the source file's base name plus "RawLab" and a running number;
 * if the name still collides, MediaStore renames it automatically.
 * For JPEG, EXIF is copied back from the source afterwards.
 */
private fun exportImage(
    context: Context,
    bitmap: Bitmap,
    settings: ExportSettings,
    loaded: LoadedImage
): Boolean {
    val baseName = loaded.fileName.substringBeforeLast('.', loaded.fileName)
        .replace(Regex("[\\\\/:*?\"<>|]"), "_")
        .ifEmpty { "photo" }
    val seq = nextExportSeq(context)
    val extension = if (settings.jpeg) "jpg" else "png"
    val name = baseName + "_RawLab_" + String.format("%03d", seq) + "." + extension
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
    // Export dialog: settings are persisted, the dialog is shown
    // first and the actual export runs only after "書き出す".
    var exportSettings by remember { mutableStateOf(loadExportSettings(context)) }
    var showExportDialog by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var estimatedSizeText by remember { mutableStateOf("―") }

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
            currentUri = uri
        }
    }

    LaunchedEffect(currentUri) {
        val uri = currentUri ?: return@LaunchedEffect
        cropMode = false
        loading = true
        status = "読み込み中..."
        params = loadStoredParams(context, uri.toString())
        val cmSetting = loadStoredColorMatrix(context, uri.toString())
        useColorMatrix = cmSetting
        val gmSetting = loadStoredGainMap(context, uri.toString())
        useGainMap = gmSetting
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

    LaunchedEffect(params, loaded) {
        val base = loaded?.base ?: return@LaunchedEffect
        if (params.isDefault()) {
            edited = base
            return@LaunchedEffect
        }
        delay(120)
        // Pixel edits first, then the spatial detail filters
        // (v0.7); DetailProcessor returns its input unchanged
        // when all three detail values are 0, so this costs
        // nothing for photos without detail edits.
        val out = withContext(Dispatchers.Default) {
            DetailProcessor.apply(ImageProcessor.apply(base, params), params)
        }
        edited = out
    }

    LaunchedEffect(params, currentUri) {
        val uri = currentUri ?: return@LaunchedEffect
        delay(500)
        storeParams(context, uri.toString(), params)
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

    val displayed = if (showBefore) loaded?.base else edited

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
            Text(text = "v0.7", fontSize = 12.sp, color = Color(0xFF9AA0A6))
            Spacer(modifier = Modifier.weight(1f))
            TextButton(
                onClick = { launcher.launch(arrayOf("image/*", "application/octet-stream")) },
                enabled = !cropMode
            ) {
                Text("開く")
            }
            TextButton(
                onClick = { params = EditParams() },
                enabled = loaded != null && !cropMode
            ) {
                Text("リセット")
            }
            FilledTonalButton(
                onClick = { showExportDialog = true },
                enabled = edited != null && !cropMode && !exporting
            ) {
                Text("書き出し")
            }
        }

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
                    Image(
                        bitmap = displayed.asImageBitmap(),
                        contentDescription = "編集中の画像",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(loaded) {
                                detectTapGestures(
                                    onPress = {
                                        showBefore = true
                                        tryAwaitRelease()
                                        showBefore = false
                                    }
                                )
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
                }
                else -> {
                    Text(
                        text = "「開く」から DNG / JPEG / PNG を選んでください",
                        color = Color(0xFF9AA0A6),
                        fontSize = 14.sp
                    )
                }
            }
        }

        val hist = histogram
        if (hist != null && displayed != null && !cropMode) {
            HistogramView(
                bins = hist,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            )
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
                            params = params.copy(
                                cropLeft = r.left,
                                cropTop = r.top,
                                cropRight = r.right,
                                cropBottom = r.bottom,
                                rotation = draftRotation
                            )
                            cropMode = false
                        }
                    ) {
                        Text("完了")
                    }
                }
            }
        } else {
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
                }
                EditCategory.COLOR -> {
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
                    // Spatial filters (v0.7), applied by
                    // DetailProcessor after the pixel edits, in
                    // the order colour NR -> luma NR -> sharpen
                    // there regardless of this display order.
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
                            "に効きます",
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
                    text = "画像を押している間、編集前が表示されます",
                    fontSize = 11.sp,
                    lineHeight = 13.sp,
                    maxLines = 1,
                    color = Color(0xFF9AA0A6)
                )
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
                    val base = loaded?.base
                    if (base != null) {
                        scope.launch {
                            val auto = withContext(Dispatchers.Default) {
                                ImageProcessor.autoLightParams(base)
                            }
                            params = params.copy(
                                exposure = auto.exposure,
                                shadows = auto.shadows,
                                highlights = auto.highlights
                            )
                            editCategory = EditCategory.LIGHT
                            status = String.format(
                                "自動補正を適用しました（露出 %.2f / シャドウ %.0f / ハイライト %.0f）",
                                auto.exposure, auto.shadows, auto.highlights
                            )
                        }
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
        }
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
                            ExportChip("PNG", !settingsNow.jpeg) {
                                val next = settingsNow.copy(jpeg = false)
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
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        try {
                                            val built = buildExportBitmap(
                                                ld, paramsSnapshot,
                                                settingsSnapshot, workingSnapshot,
                                                colorMatrixSnapshot,
                                                gainMapSnapshot
                                            )
                                            val ok = exportImage(
                                                context, built.bitmap,
                                                settingsSnapshot, ld
                                            )
                                            Triple(
                                                ok,
                                                Pair(built.bitmap.width, built.bitmap.height),
                                                built.fellBack
                                            )
                                        } catch (e: Exception) {
                                            Triple(false, Pair(0, 0), false)
                                        }
                                    }
                                    exporting = false
                                    status = when {
                                        !result.first -> "保存に失敗しました"
                                        result.third ->
                                            "フル解像度で処理できなかったため、" +
                                                "縮小して書き出しました（" +
                                                result.second.first + " x " +
                                                result.second.second + "）"
                                        else ->
                                            "Pictures/RawLab に保存しました（" +
                                                result.second.first + " x " +
                                                result.second.second + "）"
                                    }
                                    Toast.makeText(
                                        context,
                                        if (result.first) {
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
    val resetTap = Modifier.pointerInput(label) {
        detectTapGestures(onDoubleTap = { currentOnReset() })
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
                    currentOnReset()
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
            onValueChange = onChange,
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
            color = Color(0xFF9AA0A6),
            textAlign = TextAlign.End,
            modifier = Modifier
                .width(48.dp)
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
    Canvas(modifier = modifier.background(Color(0xFF0B0C0D))) {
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
