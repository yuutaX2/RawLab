package com.amano.rawlab

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build

/**
 * Lens information probe (v0.19.2, a development tool).
 *
 * Xperia 1 VII DNGs carry no lens-correction data (Sony only
 * corrects its own JPEGs), but Android lets a manufacturer publish
 * each camera's optics through the Camera2 API: radial / tangential
 * distortion coefficients (LENS_DISTORTION), the intrinsic
 * calibration (focal length and optical centre in pixels), the
 * pre-correction array the coefficients refer to, the available
 * lens-shading-map modes, and so on. Whether Sony fills these in
 * can only be seen on the device, so this probe writes a plain
 * text report of EVERY characteristic of every camera - the listed
 * ones, the physical cameras behind a logical multi-camera, and
 * unlisted ids 0..19 that answer anyway (some devices hide
 * cameras from the list) - with a short summary of the
 * lens-correction keys on top.
 *
 * Nothing is captured and the camera is never opened: these are
 * static characteristics. Since Android 10 a few of them (lens
 * pose, intrinsics, distortion among them) are only returned to
 * apps holding the CAMERA permission; the caller asks for it first
 * and the report notes when it was not granted.
 */
object LensInfoProbe {

    fun report(context: Context, cameraPermission: Boolean): String {
        val sb = StringBuilder()
        sb.append("RawLab レンズ情報レポート\n")
        sb.append("device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(" (").append(Build.DEVICE).append(")\n")
        sb.append("android: ").append(Build.VERSION.RELEASE)
            .append(" / SDK ").append(Build.VERSION.SDK_INT)
            .append(" / build ").append(Build.ID).append('\n')
        sb.append("CAMERA permission: ").append(if (cameraPermission) "granted" else "NOT granted")
            .append('\n')
        if (!cameraPermission) {
            sb.append("  -> 歪曲・光学中心などの一部の値は、カメラの権限が無いと読めません\n")
        }

        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        if (manager == null) {
            sb.append("CameraManager を取得できませんでした\n")
            return sb.toString()
        }
        val listed = try {
            manager.cameraIdList.toList()
        } catch (e: Exception) {
            sb.append("cameraIdList の取得に失敗: ").append(e.toString()).append('\n')
            emptyList()
        }
        sb.append("listed camera ids: ").append(listed.joinToString(", ")).append('\n')

        // Ids to report: the listed ones, their physical cameras,
        // and any unlisted id 0..19 that still answers.
        val ordered = LinkedHashMap<String, String>()
        for (id in listed) ordered[id] = "listed"
        for (id in listed) {
            val chars = characteristicsOrNull(manager, id) ?: continue
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                for (phys in chars.physicalCameraIds) {
                    if (!ordered.containsKey(phys)) ordered[phys] = "physical of $id"
                }
            }
        }
        for (n in 0 until 20) {
            val id = n.toString()
            if (ordered.containsKey(id)) continue
            if (characteristicsOrNull(manager, id) != null) ordered[id] = "unlisted (hidden)"
        }

        // Summary first: one block per camera with the keys that
        // matter for lens correction, then the full dumps.
        sb.append("\n===== SUMMARY =====\n")
        for ((id, how) in ordered) {
            val c = characteristicsOrNull(manager, id) ?: continue
            sb.append("\n--- camera ").append(id).append(" [").append(how).append("] ---\n")
            summary(c, sb)
        }
        sb.append("\n===== FULL DUMP =====\n")
        for ((id, how) in ordered) {
            val c = characteristicsOrNull(manager, id)
            sb.append("\n### camera ").append(id).append(" [").append(how).append("]\n")
            if (c == null) {
                sb.append("(characteristics unavailable)\n")
                continue
            }
            dumpAll(c, sb)
            if (!cameraPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val needing = try {
                    c.keysNeedingPermission.joinToString(", ") { it.name }
                } catch (e: Exception) {
                    "?"
                }
                sb.append("keys needing CAMERA permission: ").append(needing).append('\n')
            }
        }
        return sb.toString()
    }

    private fun characteristicsOrNull(manager: CameraManager, id: String): CameraCharacteristics? {
        return try {
            manager.getCameraCharacteristics(id)
        } catch (e: Exception) {
            null
        }
    }

