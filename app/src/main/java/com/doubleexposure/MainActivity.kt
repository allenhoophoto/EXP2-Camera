package com.doubleexposure

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Typeface
import android.hardware.camera2.CameraCharacteristics
import android.media.AudioManager
import android.media.MediaActionSound
import android.os.Build
import android.provider.MediaStore
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.MeteringPointFactory
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import android.util.Size
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.doubleexposure.databinding.ActivityMainBinding
import com.doubleexposure.gl.CameraBlendRenderer
import com.doubleexposure.util.ImageCropper
import com.doubleexposure.util.ImageLoader
import com.doubleexposure.util.ImageSaver
import com.doubleexposure.util.PhotoBlender
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 双重曝光相机。
 *
 * 拍第一张（底图）后，第二张直接在实时取景里叠加第一张拍摄（GPU 实时合成），
 * 混合模式 / 叠加强度 / 焦距 / 曝光 / 比例都能在拍摄过程中调整。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var renderer: CameraBlendRenderer

    private var engine: com.doubleexposure.camera.Camera2Engine? = null
    private var lastShotExif: com.doubleexposure.util.ImageSaver.ExifData? = null
    @Volatile private var lastLat: Double? = null
    @Volatile private var lastLon: Double? = null
    // 布局节奏：左右边距统一 66px；底部三块整体上移并收紧纵向间距
    private val EDGE_PX = 66
    private val STRIP_GAP = 32   // 程度条上边距（可见刻度与取景框之间留 62px）
    private val INNER_GAP = 48   // 面板上内边距（位置由模式块高度决定）
    private val BOTTOM_GAP = 173 // 快门组 → 屏幕底

    private var hasFlashUnit = false

    private var isFrontCamera = false
    private var cameraReady = false

    private var pendingSurfaceRequest: SurfaceRequest? = null
    private var cameraSurfaceReady = false

    private var baseBitmap: Bitmap? = null
    private var overlayBitmap: Bitmap? = null
    private var resultBitmap: Bitmap? = null

    private var stage = STAGE_FIRST
    private val shotQueue = java.util.ArrayDeque<Int>()
    private var shotRunning = false
    private var currentMode = 0   // 默认「正常」
    private var torchOn = false
    private var isCapturing = false
    private var lockedAe = false
    private var focusNx = 0.5f
    private var focusNy = 0.5f
    private var captureSessionActive = false
    private var downX = 0f
    private var downY = 0f
    private var evBaseIndex = 0
    private var evGestureActive = false
    private var gestureMoved = false
    private lateinit var tapDetector: android.view.GestureDetector
    private val focusPointFactory = object : MeteringPointFactory() {
        override fun convertPoint(x: Float, y: Float): android.graphics.PointF =
            android.graphics.PointF(x, y)
    }
    private var currentEvTenths = 0
    private var evMinTenths = -30
    private var evMaxTenths = 30
    private var suppressSeek = false
    private var isBlending = false

    // 比例
    // 竖排顺序：3:4 → 4:3 → 1:1 → 16:9 → 9:16
    // 比例暂时只保留 3:4，其余选项先去掉（点按比例键不再切换）
    private val ratioOptions = listOf(
        Triple(3, 4, "3:4")
    )
    private var ratioIndex = 0

    // 曝光
    private var evMinIndex = 0
    private var evMaxIndex = 0
    private var evStep = 1f / 3f

    // 焦距
    private var zoomMin = 1f
    private var zoomMax = 1f
    private var currentZoom = 1f
    private var appliedZoom = -1f          // 已下发给相机的变焦值，避免重复下发引起画面跳变
    private var zoomAnimator: android.animation.ValueAnimator? = null
    private var rawZoomWrite = false       // 平滑动画期间允许逐帧写入

    private var gridOn = true

    // 顺序：以「正常」为基准左右排开，正常固定在正中，切换时始终居中在快门上方
    // 9 加法（胶片累积）、10 平均；其余为既有 PS 混合模式
    private val modeEntries = listOf(
        9 to "加法",
        2 to "正片叠底",
        1 to "滤色",
        4 to "叠加",
        3 to "柔光",
        0 to "正常",
        8 to "强光",
        5 to "变亮",
        6 to "深色",
        7 to "颜色加深",
        10 to "平均"
    )
    private val modeViews = mutableListOf<TextView>()

    // 只放四个原生锚点：超广 0.66x / 主摄 1x / 长焦 3.05x / 潜望 5.73x
    private val zoomChips = listOf(0.6f, 1f, 2f, 3f, 6f)
    private val zoomViews = mutableListOf<TextView>()

    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var resetButton: ImageButton? = null
    private var zoomDragBase = 1f
    private var zoomDragStartX = 0f
    private var zoomDragStartY = 0f
    private var zoomDragging = false
    private var lastZoomApply = 0L
    private var cam2Control: androidx.camera.camera2.interop.Camera2CameraControl? = null
    private var pinchSpan = 0f
    private var pinchCx = 0f
    private var pinchCy = 0f

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
        }

    private val locationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val pickImageLauncher =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
            if (uri != null) onPickedImage(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        
        setContentView(binding.root)

        runCatching {
            MediaActionSound().also {
                it.load(SHUTTER_SOUND)
                shutterSound = it
            }
        }
        setupGlView()
        intent?.let { i ->
            if (i.hasExtra("rot")) {
                renderer.rotationOverrideDegrees = i.getFloatExtra("rot", 0f)
            }
        }
        setupControls()
        setupInsets()
        updateUi()

        if (hasCameraPermission()) startCamera()
        else cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        if (!hasLocationPermission()) {
            locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
        } else {
            refreshLocation()
        }
    }


    private fun lifeLog(msg: String) {
        runCatching {
            val f = java.io.File(filesDir, "life.txt")
            if (f.length() > 64 * 1024) f.writeText("")
            f.appendText(android.os.SystemClock.elapsedRealtime().toString() + " " + msg + "\n")
        }
    }

    override fun onStart() {
        super.onStart()
        lifeLog("onStart")
        // 回到前台：恢复 GLSurfaceView，表面重建后会重新开相机
        binding.glView.onResume()
        // 兜底：1.5 秒还没开起来就自己重建一张相机表面再开一次
        binding.root.postDelayed({
            if (engine == null) {
                lifeLog("retry open")
                renderer.recreateCameraSurface(1920, 1440) { s ->
                    cameraSurfaceReady = true
                    startEngine(s)
                }
            }
        }, 1500)
    }

    override fun onStop() {
        super.onStop()
        lifeLog("onStop")
        // 进后台必须真的关掉相机：否则会话挂在一个被销毁的 SurfaceTexture 上，
        // 回来就是黑屏 + 无响应
        shutdownCamera()
        runCatching { binding.glView.onPause() }
    }

    private fun shutdownCamera() {
        zoomAnim?.cancel()
        rampToken++
        binding.root.removeCallbacks(camZoomCommit)
        binding.root.removeCallbacks(camZoomRamp)
        cameraReady = false
        flipping = false
        cameraSurfaceReady = false
        appliedZoom = -1f
        renderer.dropCameraSurface()
        val old = engine
        engine = null
        runCatching { old?.release() }
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { shutterSound?.release() }
        shutterSound = null
        runCatching { engine?.release() }
        engine = null
        runCatching { binding.glView.onPause() }
        ioExecutor.shutdown()
    }

    // ---------------------------------------------------------------- 初始化

    private fun setupGlView() {
        renderer = CameraBlendRenderer(this)
        binding.glView.setEGLContextClientVersion(2)
        binding.glView.setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        renderer.view = binding.glView
        // 新镜头第一帧到达就撤掉切换黑场，比等 onReady 更快
        renderer.onCameraFrameArrived = {
            // 新镜头首帧到达，切换已经完成，立刻解除闸门，避免连点无响应
            lastFrameAt = android.os.SystemClock.elapsedRealtime()
            runOnUiThread { flipping = false; hideReturnCover() }
        }
        binding.glView.setRenderer(renderer)
        binding.glView.renderMode = android.opengl.GLSurfaceView.RENDERMODE_CONTINUOUSLY

        renderer.onCameraSurfaceReady = { surf ->
            lifeLog("surfaceReady")
            cameraSurfaceReady = true
            startEngine(surf)
        }
        tapDetector = android.view.GestureDetector(this,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    if (lockedAe) {
                        // 锁定状态下轻点一次即解除锁定
                        setAeLock(false)
                        return true
                    }
                    onPreviewTap(e.x, e.y)
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    // 有底图时双击取景框：把底图的对位复位（缩放/位移归零）
                    if (stage != STAGE_SECOND) return false
                    renderer.zoom = 1f
                    renderer.offsetX = 0f
                    renderer.offsetY = 0f
                    binding.glView.animate().cancel()
                    binding.glView.animate().scaleX(0.985f).scaleY(0.985f).setDuration(90)
                        .withEndAction {
                            binding.glView.animate().scaleX(1f).scaleY(1f)
                                .setDuration(150).start()
                        }.start()
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    // 长按取景框：锁定曝光与白平衡，再点一下解除
                    val w = binding.glView.width.toFloat()
                    val h = binding.glView.height.toFloat()
                    if (w <= 0f || h <= 0f) return
                    if (!lockedAe) {
                        onPreviewTap(e.x, e.y)
                        binding.gridOverlay.lockFocus(e.x, e.y)
                        moveFocusPoint(e.x, e.y)
                        setAeLock(true)
                    } else {
                        setAeLock(false)
                    }
                }
            })
        binding.glView.setOnTouchListener(object : View.OnTouchListener {
            override fun onTouch(v: View, event: MotionEvent): Boolean = handleTouch(event)
        })
    }

    private fun setupControls() {
        buildModeChips()
        binding.tvStage.setOnClickListener {
            if (stage == STAGE_SECOND) {
                // 只重拍第一张：丢弃底图，焦距/EV/混合模式都保留
                retake()
                binding.tvStage.animate().cancel()
                binding.tvStage.alpha = 0.55f
                binding.tvStage.animate().alpha(1f).setDuration(180).start()
            }
        }
        buildZoomChips()

        binding.btnShoot.setOnClickListener { onShutter() }
        binding.btnFlip.setOnClickListener { flipCamera() }
        binding.btnGrid.setOnClickListener { toggleGrid() }
        binding.btnRatio.setOnClickListener { cycleRatio() }
        // 统一间距方案 A：纵向间距 GAP_PX、左右边距 EDGE_PX 全模块一致
        (binding.alphaPanel.layoutParams as ConstraintLayout.LayoutParams).also { lp ->
            lp.topMargin = STRIP_GAP
            binding.alphaPanel.layoutParams = lp
        }
        // 模式文字块固定高度 109px：文字上下各留 INNER_GAP
        binding.modeScroll.setPadding(binding.modeScroll.paddingLeft, 0, binding.modeScroll.paddingRight, 0)
        (binding.modeScroll.layoutParams as LinearLayout.LayoutParams).also { lp ->
            lp.height = 105
            binding.modeScroll.layoutParams = lp
        }

        // 顶部功能图标：无圆圈底，已选择黄色、未选择白色
        tintIcon(binding.btnGrid, gridOn)
        tintIcon(binding.btnFlash, torchOn)
        tintIcon(binding.btnRatio, false)
        tintIcon(binding.btnEv, false)
        binding.btnEv.contentDescription = "添加图片"
        binding.btnEv.setOnClickListener {
            binding.evPanel.visibility = View.GONE
            tintIcon(binding.btnEv, false)
            pickImageLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        binding.btnFlash.setOnClickListener { toggleTorch() }
        binding.btnPick.postDelayed({ refreshAlbumThumb() }, 260)

        // 相册入口只保留两个：点按查看最新一张成片，长按进入系统相册看本地照片
        binding.btnPick.setOnClickListener { openLatestSavedPhoto() }
        binding.btnPick.setOnLongClickListener {
            openSystemGallery()
            true
        }

        binding.alphaWheel.value = ALPHA_OVERLAY
        binding.alphaWheel.onValueChanged = { v ->
            renderer.alpha = v
        }

        binding.seekEv.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) applyExposure(evMinTenths + progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.alphaWheel.value = ALPHA_OVERLAY
        renderer.alpha = ALPHA_OVERLAY
        torchOn = false
        renderer.blendMode = currentMode
        applyRatio()
    }

    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topBar.setPadding(
                binding.topBar.paddingLeft,
                bars.top + dp(6),
                binding.topBar.paddingRight,
                binding.topBar.paddingBottom
            )
            // 底层面板：左右 EDGE_PX、上 GAP_PX、下（系统栏 + GAP_PX）
            binding.bottomPanel.setPadding(
                EDGE_PX,
                INNER_GAP,
                EDGE_PX,
                bars.bottom + BOTTOM_GAP
            )
            insets
        }
    }

    private fun buildModeChips() {
        binding.modeRow.removeAllViews()
        modeViews.clear()
        modeEntries.forEach { (mode, name) ->
            val chip = TextView(this).apply {
                text = name
                textSize = 14f
                gravity = Gravity.CENTER
                isSingleLine = true
                setTextColor(0x80FFFFFF.toInt())
                setPadding(dp(2), dp(8), dp(2), dp(8))
            }
            val lp = LinearLayout.LayoutParams(dp(74), LinearLayout.LayoutParams.WRAP_CONTENT)
            binding.modeRow.addView(chip, lp)
            modeViews.add(chip)
        }
        // 整行作为一个拖拽面：点按立即选中、拖动实时切档、双击弹程度条
        (binding.modeScroll as? com.doubleexposure.ui.ModeSwipeScrollView)?.apply {
            onTapIndex = { i -> modeEntries.getOrNull(i)?.let { selectMode(it.first) } }
            onNearestIndex = { i -> modeEntries.getOrNull(i)?.let { selectMode(it.first, recenter = false) } }
            onDoubleTap = { toggleAlphaPanel() }
        }
        // 程度调节栏常驻：进相机即可见、可直接拖，不需要双击唤出
        binding.alphaPanel.visibility = View.VISIBLE
        binding.alphaPanel.alpha = 1f
        binding.modeScroll.post {
            val pad = ((binding.modeScroll.width - dp(74)) / 2).coerceAtLeast(0)
            binding.modeRow.setPadding(pad, 0, pad, 0)
            centerModeChip(currentMode)
            binding.btnPick.postDelayed({ alignSideButtonsOnce() }, 220)
        }
        refreshModeChips()
    }

    private fun buildZoomChips() {
        binding.zoomRow.removeAllViews()
        zoomViews.clear()

        // 胶囊区域整体拦下触摸：点两个档位之间的空隙不会穿透到取景框误触对焦
        binding.zoomPill.isClickable = true
        binding.zoomPill.setOnTouchListener { _, ev ->
            if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                binding.zoomPill.animate().alpha(0.72f).setDuration(80).start()
            } else if (ev.actionMasked == android.view.MotionEvent.ACTION_UP ||
                ev.actionMasked == android.view.MotionEvent.ACTION_CANCEL
            ) {
                binding.zoomPill.animate().alpha(0.5f).setDuration(120).start()
            }
            true
        }

        // 圆形倍数按钮：0.6 / 1 / 3 / 6，点按直接切档（四档都落在原生传感器上）
        zoomChips.forEach { ratio ->
            val chip = TextView(this).apply {
                text = if (ratio < 1f) String.format(Locale.US, "%.1fx", ratio)
                else String.format(Locale.US, "%.0fx", ratio)
                textSize = 10f
                gravity = Gravity.CENTER
                isSingleLine = true
                setTextColor(0xCCFFFFFF.toInt())
                setOnClickListener { applyZoom(ratio) }
            }
            // 触摸热区 33dp，比视觉圆形略大，手指按偏一点也不会漏到取景框
            binding.zoomRow.addView(chip, LinearLayout.LayoutParams(dp(33), dp(33)).apply {
                marginStart = dp(0)
                marginEnd = dp(0)
            })
            zoomViews.add(chip)
        }

        // 焦距环后面追加「重置」按钮（无圆圈，纯图标）
        val reset = ImageButton(this).apply {
            setImageResource(R.drawable.ic_reset)
            background = null
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = getString(R.string.btn_reset)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            setOnClickListener { resetShooting() }
        }
        resetButton = reset
        binding.zoomRow.addView(reset, LinearLayout.LayoutParams(dp(33), dp(33)).apply {
            marginStart = dp(3)
            marginEnd = dp(0)
        })

        refreshZoomChips()
    }

    private fun selectMode(mode: Int, recenter: Boolean = true) {
        if (mode == currentMode && recenter) return
        currentMode = mode
        renderer.blendMode = mode
        refreshModeChips()
        if (recenter) centerModeChip(mode)
        updateStageText()
    }

    /** 叠加程度条常驻：双击只保证可见，不再收起 */
    private fun toggleAlphaPanel() {
        binding.evPanel.visibility = View.GONE
        tintIcon(binding.btnEv, false)
        showAlphaPanel()
    }

    /** 叠加程度条：120ms 淡入 + 轻微上移，避免硬切 */
    private fun showAlphaPanel() {
        val panel = binding.alphaPanel
        val dy = 7f * resources.displayMetrics.density
        if (panel.visibility != View.VISIBLE) {
            panel.visibility = View.VISIBLE
            panel.alpha = 0f
            panel.translationY = dy
        }
        panel.animate().cancel()
        panel.animate().alpha(1f).translationY(0f).setDuration(120)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }

    private fun hideAlphaPanel() {
        // 程度条常驻：不再随拍摄状态收起，保持可见可拖
        val panel = binding.alphaPanel
        panel.animate().cancel()
        panel.visibility = View.VISIBLE
        panel.alpha = 1f
        panel.translationY = 0f
    }

    /** 把指定模式滚到屏幕正中（快门正上方），140ms 轻动画 */
    private fun centerModeChip(mode: Int) {
        val index = modeEntries.indexOfFirst { it.first == mode }
        if (index < 0) return
        binding.modeScroll.post {
            (binding.modeScroll as? com.doubleexposure.ui.ModeSwipeScrollView)
                ?.scrollToIndex(index, animate = true)
        }
    }

    /** 相册 / 自拍固定在「正常居中」时左右各两格的文字列上，之后不再随模式切换移动 */
    private var sideButtonsAligned = false

    private fun alignSideButtonsOnce() {
        val chipW = modeViews.firstOrNull()?.width ?: 0
        if (chipW <= 0 || binding.btnShoot.width <= 0) return
        val a = IntArray(2)
        val b = IntArray(2)
        binding.btnPick.translationX = 0f
        binding.btnFlip.translationX = 0f
        binding.btnShoot.getLocationOnScreen(a)
        val shutterCx = a[0] + binding.btnShoot.width / 2f
        binding.btnPick.getLocationOnScreen(b)
        binding.btnPick.translationX = (shutterCx - 2f * chipW) - (b[0] + binding.btnPick.width / 2f)
        binding.btnFlip.getLocationOnScreen(b)
        binding.btnFlip.translationX = (shutterCx + 2f * chipW) - (b[0] + binding.btnFlip.width / 2f)
        sideButtonsAligned = true
    }

    private fun refreshModeChips() {
        modeEntries.forEachIndexed { index, (mode, _) ->
            val chip = modeViews.getOrNull(index) ?: return@forEachIndexed
            val selected = mode == currentMode
            chip.background = null
            // 与叠加程度刻度统一：选中 85%、未选 40%
            chip.setTextColor(if (selected) 0xD9FFFFFF.toInt() else 0x66FFFFFF)
            chip.typeface = if (selected) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
        }
    }

    private fun refreshZoomChips() {
        zoomViews.forEachIndexed { index, chip ->
            val selected = kotlin.math.abs(zoomChips[index] - currentZoom) < 0.15f
            chip.background = if (selected) {
                ContextCompat.getDrawable(this, R.drawable.zoom_chip_circle)
            } else null
            chip.setTextColor(if (selected) 0xFFFFFFFF.toInt() else 0x99FFFFFF.toInt())
            chip.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private fun showZoomHint(ratio: Float) {
        binding.gridOverlay.showZoomLabel(String.format(Locale.US, "%.1fx", ratio))
    }

    /** 变焦：构图先用 GPU 裁切一步到位，相机变焦延迟 ~110ms 再下发，避免拖动时把请求打爆 */
    private fun applyZoom(ratio: Float) {
        val target = ratio.coerceIn(zoomMin, zoomMax)
        ensureLensForZoom(target)
        val cam = if (appliedZoom > 0f) appliedZoom else target
        // 连续手势（捏合/拖动）里每帧都会进来，这时才需要把请求往后压一压
        val continuous = (android.os.SystemClock.uptimeMillis() - lastZoomCallAt) < 200L
        lastZoomCallAt = android.os.SystemClock.uptimeMillis()
        // 当前"看得见"的倍率：相机实际倍率 × GPU 补偿
        val visNow = (cam * renderer.previewZoom).coerceAtLeast(0.1f)
        currentZoom = target
        refreshZoomChips()
        val oldAnim = zoomAnim
        zoomAnim = null
        oldAnim?.cancel()
        rampToken++
        binding.root.removeCallbacks(camZoomCommit)
        binding.root.removeCallbacks(camZoomRamp)
        pendingCamZoom = target
        // 连续缩放的思路：相机倍率立刻下发（越快越好），GPU 负责把"看得见"的倍率
        // 从当前值按对数缓动推到目标值。相机跳变的那一帧会被补偿同时抵消，所以画面是连续放大/缩小。
        if (continuous) {
            // 手势拖动时跟手优先，不做动画
            renderer.previewZoom = (target / cam).coerceAtLeast(1f)
            binding.root.postDelayed(camZoomCommit, 110)
        } else {
            animateVisibleZoom(visNow, target, target, transitionMs(visNow, target))
        }
    }

    /** 过渡时长：倍率跨得越大推得越久，但都控制在 220–460ms，保证顺滑又不拖沓 */
    private fun transitionMs(from: Float, to: Float): Long {
        val oct = kotlin.math.abs(kotlin.math.log((to / from).toDouble(), 2.0))
        return (210 + oct * 200).toLong().coerceIn(210L, 460L)
    }

    private fun camOr(fallback: Float): Float = if (appliedZoom > 0f) appliedZoom else fallback

    /** 把可见倍率从 from 按对数缓动推到 to，每帧用相机实际倍率重新折算 GPU 补偿 */
    private fun animateVisibleZoom(from: Float, to: Float, camTarget: Float, durationMs: Long) {
        // 倍率基本没变（例如启动时恢复上次档位）就不做动画，直接下发
        if (kotlin.math.abs(to - from) / to < 0.02f) {
            renderer.previewZoom = 1f
            binding.root.postDelayed(camZoomCommit, 0)
            return
        }
        val token = rampToken
        val ratio = to / from
        renderer.previewZoom = (from / camOr(from)).coerceAtLeast(1f)
        lifeLog("ramp " + String.format(Locale.US, "%.2f", from) + " -> " + String.format(Locale.US, "%.2f", to) + " " + durationMs + "ms")
        binding.root.postDelayed(camZoomCommit, 0)
        zoomAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener {
                if (token != rampToken) return@addUpdateListener
                val e = it.animatedValue as Float
                val visible = from * Math.pow(ratio.toDouble(), e.toDouble()).toFloat()
                val camNow = camOr(from)
                renderer.previewZoom = (visible / camNow).coerceAtLeast(1f)
            }
            // 动画结束按目标倍率收口，防止相机还没跟上时残留补偿
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (token == rampToken) {
                        renderer.previewZoom = (currentZoom / camOr(currentZoom)).coerceAtLeast(1f)
                    }
                }
            })
            start()
        }
    }

    /**
     * 6x 不再自己 release + 重开潜望会话：那会造成 0.45s 无帧的冻帧。
     * 改为把 6.0 直接下发给逻辑相机，让 HAL 在内部提前把潜望热起来，
     * 我们这边同时用 GPU 做推进动画，落点时镜头已经在位。
     * FORCE_PERISCOPE=true 可切回“强制独立潜望（有冻帧）”的行为。
     */
    private fun ensureLensForZoom(target: Float) {
        if (!FORCE_PERISCOPE) return
        if (isFrontCamera || switchingLens || !cameraReady) return
        val want = if (target >= 5.5f) PERISCOPE_ID else "0"
        if (want == engineCameraId) return
        val surf = renderer.surface ?: return
        switchingLens = true
        var done = false
        val doSwitch = {
            if (!done) {
                done = true
                val old = engine
                engine = null
                cameraReady = false
                runCatching { old?.release() }
                lifeLog("lensSwitch -> " + want)
                binding.root.postDelayed({
                    startEngine(surf, want)
                    binding.root.postDelayed({ switchingLens = false }, 900)
                }, 400)
            }
        }
        // 先冻结上一路画面，等新镜头首帧到了再淡出，掩盖换设备的空窗
        grabViewportSnapshot { bmp ->
            if (!isFinishing && !isDestroyed && bmp != null) runOnUiThread {
                val iv = binding.dissolveView
                iv.setImageBitmap(bmp)
                iv.alpha = 1f
                iv.visibility = View.VISIBLE
            }
            runOnUiThread { doSwitch() }
        }
        // 抓帧失败或超时也不能卡住变焦
        binding.root.postDelayed({ doSwitch() }, 150)
    }

    private fun endDissolve() {
        val iv = binding.dissolveView
        if (iv.visibility != View.VISIBLE) return
        iv.animate().cancel()
        iv.animate().alpha(0f).setDuration(260).withEndAction {
            if (iv.alpha <= 0.05f) {
                iv.visibility = View.GONE
                iv.setImageDrawable(null)
            }
        }.start()
    }

    private val camZoomCommit = Runnable {
        val r = pendingCamZoom ?: return@Runnable
        pendingCamZoom = null
        applyZoomRaw(r, force = true)
        bridgeTarget = r
        bridgeArmedAt = android.os.SystemClock.uptimeMillis()
        bridgeActive = true
    }

    /** 相机真的切到目标比例/目标镜头后，撤掉 GPU 补偿：构图不变，画质回到原生 */
    private fun onCameraState(rawZ: Float, phys: String?) {
        val appliedZ = rawZ * engineBaseZoom
        // 缩放动画期间（或刚结束后相机还没跟上时）按可见倍率实时折算补偿，
        // 保证可见倍率只由动画曲线决定，镜头/倍率跳变不会造成画面跳一下
        if (phys != lastPhys) {
            lastPhys = phys
            lifeLog("phys=" + phys + " z=" + String.format(Locale.US, "%.2f", appliedZ))
        }
        if (zoomAnim?.isRunning == true) return
        if (currentZoom > 0f && kotlin.math.abs(appliedZ - currentZoom) > 0.02f) {
            renderer.previewZoom = (currentZoom / appliedZ).coerceAtLeast(1f)
        } else if (currentZoom > 0f) {
            renderer.previewZoom = 1f
        }
        if (!bridgeActive) return
        val expectPhys = when {
            bridgeTarget < 0.95f -> "3"
            bridgeTarget < 2.4f -> "2"
            bridgeTarget < 5.2f -> "4"
            else -> "5"
        }
        val physOk = phys == null || phys == expectPhys
        // 有的机型不上报物理镜头 id / 阈值区间和 HAL 不一致，600ms 后只要比例到位就收尾，避免补偿一直挂着
        val timedOut = android.os.SystemClock.uptimeMillis() - bridgeArmedAt > 600L
        if ((physOk || timedOut) && appliedZ >= bridgeTarget * 0.97f) {
            bridgeActive = false
            val cur = renderer.previewZoom
            if (cur > 1.02f) {
                // 换镜落定后有一点点视场差，用 130ms 滑过去，避免硬跳
                val oldAnim = zoomAnim
                zoomAnim = null
                oldAnim?.cancel()
                zoomAnim = android.animation.ValueAnimator.ofFloat(cur, 1f).apply {
                    duration = 90
                    interpolator = android.view.animation.DecelerateInterpolator()
                    addUpdateListener { renderer.previewZoom = it.animatedValue as Float }
                    start()
                }
            } else {
                renderer.previewZoom = 1f
            }
        }
    }

    /** 只把变焦比写进捕获请求（force=true 时即使数值相同也下发） */
    private fun applyZoomRaw(target: Float, force: Boolean = false) {
        if (!force && kotlin.math.abs(target - appliedZoom) < 0.01f) return
        appliedZoom = target
        engine?.setZoom(target / engineBaseZoom)
    }

    /** 拖动期间用焦距环里的居中数字代替档位按钮，读数实时跟手 */
    private fun enterZoomDrag() {
        binding.tvZoomValue.visibility = View.VISIBLE
        binding.zoomRow.animate().alpha(0f).setDuration(90).start()
    }

    private fun exitZoomDrag() {
        binding.zoomRow.animate().alpha(1f).setDuration(120).start()
        binding.tvZoomValue.postDelayed({
            if (!zoomDragging) binding.tvZoomValue.visibility = View.GONE
        }, 180)
    }

    private fun updateZoomValueLabel(ratio: Float) {
        binding.tvZoomValue.text = String.format(Locale.US, "%.1fx", ratio)
    }

    /** tinthes 以 0.1EV 为单位；折算成相机自己的补偿档次（这台机器是 0.00303EV/档） */
    private fun applyExposure(tenths: Int) {
        val t = tenths.coerceIn(evMinTenths, evMaxTenths)
        currentEvTenths = t
        val ev = t / 10f
        val raw = if (evStep > 0f) (ev / evStep).roundToInt() else 0
        engine?.setEvComp(raw.coerceIn(evMinIndex, evMaxIndex))
        suppressSeek = true
        binding.seekEv.progress = (t - evMinTenths).coerceAtLeast(0)
        suppressSeek = false
        binding.tvEvValue.text = if (kotlin.math.abs(ev) < 0.05f) {
            "0.0"
        } else {
            String.format(Locale.US, "%+.1f", ev)
        }
    }

    private fun toggleGrid() {
        gridOn = !gridOn
        binding.gridOverlay.visibility = if (gridOn) View.VISIBLE else View.GONE
        binding.btnGrid.imageTintList = ColorStateList.valueOf(
            if (gridOn) 0xFFFFD60A.toInt() else 0xFFFFFFFF.toInt()
        )
    }

    private fun tintIcon(view: android.widget.ImageButton, active: Boolean) {
        view.imageTintList = ColorStateList.valueOf(
            if (active) 0xFFFFD60A.toInt() else 0xFFFFFFFF.toInt()
        )
    }

    private fun toggleTorch() {
        if (!hasFlashUnit) return
        torchOn = !torchOn
        engine?.setTorch(torchOn)
        tintIcon(binding.btnFlash, torchOn)
    }

    private fun cycleRatio() {
        ratioIndex = (ratioIndex + 1) % ratioOptions.size
        applyRatio()
    }

    private fun applyRatio() {
        val (w, h, label) = ratioOptions[ratioIndex]
        val lp = binding.glView.layoutParams as ConstraintLayout.LayoutParams
        lp.dimensionRatio = "$w:$h"
        binding.glView.layoutParams = lp
    }

    private fun currentRatioValue(): Float {
        val (w, h, _) = ratioOptions[ratioIndex]
        return w.toFloat() / h.toFloat()
    }

    // ---------------------------------------------------------------- 相机

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /** 取最近一次已知位置，按下快门时实时更新，用于写进照片 GPS */
    private fun refreshLocation() {
        if (!hasLocationPermission()) return
        try {
            val lm = getSystemService(android.content.Context.LOCATION_SERVICE) as android.location.LocationManager
            val loc = listOf(
                android.location.LocationManager.NETWORK_PROVIDER,
                android.location.LocationManager.GPS_PROVIDER,
                android.location.LocationManager.PASSIVE_PROVIDER
            ).mapNotNull { p ->
                runCatching { lm.getLastKnownLocation(p) }.getOrNull()
            }.maxByOrNull { it.time }
            if (loc != null) {
                lastLat = loc.latitude
                lastLon = loc.longitude
            }
        } catch (e: Throwable) {
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    /** 在系统给出的后置相机里挑主摄（JPEG 分辨率最高的一颗），避免近距离时被切到超广微距 */
    private fun mainBackSelector(): CameraSelector = CameraSelector.Builder()
        .requireLensFacing(CameraSelector.LENS_FACING_BACK)
        .addCameraFilter { infos ->
            val best = infos.maxByOrNull { info ->
                runCatching {
                    val map = Camera2CameraInfo.from(info)
                        .getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    map?.getOutputSizes(android.graphics.ImageFormat.JPEG)
                        ?.maxOfOrNull { it.width.toLong() * it.height } ?: 0L
                }.getOrDefault(0L)
            }
            listOf(best ?: infos.first())
        }
        .build()

    /** GL 表面就绪后启动 Camera2 引擎（预览与 12MP JPEG 同会话，按快门不切流） */
    private fun startCamera() {
        // 相机由 Camera2 引擎在 GL 表面就绪后启动
    }

    private var engineCameraId = "0"
    /** 物理潜望独立成像时相对主摄的等效倍率 */
    private var engineBaseZoom = 1f
    private var lastPhys: String? = "?"
    /** true：6x 强制打开独立潜望（有 0.45s 冻帧）；false：交给 HAL 内部热身 + 推进动画 */
    private val FORCE_PERISCOPE = false
    private var switchingLens = false

    private fun startEngine(surface: android.view.Surface, camId: String = engineCameraId) {
        lifeLog("startEngine engineNull=" + (engine == null) + " cam=" + camId)
        if (engine != null) return
        engineCameraId = camId
        engineBaseZoom = if (camId == PERISCOPE_ID) PERISCOPE_EQUIV else 1f
        val e = com.doubleexposure.camera.Camera2Engine(this, camId)
        engine = e
        e.onAppliedState = { z, phys -> runOnUiThread { onCameraState(z, phys) } }
        e.listener = object : com.doubleexposure.camera.Camera2Engine.Listener {
            override fun onReady(
                previewW: Int,
                previewH: Int,
                sensorOrientation: Int,
                mirror: Boolean,
                zoomMinRatio: Float,
                zoomMaxRatio: Float,
                evMinIndexValue: Int,
                evMaxIndexValue: Int,
                evStepValue: Float,
                hasFlash: Boolean
            ) {
                // 前置传感器方向与后置相反，需补 180° 才不会上下颠倒
                renderer.cameraRotationDegrees =
                    if (mirror) ((sensorOrientation + 180) % 360).toFloat() else sensorOrientation.toFloat()
                renderer.mirror = false
                renderer.flipVertical = mirror
                renderer.setPreviewBufferSize(previewW, previewH)
                renderer.setCameraFrameSize(previewW, previewH)
                if (camId != PERISCOPE_ID) {
                    zoomMin = zoomMinRatio
                    zoomMax = zoomMaxRatio
                } else {
                    // 刚换上潜望时补一次对焦，避免停在模糊的上一帧对焦位置
                    binding.root.postDelayed({ if (engine === e) e.tapFocus(0.5f, 0.5f) }, 250)
                }
                evMinIndex = evMinIndexValue
                evMaxIndex = evMaxIndexValue
                evStep = evStepValue
                evMinTenths = (evMinIndex * evStep * 10f).toInt() - 1
                evMaxTenths = (evMaxIndex * evStep * 10f).toInt() + 1
                binding.seekEv.max = (evMaxTenths - evMinTenths).coerceAtLeast(1)
                hasFlashUnit = hasFlash
                cameraReady = true
                errorRetry = 0
                lifeLog("onReady zoomRange=" + zoomMinRatio + ".." + zoomMaxRatio)
                if (binding.dissolveView.visibility == View.VISIBLE) {
                    binding.root.postDelayed({ endDissolve() }, 120)
                }
                appliedZoom = -1f
                applyZoom(currentZoom)
                applyExposure(currentEvTenths)
            }

            override fun onError(msg: String) {
                lifeLog("onError " + msg)
                cameraReady = false
                // 相机被系统占用或临时不可用时自动重试，避免停在黑屏死界面上
                if (errorRetry < MAX_CAMERA_ERROR_RETRIES && !isFinishing && !isDestroyed) {
                    errorRetry++
                    binding.root.postDelayed({
                        if (engine === e && !cameraReady) {
                            engine = null
                            runCatching { e.release() }
                            renderer.recreateCameraSurface(1920, 1440) { s ->
                                cameraSurfaceReady = true
                                startEngine(s)
                            }
                        }
                    }, 1200)
                }
            }
        }
        // 先把 GL 侧 SurfaceTexture 的缓冲区尺寸设成上一版预览的 1920×1440，
        // 否则 Camera2 会按默认尺寸配置流，取景分辨率会比上一版低
        renderer.setPreviewBufferSize(1920, 1440)
        e.start(surface, 1920, 1440, isFrontCamera) { }
    }

    private fun bindCamera(forCapture: Boolean = false) {
        // Camera2 引擎常驻，不再按快门重绑会话
    }

    private var flipping = false
    private var errorRetry = 0

    private fun flipCamera() {
        if (flipping) return
        setAeLock(false)
        flipping = true
        isFrontCamera = !isFrontCamera
        engineCameraId = "0"
        engineBaseZoom = 1f
        renderer.resetTransform()
        cameraReady = false
        binding.glView.scaleX = 1f

        // 点击时中间的翻转按钮轻微放大一下，给出点击反馈
        binding.btnFlip.animate().cancel()
        binding.btnFlip.animate().scaleX(1.12f).scaleY(1.12f).setDuration(90)
            .withEndAction {
                binding.btnFlip.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
            }
            .start()

        // 切镜头必须换新的 SurfaceTexture，否则新会话拿不到预览帧（会黑屏）
        renderer.recreateCameraSurface(1920, 1440) { surface ->
            engine?.switchLens(isFrontCamera, 1920, 1440, surface) { }
        }
        // 兜底：万一一帧都没来，1s 后也放开闸门
        binding.root.postDelayed({ flipping = false }, 1000)
    }

    // ---------------------------------------------------------------- 拍摄 / 合成

    /** 锁定/解除 AE+AWB：保证两张照片的曝光与白平衡一致 */
    private fun setAeLock(lock: Boolean) {
        lockedAe = lock
        engine?.setExposureLock(lock)
        if (!lock) binding.gridOverlay.unlockFocus()
    }

    /** 记住当前对焦点，镜头切换或重新开会话后要重新下发测光区域 */
    private fun moveFocusPoint(x: Float, y: Float) {
        val w = binding.glView.width.toFloat()
        val h = binding.glView.height.toFloat()
        if (w <= 0f || h <= 0f) return
        focusNx = (x / w).coerceIn(0f, 1f)
        focusNy = (y / h).coerceIn(0f, 1f)
    }

    // ---------------------------------------------------------------- 拍摄设置（P1）

    private var shutterSound: MediaActionSound? = null

    @Volatile private var lastFrameAt = 0L
    private var bridgeActive = false
    private var bridgeTarget = 1f
    private var pendingCamZoom: Float? = null
    private var zoomAnim: android.animation.ValueAnimator? = null
    private var camZoomRamp: Runnable = Runnable { }
    private var lastZoomCallAt = 0L
    private var rampToken = 0
    private var bridgeArmedAt = 0L

    /** MediaActionSound.SOUND_TYPE_SHUTTER 的常量值（0），直接引用常量在某些 SDK 版本下解析失败 */
    private val SHUTTER_SOUND = 0

    private fun playShutterFeedback() {
        refreshLocation()
        runCatching { shutterSound?.play(SHUTTER_SOUND) }
        // 快门反馈：画面黑一下就回来，不用白闪
        val veil = binding.zoomVeilView
        veil.animate().cancel()
        veil.alpha = 1f
        veil.animate().alpha(0f).setDuration(110).start()
        binding.btnShoot.animate().cancel()
        binding.btnShoot.scaleX = 0.94f
        binding.btnShoot.scaleY = 0.94f
        binding.btnShoot.animate().scaleX(1f).scaleY(1f).setDuration(110).start()
    }



    private fun onShutter() {
        zoomAnim?.cancel(); rampToken++
        binding.root.removeCallbacks(camZoomRamp)
        binding.root.removeCallbacks(camZoomCommit)
        pendingCamZoom?.let { r ->
            pendingCamZoom = null
            applyZoomRaw(r, force = true)
            // 相机已经按目标比例出片，取景器也要同步到同一构图，避免预览/成片对不上
            renderer.previewZoom = 1f
        }
        if (!cameraReady) {
            lifeLog("shutter ignored cameraReady=false")
            if (engine == null) {
                renderer.recreateCameraSurface(1920, 1440) { s ->
                    cameraSurfaceReady = true
                    startEngine(s)
                }
            }
            return
        }
        tShutter = android.os.SystemClock.elapsedRealtime()
        playShutterFeedback()
        val stageNow = stage
        // 按下就切态：第一张立即进第二张态，第二张立即回取景态（不等抓帧结果）
        if (stageNow == STAGE_FIRST) {
            stage = STAGE_SECOND
            updateUi()
            showAlphaPanel()
        } else {
            stage = STAGE_FIRST
            renderer.setOverlayBitmap(null)
            updateUi()
            hideAlphaPanel()
        }
        // 抓帧请求排队串行处理，避免连按时后一张覆盖前一张
        shotQueue.addLast(stageNow)
        pumpShotQueue()
    }

    private var tShutter = 0L
    private var shotToken = 0

    private fun pumpShotQueue() {
        if (shotRunning) return
        val shotStage = shotQueue.peekFirst() ?: return
        shotRunning = true
        val token = ++shotToken
        // 看门狗：3.5s 还没结果就解除占用，保证快门不会永久卡死
        binding.root.postDelayed({
            if (shotRunning && token == shotToken) {
                shotQueue.pollFirst()
                shotRunning = false
                pumpShotQueue()
            }
        }, 3500)
        val fallback = {
            // 兜底：直接取一帧取景画面，保证不丢拍
            renderer.requestCapture { bmp ->
                runOnUiThread {
                    if (shotQueue.isNotEmpty()) shotQueue.removeFirst()
                    shotRunning = false
                    if (bmp != null) deliverShot(shotStage, bmp)
                    pumpShotQueue()
                }
            }
        }
        val eng = engine
        if (eng == null) {
            fallback()
            return
        }
        // 先把按下瞬间的取景帧作为占位叠加，满分辨率到货后再替换，视觉上没有等待
        if (shotStage == STAGE_FIRST) {
            runCatching {
                renderer.requestCapture { quick ->
                    if (quick != null) runOnUiThread { if (stage == STAGE_SECOND) renderer.setOverlayBitmap(quick) }
                }
            }
        }
        // 满传感器 JPEG：预览不断流，按下后另发一条 STILL_CAPTURE
        eng.captureJpeg { shot ->
            if (shot == null) {
                fallback()
                return@captureJpeg
            }
            ioExecutor.execute {
                lastShotExif = com.doubleexposure.util.ImageSaver.ExifData(
                    android.os.Build.MANUFACTURER ?: "",
                    android.os.Build.MODEL ?: "",
                    shot.iso,
                    shot.exposureNs,
                    shot.fNumber,
                    shot.focalMm,
                    shot.zoom,
                    lastLat,
                    lastLon
                )
                val t1 = android.os.SystemClock.elapsedRealtime() - tShutter
                val bmp = decodeJpegPortrait(shot.bytes)
                // 裁剪放在 IO 线程做，避免 12MP 裁剪堵住主线程
                val cropped = bmp?.let { ImageCropper.cropToRatio(it, currentRatioValue(), 1f) }
                runOnUiThread {
                    if (token != shotToken) return@runOnUiThread
                    if (shotQueue.isNotEmpty()) shotQueue.removeFirst()
                    shotRunning = false
                    if (cropped != null) deliverShot(shotStage, cropped) else fallback()
                    runCatching {
                        java.io.File(filesDir, "timing.txt")
                            .writeText("jpeg=$t1 decode=" + (android.os.SystemClock.elapsedRealtime() - tShutter))
                    }
                    pumpShotQueue()
                }
            }
        }
    }

    /** 解码满分辨率 JPEG（像素本身是横向，按 EXIF/传感器方向转正） */
    private fun decodeJpegPortrait(bytes: ByteArray): Bitmap? {
        return runCatching {
            val opts = android.graphics.BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val raw = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            val rotated = android.graphics.Bitmap.createBitmap(
                raw, 0, 0, raw.width, raw.height,
                // 前置传感器方向相反，解码后要转 270° 才是正的
                android.graphics.Matrix().apply { postRotate(if (isFrontCamera) 270f else 90f) }, true
            )
            if (rotated !== raw) raw.recycle()
            rotated
        }.getOrNull()
    }

    private fun deliverShot(shotStage: Int, bitmap: Bitmap) {
        // 入参已是裁好的满分辨率图
        when (shotStage) {
            STAGE_FIRST -> {
                baseBitmap = bitmap
                // 预览叠加只需要屏幕级清晰度，缩小后再上传纹理，取景不卡
                renderer.setOverlayBitmap(previewCopy(bitmap))
                renderer.resetTransform()
                showThumbnail(bitmap)
                // 第二张沿用第一张的测光与白平衡（AE/AWB 锁定）
                setAeLock(true)
            }

            STAGE_SECOND -> {
                overlayBitmap = bitmap
                showThumbnail(bitmap)
                blendNow(bitmap)
            }
        }
        if (shotStage == STAGE_SECOND) {
            // 预览叠加清空后不必再留 12MP 副本
        }
    }

    /** 生成给 GL 预览用的缩小副本（长边不超过屏幕高，够清晰且上传快） */
    private fun previewCopy(src: Bitmap): Bitmap {
        val maxSide = 1440
        val longSide = maxOf(src.width, src.height)
        if (longSide <= maxSide) return src
        val scale = maxSide.toFloat() / longSide
        return runCatching {
            Bitmap.createScaledBitmap(
                src,
                (src.width * scale).toInt().coerceAtLeast(1),
                (src.height * scale).toInt().coerceAtLeast(1),
                true
            )
        }.getOrDefault(src)
    }

    private fun grabViewportSnapshot(onDone: (android.graphics.Bitmap?) -> Unit) {
        val view = binding.glView
        if (view.width <= 0 || view.height <= 0) {
            onDone(null)
            return
        }
        val bmp = try {
            android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
        } catch (e: Throwable) {
            onDone(null)
            return
        }
        try {
            android.view.PixelCopy.request(
                view,
                bmp,
                { result ->
                    if (result == android.view.PixelCopy.SUCCESS) onDone(bmp) else onDone(null)
                },
                android.os.Handler(android.os.Looper.getMainLooper())
            )
        } catch (e: Throwable) {
            onDone(null)
        }
    }

    private fun blendNow(overlay: Bitmap) {
        val base = baseBitmap ?: return
        val mode = currentMode
        val alpha = renderer.alpha
        val zoom = renderer.zoom
        val offsetX = renderer.offsetX
        val offsetY = renderer.offsetY

        // 按下第二张后立刻回到可拍摄状态，不等合成与保存
        baseBitmap = null
        overlayBitmap = null
        resultBitmap = null
        renderer.setOverlayBitmap(null)
        renderer.resetTransform()
        stage = STAGE_FIRST
        setAeLock(false)
        updateUi()
        binding.alphaPanel.visibility = View.VISIBLE
        // 合成走 CPU + IO 线程：不占 GL/主线程，取景不会冻住
        ioExecutor.execute {
            val t0 = System.currentTimeMillis()
            val result = PhotoBlender.blend(base, overlay, mode, alpha, zoom, offsetX, offsetY)
            lifeLog("blend align=" + PhotoBlender.lastAlignX + "," + PhotoBlender.lastAlignY +
                    " cost=" + (System.currentTimeMillis() - t0) + "ms")
            if (result != null) {
                // 保留两张原图与配方，供相册里的蒙版再编辑
                com.doubleexposure.util.WorkStore.saveWork(
                    applicationContext, base, overlay, result, mode, alpha, zoom, offsetX, offsetY,
                    PhotoBlender.lastAlignX, PhotoBlender.lastAlignY
                )
                resultBitmap = result
                runOnUiThread { showThumbnail(result) }
                ImageSaver.save(applicationContext, result, 95, lastShotExif)
            }
        }
    }


    override fun onPause() {
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        refreshAlbumThumb()
    }

    /** 相册小圆片在没有进行中的拍摄时，显示最近一张已保存的作品 */
    /** 进外部相册前，把当前取景画面抓一份存着；回来时先盖住它，等首帧到了再淡出 */
    private fun captureReturnCover() {
        val v = binding.glView
        if (v.width <= 0 || v.height <= 0) return
        runCatching {
            val bmp = Bitmap.createBitmap(
                (v.width / 2).coerceAtLeast(1), (v.height / 2).coerceAtLeast(1),
                Bitmap.Config.ARGB_8888
            )
            android.view.PixelCopy.request(v, bmp, { result ->
                if (result == android.view.PixelCopy.SUCCESS) {
                    binding.returnCover.setImageBitmap(bmp)
                    binding.returnCover.alpha = 1f
                    binding.returnCover.visibility = View.VISIBLE
                }
            }, android.os.Handler(mainLooper))
        }
    }

    private fun hideReturnCover() {
        val v = binding.returnCover
        if (v.visibility != View.VISIBLE) return
        v.animate().cancel()
        v.animate().alpha(0f).setDuration(120).withEndAction {
            v.visibility = View.GONE
            v.setImageDrawable(null)
            v.alpha = 1f
        }.start()
    }

    /** 打开最新一张成片：查系统 MediaStore 里本 App 的目录，取最新一条 */
    private fun openLatestSavedPhoto() {
        val uri = latestSavedUri()
        val view = Intent(Intent.ACTION_VIEW).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (uri != null) {
                setDataAndType(uri, "image/*")
            } else {
                type = "image/*"
            }
        }
        captureReturnCover()
        runCatching { startActivity(view) }
            .onFailure { openSystemGallery() }
    }

    private fun openSystemGallery() {
        val gallery = Intent(Intent.ACTION_VIEW).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        captureReturnCover()
        runCatching { startActivity(gallery) }
    }

    private fun latestSavedUri(): Uri? {
        val projection = arrayOf(MediaStore.Images.Media._ID)
        val cursor = runCatching {
            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                MediaStore.Images.Media.RELATIVE_PATH + " LIKE ?",
                arrayOf("Pictures/DoubleExposure%"),
                MediaStore.Images.Media.DATE_ADDED + " DESC"
            )
        }.getOrNull() ?: return null
        cursor.use { c ->
            if (c.moveToFirst()) {
                return android.content.ContentUris.withAppendedId(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0)
                )
            }
        }
        return null
    }

    private fun refreshAlbumThumb() {
        if (stage != STAGE_FIRST || baseBitmap != null) return
        val work = com.doubleexposure.util.WorkStore.latest(applicationContext)
        if (work == null) {
            binding.ivThumb.setImageBitmap(null)
            binding.ivThumb.visibility = View.GONE
            binding.tvPlus.visibility = View.VISIBLE
            return
        }
        ioExecutor.execute {
            val bmp = com.doubleexposure.util.WorkStore.loadBitmap(work.composite, 480) ?: return@execute
            runOnUiThread {
                if (stage == STAGE_FIRST && baseBitmap == null) showThumbnail(bmp)
            }
        }
    }

    private fun retake() {
        baseBitmap = null
        overlayBitmap = null
        resultBitmap = null
        renderer.setOverlayBitmap(null)
        renderer.resetTransform()
        setAeLock(false)
        binding.ivThumb.setImageBitmap(null)
        binding.ivThumb.visibility = View.GONE
        binding.tvPlus.visibility = View.VISIBLE
        binding.alphaPanel.visibility = View.VISIBLE
        stage = STAGE_FIRST
        updateUi()
    }

    private fun resetShooting() {
        retake()
        applyZoom(1f)
        applyExposure(0)
        binding.alphaWheel.value = ALPHA_OVERLAY
        renderer.alpha = ALPHA_OVERLAY
        // 重置后回到默认混合模式「正常」，并让它停在快门正上方
        selectMode(0)
    }

    // ---------------------------------------------------------------- 相册选图

    private fun onPickedImage(uri: Uri) {
        lifeLog("pick uri=$uri stage=$stage")
        val bitmap = ImageLoader.loadFromUri(contentResolver, uri)
        if (bitmap == null) {
            lifeLog("pick load null")
            return
        }
        lifeLog("pick loaded ${bitmap.width}x${bitmap.height}")
        val cropped = ImageCropper.cropToRatio(bitmap, currentRatioValue(), 1f)
        showThumbnail(cropped)
        when (stage) {
            STAGE_FIRST -> {
                baseBitmap = cropped
                renderer.setOverlayBitmap(cropped)
                renderer.resetTransform()
                stage = STAGE_SECOND
                updateUi()
                binding.alphaPanel.visibility = View.VISIBLE
            }

            STAGE_SECOND -> {
                overlayBitmap = cropped
                blendNow(cropped)
            }
        }
    }

    private fun showThumbnail(bitmap: Bitmap) {
        binding.tvPlus.visibility = View.GONE
        binding.ivThumb.visibility = View.VISIBLE
        binding.ivThumb.setImageBitmap(thumbCopy(bitmap))
    }

    /** 相册小圆片只需要很小一张图，避免 ImageView 长期持有 12MP */
    private fun thumbCopy(src: Bitmap): Bitmap {
        val size = 320
        val scale = size.toFloat() / maxOf(src.width, src.height)
        if (scale >= 1f) return src
        return runCatching {
            Bitmap.createScaledBitmap(
                src,
                (src.width * scale).toInt().coerceAtLeast(1),
                (src.height * scale).toInt().coerceAtLeast(1),
                true
            )
        }.getOrDefault(src)
    }

    // ---------------------------------------------------------------- UI 状态

    private fun updateUi() {
        updateStageText()
    }

    private fun updateStageText() {
        // 「第N张」拍摄提示不显示；保留占位(invisible)，取景框位置与基线完全一致
        binding.tvStage.visibility = View.INVISIBLE
    }

    // ---------------------------------------------------------------- 手势

    private fun handleTouch(event: MotionEvent): Boolean {
        tapDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                downX = event.x
                downY = event.y
                evBaseIndex = currentEvTenths
                evGestureActive = false
                gestureMoved = false
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                gestureMoved = true
                evGestureActive = false
                binding.gridOverlay.hideFocusRing()
                pinchSpan = twoFingerSpan(event)
                pinchCx = twoFingerCenterX(event)
                pinchCy = twoFingerCenterY(event)
            }

            MotionEvent.ACTION_POINTER_UP -> {
                pinchSpan = 0f
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    val span = twoFingerSpan(event)
                    val delta = if (pinchSpan > 1f) span / pinchSpan else 1f
                    if (stage == STAGE_SECOND) {
                        // 已经有底图：两指缩放 / 拖动的是底图层，用来对位构图
                        if (kotlin.math.abs(delta - 1f) > 0.02f) {
                            renderer.zoom = (renderer.zoom * delta).coerceIn(1f, 3f)
                        } else {
                            val dx = twoFingerCenterX(event) - pinchCx
                            val dy = twoFingerCenterY(event) - pinchCy
                            renderer.offsetX = (renderer.offsetX + dx / binding.glView.width).coerceIn(-1f, 1f)
                            renderer.offsetY = (renderer.offsetY + dy / binding.glView.height).coerceIn(-1f, 1f)
                        }
                    } else if (kotlin.math.abs(delta - 1f) > 0.02f) {
                        // 还没底图：两指张开/收拢 = 无极调焦距
                        applyZoom(currentZoom * delta.coerceIn(0.5f, 2f))
                        showZoomHint(currentZoom)
                    }
                    pinchSpan = span
                    pinchCx = twoFingerCenterX(event)
                    pinchCy = twoFingerCenterY(event)
                } else {
                    val totalDy = downY - event.y   // 上滑为正
                    val totalDx = event.x - downX
                    if (!gestureMoved &&
                        (kotlin.math.abs(totalDy) > dp(10) || kotlin.math.abs(totalDx) > dp(10))
                    ) {
                        gestureMoved = true
                    }
                    if (gestureMoved) {
                        // 单指上下滑：调曝光，圆环跟手并实时显示 EV
                        val step = (totalDy / dp(16)).toInt()
                        val target = (evBaseIndex + step).coerceIn(evMinTenths, evMaxTenths)
                        if (target != currentEvTenths) applyExposure(target)
                        binding.gridOverlay.showEv(downX, downY, evLabel(target))
                        evGestureActive = true
                    }
                }
                lastTouchX = event.x
                lastTouchY = event.y
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (evGestureActive) {
                    binding.root.postDelayed({ binding.gridOverlay.hideFocusRing() }, 700)
                }
                evGestureActive = false
            }
        }
        return true
    }

    private fun twoFingerSpan(e: MotionEvent): Float {
        if (e.pointerCount < 2) return 0f
        val dx = e.getX(0) - e.getX(1)
        val dy = e.getY(0) - e.getY(1)
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    private fun twoFingerCenterX(e: MotionEvent): Float =
        if (e.pointerCount < 2) e.x else (e.getX(0) + e.getX(1)) / 2f

    private fun twoFingerCenterY(e: MotionEvent): Float =
        if (e.pointerCount < 2) e.y else (e.getY(0) + e.getY(1)) / 2f

    private fun evLabel(tenths: Int): String {
        val ev = tenths / 10f
        return if (kotlin.math.abs(ev) < 0.05f) "0.0" else String.format(Locale.US, "EV %+.1f", ev)
    }

    /** 点按取景框：显示对焦框并让相机对焦/测光到该点 */
    private fun onPreviewTap(viewX: Float, viewY: Float) {
        binding.gridOverlay.showFocus(viewX, viewY)
        val w = binding.glView.width.toFloat()
        val h = binding.glView.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val nx = (viewX / w).coerceIn(0f, 1f)
        val ny = (viewY / h).coerceIn(0f, 1f)
        // 视图坐标 → 传感器归一化坐标（竖屏，按传感器方向旋转）
        // 用当前纹理矩阵精确反算传感器坐标（与画面所见完全一致）
        val uv = renderer.sensorUvForView(nx, ny) ?: return
        val sx = uv[0]
        val sy = uv[1]
        engine?.tapFocus(sx, sy)
    }

    // ---------------------------------------------------------------- 工具

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        /** 相机引擎彻底失败后的外层恢复次数。成功出帧后会清零。 */
        private const val MAX_CAMERA_ERROR_RETRIES = 5

        const val PERISCOPE_ID = "5"
        const val PERISCOPE_EQUIV = 5.734f

        private const val ALPHA_OVERLAY = 0.50f
        private const val STAGE_FIRST = 0
        private const val STAGE_SECOND = 1
        private const val STAGE_RESULT = 2
    }
}
