package com.doubleexposure.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 直接走 Camera2：预览流和最高分辨率 JPEG 流放在同一个会话里同时开。
 * 按快门不再切换会话（预览不会中断），只是额外发一条 STILL_CAPTURE 请求，
 * 拿到的就是满传感器的原始 JPEG（4096×3072，质量 98，带完整 EXIF）。
 */
class Camera2Engine(context: Context, private val forcedCameraId: String? = null) {

    private companion object {
        /** 单次相机故障最多自动重试次数。成功建会话后会重新计数。 */
        const val MAX_RECONNECT_RETRIES = 5
    }

    private val appContext = context.applicationContext

    interface Listener {
        fun onReady(previewW: Int, previewH: Int, sensorOrientation: Int, mirror: Boolean,
                    zoomMin: Float, zoomMax: Float,
                    evMinIndex: Int, evMaxIndex: Int, evStep: Float, hasFlash: Boolean)
        fun onError(msg: String)
    }

    var listener: Listener? = null

    private var thread: HandlerThread? = null
    private var bg: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null

    /** 相机实际生效的变焦比例 / 当前参与成像的物理镜头 id，用于前端把 GPU 补偿撤掉 */
    var onAppliedState: ((Float, String?) -> Unit)? = null

    private val stateCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: android.hardware.camera2.TotalCaptureResult
        ) {
            val z = runCatching { result.get(CaptureResult.CONTROL_ZOOM_RATIO) }.getOrNull() ?: return
            val phys = runCatching {
                result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            }.getOrNull()
            onAppliedState?.invoke(z, phys)
        }
    }
    private var jpegReader: ImageReader? = null
    private var chars: CameraCharacteristics? = null
    private var previewSurface: Surface? = null
    private var request: CaptureRequest.Builder? = null

    private var zoomRatio = 1f
    private var evIndex = 0
    private var torchOn = false
    private var frontCamera = false
    private val pending = AtomicBoolean(false)
    private var captureGen = 0
    private var openW = 1920
    private var openH = 1440
    private var openRetries = 0
    private var openGen = 0
    private var wdRetries = 0
    private var lastOnStarted: (() -> Unit)? = null

    private val logFile get() = java.io.File(appContext.filesDir, "engine.txt")

    private fun log(msg: String) {
        runCatching {
            // 限制日志体积，避免长期使用无限增长
            if (logFile.length() > 128 * 1024) logFile.writeText("")
            logFile.appendText(android.os.SystemClock.elapsedRealtime().toString() + " " + msg + "\n")
        }
    }

    private val main: Handler by lazy { Handler(android.os.Looper.getMainLooper()) }

    fun start(surface: Surface, previewW: Int, previewH: Int, front: Boolean, onStarted: () -> Unit) {
        previewSurface = surface
        frontCamera = front
        val ht = HandlerThread("cam2-engine").also { it.start() }
        thread = ht
        bg = Handler(ht.looper)
        bg?.post { openInternal(previewW, previewH, onStarted) }
    }

    fun switchLens(front: Boolean, previewW: Int, previewH: Int, surface: Surface, onStarted: () -> Unit) {
        frontCamera = front
        previewSurface = surface
        wdRetries = 0
        bg?.post {
            // 必须先彻底关掉旧相机再开新的：并发会让相机服务拒开新会话，表现为一直黑屏
            closeInternal()
            openInternal(previewW, previewH, onStarted)
        }
    }

    private fun manager(): CameraManager =
        appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private fun pickCameraId(mgr: CameraManager): String? {
        val facing = if (frontCamera) CameraCharacteristics.LENS_FACING_FRONT
        else CameraCharacteristics.LENS_FACING_BACK
        val candidates = mgr.cameraIdList.mapNotNull { id ->
            val c = runCatching { mgr.getCameraCharacteristics(id) }.getOrNull() ?: return@mapNotNull null
            if (c.get(CameraCharacteristics.LENS_FACING) != facing) return@mapNotNull null
            id to c
        }
        if (candidates.isEmpty()) return null
        if (frontCamera) return candidates.first().first
        var best: String? = null
        var bestArea = 0L
        candidates.forEach { (id, c) ->
            val area = runCatching {
                c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(ImageFormat.JPEG)
                    ?.maxOfOrNull { it.width.toLong() * it.height } ?: 0L
            }.getOrDefault(0L)
            if (area > bestArea) {
                bestArea = area
                best = id
            }
        }
        return best ?: candidates.first().first
    }

    private fun closeInternal() {
        val oldSession = session
        val oldDevice = device
        val oldReader = jpegReader
        session = null
        device = null
        jpegReader = null
        request = null
        pending.set(false)
        runCatching { oldSession?.close() }
        runCatching { oldDevice?.close() }
        runCatching { oldReader?.close() }
    }

    /** 把逻辑相机与它名下各物理镜头的焦距/传感器尺寸/变焦范围写进 lens.txt，用于核对焦段映射 */
    private fun dumpLenses(mgr: android.hardware.camera2.CameraManager, id: String, c: android.hardware.camera2.CameraCharacteristics) {
        runCatching {
            val sb = StringBuilder()
            fun diagOf(ch: android.hardware.camera2.CameraCharacteristics): Double {
                val size = ch.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val d = if (size != null) kotlin.math.sqrt(size.width.toDouble() * size.width + size.height.toDouble() * size.height) else 0.0
                return if (d > 0) 43.27 / d else 0.0
            }
            fun desc(tag: String, ch: android.hardware.camera2.CameraCharacteristics) {
                val focal = ch.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString(",") ?: "-"
                val size = ch.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                    ?.let { String.format(java.util.Locale.US, "%.2f×%.2fmm", it.width, it.height) } ?: "-"
                val diag = diagOf(ch)
                val eq = ch.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?.joinToString(",") { String.format(java.util.Locale.US, "%.1f", it * diag) } ?: "-"
                val zr = runCatching { ch.get(android.hardware.camera2.CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) }.getOrNull()
                val zrS = if (zr != null) "${zr.lower}..${zr.upper}" else "-"
                val zoomMax = runCatching { ch.get(android.hardware.camera2.CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) }.getOrNull()
                val logical = runCatching { ch.get(android.hardware.camera2.CameraCharacteristics.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE) }.getOrNull()
                sb.append("$tag focal=$focal size=$size diag=${String.format(java.util.Locale.US, "%.2f", diag)} eq35=$eq zoomRatio=$zrS maxDigital=$zoomMax sync=$logical\n")
            }
            sb.append("logicalId=$id\n")
            desc("LOGICAL", c)
            val phys = runCatching { c.physicalCameraIds }.getOrDefault(emptySet())
            for (pid in phys) {
                val pc = runCatching { mgr.getCameraCharacteristics(pid) }.getOrNull() ?: continue
                desc("PHYS[$pid]", pc)
            }
            val f = java.io.File(appContext.filesDir, "lens.txt")
            f.writeText(sb.toString())
            log("lens dump ok")
        }
    }

    private fun openInternal(wantPreviewW: Int, wantPreviewH: Int, onStarted: () -> Unit) {
        openW = wantPreviewW
        openH = wantPreviewH
        lastOnStarted = onStarted
        closeInternal()
        val mgr = manager()
        val id = forcedCameraId ?: pickCameraId(mgr)
        if (id == null) {
            listener?.onError("no camera")
            return
        }
        val c = runCatching { mgr.getCameraCharacteristics(id) }.getOrNull()
        if (c == null) {
            listener?.onError("no characteristics")
            return
        }
        chars = c
        dumpLenses(mgr, id, c)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

        val wantArea = wantPreviewW * wantPreviewH
        val previewSizes = map?.getOutputSizes(android.graphics.SurfaceTexture::class.java) ?: arrayOf()
        // 优先 4:3（与传感器/上一版预览一致），其次面积最接近目标；避免挑到 16:9 的窄条导致取景发虚
        val chosenPreview = previewSizes.minByOrNull { s ->
            val aspectPenalty = kotlin.math.abs(4.0 / 3.0 - s.width.toDouble() / s.height) * 1000.0
            val areaPenalty = kotlin.math.abs(s.width * s.height - wantArea).toDouble() / wantArea
            aspectPenalty + areaPenalty
        } ?: Size(wantPreviewW, wantPreviewH)
        val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG) ?: arrayOf()
        val maxJpeg = jpegSizes.maxByOrNull { it.width.toLong() * it.height } ?: Size(4096, 3072)

        val zoomRange = runCatching { c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) }.getOrNull()
        val evRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val evStep = (c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f)
            .takeIf { it > 0f } ?: 0.00303f
        val sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val isFront = c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val hasFlash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false
        val zoomMin = zoomRange?.lower ?: 1f
        val zoomMax = zoomRange?.upper ?: 1f

        jpegReader = ImageReader.newInstance(maxJpeg.width, maxJpeg.height, ImageFormat.JPEG, 3)

        // 看门狗：1.5s 内没建好会话就自动重开，避免切换后卡在黑屏
        val gen = ++openGen
        val watchdogCamId = id
        bg?.postDelayed({
            if (openGen == gen && session == null && wdRetries < MAX_RECONNECT_RETRIES) {
                wdRetries++
                runCatching { log("open timeout, retry " + watchdogCamId) }
                openRetries = 0
                openInternal(wantPreviewW, wantPreviewH, onStarted)
            } else if (openGen == gen && session == null) {
                runCatching { log("open timeout, retries exhausted " + watchdogCamId) }
                main.post { listener?.onError("open timeout") }
            }
        }, 1500)

        try {
            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    device = cam
                    val surfaces = ArrayList<Surface>(2)
                    previewSurface?.let { surfaces.add(it) }
                    jpegReader?.let { surfaces.add(it.surface) }
                    cam.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            openGen++
                            openRetries = 0
                            wdRetries = 0
                            val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                            previewSurface?.let { b.addTarget(it) }
                            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio.coerceIn(zoomMin, zoomMax))
                            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
                            b.set(CaptureRequest.FLASH_MODE,
                                if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
                            request = b
                            runCatching { s.setRepeatingRequest(b.build(), stateCb, bg) }
                            main.post {
                                listener?.onReady(
                                    chosenPreview.width, chosenPreview.height, sensorOrientation, isFront,
                                    zoomMin, zoomMax,
                                    evRange?.lower ?: 0, evRange?.upper ?: 0, evStep, hasFlash
                                )
                                onStarted()
                            }
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            main.post { listener?.onError("configure failed") }
                        }
                    }, bg)
                }

                override fun onDisconnected(cam: CameraDevice) {
                    log("disconnected")
                    if (cam !== device) return
                    if (openRetries < MAX_RECONNECT_RETRIES) {
                        openRetries++
                        bg?.postDelayed({ openInternal(openW, openH, lastOnStarted ?: {}) }, 500)
                    } else {
                        main.post { listener?.onError("camera disconnected") }
                    }
                }

                override fun onError(cam: CameraDevice, error: Int) {
                    log("device error " + error)
                    if (cam !== device) return
                    // 相机被占用 / 数量超限 / 短暂不可用都重连
                    if ((error == 1 || error == 2 || error == 3) && openRetries < MAX_RECONNECT_RETRIES) {
                        openRetries++
                        bg?.postDelayed({
                            runCatching { cam.close() }
                            openInternal(openW, openH, lastOnStarted ?: {})
                        }, 700)
                    } else {
                        main.post { listener?.onError("open error $error") }
                    }
                }
            }, bg)
        } catch (t: Throwable) {
            main.post { listener?.onError("open exception " + t.message) }
        }
    }

    fun setZoom(ratio: Float) {
        zoomRatio = ratio
        bg?.post {
            val b = request ?: return@post
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio)
            runCatching { session?.setRepeatingRequest(b.build(), stateCb, bg) }
        }
    }

    fun setEvComp(index: Int) {
        evIndex = index
        bg?.post {
            val b = request ?: return@post
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, index)
            runCatching { session?.setRepeatingRequest(b.build(), stateCb, bg) }
        }
    }

    fun setTorch(on: Boolean) {
        torchOn = on
        bg?.post {
            val b = request ?: return@post
            b.set(CaptureRequest.FLASH_MODE,
                if (on) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            runCatching { session?.setRepeatingRequest(b.build(), stateCb, bg) }
        }
    }

    /** 点按对焦：对焦/测光区域搬到点击位置并触发一次 AF */
    fun tapFocus(nx: Float, ny: Float) {
        bg?.post {
            val b = request ?: return@post
            val cs = chars ?: return@post
            val active = cs.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
            val regionW = (active.width() * 0.12f).toInt().coerceAtLeast(1)
            val regionH = (active.height() * 0.12f).toInt().coerceAtLeast(1)
            val cx = (active.left + nx * active.width()).toInt().coerceIn(active.left, active.right - 1)
            val cy = (active.top + ny * active.height()).toInt().coerceIn(active.top, active.bottom - 1)
            val left = (cx - regionW / 2).coerceIn(active.left, (active.right - regionW).coerceAtLeast(active.left))
            val top = (cy - regionH / 2).coerceIn(active.top, (active.bottom - regionH).coerceAtLeast(active.top))
            val region = arrayOf(MeteringRectangle(Rect(left, top, left + regionW, top + regionH), 1000))
            b.set(CaptureRequest.CONTROL_AF_REGIONS, region)
            b.set(CaptureRequest.CONTROL_AE_REGIONS, region)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            runCatching { session?.capture(b.build(), null, bg) }
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            runCatching { session?.setRepeatingRequest(b.build(), stateCb, bg) }
        }
    }

    /**
     * AE / AWB 锁定。双重曝光要拍两张，若两次测光各自重置，
     * 容易出现「一张亮一张暗」「色温不一致」；锁定后两张用同一套曝光与白平衡。
     */
    fun setExposureLock(lock: Boolean) {
        bg?.post {
            val b = request ?: return@post
            val aeOk = chars?.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
            val awbOk = chars?.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true
            b.set(CaptureRequest.CONTROL_AE_LOCK, lock && aeOk)
            b.set(CaptureRequest.CONTROL_AWB_LOCK, lock && awbOk)
            runCatching { session?.setRepeatingRequest(b.build(), stateCb, bg) }
        }
    }

    /** 抓拍结束后重新下发连拍请求：部分机型（含 ColorOS）拍完会让预览流停住 */
    private fun resumePreview() {
        val b = request ?: return
        runCatching { session?.setRepeatingRequest(b.build(), stateCb, bg) }
    }

    /** 一次抓拍的结果：原始 JPEG 字节 + 拍摄参数（用于写入 EXIF） */
    class JpegShot(
        val bytes: ByteArray,
        val iso: Int,
        val exposureNs: Long,
        val fNumber: Float,
        val focalMm: Float,
        val zoom: Float
    )

    /** 满分辨率 JPEG 抓拍；回调在主线程拿到原始字节与参数 */
    fun captureJpeg(onJpeg: (JpegShot?) -> Unit) {
        bg?.post {
            val cam = device
            val s = session
            val rd = jpegReader
            if (cam == null || s == null || rd == null || !pending.compareAndSet(false, true)) {
                main.post { onJpeg(null) }
                return@post
            }
            val gen = ++captureGen
            var bytes: ByteArray? = null
            var completed: android.hardware.camera2.TotalCaptureResult? = null
            var delivered = false
            fun deliver() {
                if (delivered) return
                if (gen != captureGen) return
                val b0 = bytes ?: return
                delivered = true
                val res = completed
                val iso = res?.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY) ?: 0
                val expo = res?.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                val fNum = res?.get(android.hardware.camera2.CaptureResult.LENS_APERTURE) ?: 0f
                val focal = res?.get(android.hardware.camera2.CaptureResult.LENS_FOCAL_LENGTH) ?: 0f
                val shot = JpegShot(b0, iso, expo, fNum, focal, zoomRatio)
                pending.set(false)
                bg?.postDelayed({ resumePreview() }, 120)
                main.post { onJpeg(shot) }
            }
            rd.setOnImageAvailableListener({ r ->
                val img = runCatching { r.acquireNextImage() }.getOrNull()
                if (img != null) {
                    val buf = img.planes[0].buffer
                    val b = ByteArray(buf.remaining())
                    buf.get(b)
                    bytes = b
                    img.close()
                }
                // 图片与拍摄参数都到齐再回调（EXIF 需要 TotalCaptureResult）
                deliver()
                if (!delivered) bg?.postDelayed({ deliver() }, 220)
            }, bg)
            // 看门狗：万一设备没回图，也必须把门闩放开，避免后续快门全部卡死
            bg?.postDelayed({
                if (gen == captureGen && pending.get()) {
                    pending.set(false)
                    delivered = true
                    resumePreview()
                    main.post { onJpeg(null) }
                }
            }, 2500)
            try {
                val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(rd.surface)
                b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                b.set(CaptureRequest.FLASH_MODE,
                    if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
                b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                // 本机前后摄都用 90°，前置用 270° 会上下颠倒
                b.set(CaptureRequest.JPEG_ORIENTATION, 90)
                // 把预览 Surface 也加进抓拍请求：拍摄期间预览不断流，画面不会黑
                previewSurface?.let { b.addTarget(it) }
                s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        s2: CameraCaptureSession,
                        req: CaptureRequest,
                        result: android.hardware.camera2.TotalCaptureResult
                    ) {
                        completed = result
                        deliver()
                    }
                }, bg)
            } catch (t: Throwable) {
                pending.set(false)
                main.post { onJpeg(null) }
            }
        }
    }

    fun release() {
        bg?.post { closeInternal() }
        thread?.quitSafely()
        thread = null
        bg = null
    }
}
