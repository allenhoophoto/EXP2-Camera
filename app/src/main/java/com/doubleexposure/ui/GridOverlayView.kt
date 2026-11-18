package com.doubleexposure.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View

/**
 * 取景框叠加层：三分构图网格线 + 圆形对焦框 + 曝光值实时显示。
 * 对焦框为圆形、不透明度 70%；滑动调曝光时在圆形中央实时显示 EV 值。
 */
class GridOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val dpi = context.resources.displayMetrics.density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(56, 255, 255, 255)
        strokeWidth = dpi * 0.8f
    }

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = dpi * 1.6f
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = dpi * 13f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val ringRadiusDp = 34f * 0.9f   // 比原尺寸缩小 10%
    private var focusX = -1f
    private var focusY = -1f
    private var ringScale = 1f
    private var ringAlpha = 255
    private var evText: String? = null
    private var lockText: String? = null
    private var zoomLabel: String? = null
    private var focusAnimator: ValueAnimator? = null

    /** 圆形对焦框：快速收拢到原位，停留 2 秒后淡出 */
    fun showFocus(x: Float, y: Float) {
        focusX = x
        focusY = y
        evText = null
        focusAnimator?.cancel()
        ringScale = 1.3f
        ringAlpha = 255
        invalidate()

        focusAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260
            addUpdateListener { anim ->
                ringScale = 1.3f - 0.3f * (anim.animatedValue as Float)
                invalidate()
            }
            start()
        }

        removeCallbacks(hideFocusTask)
        postDelayed(hideFocusTask, 2000)
    }

    private val hideFocusTask = Runnable {
        focusAnimator?.cancel()
        focusAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300
            addUpdateListener { anim ->
                ringAlpha = 255 - (255 * (anim.animatedValue as Float)).toInt()
                invalidate()
            }
            start()
        }
    }

    /** 调曝光时：圆环跟手，中央实时显示 EV 值 */
    fun showEv(x: Float, y: Float, text: String) {
        focusAnimator?.cancel()
        removeCallbacks(hideFocusTask)
        focusX = x
        focusY = y
        ringScale = 1f
        ringAlpha = 255
        evText = text
        invalidate()
    }

    /** 无极/拖动变焦时在取景框底部显示当前倍率 */
    fun showZoomLabel(text: String) {
        zoomLabel = text
        removeCallbacks(hideZoomTask)
        postDelayed(hideZoomTask, 1200)
        invalidate()
    }

    private val hideZoomTask = Runnable {
        zoomLabel = null
        invalidate()
    }

    /** 锁定 AE/AF：圆环改为琥珀色并常驻，下方显示「AE/AF 已锁」 */
    fun lockFocus(x: Float, y: Float) {
        focusAnimator?.cancel()
        removeCallbacks(hideFocusTask)
        focusX = x
        focusY = y
        ringScale = 1f
        ringAlpha = 255
        evText = null
        lockText = "AE / AF 已锁"
        invalidate()
    }

    /** 解除锁定：文字清掉并淡出圆环 */
    fun unlockFocus() {
        lockText = null
        hideFocusRing()
    }

    fun hideFocusRing() {
        removeCallbacks(hideFocusTask)
        focusAnimator?.cancel()
        evText = null
        focusX = -1f
        focusY = -1f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val thirdW = w / 3f
        val thirdH = h / 3f
        for (i in 1..2) {
            canvas.drawLine(thirdW * i, 0f, thirdW * i, h, gridPaint)
            canvas.drawLine(0f, thirdH * i, w, thirdH * i, gridPaint)
        }

        zoomLabel?.let { z ->
            textPaint.alpha = (255 * 0.8f).toInt()
            canvas.drawText(z, w / 2f, h - 118f * dpi, textPaint)
        }

        if (focusX >= 0f && focusY >= 0f) {
            val radius = ringRadiusDp * dpi * ringScale
            ringPaint.alpha = (ringAlpha * 0.7f).toInt().coerceIn(0, 255)
            if (lockText != null) {
                // 锁定时用琥珀色，和普通白色对焦框区分开
                ringPaint.color = Color.parseColor("#FFD60A")
            } else {
                ringPaint.color = Color.WHITE
            }
            canvas.drawCircle(focusX, focusY, radius, ringPaint)

            lockText?.let { lt ->
                if (ringAlpha > 40) {
                    textPaint.alpha = (ringAlpha * 0.7f).toInt().coerceIn(0, 255)
                    canvas.drawText(lt, focusX, focusY + radius + 30f * dpi, textPaint)
                }
            }

            val label = evText
            if (!label.isNullOrEmpty() && ringAlpha > 40) {
                textPaint.alpha = (ringAlpha * 0.7f).toInt().coerceIn(0, 255)
                canvas.drawText(label, focusX, focusY + textPaint.textSize / 3f, textPaint)
            }
        }
    }
}
