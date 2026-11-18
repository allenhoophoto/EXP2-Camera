package com.doubleexposure.ui

import android.animation.ValueAnimator
import android.content.Context
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.animation.DecelerateInterpolator
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 混合模式行：整行就是一个拖拽面。
 *
 * - 拖动时行「跟手」实时位移，手指经过哪个档位就立刻切到哪个（预览同步变化，像拨盘）
 * - 抬手吸到最近的档位（140ms 轻动画）
 * - 点按立即选中，不再等双击超时；双击回调弹叠加程度条
 *
 * 所有手势都在这一层处理，子档位不再消费触摸，避免两套手势打架。
 */
class ModeSwipeScrollView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : HorizontalScrollView(context, attrs) {

    /** 点按：立即选中第 index 个档位 */
    var onTapIndex: ((Int) -> Unit)? = null

    /** 拖动中手指经过的档位（实时切换） */
    var onNearestIndex: ((Int) -> Unit)? = null

    /** 双击 */
    var onDoubleTap: (() -> Unit)? = null

    /** 旧交互（相册编辑器分类行用）：一次手势结束时按方向切一格 */
    var onSwipeSwitch: ((Int) -> Unit)? = null

    /** 统一拖拽模式：只有当上层接入了点按/实时切档回调时才接管整行触摸 */
    private val unified: Boolean
        get() = onTapIndex != null || onNearestIndex != null

    private var legacyDone = false

    private val density = resources.displayMetrics.density
    private val slop = 6f * density
    private var downX = 0f
    private var downY = 0f
    private var startScroll = 0
    private var dragging = false
    private var lastTapAt = 0L
    private var lastTapX = 0f
    private var lastNearest = -1
    private var snapAnim: ValueAnimator? = null

    private fun row(): LinearLayout? = getChildAt(0) as? LinearLayout

    /** 内容坐标 x → 档位下标 */
    private fun indexAtContentX(x: Float): Int {
        val r = row() ?: return -1
        if (r.childCount == 0) return -1
        for (i in 0 until r.childCount) {
            val c = r.getChildAt(i)
            if (x >= c.left && x <= c.right) return i
        }
        // 落在档位之间的空隙里就取最近的
        var best = 0
        var bestD = Float.MAX_VALUE
        for (i in 0 until r.childCount) {
            val c = r.getChildAt(i)
            val d = abs((c.left + c.right) / 2f - x)
            if (d < bestD) {
                bestD = d
                best = i
            }
        }
        return best
    }

    /** 离屏幕中间最近的档位 */
    private fun nearestIndex(): Int {
        val r = row() ?: return -1
        if (r.childCount == 0) return -1
        val viewCenter = scrollX + width / 2f
        var best = 0
        var bestD = Float.MAX_VALUE
        for (i in 0 until r.childCount) {
            val c = r.getChildAt(i)
            val d = abs((c.left + c.right) / 2f - viewCenter)
            if (d < bestD) {
                bestD = d
                best = i
            }
        }
        return best
    }

    private fun maxScrollX(): Int {
        val r = row() ?: return 0
        return (r.width - width).coerceAtLeast(0)
    }

    private fun emitNearest() {
        val i = nearestIndex()
        if (i >= 0 && i != lastNearest) {
            lastNearest = i
            tick()
            onNearestIndex?.invoke(i)
        }
    }

    /** 每过一个档位给一次轻振动，像拨盘卡到位 */
    private fun tick() {
        performHapticFeedback(
            android.view.HapticFeedbackConstants.CLOCK_TICK,
            android.view.HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
        )
    }

    /** 把第 index 个档位滚到正中；animate=false 时直接归位 */
    fun scrollToIndex(index: Int, animate: Boolean) {
        val r = row() ?: return
        if (r.childCount == 0) return
        val c = r.getChildAt(index.coerceIn(0, r.childCount - 1)) ?: return
        val target = ((c.left + c.right) / 2f - width / 2f).roundToInt()
            .coerceIn(0, maxScrollX())
        snapAnim?.cancel()
        if (!animate) {
            scrollTo(target, 0)
            return
        }
        val from = scrollX
        if (from == target) return
        snapAnim = ValueAnimator.ofInt(from, target).apply {
            duration = 140L
            interpolator = DecelerateInterpolator()
            addUpdateListener { scrollTo(it.animatedValue as Int, 0) }
            start()
        }
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!unified) return super.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                snapAnim?.cancel()
                downX = ev.x
                downY = ev.y
                startScroll = scrollX
                dragging = false
                lastNearest = -1
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (!dragging && abs(dx) > slop && abs(dx) > abs(dy)) dragging = true
                if (dragging) {
                    scrollTo((startScroll - dx).roundToInt().coerceIn(0, maxScrollX()), 0)
                    emitNearest()
                }
            }

            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    val i = nearestIndex()
                    val changed = i != lastNearest
                    lastNearest = i
                    if (i >= 0) {
                        if (changed) tick()
                        onNearestIndex?.invoke(i)
                    }
                    scrollToIndex(i, true)
                } else {
                    val now = SystemClock.uptimeMillis()
                    if (now - lastTapAt < 300L && abs(ev.x - lastTapX) < 90f * density) {
                        lastTapAt = 0L
                        onDoubleTap?.invoke()
                    } else {
                        lastTapAt = now
                        lastTapX = ev.x
                        val i = indexAtContentX(ev.x + scrollX)
                        if (i >= 0) {
                            tick()
                            onTapIndex?.invoke(i)
                            scrollToIndex(i, true)
                        }
                    }
                }
                dragging = false
            }

            MotionEvent.ACTION_CANCEL -> {
                if (dragging) scrollToIndex(nearestIndex(), true)
                dragging = false
            }
        }
        return true
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (unified) return false
        // 旧模式：不拦截（子项点击照常），只在抬手时判断左右滑动
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                legacyDone = false
            }
            MotionEvent.ACTION_UP -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (!legacyDone && abs(dx) > 48f * density && abs(dx) > abs(dy) * 1.5f) {
                    legacyDone = true
                    onSwipeSwitch?.invoke(if (dx < 0f) 1 else -1)
                }
            }
        }
        return false
    }
}
