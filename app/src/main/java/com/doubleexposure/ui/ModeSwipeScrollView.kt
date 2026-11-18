package com.doubleexposure.ui

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.HorizontalScrollView
import kotlin.math.abs

/**
 * 混合模式行的容器：不拦截触摸（保证点按/双击照常可用），
 * 只在一次手势结束时判断左右滑动，回调切换模式，每个手势只触发一次。
 */
class ModeSwipeScrollView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : HorizontalScrollView(context, attrs) {

    /** +1 切到下一个，-1 切到上一个 */
    var onSwipeSwitch: ((Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private var downX = 0f
    private var downY = 0f
    private var done = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                done = false
            }
            MotionEvent.ACTION_UP -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (!done && abs(dx) > 48f * density && abs(dx) > abs(dy) * 1.5f) {
                    done = true
                    onSwipeSwitch?.invoke(if (dx < 0f) 1 else -1)
                }
            }
        }
        // 一律不拦截，子控件的点击/双击由各自的手势检测处理
        return false
    }
}