    private fun summary(c: CameraCharacteristics, sb: StringBuilder) {
        fun line(label: String, value: Any?) {
            sb.append(label).append(": ").append(if (value == null) "なし" else fmt(value)).append('\n')
        }
        val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_BACK -> "背面"
            CameraCharacteristics.LENS_FACING_FRONT -> "前面"
            CameraCharacteristics.LENS_FACING_EXTERNAL -> "外部"
            else -> "不明"
        }
        line("向き", facing)
        line("焦点距離 (mm, 実焦点)", c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS))
        line("絞り", c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES))
        line("センサー物理サイズ (mm)", c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE))
        line("画素配列サイズ", c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE))
        line("有効領域", c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE))
        line("補正前の有効領域", c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE))
        line("CFA配列", c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)?.let { cfaName(it) })
        line("ホワイトレベル", c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            line("歪曲係数 LENS_DISTORTION [k1,k2,k3,p1,p2]", c.get(CameraCharacteristics.LENS_DISTORTION))
            line(
                "歪曲補正モード",
                c.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)
            )
        }
        line("旧 LENS_RADIAL_DISTORTION", c.get(CameraCharacteristics.LENS_RADIAL_DISTORTION))
        line("内部パラメータ [fx,fy,cx,cy,s]", c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION))
        line("レンズ位置 (m)", c.get(CameraCharacteristics.LENS_POSE_TRANSLATION))
        line("レンズ回転 (四元数)", c.get(CameraCharacteristics.LENS_POSE_ROTATION))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            line(
                "歪曲係数（最大解像度）",
                c.get(CameraCharacteristics.LENS_DISTORTION_MAXIMUM_RESOLUTION)
            )
            line(
                "内部パラメータ（最大解像度）",
                c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION_MAXIMUM_RESOLUTION)
            )
            line(
                "画素配列（最大解像度）",
                c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)
            )
        }
        line("周辺減光マップのモード", c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES))
        line("シェーディング補正モード", c.get(CameraCharacteristics.SHADING_AVAILABLE_MODES))
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        if (caps != null) {
            val names = caps.map { capName(it) }
            line("機能", names.joinToString(", "))
        } else {
            line("機能", null)
        }
    }

    private fun dumpAll(c: CameraCharacteristics, sb: StringBuilder) {
        val keys = try {
            c.keys
        } catch (e: Exception) {
            emptyList()
        }
        for (key in keys.sortedBy { it.name }) {
            // The stream configuration maps are huge and say
            // nothing about the optics.
            if (key.name.contains("streamConfigurationMap", ignoreCase = true)) continue
            val v: Any? = try {
                @Suppress("UNCHECKED_CAST")
                c.get(key as CameraCharacteristics.Key<Any>)
            } catch (e: Exception) {
                "(error: " + e.javaClass.simpleName + ")"
            }
            sb.append(key.name).append(" = ").append(if (v == null) "null" else fmt(v)).append('\n')
        }
    }

    /** Readable text for any characteristic value, arrays included. */
    private fun fmt(v: Any): String {
        return when (v) {
            is FloatArray -> v.joinToString(", ", "[", "]")
            is IntArray -> v.joinToString(", ", "[", "]")
            is LongArray -> v.joinToString(", ", "[", "]")
            is BooleanArray -> v.joinToString(", ", "[", "]")
            is ByteArray -> v.joinToString(", ", "[", "]")
            is DoubleArray -> v.joinToString(", ", "[", "]")
            is Array<*> -> v.joinToString(", ", "[", "]") { if (it == null) "null" else fmt(it) }
            is Collection<*> -> v.joinToString(", ", "[", "]") { if (it == null) "null" else fmt(it) }
            else -> v.toString()
        }
    }

    private fun cfaName(v: Int): String = when (v) {
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGB -> "RGB"
        else -> v.toString()
    }

    private fun capName(v: Int): String = when (v) {
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "MANUAL_SENSOR"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "MANUAL_POST_PROCESSING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT -> "DEPTH_OUTPUT"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "LOGICAL_MULTI_CAMERA"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR -> "ULTRA_HIGH_RESOLUTION"
        else -> v.toString()
    }
}
