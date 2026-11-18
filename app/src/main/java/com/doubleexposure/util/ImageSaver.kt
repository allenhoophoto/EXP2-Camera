package com.doubleexposure.util

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把合成结果保存到系统相册（Pictures/DoubleExposure）。
 */
object ImageSaver {

    /** 相机拍摄参数，写进成片 EXIF，让照片保留原始拍摄信息 */
    data class ExifData(
        val make: String,
        val model: String,
        val iso: Int,
        val exposureNs: Long,
        val fNumber: Float,
        val focalMm: Float,
        val zoom: Float,
        val latitude: Double? = null,
        val longitude: Double? = null
    )

    fun save(context: Context, bitmap: Bitmap, quality: Int = 95, exif: ExifData? = null): Uri? {
        val fileName = "DE_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveWithMediaStore(context, bitmap, fileName, quality, exif)
        } else {
            saveLegacy(context, bitmap, fileName, quality, exif)
        }
    }

    private fun saveWithMediaStore(
        context: Context,
        bitmap: Bitmap,
        fileName: String,
        quality: Int,
        exif: ExifData? = null
    ): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/DoubleExposure")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = try {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (e: Throwable) {
            null
        } ?: return null

        try {
            // 先写到缓存文件，写好 EXIF 再整段拷进相册，保证元数据不丢
            val tmp = File(context.cacheDir, "save_tmp.jpg")
            FileOutputStream(tmp).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            }
            exif?.let { writeExif(tmp, it, bitmap.width, bitmap.height) }
            resolver.openOutputStream(uri)?.use { out ->
                tmp.inputStream().use { ins -> ins.copyTo(out) }
            }
            tmp.delete()
        } catch (e: Throwable) {
            resolver.delete(uri, null, null)
            return null
        }

        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }

    /** 十进制度 → EXIF 需要的 度/分/秒 有理数串 */
    private fun dms(value: Double): String {
        val a = kotlin.math.abs(value)
        val deg = a.toInt()
        val minTotal = (a - deg) * 60.0
        val min = minTotal.toInt()
        val sec = ((minTotal - min) * 60.0 * 10000).toInt().coerceAtLeast(0)
        return "$deg/1,$min/1,$sec/10000"
    }

    private fun writeExif(file: File, data: ExifData, width: Int, height: Int) {
        runCatching {
            val e = android.media.ExifInterface(file.absolutePath)
            e.setAttribute(android.media.ExifInterface.TAG_MAKE, data.make)
            e.setAttribute(android.media.ExifInterface.TAG_MODEL, data.model)
            e.setAttribute(
                android.media.ExifInterface.TAG_DATETIME_ORIGINAL,
                SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
            )
            e.setAttribute(android.media.ExifInterface.TAG_ORIENTATION, "1")
            e.setAttribute(android.media.ExifInterface.TAG_IMAGE_WIDTH, width.toString())
            e.setAttribute(android.media.ExifInterface.TAG_IMAGE_LENGTH, height.toString())
            if (data.iso > 0) {
                e.setAttribute(android.media.ExifInterface.TAG_ISO_SPEED_RATINGS, data.iso.toString())
            }
            if (data.exposureNs > 0) {
                e.setAttribute(
                    android.media.ExifInterface.TAG_EXPOSURE_TIME,
                    (data.exposureNs.toDouble() / 1_000_000_000.0).toString()
                )
            }
            if (data.fNumber > 0f) {
                e.setAttribute(android.media.ExifInterface.TAG_F_NUMBER, data.fNumber.toString())
            }
            if (data.focalMm > 0f) {
                e.setAttribute(android.media.ExifInterface.TAG_FOCAL_LENGTH, data.focalMm.toString() + "/1")
            }
            data.latitude?.let { lat ->
                e.setAttribute(
                    android.media.ExifInterface.TAG_GPS_LATITUDE,
                    dms(lat)
                )
                e.setAttribute(
                    android.media.ExifInterface.TAG_GPS_LATITUDE_REF,
                    if (lat >= 0) "N" else "S"
                )
            }
            data.longitude?.let { lon ->
                e.setAttribute(
                    android.media.ExifInterface.TAG_GPS_LONGITUDE,
                    dms(lon)
                )
                e.setAttribute(
                    android.media.ExifInterface.TAG_GPS_LONGITUDE_REF,
                    if (lon >= 0) "E" else "W"
                )
            }
            e.setAttribute(android.media.ExifInterface.TAG_SOFTWARE, "DoubleExposure")
            e.saveAttributes()
        }
    }

    private fun saveLegacy(
        context: Context,
        bitmap: Bitmap,
        fileName: String,
        quality: Int,
        exif: ExifData? = null
    ): Uri? {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            "DoubleExposure"
        )
        if (!dir.exists() && !dir.mkdirs()) return null
        val file = File(dir, fileName)
        try {
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            }
            exif?.let { writeExif(file, it, bitmap.width, bitmap.height) }
        } catch (e: Exception) {
            return null
        }
        MediaScannerConnection.scanFile(
            context,
            arrayOf(file.absolutePath),
            arrayOf("image/jpeg"),
            null
        )
        return Uri.fromFile(file)
    }
}
