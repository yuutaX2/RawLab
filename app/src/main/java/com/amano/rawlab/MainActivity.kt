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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PREFS_NAME = "rawlab_edits"
private const val WORK_MAX_DIM = 2048

private data class LoadedImage(
    val base: Bitmap,
    val previewMode: Boolean,
    val infoText: String
)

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

private fun loadImage(context: Context, uri: Uri): LoadedImage? {
    val bytes = try {
        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
    } catch (e: Exception) {
        null
    } ?: return null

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
                    DngParser.developUncompressed(bytes, info, WORK_MAX_DIM)
                } catch (e: Exception) {
                    null
                }
                if (developed != null) {
                    // developUncompressed returns sensor-orientation
                    // pixels; apply the DNG Orientation tag once.
                    return LoadedImage(
                        DngParser.applyOrientation(developed, info.orientation),
                        false,
                        infoText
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
                    val scaled = ImageProcessor.downscaleTo(preview, WORK_MAX_DIM)
                    return LoadedImage(
                        DngParser.applyOrientation(scaled, info.orientation),
                        true,
                        infoText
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
    val scaled = ImageProcessor.downscaleTo(decoded, WORK_MAX_DIM)
    return LoadedImage(DngParser.applyOrientation(scaled, exifOrientation), false, infoText)
}

private fun exportJpeg(context: Context, bitmap: Bitmap): Boolean {
    val name = "RawLab_" + System.currentTimeMillis() + ".jpg"
    val values = ContentValues()
    values.put(MediaStore.Images.Media.DISPLAY_NAME, name)
    values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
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
            out.use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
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
    if (!ok) resolver.delete(uri, null, null)
    return ok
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
        val result = withContext(Dispatchers.IO) { loadImage(context, uri) }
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
        val out = withContext(Dispatchers.Default) { ImageProcessor.apply(base, params) }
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

    val displayed = if (showBefore) loaded?.base else edited

    Column(
        modifier = Modifier
            .fillMaxSize()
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
            Text(text = "v0.3", fontSize = 12.sp, color = Color(0xFF9AA0A6))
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
                onClick = {
                    val bmp = edited
                    if (bmp != null) {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { exportJpeg(context, bmp) }
                            Toast.makeText(
                                context,
                                if (ok) "Pictures/RawLab に保存しました" else "保存に失敗しました",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                },
                enabled = edited != null && !cropMode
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
                    .height(264.dp)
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
                .height(264.dp)
                .background(Color(0xFF1E2023))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilledTonalButton(
                    onClick = {
                        draftRect.value = CropRect(
                            params.cropLeft, params.cropTop,
                            params.cropRight, params.cropBottom
                        )
                        draftRotation = params.rotation
                        cropAspect.value = null
                        cropMode = true
                    },
                    enabled = loaded != null
                ) {
                    Text("切り抜き")
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "回転と切り抜きができます",
                    fontSize = 11.sp,
                    color = Color(0xFF9AA0A6)
                )
            }
            EditSlider("露出", params.exposure, -3f, 3f, "%.2f") {
                params = params.copy(exposure = it)
            }
            EditSlider("コントラスト", params.contrast, -100f, 100f, "%.0f") {
                params = params.copy(contrast = it)
            }
            EditSlider("ハイライト", params.highlights, -100f, 100f, "%.0f") {
                params = params.copy(highlights = it)
            }
            EditSlider("シャドウ", params.shadows, -100f, 100f, "%.0f") {
                params = params.copy(shadows = it)
            }
            EditSlider("白レベル", params.whites, -100f, 100f, "%.0f") {
                params = params.copy(whites = it)
            }
            EditSlider("黒レベル", params.blacks, -100f, 100f, "%.0f") {
                params = params.copy(blacks = it)
            }
            EditSlider(
                "色温度", params.temperature, -100f, 100f, "%.0f",
                dotStart = Color(0xFF5B8DEF), dotEnd = Color(0xFFFFC93C)
            ) {
                params = params.copy(temperature = it)
            }
            EditSlider(
                "色かぶり補正", params.tint, -100f, 100f, "%.0f",
                dotStart = Color(0xFF66BB6A), dotEnd = Color(0xFFD63384)
            ) {
                params = params.copy(tint = it)
            }
            EditSlider("彩度", params.saturation, -100f, 100f, "%.0f") {
                params = params.copy(saturation = it)
            }
            EditSlider("自然な彩度", params.vibrance, -100f, 100f, "%.0f") {
                params = params.copy(vibrance = it)
            }
            Text(
                text = "画像を押している間、編集前が表示されます",
                fontSize = 11.sp,
                color = Color(0xFF9AA0A6),
                modifier = Modifier.padding(top = 4.dp)
            )
        }
        }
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
    onChange: (Float) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            color = Color(0xFFE8EAED),
            modifier = Modifier.width(92.dp)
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
            modifier = Modifier.weight(1f)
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
            modifier = Modifier.width(48.dp)
        )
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
