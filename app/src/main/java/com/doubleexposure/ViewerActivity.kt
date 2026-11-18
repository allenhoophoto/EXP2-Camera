package com.doubleexposure

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.util.LruCache
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.graphics.RectF
import android.animation.ValueAnimator
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.doubleexposure.ui.ZoomImageView
import com.doubleexposure.util.WorkStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 相册：默认为缩略图网格（双指捏合可增减列数），点开单张可双击放大；
 * 单张页可删除 / 进入后期编辑；底栏「选图」把系统相片交回相机页。
 */
class ViewerActivity : AppCompatActivity() {

    private lateinit var grid: RecyclerView
    private lateinit var pager: ViewPager2
    private lateinit var pagerLayer: View
    private lateinit var backdrop: View
    private var zoomOverlay: ImageView? = null
    private var morphAnim: ValueAnimator? = null
    private lateinit var counter: TextView
    private lateinit var empty: TextView
    private lateinit var collectionsView: View
    private lateinit var collectionsBox: LinearLayout
    private lateinit var tabHighlight: View
    private lateinit var tabLibrary: TextView
    private lateinit var tabCollections: TextView
    private var tabIndex = 0
    private var chromeVisible = true
    private lateinit var gridAdapter: GridAdapter
    private lateinit var pagerAdapter: PagerAdapter

    private val works = mutableListOf<WorkStore.Work>()
    private var spans = 3
    private var pinchAccum = 1f
    private val io = Executors.newFixedThreadPool(2)

