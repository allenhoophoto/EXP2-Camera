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

    /** 最近一次合成用到的自动配准位移（原图像素），供 WorkStore 落盘，供再编辑复用 */
    @Volatile var lastAlignX = 0f
    @Volatile var lastAlignY = 0f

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

        // 1) 自动配准：手持拍两张会有整体位移，先把叠加层反向平移回去，再叠加用户的手动缩放/平移
        val auto = AutoAligner.estimate(base, overlay)
        // 小于 3px 的位移当作抖动，不做补偿，避免亚像素来回拉扯
        val ax = if (auto != null && kotlin.math.abs(auto.first) >= 3f) auto.first else 0f
        val ay = if (auto != null && kotlin.math.abs(auto.second) >= 3f) auto.second else 0f
        lastAlignX = ax
        lastAlignY = ay

        // 2) 把第二张按变焦/平移摆到与底图一致的位置
        val layer = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(layer)
        val z = if (zoom < 1f) 1f else zoom
        val matrix = Matrix()
        matrix.postScale(z, z, w / 2f, h / 2f)
        matrix.postTranslate(offsetX * w - ax, offsetY * h - ay)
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

                // 亮度蒙版：底图越亮，叠加越淡；底图中间调/暗部保留全额叠加
                val lum = (0.2126f * br + 0.7152f * bg + 0.0722f * bb) / 255f
                val wMask = alphaForLuma(lum, a)
                val r = mixChannel(br, or, mode, wMask)
                val g = mixChannel(bg, og, mode, wMask)
                val bl = mixChannel(bb, ob, mode, wMask)
                outPx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
            }
            result.setPixels(outPx, 0, w, 0, y, w, rows)
            y += rows
        }
        layer.recycle()
        return result
    }

    /**
     * 亮度蒙版曲线：高光（>0.55）逐渐减少叠加，0.95 以上只留 35%，
     * 避免天空/灯箱叠上一层灰；中间调与暗部保持满强度，保住双曝的层次。
     */
    private fun alphaForLuma(lum: Float, a: Float): Float {
        val t = ((lum - 0.55f) / 0.40f).coerceIn(0f, 1f)
        val smooth = t * t * (3f - 2f * t)
        return a * (1f - 0.65f * smooth)
    }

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
                val denom = Math.max(b, 0.004f)
                (1f - (1f - o) / denom).coerceIn(0f, 1f)
            }
            8 -> if (o >= 0.5f) 1f - 2f * (1f - o) * (1f - b) else 2f * o * b   // 强光
            9 -> Math.min(1f, b + o * 0.5f)                                  // 加法：第二张 -1EV 折半后亮度累加，高光截白
            10 -> (b + o) * 0.5f                                             // 平均
            else -> o
        }
        val mixed = b + (blended - b) * alpha
        return (mixed.coerceIn(0f, 1f) * 255f).toInt()
    }
}
