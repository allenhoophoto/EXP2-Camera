package com.doubleexposure.util

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint

/**
 * 带蒙版的双重曝光合成：alpha 逐像素乘以蒙版值（0 = 只留底图，255 = 完全按配方叠加）。
 * 混合公式与 PhotoBlender / camera_fragment_shader.glsl 一致。
 */
object MaskBlender {

    /** 把第二张按变焦/平移摆到与底图一致的位置，蒙版混合前必须先对齐 */
    fun placeOverlay(baseW: Int, baseH: Int, overlay: Bitmap, zoom: Float, offsetX: Float, offsetY: Float): Bitmap {
        val layer = Bitmap.createBitmap(baseW, baseH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(layer)
        val z = if (zoom < 1f) 1f else zoom
        val matrix = Matrix()
        matrix.postScale(z, z, baseW / 2f, baseH / 2f)
        matrix.postTranslate(offsetX * baseW, offsetY * baseH)
        canvas.drawBitmap(overlay, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
        return layer
    }

    fun blend(
        base: Bitmap,
        overlay: Bitmap,
        mode: Int,
        alpha: Float,
        mask: Bitmap
    ): Bitmap? {
        val w = base.width
        val h = base.height
        if (w <= 0 || h <= 0) return null
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val stripRows = 64
        val basePx = IntArray(w * stripRows)
        val overPx = IntArray(w * stripRows)
        val maskPx = IntArray(w * stripRows)
        val outPx = IntArray(w * stripRows)

        var y = 0
        while (y < h) {
            val rows = minOf(stripRows, h - y)
            val n = w * rows
            base.getPixels(basePx, 0, w, 0, y, w, rows)
            overlay.getPixels(overPx, 0, w, 0, y, w, rows)
            mask.getPixels(maskPx, 0, w, 0, y, w, rows)
            for (i in 0 until n) {
                val b = basePx[i]
                val o = overPx[i]
                val m = ((maskPx[i] shr 16) and 0xFF) / 255f
                val a = alpha * m
                val br = (b shr 16) and 0xFF
                val bg = (b shr 8) and 0xFF
                val bb = b and 0xFF

                val r = mix(br, (o shr 16) and 0xFF, mode, a)
                val g = mix(bg, (o shr 8) and 0xFF, mode, a)
                val bl = mix(bb, o and 0xFF, mode, a)
                outPx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
            }
            result.setPixels(outPx, 0, w, 0, y, w, rows)
            y += rows
        }
        return result
    }

    fun mix(bc: Int, oc: Int, mode: Int, alpha: Float): Int {
        val b = bc / 255f
        val o = oc / 255f
        val blended = when (mode) {
            0 -> o
            1 -> 1f - (1f - b) * (1f - o)
            2 -> b * o
            3 -> {
                val low = 2f * b * o + b * b * (1f - 2f * o)
                val high = Math.sqrt(b.toDouble()).toFloat() * (2f * o - 1f) + 2f * b * (1f - o)
                if (o >= 0.5f) high else low
            }
            4 -> if (b >= 0.5f) 1f - 2f * (1f - b) * (1f - o) else 2f * b * o
            5 -> Math.max(b, o)
            6 -> Math.min(b, o)
            7 -> {
                val denom = Math.max(b, 0.004f)
                (1f - (1f - o) / denom).coerceIn(0f, 1f)
            }
            8 -> if (o >= 0.5f) 1f - 2f * (1f - o) * (1f - b) else 2f * o * b
            9 -> Math.min(1f, b + o * 0.5f)
            10 -> (b + o) * 0.5f
            else -> o
        }
        val mixed = b + (blended - b) * alpha
        return (mixed.coerceIn(0f, 1f) * 255f).toInt()
    }
}
