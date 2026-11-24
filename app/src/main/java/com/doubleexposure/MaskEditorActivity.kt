package com.doubleexposure

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.doubleexposure.ui.AlphaBarView
import com.doubleexposure.util.ImageSaver
import com.doubleexposure.util.MaskBlender
import com.doubleexposure.util.WorkStore
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 后期编辑器：底部「大类 → 子菜单 → 参数」三级结构。
 * 目前只有「合成」这一大类接了真实功能（蒙版 / 混合模式 / 叠加程度），
 * 光影、色彩、细节三类先出界面骨架，参数滑杆可拖动但不参与运算。
 */
class MaskEditorActivity : AppCompatActivity() {

    private lateinit var ivEdit: ImageView
    private lateinit var work: WorkStore.Work

    private lateinit var catRow: LinearLayout
    private lateinit var catScroll: com.doubleexposure.ui.ModeSwipeScrollView
    private lateinit var subRow: LinearLayout
    private lateinit var subScroll: com.doubleexposure.ui.ModeSwipeScrollView
    private lateinit var subDivider: View
    private lateinit var detailHost: FrameLayout
    private lateinit var bottomRoot: LinearLayout
    private lateinit var topBar: LinearLayout

    // 预览数据
    private var baseSmall: Bitmap? = null
    private var overSmall: Bitmap? = null
    private var maskSmall: Bitmap? = null
    private var preview: Bitmap? = null

    private val worker = Executors.newSingleThreadExecutor()
    private val dirty = AtomicBoolean(false)
    private var erasing = false
    private var currentMode = 0
    private var currentAlpha = 0.5f

    // 笔刷大小（0..1 → 半径 2%..16%）
    private var brushTicks = 0.3f

    private val modeEntries = listOf(
        9 to "加法", 2 to "正片叠底", 1 to "滤色", 4 to "叠加", 3 to "柔光", 0 to "正常",
        8 to "强光", 5 to "变亮", 6 to "深色", 7 to "颜色加深", 10 to "平均"
    )

    private val categories: List<Pair<String, List<String>>> = listOf(
        "合成" to listOf("蒙版", "混合模式", "叠加程度", "几何", "图层"),
        "光影" to listOf("曝光", "对比", "高光", "阴影", "白色", "黑色", "曲线", "清晰度", "去雾"),
        "色彩" to listOf("色温", "色调", "饱和度", "自然饱和", "HSL", "分离色调", "色阶"),
        "细节" to listOf("锐化", "降噪", "颗粒", "暗角", "镜头校正", "裁切")
    )

    private var catIndex = -1
    private var subIndex = -1
    private val catViews = mutableListOf<TextView>()
    private val subViews = mutableListOf<TextView>()
    private var undoBtn: TextView? = null
    private val paramValues = HashMap<String, Float>()

    // 显示变换（双指缩放/拖动）
    private var fitScale = 1f
    private var dispScale = 1f
    private var tx = 0f
    private var ty = 0f
    private var zooming = false
    private var strokeStarted = false
    private var downX = 0f
    private var downY = 0f
    private var lastSpan = 0f
    private var lastFocusX = 0f
    private var lastFocusY = 0f

