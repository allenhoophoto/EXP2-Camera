package com.doubleexposure.ui

import android.content.Context
import android.graphics.Matrix
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.abs
import kotlin.math.min

/**
 * 单张照片查看用的图片视图：双指缩放、双击在「贴合」与 2.2 倍之间切换、放大后可拖动。
 * 未放大时不拦截横向滑动，交给外层翻页控件。
 */
class ZoomImageView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : AppCompatImageView(context, attrs) {

    private val matrix = Matrix()
    private var fitScale = 1f
    private var dispScale = 1f
    private var tx = 0f
    private var ty = 0f
    private var lastSpan = 1f

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            lastSpan = detector.scaleFactor.takeIf { it > 0f } ?: 1f
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val factor = if (detector.scaleFactor > 0f) detector.scaleFactor / lastSpan else 1f
            lastSpan = detector.scaleFactor.takeIf { it > 0f } ?: 1f
            zoomAt(detector.focusX, detector.focusY, factor)
            return true
        }
    })

    private val tapDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onSingleTap?.invoke()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (dispScale > fitScale * 1.05f) {
                resetToFit()
            } else {
                zoomAt(e.x, e.y, 2.2f)
                onZoomIn?.invoke()
            }
            return true
        }

        override fun onDown(e: MotionEvent): Boolean = true
    })

    /** 双击放大时回调，供外部按需加载更高清的图。 */
    var onZoomIn: (() -> Unit)? = null

    /** 单击（非双击）回调：用于隐藏/显示工具栏 */
    var onSingleTap: (() -> Unit)? = null

    /** 未放大时向下拖动，回调当前位移（px），用于跟手下拉关闭 */
    var onVerticalDrag: ((Float) -> Unit)? = null

    /** 下拉松手，回调总位移（px） */
    var onDragEnd: ((Float) -> Unit)? = null

    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var draggingDown = false

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        post { resetToFit() }
    }

    override fun setImageBitmap(bm: android.graphics.Bitmap?) {
        super.setImageBitmap(bm)
        post { resetToFit() }
    }

    /** 换成更高清的位图但保持当前缩放比例与居中，避免视觉上跳一下。 */
    fun setImageKeepZoom(bm: android.graphics.Bitmap?) {
        val ratio = if (fitScale > 0f) dispScale / fitScale else 1f
        super.setImageBitmap(bm)
        post {
            resetToFit()
            if (ratio > 1.02f) {
                zoomAt(width / 2f, height / 2f, ratio)
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) resetToFit()
    }

    fun resetToFit() {
        val d = drawable ?: return
        if (width == 0 || height == 0) return
        fitScale = min(width.toFloat() / d.intrinsicWidth, height.toFloat() / d.intrinsicHeight)
        if (fitScale <= 0f) fitScale = 1f
        dispScale = fitScale
        tx = (width - d.intrinsicWidth * fitScale) / 2f
        ty = (height - d.intrinsicHeight * fitScale) / 2f
        apply()
    }

    private fun zoomAt(fx: Float, fy: Float, factor: Float) {
        val d = drawable ?: return
        val target = (dispScale * factor).coerceIn(fitScale, fitScale * 6f)
        val k = target / dispScale
        tx = fx - k * (fx - tx)
        ty = fy - k * (fy - ty)
        dispScale = target
        clamp()
        apply()
    }

    private fun clamp() {
        val d = drawable ?: return
        val w = d.intrinsicWidth * dispScale
        val h = d.intrinsicHeight * dispScale
        tx = if (w <= width) (width - w) / 2f else tx.coerceIn(width - w, 0f)
        ty = if (h <= height) (height - h) / 2f else ty.coerceIn(height - h, 0f)
    }

    private fun apply() {
        matrix.setScale(dispScale, dispScale)
        matrix.postTranslate(tx, ty)
        imageMatrix = matrix
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        tapDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                dragging = false
                draggingDown = false
                parent?.requestDisallowInterceptTouchEvent(dispScale > fitScale * 1.05f)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scaleDetector.isInProgress && !draggingDown) {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (abs(dx) > 4f || abs(dy) > 4f) dragging = true
                    if (dispScale <= fitScale * 1.05f && dy > 8f && dy > abs(dx) * 1.2f) {
                        draggingDown = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                        onVerticalDrag?.invoke(dy)
                    }
                    if (dispScale > fitScale * 1.05f) {
                        tx += dx
                        ty += dy
                        downX = event.x
                        downY = event.y
                        clamp()
                        apply()
                    }
                } else if (draggingDown) {
                    onVerticalDrag?.invoke(event.y - downY)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (draggingDown) {
                    onDragEnd?.invoke(event.y - downY)
                    draggingDown = false
                }
            }
        }
        return true
    }
}
