package com.doubleexposure.util

import android.graphics.Bitmap

/**
 * 按取景比例居中裁切照片。
 */
object ImageCropper {

    fun cropToRatio(src: Bitmap, widthRatio: Float, heightRatio: Float): Bitmap {
        val target = widthRatio / heightRatio
        val current = src.width.toFloat() / src.height.toFloat()
        if (kotlin.math.abs(target - current) < 0.01f) return src

        val outWidth: Int
        val outHeight: Int
        if (current > target) {
            outHeight = src.height
            outWidth = (outHeight * target).toInt()
        } else {
            outWidth = src.width
            outHeight = (outWidth / target).toInt()
        }
        val x = (src.width - outWidth) / 2
        val y = (src.height - outHeight) / 2
        return Bitmap.createBitmap(src, x, y, outWidth, outHeight)
    }
}