    // 撤销栈（存蒙版快照）
    private val undoStack = ArrayDeque<Bitmap>()
    private val undoLimit = 12

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_mask_editor)
        ivEdit = findViewById(R.id.ivEdit)
        catRow = findViewById(R.id.catRow)
        catScroll = findViewById(R.id.catScroll)
        subRow = findViewById(R.id.subRow)
        subScroll = findViewById(R.id.subScroll)
        subDivider = findViewById(R.id.subDivider)
        detailHost = findViewById(R.id.detailHost)
        bottomRoot = findViewById(R.id.bottomRoot)
        topBar = findViewById(R.id.topBar)

        val id = intent.getStringExtra("workId")
        val w = WorkStore.listWorks(this, 20).firstOrNull { it.id == id } ?: WorkStore.latest(this)
        if (w == null) { finish(); return }
        work = w

        currentMode = work.mode
        currentAlpha = work.alpha
        loadSmall()
        setupTouch()
        buildCategoryBar()
        ivEdit.postDelayed({ if (dispScale <= fitScale * 1.02f) fitToView() }, 220)
        // 每次全局布局完成后按顶栏/面板的实际高度校正画面区（比单次回调可靠）
        val rootView = findViewById<View>(android.R.id.content)
        rootView.viewTreeObserver.addOnGlobalLayoutListener {
            if (dispScale <= fitScale * 1.02f) fitToView()
        }
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { _, insets ->
            applyWindowInsets(insets)
            insets
        }
        // 兜底：个别机型首次不会回调，主动取一次根窗口 insets
        findViewById<View>(android.R.id.content).post {
            runCatching {
                androidx.core.view.ViewCompat.getRootWindowInsets(ivEdit)?.let { applyWindowInsets(it) }
            }
        }
        findViewById<View>(R.id.btnEdBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnEdSave).setOnClickListener { saveFull() }
    }

    // ---------------------------------------------------------------- 数据

    private fun loadSmall() {
        val base = WorkStore.loadBitmap(work.base, 1080) ?: run { finish(); return }
        val over = WorkStore.loadBitmap(work.overlay, 1080) ?: run { finish(); return }
        baseSmall = base
        overSmall = MaskBlender.placeOverlay(base.width, base.height, over, work.zoom, work.offsetX, work.offsetY)
        maskSmall = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)   // 默认全露：与已保存的合成一致
        }
        recompute()
    }

    // ---------------------------------------------------------------- 触摸

    private fun setupTouch() {
        val doubleTap = android.view.GestureDetector(this,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    zoomTo(if (dispScale > fitScale * 1.15f) fitScale else fitScale * 2f, e.x, e.y)
                    return true
                }

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    strokeStarted = true
                    pushUndo()
                    paintAt(e.x, e.y)
                    scheduleRecompute()
                    return true
                }
            })

        ivEdit.setOnTouchListener { _, e ->
            doubleTap.onTouchEvent(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    strokeStarted = false
                    zooming = false
                    lastSpan = 0f
                    downX = e.x
                    downY = e.y
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (e.pointerCount >= 2) {
                        zooming = true
                        lastSpan = spacing(e)
                        lastFocusX = focusX(e)
                        lastFocusY = focusY(e)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (e.pointerCount >= 2) {
                        zooming = true
                        val span = spacing(e)
                        val fx = focusX(e)
                        val fy = focusY(e)
                        if (lastSpan > 0f && span > 0f) {
                            val k = span / lastSpan
                            val newScale = (dispScale * k).coerceIn(fitScale, fitScale * 6f)
                            val realK = newScale / dispScale
                            tx = fx - (fx - tx) * realK + (fx - lastFocusX)
                            ty = fy - (fy - ty) * realK + (fy - lastFocusY)
                            dispScale = newScale
                            clampTranslation()
                            applyTransform()
                        }
                        lastSpan = span
                        lastFocusX = fx
                        lastFocusY = fy
                    } else if (!zooming && !strokeStarted) {
                        val dx = e.x - downX
                        val dy = e.y - downY
                        if (dx * dx + dy * dy > 64f) {
                            strokeStarted = true
                            pushUndo()
                            paintAt(downX, downY)
                            paintAt(e.x, e.y)
                        }
                    } else if (!zooming) {
                        paintAt(e.x, e.y)
                    }
                    true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (e.pointerCount <= 2) {
                        zooming = false
                        lastSpan = 0f
                        scheduleRecompute()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    zooming = false
                    scheduleRecompute()
                    true
                }
                else -> false
            }
        }
        ivEdit.post { fitToView() }
    }

    private fun zoomTo(target: Float, fx: Float, fy: Float) {
        val newScale = target.coerceIn(fitScale, fitScale * 6f)
        val k = newScale / dispScale
        tx = fx - (fx - tx) * k
        ty = fy - (fy - ty) * k
        dispScale = newScale
        clampTranslation()
        applyTransform()
    }

    private fun spacing(e: MotionEvent): Float {
        if (e.pointerCount < 2) return 0f
        val dx = e.getX(0) - e.getX(1)
        val dy = e.getY(0) - e.getY(1)
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    private fun focusX(e: MotionEvent): Float {
        if (e.pointerCount < 2) return e.x
        return (e.getX(0) + e.getX(1)) / 2f
    }

    private fun focusY(e: MotionEvent): Float {
        if (e.pointerCount < 2) return e.y
        return (e.getY(0) + e.getY(1)) / 2f
    }

    private fun fitToView() {
        val mask = maskSmall ?: return
        val vw = ivEdit.width.toFloat()
        val vh = ivEdit.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        fitScale = minOf(vw / mask.width, vh / mask.height)
        dispScale = fitScale
        tx = (vw - mask.width * fitScale) / 2f
        ty = (vh - mask.height * fitScale) / 2f
        applyTransform()
    }

    private fun clampTranslation() {
        val mask = maskSmall ?: return
        val vw = ivEdit.width.toFloat()
        val vh = ivEdit.height.toFloat()
        val iw = mask.width * dispScale
        val ih = mask.height * dispScale
        tx = if (iw <= vw) (vw - iw) / 2f else tx.coerceIn(vw - iw, 0f)
        ty = if (ih <= vh) (vh - ih) / 2f else ty.coerceIn(vh - ih, 0f)
    }

    private fun applyTransform() {
        val m = android.graphics.Matrix()
        m.postScale(dispScale, dispScale)
        m.postTranslate(tx, ty)
        ivEdit.imageMatrix = m
    }

    private fun paintAt(x: Float, y: Float) {
        val mask = maskSmall ?: return
        val inv = android.graphics.Matrix()
        if (!ivEdit.imageMatrix.invert(inv)) return
        val pt = floatArrayOf(x, y)
        inv.mapPoints(pt)
        val mx = pt[0]
        val my = pt[1]
        val bw = mask.width.toFloat()
        val bh = mask.height.toFloat()
        if (mx < 0 || my < 0 || mx > bw || my > bh) return

        val radius = bw * (0.02f + brushTicks * 0.14f) * (fitScale / dispScale)
        val canvas = Canvas(mask)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val value = if (erasing) 0 else 255
        val inner = Color.argb(255, value, value, value)
        val outer = Color.argb(0, value, value, value)
        paint.shader = RadialGradient(mx, my, radius, inner, outer, Shader.TileMode.CLAMP)
        canvas.drawCircle(mx, my, radius, paint)
        paint.shader = null
        dirty.set(true)
        scheduleRecompute()
    }

    private var pending = false

    private fun scheduleRecompute() {
        if (pending) return
        pending = true
        ivEdit.postDelayed({
            pending = false
            worker.execute { recompute() }
        }, 120)
    }

    private fun recompute() {
        val b = baseSmall ?: return
        val o = overSmall ?: return
        val m = maskSmall ?: return
        val out = MaskBlender.blend(b, o, currentMode, currentAlpha, m) ?: return
        val old = preview
        preview = out
        runOnUiThread {
            ivEdit.scaleType = ImageView.ScaleType.MATRIX
            ivEdit.setImageBitmap(out)
            if (dispScale <= 0f) fitToView() else applyTransform()
        }
        if (old != null && old !== out) old.recycle()
    }

    // ---------------------------------------------------------------- 三级界面

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()

    private fun applyWindowInsets(insets: androidx.core.view.WindowInsetsCompat) {
        val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        bottomRoot.setPadding(0, 0, 0, bars.bottom)
        topBar.setPadding(dp(13f), bars.top + dp(6f), dp(12f), 0)
    }

    /** 让预览只占「顶栏以下、菜单以上」的区域，整张图不被面板压住。 */
    private fun applyCanvasInsets() {
        val lp = ivEdit.layoutParams as FrameLayout.LayoutParams
        val bottom = if (bottomRoot.height > 0) bottomRoot.height else dp(64f)
        val top = if (topBar.height > 0) topBar.height else dp(100f)
        val targetTop = top
        val targetBottom = bottom + dp(6f)
        if (lp.topMargin != targetTop || lp.bottomMargin != targetBottom) {
            lp.topMargin = targetTop
            lp.bottomMargin = targetBottom
            ivEdit.layoutParams = lp
            // 布局生效后再按新尺寸重算 fit，避免用旧视口算出被裁切的图
            ivEdit.post { if (dispScale <= fitScale * 1.02f) fitToView() }
        }
    }

    private val selColor = 0xF2FFFFFF.toInt()
    private val dimColor = 0x66FFFFFF

    private fun buildCategoryBar() {
        catRow.removeAllViews()
        catViews.clear()
        val chipW = dp(84f)
        categories.forEachIndexed { i, (name, _) ->
            val tv = TextView(this).apply {
                text = name
                textSize = 13f
                gravity = Gravity.CENTER
                letterSpacing = 0.1f
                isSingleLine = true
                setTextColor(dimColor)
                setOnClickListener { selectCategory(i) }
            }
            catRow.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            catViews.add(tv)
        }
        catScroll.post {
            val w = catScroll.width / categories.size
            catViews.forEach { v ->
                v.layoutParams = LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.MATCH_PARENT)
            }
        }
        catScroll.onSwipeSwitch = { step ->
            val target = (catIndex + step).coerceIn(0, categories.size - 1)
            if (target != catIndex) selectCategory(target)
        }

        selectCategory(0)
    }

    private fun selectCategory(i: Int) {
        if (i == catIndex) return
        catIndex = i
        subIndex = -1
        catViews.forEachIndexed { idx, tv ->
            tv.setTextColor(if (idx == i) selColor else dimColor)
        }
        centerChip(catScroll, catViews.getOrNull(i))
        buildSubRow(i)
        detailHost.removeAllViews()
    }

    private fun buildSubRow(catIdx: Int) {
        subRow.removeAllViews()
        subViews.clear()
        val chipW = dp(92f)
        val subs = categories[catIdx].second
        subs.forEachIndexed { idx, name ->
            val tv = TextView(this).apply {
                text = name
                textSize = 13f
                gravity = Gravity.CENTER
                letterSpacing = 0.05f
                isSingleLine = true
                setTextColor(dimColor)
                setOnClickListener { selectSub(idx) }
            }
            subRow.addView(tv, LinearLayout.LayoutParams(chipW, ViewGroup.LayoutParams.MATCH_PARENT))
            subViews.add(tv)
        }
        subScroll.onSwipeSwitch = { step ->
            val target = (subIndex + step).coerceIn(0, subs.size - 1)
            if (target != subIndex) selectSub(target)
        }
        subScroll.post { subScroll.scrollTo(0, 0) }
        showSubRow(true)
    }

    private fun showSubRow(show: Boolean) {
        subScroll.animate().cancel()
        subScroll.visibility = if (show) View.VISIBLE else View.GONE
        subDivider.visibility = subScroll.visibility
        if (show) {
            subScroll.alpha = 0f
            subScroll.translationY = dp(6f).toFloat()
            subScroll.animate().alpha(1f).translationY(0f).setDuration(150).start()
        }
    }

    private fun selectSub(idx: Int) {
        if (idx == subIndex) return
        subIndex = idx
        subViews.forEachIndexed { i, tv ->
            tv.setTextColor(if (i == idx) selColor else dimColor)
        }
        centerChip(subScroll, subViews.getOrNull(idx))
        buildDetail(categories[catIndex].second[idx])
    }

    /** 与相机模式条一致：选中项平滑滚到正中（受内容边界约束） */
    private fun centerChip(scroll: android.widget.HorizontalScrollView, chip: View?) {
        chip ?: return
        if (scroll.width <= 0) return
        val row = scroll.getChildAt(0) ?: return
        val maxScroll = (row.width - scroll.width).coerceAtLeast(0)
        val target = (chip.left - (scroll.width - chip.width) / 2).coerceIn(0, maxScroll)
        val from = scroll.scrollX
        if (from == target) return
        val anim = android.animation.ValueAnimator.ofInt(from, target).apply {
            duration = 220
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { scroll.scrollTo(it.animatedValue as Int, 0) }
        }
        scroll.tag = anim
        anim.start()
    }

    private fun buildDetail(name: String) {
        detailHost.removeAllViews()
        val v: View = when (name) {
            "蒙版" -> buildMaskTools()
            "混合模式" -> buildModePanel()
            "叠加程度" -> buildAlphaPanel()
            else -> buildParamPanel(name)
        }
        detailHost.addView(v)
        v.alpha = 0f
        v.translationY = dp(8f).toFloat()
        v.animate().alpha(1f).translationY(0f).setDuration(150).start()
    }

    private fun buildMaskTools(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(12f), dp(18f), dp(2f))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun tool(label: String, selected: Boolean): TextView {
            val tv = TextView(this).apply {
                text = label
                textSize = 13f
                letterSpacing = 0.05f
                setPadding(dp(11f), dp(9f), dp(11f), dp(9f))
                setTextColor(if (selected) selColor else dimColor)
            }
            row.addView(tv)
            return tv
        }
        val brush = tool("画笔", true)
        val eraser = tool("橡皮", false)
        val invert = tool("反相", false)
        val undo = tool("撤销", false)
        val clear = tool("清空", false)
        undoBtn = undo

        brush.setOnClickListener {
            erasing = false
            brush.setTextColor(selColor)
            eraser.setTextColor(dimColor)
        }
        eraser.setOnClickListener {
            erasing = true
            eraser.setTextColor(selColor)
            brush.setTextColor(dimColor)
        }
        invert.setOnClickListener {
            val m = maskSmall ?: return@setOnClickListener
            pushUndo()
            val px = IntArray(m.width * m.height)
            m.getPixels(px, 0, m.width, 0, 0, m.width, m.height)
            for (i in px.indices) {
                val r = (px[i] shr 16) and 0xFF
                val nv = 255 - r
                px[i] = (0xFF shl 24) or (nv shl 16) or (nv shl 8) or nv
            }
            m.setPixels(px, 0, m.width, 0, 0, m.width, m.height)
            recompute()
        }
        undo.setOnClickListener { undo() }
        clear.setOnClickListener {
            pushUndo()
            maskSmall?.eraseColor(Color.WHITE)
            recompute()
        }

        root.addView(row)
        root.addView(AlphaBarView(this).apply {
            value = brushTicks
            onValueChanged = { brushTicks = it }
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4f) })
        root.addView(View(this).apply {
            setBackgroundColor(0x10FFFFFF)
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)
        ).apply { topMargin = dp(8f) })
        refreshUndoBtn()
        return root
    }

    private fun buildModePanel(): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10f), 0, dp(8f))
        }
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), 0, dp(14f), 0)
        }
        val chips = mutableListOf<TextView>()
        fun paint() {
            chips.forEachIndexed { i, tv ->
                tv.setTextColor(if (modeEntries[i].first == currentMode) selColor else dimColor)
            }
        }
        modeEntries.forEach { (mid, label) ->
            val tv = TextView(this).apply {
                text = label
                textSize = 13f
                letterSpacing = 0.05f
                gravity = Gravity.CENTER
                setPadding(dp(15f), dp(11f), dp(15f), dp(11f))
                setOnClickListener {
                    currentMode = mid
                    paint()
                    scheduleRecompute()
                }
            }
            row.addView(tv)
            chips.add(tv)
        }
        paint()
        scroll.addView(row)
        panel.addView(scroll)
        return panel
    }

    private fun buildAlphaPanel(): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(18f), dp(18f), dp(12f))
        }
        panel.addView(AlphaBarView(this).apply {
            value = currentAlpha
            onValueChanged = { v ->
                currentAlpha = v
                scheduleRecompute()
            }
        })
        return panel
    }

    private fun buildParamPanel(name: String): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(16f), dp(18f), dp(10f))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = name
            textSize = 13f
            letterSpacing = 0.1f
            setTextColor(0x99FFFFFF.toInt())
        })
        val spacer = android.widget.Space(this)
        head.addView(spacer, LinearLayout.LayoutParams(0, 1, 1.0f))
        val valueText = TextView(this).apply {
            text = "0"
            textSize = 12f
            letterSpacing = 0.08f
            setTextColor(0x59FFFFFF.toInt())
        }
        head.addView(valueText)
        root.addView(head)

        val start = paramValues[name] ?: 0.5f
        root.addView(AlphaBarView(this).apply {
            value = start
            onValueChanged = { v ->
                paramValues[name] = v
                val n = ((v - 0.5f) * 200f).toInt()
                valueText.text = if (n > 0) "+$n" else "$n"
            }
        })
        return root
    }

    // ---------------------------------------------------------------- 历史

    private fun pushUndo() {
        val mask = maskSmall ?: return
        undoStack.addLast(mask.copy(Bitmap.Config.ARGB_8888, true))
        while (undoStack.size > undoLimit) undoStack.removeFirst().recycle()
        refreshUndoBtn()
    }

    private fun undo() {
        val snap = undoStack.removeLastOrNull() ?: return
        val old = maskSmall
        maskSmall = snap
        old?.let { if (it !== snap) it.recycle() }
        refreshUndoBtn()
        worker.execute { recompute() }
    }

    private fun refreshUndoBtn() {
        undoBtn?.setTextColor(if (undoStack.isEmpty()) 0x55FFFFFF else selColor)
    }

    // ---------------------------------------------------------------- 保存

    private fun saveFull() {
        val btn = findViewById<TextView>(R.id.btnEdSave)
        if (!btn.isEnabled) return
        btn.text = "保存中"
        btn.isEnabled = false
        val mask = maskSmall ?: return
        worker.execute {
            var ok = false
            for (maxEdge in intArrayOf(0, 3072)) {
                try {
                    val base = WorkStore.loadBitmap(work.base, maxEdge) ?: continue
                    val overRaw = WorkStore.loadBitmap(work.overlay, maxEdge) ?: continue
                    val over = MaskBlender.placeOverlay(base.width, base.height, overRaw, work.zoom, work.offsetX, work.offsetY)
                    val fullMask = Bitmap.createScaledBitmap(mask, base.width, base.height, true)
                    val out = MaskBlender.blend(base, over, currentMode, currentAlpha, fullMask)
                    if (out != null) {
                        ImageSaver.save(applicationContext, out, 95, null)
                        runCatching {
                            File(work.base.parentFile, "meta.txt").writeText(
                                "mode=" + currentMode + "\nalpha=" + currentAlpha +
                                    "\nzoom=" + work.zoom + "\nox=" + work.offsetX + "\noy=" + work.offsetY
                            )
                        }
                        runCatching {
                            FileOutputStream(work.composite).use { out.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                        }
                        dbg("saved ${out.width}x${out.height}")
                        out.recycle()
                        ok = true
                    }
                    base.recycle(); over.recycle(); fullMask.recycle()
                    if (ok) break
                } catch (t: Throwable) {
                    dbg("save fail edge=" + maxEdge + " " + t)
                }
            }
            runOnUiThread {
                if (!btn.isEnabled) restoreSaveBtn()
                if (ok) finish()
            }
        }
    }

    private fun restoreSaveBtn() {
        val btn = findViewById<TextView>(R.id.btnEdSave)
        btn.text = "保存"
        btn.isEnabled = true
    }

    private fun dbg(msg: String) {
        runCatching { File(filesDir, "mask_debug.txt").appendText(msg + "\n") }
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdown()
        preview?.recycle()
        baseSmall?.recycle()
        overSmall?.recycle()
        maskSmall?.recycle()
    }
}
