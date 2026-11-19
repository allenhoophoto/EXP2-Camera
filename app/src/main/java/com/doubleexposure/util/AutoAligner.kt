package com.doubleexposure.util

import android.graphics.Bitmap

/**
 * 两张手持拍摄的自动配准。
 *
 * 12MP 全图跑特征点太慢，这里用「梯度投影 + 一维归一化互相关」：
 * 把两张图的 |水平梯度| 沿列求和得到一条列曲线、|垂直梯度| 沿行求和得到一条行曲线，
 * 两条曲线各自做 NCC 搜索位移，就能拿到整体平移量（手持双曝 99% 的错位是纯平移）。
 * 精度约 ±2px，整图耗时几十毫秒，可以放在合成线程里。
 */
object AutoAligner {

    /** 返回叠加图相对底图的「内容位移」(dx, dy)，单位是原图像素，+x 向右、+y 向下；不可信时返回 null */
    fun estimate(base: Bitmap, overlay: Bitmap): Pair<Float, Float>? {
        val w = base.width
        val h = base.height
        if (w < 64 || h < 64) return null
        if (overlay.width != w || overlay.height != h) return null

        val step = 2
        val cols = w / step
        val rows = h / step
        if (cols < 32 || rows < 32) return null

        val bx = FloatArray(cols)
        val by = FloatArray(rows)
        val ox = FloatArray(cols)
        val oy = FloatArray(rows)

        val stripRows = 64
        val bPx = IntArray(w * stripRows)
        val oPx = IntArray(w * stripRows)

        var y0 = 0
        while (y0 < h) {
            val nRows = minOf(stripRows, h - y0)
            base.getPixels(bPx, 0, w, 0, y0, w, nRows)
            overlay.getPixels(oPx, 0, w, 0, y0, w, nRows)
            for (r in 0 until nRows) {
                val rowOff = r * w
                var rowSumB = 0f
                var rowSumO = 0f
                var x = 0
                while (x + step < w) {
                    val i0 = rowOff + x
                    val i1 = rowOff + x + step
                    val lb0 = (bPx[i0] shr 8) and 0xFF
                    val lb1 = (bPx[i1] shr 8) and 0xFF
                    val lo0 = (oPx[i0] shr 8) and 0xFF
                    val lo1 = (oPx[i1] shr 8) and 0xFF
                    val gb = kotlin.math.abs(lb1 - lb0).toFloat()
                    val go = kotlin.math.abs(lo1 - lo0).toFloat()
                    bx[x / step] += gb
                    ox[x / step] += go
                    rowSumB += gb
                    rowSumO += go
                    x += step
                }
                val ry = (y0 + r) / step
                if (ry < rows) {
                    by[ry] += rowSumB
                    oy[ry] += rowSumO
                }
            }
            y0 += nRows
        }

        val maxLag = 64
        val sx = bestLag(bx, ox, maxLag)
        val sy = bestLag(by, oy, maxLag)
        if (sx.second < 0.30f || sy.second < 0.30f) return null
        // 位移大到离谱说明两张根本不是同一场景，不要硬对齐
        if (kotlin.math.abs(sx.first) > w * 0.12f || kotlin.math.abs(sy.first) > h * 0.12f) return null
        // 一维相关算出的 bestLag 是内容位移的相反数，取反即为叠加图相对底图的内容位移
        return (-sx.first) to (-sy.first)
    }

    /** 返回 (位移, NCC 峰值)；位移以「原图像素」为单位 */
    private fun bestLag(ref: FloatArray, mov: FloatArray, maxLag: Int): Pair<Float, Float> {
        val step = 2
        val n = ref.size
        var bestLagPx = 0f
        var bestScore = -2f
        for (lag in -maxLag..maxLag) {
            val score = ncc(ref, mov, lag, n)
            if (score > bestScore) {
                bestScore = score
                bestLagPx = lag.toFloat() * step
            }
        }
        return bestLagPx to bestScore
    }

    /** ref[i] 与 mov[i - lag] 的相关度 */
    private fun ncc(ref: FloatArray, mov: FloatArray, lag: Int, n: Int): Float {
        var i0 = 0
        var i1 = n
        if (lag >= 0) i0 = lag else i1 = n + lag
        val count = i1 - i0
        if (count < 24) return -2f
        var ma = 0.0
        var mb = 0.0
        for (i in i0 until i1) {
            ma += ref[i]
            mb += mov[i - lag]
        }
        ma /= count
        mb /= count
        var num = 0.0
        var sa = 0.0
        var sb = 0.0
        for (i in i0 until i1) {
            val da = ref[i] - ma
            val db = mov[i - lag] - mb
            num += da * db
            sa += da * da
            sb += db * db
        }
        if (sa < 1e-6 || sb < 1e-6) return -2f
        return (num / (Math.sqrt(sa) * Math.sqrt(sb))).toFloat()
    }
}