    private val thumbCache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 10).toInt()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val picker =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
            if (uri != null) {
                setResult(RESULT_OK, Intent().setData(uri))
                finish()
            }
        }

    private lateinit var pinch: ScaleGestureDetector

    private fun buildPinch() = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            pinchAccum *= detector.scaleFactor
            if (pinchAccum > 1.32f) {
                pinchAccum = 1f
                setSpans(spans - 1)
            } else if (pinchAccum < 0.76f) {
                pinchAccum = 1f
                setSpans(spans + 1)
            }
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            pinchAccum = 1f
        }
    })

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_viewer)

        grid = findViewById(R.id.photoGrid)
        pager = findViewById(R.id.photoPager)
        pagerLayer = findViewById(R.id.pagerLayer)
        backdrop = findViewById(R.id.pagerBackdrop)
        counter = findViewById(R.id.tvCounter)
        empty = findViewById(R.id.tvEmpty)
        collectionsView = findViewById(R.id.collectionsView)
        collectionsBox = findViewById(R.id.collectionsBox)
        tabHighlight = findViewById(R.id.tabHighlight)
        tabLibrary = findViewById(R.id.tabLibrary)
        tabCollections = findViewById(R.id.tabCollections)
        tabLibrary.setOnClickListener { setTab(0) }
        tabCollections.setOnClickListener { setTab(1) }

        spans = defaultSpans()
        gridAdapter = GridAdapter()
        grid.layoutManager = GridLayoutManager(this, spans)
        grid.adapter = gridAdapter
        pinch = buildPinch()
        grid.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or_, ob ->
            if ((r - l) != (or_ - ol)) gridAdapter.notifyDataSetChanged()
        }
        grid.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                pinch.onTouchEvent(e)
                return false
            }
        })

        pagerAdapter = PagerAdapter()
        pager.adapter = pagerAdapter
        pager.offscreenPageLimit = 1
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) { updateCounter() }
        })

        listOf(R.id.btnViewerBack, R.id.btnDelete, R.id.btnEditMask, R.id.btnPickPhoto).forEach {
            pressFeedback(findViewById(it))
        }

        findViewById<View>(R.id.btnViewerBack).setOnClickListener {
            if (pagerLayer.visibility == View.VISIBLE) closePager() else leave()
        }
        findViewById<View>(R.id.btnPickPhoto).setOnClickListener {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        findViewById<View>(R.id.btnDelete).setOnClickListener { deleteCurrent() }
        findViewById<View>(R.id.btnEditMask).setOnClickListener {
            val work = works.getOrNull(pager.currentItem) ?: return@setOnClickListener
            startActivity(Intent(this, MaskEditorActivity::class.java).putExtra("workId", work.id))
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.fade_in, R.anim.fade_out)
        }

        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { _, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            findViewById<View>(R.id.viewerTop).setPadding(
                (12 * resources.displayMetrics.density).toInt(), bars.top + (6 * resources.displayMetrics.density).toInt(),
                (12 * resources.displayMetrics.density).toInt(), 0
            )
            findViewById<View>(R.id.viewerBar).setPadding(
                (18 * resources.displayMetrics.density).toInt(), 0,
                (18 * resources.displayMetrics.density).toInt(), bars.bottom + (12 * resources.displayMetrics.density).toInt()
            )
            findViewById<View>(R.id.pagerBar).setPadding(
                (20 * resources.displayMetrics.density).toInt(), 0,
                (20 * resources.displayMetrics.density).toInt(), bars.bottom + (24 * resources.displayMetrics.density).toInt()
            )
            insets
        }

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                dbg("back pagerVis=${pagerLayer.visibility}")
                if (pagerLayer.visibility == View.VISIBLE) closePager() else leave()
            }
        })

        reload()
    }

    override fun onResume() {
        super.onResume()
        if (pagerLayer.visibility != View.VISIBLE) reload()
    }

    /** 文字按钮的按下回弹，点起来不生硬 */
    private fun pressFeedback(v: View) {
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90).start()
                MotionEvent.ACTION_UP -> {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(160)
                        .interpolator = DecelerateInterpolator()
                    view.performClick()
                }
                MotionEvent.ACTION_CANCEL -> view.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
            }
            true
        }
    }

    /** 退出相册也淡出，别直接消失 */
    private fun leave() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(R.anim.fade_in, R.anim.fade_out)
    }

    private fun defaultSpans(): Int {
        val w = resources.displayMetrics.widthPixels
        val d = resources.displayMetrics.density
        return (w / (112 * d)).toInt().coerceIn(2, 5)
    }

    private fun setSpans(n: Int) {
        val v = n.coerceIn(2, 6)
        if (v == spans) return
        spans = v
        (grid.layoutManager as GridLayoutManager).spanCount = v
        gridAdapter.notifyDataSetChanged()
        grid.alpha = 0.72f
        grid.animate().alpha(1f).setDuration(220).start()
    }

    private fun reload() {
        works.clear()
        works.addAll(WorkStore.listWorks(this, 20))
        gridAdapter.notifyDataSetChanged()
        pagerAdapter.notifyDataSetChanged()
        updateEmpty(works.isEmpty())
        updateCounter()
    }

    /** 当前单张页里的图片视图（ZoomImageView） */
    private fun currentPageImage(): ZoomImageView? {
        val rv = runCatching { pager.getChildAt(0) as RecyclerView }.getOrNull() ?: return null
        val holder = rv.findViewHolderForAdapterPosition(pager.currentItem) ?: return null
        return holder.itemView as? ZoomImageView
    }

    private fun gridCell(pos: Int): View? =
        runCatching { grid.findViewHolderForAdapterPosition(pos)?.itemView }.getOrNull()

    /** 某个视图在 pagerLayer 坐标系里的矩形 */
    private fun rectIn(v: View, container: View): RectF {
        val a = IntArray(2)
        val b = IntArray(2)
        v.getLocationOnScreen(a)
        container.getLocationOnScreen(b)
        val x = (a[0] - b[0]).toFloat()
        val y = (a[1] - b[1]).toFloat()
        return RectF(x, y, x + v.width, y + v.height)
    }

    /** 大图在屏幕上的贴合矩形（按 ZoomImageView 的规则：等比塞满、居中） */
    private fun targetRect(iv: ZoomImageView, container: View): RectF? {
        val d = iv.drawable ?: return null
        val iw = d.intrinsicWidth.toFloat()
        val ih = d.intrinsicHeight.toFloat()
        if (iw <= 0f || ih <= 0f || iv.width == 0 || iv.height == 0) return null
        val fit = kotlin.math.min(iv.width.toFloat() / iw, iv.height.toFloat() / ih)
        val w = iw * fit
        val h = ih * fit
        val c = rectIn(iv, container)
        val cx = c.centerX()
        val cy = c.centerY()
        return RectF(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
    }

    private fun bitmapOf(v: View): android.graphics.Bitmap? =
        (v as? ImageView)?.drawable?.let { (it as? android.graphics.drawable.BitmapDrawable)?.bitmap }

    /** 过渡用的浮动图片层：按当前矩形做居中裁切显示，保证形变过程内容连续 */
    private fun ensureOverlay(): ImageView {
        zoomOverlay?.let { return it }
        val v = ImageView(this)
        v.scaleType = ImageView.ScaleType.MATRIX
        v.visibility = View.GONE
        (pagerLayer as FrameLayout).addView(v, 2, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        zoomOverlay = v
        return v
    }

    private fun paintOverlay(v: ImageView, rect: RectF, bm: android.graphics.Bitmap) {
        val k = kotlin.math.max(rect.width() / bm.width.toFloat(), rect.height() / bm.height.toFloat())
        val m = android.graphics.Matrix()
        m.setScale(k, k)
        m.postTranslate(rect.centerX() - bm.width * k / 2f, rect.centerY() - bm.height * k / 2f)
        v.imageMatrix = m
    }

    /** 让浮动图片层从 from 矩形连续形变到 to 矩形 */
    private fun morphOverlay(
        from: RectF, to: RectF, bm: android.graphics.Bitmap, duration: Long,
        accelerate: Boolean, onEnd: () -> Unit
    ) {
        morphAnim?.cancel()
        val v = ensureOverlay()
        v.setImageBitmap(bm)
        v.visibility = View.VISIBLE
        paintOverlay(v, from, bm)
        var canceled = false
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = duration
        anim.interpolator = if (accelerate) AccelerateInterpolator() else DecelerateInterpolator()
        anim.addUpdateListener { a ->
            val t = a.animatedValue as Float
            val r = RectF(
                from.left + (to.left - from.left) * t,
                from.top + (to.top - from.top) * t,
                from.right + (to.right - from.right) * t,
                from.bottom + (to.bottom - from.bottom) * t
            )
            paintOverlay(v, r, bm)
        }
        anim.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: android.animation.Animator) {
                canceled = true
            }

            override fun onAnimationEnd(animation: android.animation.Animator) {
                if (canceled) return
                v.visibility = View.GONE
                v.setImageBitmap(null)
                onEnd()
            }
        })
        morphAnim = anim
        anim.start()
    }

    private fun dbg(msg: String) {
        runCatching {
            java.io.File(filesDir, "viewer_dbg.txt").appendText("${System.currentTimeMillis()} $msg\n")
        }
    }

    private fun openPager(position: Int, source: View? = null) {
        dbg("openPager pos=$position pagerVis=${pagerLayer.visibility}")
        if (works.isEmpty()) return
        pagerLayer.animate().cancel()
        pagerLayer.visibility = View.VISIBLE
        pagerLayer.scaleX = 1f
        pagerLayer.scaleY = 1f
        pagerLayer.alpha = 1f
        pagerLayer.translationY = 0f
        chromeVisible = true
        findViewById<View>(R.id.viewerTop).alpha = 1f
        findViewById<View>(R.id.viewerBar).visibility = View.GONE
        pager.setCurrentItem(position.coerceIn(0, works.size - 1), false)
        updateCounter()

        // 黑底快速淡入，图本身从缩略图格子连续放大到贴合矩形
        val dm = resources.displayMetrics.density
        backdrop.animate().cancel()
        backdrop.alpha = 0f
        backdrop.animate().alpha(1f).setDuration(160).start()

        val bar = findViewById<View>(R.id.pagerBar)
        bar.animate().cancel()
        bar.translationY = 24f * dm
        bar.alpha = 0f
        bar.animate().translationY(0f).alpha(1f)
            .setDuration(240).setStartDelay(90).setInterpolator(DecelerateInterpolator()).start()

        val thumbPos = position.coerceIn(0, works.size - 1)
        fun start(retry: Int) {
            val iv = currentPageImage()
            val cell = source ?: gridCell(thumbPos)
            val target = iv?.let { targetRect(it, pagerLayer) }
            val bm = cell?.let { bitmapOf(it) } ?: iv?.let { bitmapOf(it) }
            if (iv == null || cell == null || target == null || bm == null) {
                if (retry > 0) pager.postDelayed({ start(retry - 1) }, 32)
                return
            }
            iv.alpha = 0f
            val from = rectIn(cell, pagerLayer)
            morphOverlay(from, target, bm, 340, false) {
                iv.alpha = 1f
                iv.animate().cancel()
                iv.scaleX = 1f
                iv.scaleY = 1f
                iv.translationX = 0f
                iv.translationY = 0f
            }
        }
        pager.post { start(3) }
    }

    private fun closePager() {
        dbg("closePager cur=${pager.currentItem}")
        val dm = resources.displayMetrics.density
        val bar = findViewById<View>(R.id.pagerBar)
        val iv = currentPageImage()
        val cell = gridCell(pager.currentItem)

        bar.animate().cancel()
        bar.animate().alpha(0f).translationY(18f * dm).setDuration(130).start()
        backdrop.animate().cancel()
        backdrop.animate().alpha(0f).setDuration(240).start()

        val finish = Runnable {
            dbg("close finish")
            pagerLayer.visibility = View.GONE
            pagerLayer.alpha = 1f
            pagerLayer.translationY = 0f
            backdrop.alpha = 1f
            iv?.alpha = 1f
            bar.alpha = 1f
            bar.translationY = 0f
            findViewById<View>(R.id.viewerBar).visibility = View.VISIBLE
            reload()
        }

        val target = iv?.let { targetRect(it, pagerLayer) }
        val from = cell?.let { rectIn(it, pagerLayer) }
        val bm = iv?.let { bitmapOf(it) }
        if (iv != null && target != null && from != null && bm != null) {
            iv.alpha = 0f
            morphOverlay(target, from, bm, 260, true) { pagerLayer.postDelayed(finish, 20) }
        } else {
            finish.run()
        }
    }

    /** 底部胶囊切换：滑块横移 + 两个视图交叉淡变 */
    private fun setTab(i: Int) {
        if (i == tabIndex) return
        tabIndex = i
        val dm = resources.displayMetrics.density
        tabHighlight.animate().cancel()
        tabHighlight.animate().translationX(92f * dm * i).setDuration(240)
            .setInterpolator(DecelerateInterpolator()).start()
        tabLibrary.animate().cancel()
        tabLibrary.animate().alpha(if (i == 0) 1f else 0.5f).setDuration(200).start()
        tabCollections.animate().cancel()
        tabCollections.animate().alpha(if (i == 1) 1f else 0.5f).setDuration(200).start()

        val inV = if (i == 1) collectionsView else grid
        val outV = if (i == 1) grid else collectionsView
        if (i == 1) buildCollections()
        inV.visibility = View.VISIBLE
        inV.alpha = 0f
        inV.animate().alpha(1f).setDuration(180).start()
        outV.animate().cancel()
        outV.animate().alpha(0f).setDuration(140).withEndAction {
            if (outV !== inV) {
                outV.visibility = View.GONE
                outV.alpha = 1f
            }
        }.start()
    }

    /** 精选集：按日期分组，日期大标题 + 三列缩略图，仿 iOS 18 照片的集合流 */
    private fun buildCollections() {
        collectionsBox.removeAllViews()
        if (works.isEmpty()) {
            val tv = TextView(this).apply {
                text = "还没有作品"
                setTextColor(0x4DFFFFFF)
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(0, (120 * resources.displayMetrics.density).toInt(), 0, 0)
            }
            collectionsBox.addView(tv, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            return
        }
        val dm = resources.displayMetrics.density
        val fmt = SimpleDateFormat("M月d日 EEEE", Locale.CHINA)
        val groups = works.groupBy { w ->
            val ms = w.id.toLongOrNull() ?: 0L
            fmt.format(Date(ms))
        }
        val gap = (2 * dm).toInt()
        val cell = ((resources.displayMetrics.widthPixels - gap * (spans - 1)) / spans)
        var first = true
        for ((day, list) in groups) {
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((14 * dm).toInt(), (if (first) 6 else 20).toInt() * (dm.toInt()), (14 * dm).toInt(), (8 * dm).toInt())
            }
            header.addView(TextView(this).apply {
                text = day
                setTextColor(0xE6FFFFFF.toInt())
                textSize = 22f
                letterSpacing = 0.01f
                typeface = android.graphics.Typeface.create(
                    android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD
                )
            })
            header.addView(TextView(this).apply {
                text = "${list.size} 张"
                setTextColor(0x66FFFFFF)
                textSize = 12f
                setPadding(0, (3 * dm).toInt(), 0, 0)
            })
            collectionsBox.addView(header)
            first = false

            for (chunk in list.chunked(spans)) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, cell)
                chunk.forEachIndexed { idx, work ->
                    val iv = ImageView(this).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        tag = work.id
                        isClickable = true
                    }
                    val lp = LinearLayout.LayoutParams(cell, cell)
                    if (idx > 0) lp.marginStart = gap
                    row.addView(iv, lp)
                    thumbCache.get(work.id)?.let { iv.setImageBitmap(it) } ?: run {
                        io.execute {
                            val bmp = WorkStore.loadBitmap(work.composite, 420) ?: return@execute
                            thumbCache.put(work.id, bmp)
                            runOnUiThread { if (iv.tag == work.id) iv.setImageBitmap(bmp) }
                        }
                    }
                    iv.setOnClickListener {
                        val p = works.indexOfFirst { it.id == work.id }
                        if (p >= 0) openPager(p, iv)
                    }
                }
                collectionsBox.addView(row)
            }
        }
    }

    /** 单张页单击：隐藏 / 显示上下栏 */
    private fun setChromeVisible(visible: Boolean) {
        if (chromeVisible == visible) return
        chromeVisible = visible
        val dm = resources.displayMetrics.density
        val top = findViewById<View>(R.id.viewerTop)
        val bar = findViewById<View>(R.id.pagerBar)
        top.animate().cancel()
        bar.animate().cancel()
        if (visible) {
            top.animate().alpha(1f).setDuration(220).start()
            bar.animate().alpha(1f).translationY(0f).setDuration(220)
                .setInterpolator(DecelerateInterpolator()).start()
        } else {
            top.animate().alpha(0f).setDuration(180).start()
            bar.animate().alpha(0f).translationY(16f * dm).setDuration(180)
                .setInterpolator(AccelerateInterpolator()).start()
        }
    }

    /** 下拉松手：超过阈值就缩回缩略图退出，否则弹回原位 */
    private fun handleDragEnd(dy: Float) {
        val dm = resources.displayMetrics.density
        if (dy > 140f * dm) {
            pagerLayer.animate().cancel()
            pagerLayer.translationY = 0f
            chromeVisible = true
            findViewById<View>(R.id.viewerTop).alpha = 1f
            closePager()
        } else {
            pagerLayer.animate().translationY(0f).setDuration(260)
                .setInterpolator(DecelerateInterpolator()).start()
        }
    }

    private fun deleteCurrent() {
        val idx = pager.currentItem
        val work = works.getOrNull(idx) ?: return
        WorkStore.delete(this, work.id)
        thumbCache.remove(work.id)

        // 先让当前这张淡出缩小，再换到下一张淡入，避免「啪」一下跳走
        pager.animate().cancel()
        pager.animate().alpha(0f).scaleX(0.94f).scaleY(0.94f)
            .setDuration(150).setInterpolator(AccelerateInterpolator())
            .withEndAction {
                works.removeAt(idx)
                pagerAdapter.notifyDataSetChanged()
                gridAdapter.notifyDataSetChanged()
                updateEmpty(works.isEmpty())
                if (works.isEmpty()) {
                    pager.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(1).start()
                    closePager()
                    return@withEndAction
                }
                pager.setCurrentItem(idx.coerceAtMost(works.size - 1), false)
                updateCounter()
                pager.animate().alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(240).setInterpolator(DecelerateInterpolator()).start()
            }.start()
    }

    /** 空态文案淡入淡出，不要一帧闪变 */
    private fun updateEmpty(isEmpty: Boolean) {
        if (isEmpty) {
            empty.visibility = View.VISIBLE
            empty.alpha = 0f
            empty.animate().alpha(1f).setDuration(220).start()
        } else if (empty.visibility == View.VISIBLE) {
            empty.animate().alpha(0f).setDuration(160).withEndAction {
                empty.visibility = View.GONE
                empty.alpha = 1f
            }.start()
        }
    }

    private fun updateCounter() {
        val n = works.size
        val text = if (pagerLayer.visibility == View.VISIBLE && n > 0) {
            "${pager.currentItem + 1} / $n"
        } else {
            "$n 张"
        }
        if (counter.text != text) {
            counter.animate().cancel()
            counter.alpha = 0.35f
            counter.text = text
            counter.animate().alpha(1f).setDuration(180).start()
        } else {
            counter.text = text
        }
    }

    // ---------------------------------------------------------------- 网格

    private inner class GridAdapter : RecyclerView.Adapter<GridHolder>() {

        override fun getItemCount() = works.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GridHolder {
            val ctx = parent.context
            val frame = FrameLayout(ctx)
            val iv = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
                )
                contentDescription = "作品"
            }
            frame.addView(iv)
            frame.isClickable = true
            return GridHolder(frame, iv)
        }

        override fun onBindViewHolder(holder: GridHolder, position: Int) {
            val work = works[position]
            // 宽度由 GridLayoutManager 按列宽分配，高度取列宽做成正方形
            val column = (grid.width / spans).takeIf { it > 0 }
                ?: (resources.displayMetrics.widthPixels / spans)
            holder.itemView.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, column
            )
            // 列宽是布局阶段才确定的，量好宽度后再把高度对齐成正方形
            holder.itemView.post {
                val w = holder.itemView.width
                if (w > 0 && holder.itemView.height != w) {
                    holder.itemView.layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, w
                    )
                }
            }
            val gap = (1f * resources.displayMetrics.density).toInt()
            (holder.iv.layoutParams as FrameLayout.LayoutParams).setMargins(gap, gap, gap, gap)

            holder.iv.setImageDrawable(null)
            holder.tag = work.id
            thumbCache.get(work.id)?.let {
                holder.iv.setImageBitmap(it)
                return
            }
            io.execute {
                val bmp = WorkStore.loadBitmap(work.composite, 420) ?: return@execute
                thumbCache.put(work.id, bmp)
                runOnUiThread { if (holder.tag == work.id) holder.iv.setImageBitmap(bmp) }
            }
            holder.itemView.setOnClickListener {
                val p = holder.bindingAdapterPosition.takeIf { it >= 0 } ?: position
                openPager(p, holder.itemView)
            }
        }
    }

    private class GridHolder(val root: View, val iv: ImageView) : RecyclerView.ViewHolder(root) {
        var tag: String? = null
    }

    // ---------------------------------------------------------------- 单张

    private inner class PagerAdapter : RecyclerView.Adapter<PagerHolder>() {

        override fun getItemCount() = works.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PagerHolder {
            val ctx = parent.context
            val iv = ZoomImageView(ctx)
            iv.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            return PagerHolder(iv)
        }

        override fun onBindViewHolder(holder: PagerHolder, position: Int) {
            val work = works[position]
            holder.iv.animate().cancel()
            holder.iv.scaleX = 1f
            holder.iv.scaleY = 1f
            holder.iv.translationX = 0f
            holder.iv.translationY = 0f
            holder.iv.resetToFit()
            holder.iv.setImageDrawable(null)
            holder.tag = work.id
            holder.hiRes = false
            // 手势回调必须无条件接线，不能放在缩略图命中缓存的提前 return 之后
            holder.iv.onSingleTap = { setChromeVisible(!chromeVisible) }
            holder.iv.onVerticalDrag = { dy -> if (dy > 0f) pagerLayer.translationY = dy }
            holder.iv.onDragEnd = { dy -> handleDragEnd(dy) }
            holder.iv.onZoomIn = {
                if (!holder.hiRes) {
                    holder.hiRes = true
                    io.execute {
                        val full = WorkStore.loadBitmap(work.composite, 0) ?: return@execute
                        runOnUiThread { if (holder.tag == work.id) holder.iv.setImageKeepZoom(full) }
                    }
                }
            }
            val cached = thumbCache.get(work.id)
            if (cached != null) {
                holder.iv.setImageBitmap(cached)
                return
            }
            io.execute {
                val bmp = WorkStore.loadBitmap(work.composite, 2000) ?: return@execute
                runOnUiThread { if (holder.tag == work.id) holder.iv.setImageBitmap(bmp) }
            }
        }
    }

    private class PagerHolder(val iv: ZoomImageView) : RecyclerView.ViewHolder(iv) {
        var tag: String? = null
        var hiRes = false
    }
}
