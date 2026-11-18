package com.doubleexposure.util

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint

/**
 * CPU 版双重曝光合成。
 *
 * 之前是走 GL 离屏渲染 + glReadPixels，12MP 回读要 ~1 秒，而且卡在 GL 线程上，
 * 预览会跟着冻住。这里改成纯 CPU 合成，放在后台线程跑，取景与快门完全不受影响。
 * 混合公式与 camera_fragment_shader.glsl 的 blendColor 保持一致。
 */
object PhotoBlender {

    fun blend(
        base: Bitmap,
        overlay: Bitmap,
        mode: Int,
        alpha: Float,
        zoom: Float,
        offsetX: Float,
        offsetY: Float
    ): Bitmap? {
        val w = base.width
        val h = base.height
        if (w <= 0 || h <= 0) return null

        // 1) 把第二张按变焦/平移摆到与底图一致的位置
        val layer = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(layer)
        val z = if (zoom < 1f) 1f else zoom
        val matrix = Matrix()
        matrix.postScale(z, z, w / 2f, h / 2f)
        matrix.postTranslate(offsetX * w, offsetY * h)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(overlay, matrix, paint)

        // 2) 分条带混合：一次只驻留几行像素，避免 12MP 全图 int 数组导致的 OOM/卡死
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val a = alpha.coerceIn(0f, 1f)
        val stripRows = 64
        val basePx = IntArray(w * stripRows)
        val overPx = IntArray(w * stripRows)
        val outPx = IntArray(w * stripRows)

        var y = 0
        while (y < h) {
            val rows = minOf(stripRows, h - y)
            val n = w * rows
            base.getPixels(basePx, 0, w, 0, y, w, rows)
            layer.getPixels(overPx, 0, w, 0, y, w, rows)
            for (i in 0 until n) {
                val b = basePx[i]
                val o = overPx[i]
                val br = (b shr 16) and 0xFF
                val bg = (b shr 8) and 0xFF
                val bb = b and 0xFF
                val or = (o shr 16) and 0xFF
                val og = (o shr 8) and 0xFF
                val ob = o and 0xFF

                val r = mixChannel(br, or, mode, a)
                val g = mixChannel(bg, og, mode, a)
                val bl = mixChannel(bb, ob, mode, a)
                outPx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
            }
            result.setPixels(outPx, 0, w, 0, y, w, rows)
            y += rows
        }
        layer.recycle()
        return result
    }

    // sRGB <-> 线性光 查表：12MP 上逐像素做 pow 太慢，查表几乎零成本
    private val SRGB2LIN = FloatArray(256) { i ->
        Math.pow(i / 255.0, 2.2).toFloat()
    }
    private val LIN2SRGB = (0..4095).map { i ->
        (Math.pow(i / 4095.0, 1.0 / 2.2) * 255.0 + 0.5).toInt().coerceIn(0, 255)
    }.toIntArray()
    private val FLOAT2LIN = FloatArray(1024) { i ->
        Math.pow(i / 1023.0, 2.2).toFloat()
    }

    private fun srgbToLin(v: Float): Float =
        FLOAT2LIN[(v.coerceIn(0f, 1f) * 1023f).toInt()]

    private fun linToSrgb(v: Float): Int =
        LIN2SRGB[(v.coerceIn(0f, 1f) * 4095f).toInt()]

    private fun mixChannel(bc: Int, oc: Int, mode: Int, alpha: Float): Int {
        val b = bc / 255f
        val o = oc / 255f
        val blended = when (mode) {
            0 -> o
            1 -> 1f - (1f - b) * (1f - o)                                    // 滤色
            2 -> b * o                                                       // 正片叠底
            3 -> {                                                           // 柔光
                val low = 2f * b * o + b * b * (1f - 2f * o)
                val high = Math.sqrt(b.toDouble()).toFloat() * (2f * o - 1f) + 2f * b * (1f - o)
                if (o >= 0.5f) high else low
            }
            4 -> if (b >= 0.5f) 1f - 2f * (1f - b) * (1f - o) else 2f * b * o   // 叠加
            5 -> Math.max(b, o)                                             // 变亮
            6 -> Math.min(b, o)                                             // 深色
            7 -> {                                                          // 颜色加深
                val denom = Math.max(b, 0.06f)
                (1f - (1f - o) / denom).coerceIn(0f, 1f)
            }
            8 -> if (o >= 0.5f) 1f - 2f * (1f - o) * (1f - b) else 2f * o * b   // 强光
            else -> o
        }
        // 强度混合在线性光里做，与着色器一致：暗部不发灰、亮部不发白
        val bLin = srgbToLin(b)
        val blLin = srgbToLin(blended)
        return linToSrgb(bLin + (blLin - bLin) * alpha)
    }
}
