package com.doubleexposure.util

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.File

/**
 * 图片解码：按长边限制降采样（GPU 纹理不能太大），并根据 EXIF 摆正方向。
 */
object ImageLoader {

    private const val DEFAULT_MAX_SIZE = 4096

    fun loadFromFile(file: File, maxSize: Int = DEFAULT_MAX_SIZE): Bitmap? {
        if (!file.exists()) return null
        var bitmap: Bitmap? = null
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val options = BitmapFactory.Options().apply {
                inSampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight, maxSize)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            bitmap = BitmapFactory.decodeFile(file.absolutePath, options)
        } catch (e: Exception) {
            return null
        }
        if (bitmap == null) return null

        val degrees = try {
            degreesOf(ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
            ))
        } catch (e: Exception) {
            0
        }
        return rotateIfNeeded(bitmap, degrees)
    }

    fun loadFromUri(
        resolver: ContentResolver,
        uri: Uri,
        maxSize: Int = DEFAULT_MAX_SIZE
    ): Bitmap? {
        var bitmap: Bitmap? = null
        var degrees = 0
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val options = BitmapFactory.Options().apply {
                inSampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight, maxSize)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }?.let {
                bitmap = it
            }
            resolver.openInputStream(uri)?.use {
                degrees = degreesOf(ExifInterface(it).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                ))
            }
        } catch (e: Exception) {
            return null
        }
        val result = bitmap ?: return null
        return rotateIfNeeded(result, degrees)
    }

    private fun calculateSampleSize(width: Int, height: Int, maxSize: Int): Int {
        var sample = 1
        var w = width
        var h = height
        while (w / sample > maxSize || h / sample > maxSize) {
            sample *= 2
        }
        return sample
    }

    private fun degreesOf(orientation: Int): Int = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90
        ExifInterface.ORIENTATION_ROTATE_180 -> 180
        ExifInterface.ORIENTATION_ROTATE_270 -> 270
        else -> 0
    }

    private fun rotateIfNeeded(bitmap: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return bitmap
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }
}
