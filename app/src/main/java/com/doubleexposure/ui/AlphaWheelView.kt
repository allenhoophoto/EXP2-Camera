package com.doubleexposure.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 叠加程度：拨轮正面（横向齿纹带）。
 *
 * - 一条通栏、等高的竖向细齿纹，像手拨轮的齿面；
 * - 左右拖动时齿纹整条跟着平移（1:1 跟手），滚动手感等同拨轮；
 * - 每滚过一格给一次轻振动；
 * - 不显示文字/指针，读数靠取景框里的实时叠加效果。
 */
class AlphaWheelView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val touchHeight = 36f * density      // 热区
    private val tickH = 13f * density            // 齿纹高度（视觉）
    private val tickW = 2f * density
    private val spacing = 13f * density           // 齿间距
    private val travel = 260f * density          // 走满整个量程所需的拖动距离
    private val sidePad = 6f * density
    private val fadeWidth = 108f * density   // 两端渐隐宽度：让齿纹带看起来像圆弧拨轮

    private val baseAlpha = 0x66                  // 未选中齿纹：40%

    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FFFFFF.toInt()
    }

    private var dragging = false
    private var anchorX = 0f
    private var baseValue = 0f
    private var lastStep = 0

    var value = 0.5f
        set(v) {
            field = v.coerceIn(0f, 1f)
            invalidate()
        }

    var onValueChanged: ((Float) -> Unit)? = null

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), touchHeight.toInt())
    }

    private fun applyValue(v: Float) {
        if (abs(v - value) < 0.0005f) return
        value = v
        val step = (v * travel / spacing).toInt()
        if (step != lastStep) {
            lastStep = step
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        onValueChanged?.invoke(v)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = true
                anchorX = event.x
                baseValue = value
                lastStep = (value * travel / spacing).toInt()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                val dx = event.x - anchorX
                applyValue((baseValue - dx / travel).coerceIn(0f, 1f))
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val cy = height / 2f
        val top = cy - tickH / 2f
        val bottom = cy + tickH / 2f
        val usableLeft = sidePad
        val usableRight = width - sidePad

        // 齿纹随数值整条平移：数值越大，齿纹向左滚
        val phase = (width / 2f - value * travel) % spacing
        val startX = usableLeft + ((phase - usableLeft) % spacing + spacing) % spacing

        var x = startX
        while (x <= usableRight) {
            // 两端按到边缘的距离做渐隐，齿纹越靠边越淡，模拟拨轮侧面的消失弧度
            val edgeDist = minOf(x - 2f, width - 2f - x).coerceAtLeast(0f)
            val a = (edgeDist / fadeWidth).coerceIn(0f, 1f)
            val eased = a * a * (3f - 2f * a) * a   // 更强的边缘衰减，形成弧形消失
            tickPaint.alpha = (baseAlpha * eased).roundToInt()
            if (tickPaint.alpha > 2) {
                canvas.drawRect(x - tickW / 2f, top, x + tickW / 2f, bottom, tickPaint)
            }
            x += spacing
        }
        tickPaint.alpha = baseAlpha

    }
}
