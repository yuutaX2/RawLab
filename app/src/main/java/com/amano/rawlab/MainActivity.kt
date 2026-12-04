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
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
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
            Text(text = "v0.2", fontSize = 12.sp, color = Color(0xFF9AA0A6))
            Spacer(modifier = Modifier.weight(1f))
            TextButton(onClick = { launcher.launch(arrayOf("image/*", "application/octet-stream")) }) {
                Text("開く")
            }
            TextButton(
                onClick = { params = EditParams() },
                enabled = loaded != null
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
                enabled = edited != null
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
                .background(Color(0xFF0B0C0D)),
            contentAlignment = Alignment.Center
        ) {
            when {
                loading -> CircularProgressIndicator(color = Color(0xFFD0D3D8))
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
        if (hist != null && displayed != null) {
            HistogramView(
                bins = hist,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(264.dp)
                .background(Color(0xFF1E2023))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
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
            EditSlider("色温度", params.temperature, -100f, 100f, "%.0f") {
                params = params.copy(temperature = it)
            }
            EditSlider("色かぶり補正", params.tint, -100f, 100f, "%.0f") {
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

@Composable
private fun EditSlider(
    label: String,
    value: Float,
    min: Float,
    max: Float,
    format: String,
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
