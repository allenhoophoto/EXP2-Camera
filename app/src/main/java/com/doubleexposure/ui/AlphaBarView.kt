package com.doubleexposure.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * 叠加程度刻度尺：一排等高的竖向细条纹分布在整条宽度上，
 * 当前数值对应位置那一根为 70% 高亮，其余 40%；在条上左右拉动改数值；两端渐隐。
 */
class AlphaBarView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFFFFF }          // 40% 透明
    private val brightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD9FFFFFF.toInt() } // 85% 不透明
    private val rect = RectF()

    private val density = resources.displayMetrics.density
    private val tickWidth = 2f * density
    private val tickH = 11.2f * density   // 高度再缩短 20%
    private val tickCount = 29
    private val fadeWidth = 60f * density     // 两端渐隐范围（再加强 20%）

    private val fadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
    }
    private var fadeShaderWidth = 0f

    var value = 0.65f
        set(v) {
            field = v.coerceIn(0f, 1f)
            invalidate()
        }

    var onValueChanged: ((Float) -> Unit)? = null


    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, (tickH + 10f * density).toInt())
    }

    private fun updateFromX(x: Float) {
        val pad = 2f * density
        val usable = width.toFloat() - pad * 2f
        if (usable <= 0f) return
        val v = ((x - pad) / usable).coerceIn(0f, 1f)
        if (v != value) {
            value = v
            onValueChanged?.invoke(v)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                updateFromX(event.x)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val cy = height / 2f
        val pad = 2f * density
        val usable = width.toFloat() - pad * 2f
        val current = value * (tickCount - 1)

        canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)

        for (i in 0 until tickCount) {
            val x = pad + usable * i / (tickCount - 1)
            val isCurrent = abs(i - current) < 0.5f
            val paint = if (isCurrent) brightPaint else dimPaint
            rect.set(x - tickWidth / 2f, cy - tickH / 2f, x + tickWidth / 2f, cy + tickH / 2f)
            canvas.drawRoundRect(rect, tickWidth / 2f, tickWidth / 2f, paint)
        }

        if (fadeShaderWidth != width.toFloat()) {
            fadeShaderWidth = width.toFloat()
            val fw = fadeWidth.coerceAtMost(width / 2f)
            fadePaint.shader = LinearGradient(
                0f, 0f, width.toFloat(), 0f,
                intArrayOf(Color.BLACK, Color.TRANSPARENT, Color.TRANSPARENT, Color.BLACK),
                floatArrayOf(0f, (fw / width).coerceIn(0f, 0.49f), (1f - fw / width).coerceIn(0.51f, 1f), 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fadePaint)
        canvas.restore()
    }
}
