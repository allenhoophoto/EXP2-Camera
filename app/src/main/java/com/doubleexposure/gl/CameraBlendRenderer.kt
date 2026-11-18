package com.doubleexposure.gl

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.os.Handler
import android.os.Looper
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * 相机 + 底图实时双重曝光渲染器。
 *
 * 相机帧通过 SurfaceTexture 接到本渲染器的 GL 上下文里，
 * 和「第一张底图」在同一个片元着色器里按混合模式合成，
 * 所以取景画面就是最终效果（所见即所得）。
 */
class CameraBlendRenderer(private val context: Context) : GLSurfaceView.Renderer {

    var view: GLSurfaceView? = null

    /** 换镜头后首帧到达的回调（主线程），用于撤掉切换黑场 */
    var onCameraFrameArrived: (() -> Unit)? = null

    /** 新 SurfaceTexture 还没出帧前，禁止继续显示上一颗镜头的残留画面 */
    @Volatile private var blankUntilFrame = false

    /** 相机 Surface 准备好时回调（主线程） */
    var onCameraSurfaceReady: ((Surface) -> Unit)? = null

    /** 有新相机帧时回调（主线程），用来触发 requestRender */
    var onFrameAvailable: (() -> Unit)? = null

    var cameraWidth = 1280
        private set
    var cameraHeight = 960
        private set

    /** 相机传感器方向（度），用于把画面摆正 */
    var cameraRotationDegrees = 90f

    /** 调试用：直接指定 UV 旋转角度（度），null 表示按相机方向自动判断 */
    var rotationOverrideDegrees: Float? = null

    @Volatile
    var hasOverlay = false

    @Volatile
    var alpha = 0.55f

    /** 0 正常、1 滤色、2 正片叠底、3 柔光、4 叠加 */
    @Volatile
    var blendMode = 0

    @Volatile
    var zoom = 1f

    /** 预览用的 GPU 裁切倍数：补偿相机换镜头/裁切还没跟上时的那段构图差，保证画面不跳 */
    @Volatile
    var previewZoom = 1f

    @Volatile
    var offsetX = 0f

    @Volatile
    var offsetY = 0f

    /** 前置摄像头需要水平镜像取景画面 */
    @Volatile
    var mirror = false

    private var overlayBitmap: Bitmap? = null
    private var overlayDirty = false

    private var cameraProgram = 0
    private var photoProgram = 0
    private var cameraTexId = 0
    private var cameraTexId2 = 0
    private var cameraSurfaceTexture2: SurfaceTexture? = null
    private var cameraSurface2: Surface? = null
    private var newFrameAvailable2 = false
    private val texMatrix2 = FloatArray(16)
    /** true 时渲染潜望（第二路）的画面，切换当帧生效，没有黑场 */
    @Volatile var useSecondCamera = false
    val surface2: Surface? get() = cameraSurface2
    /** 换路时的短叠化：把上一路画面按递减透明度覆盖在新画面上 */
    private var fadeStartNs = 0L
    private var fadeDurMs = 140f
    fun startCrossFade(durationMs: Float = 140f) {
        fadeDurMs = durationMs
        fadeStartNs = System.nanoTime()
    }
    private fun otherCameraTex(): Int = if (useSecondCamera) cameraTexId else cameraTexId2
    private fun otherTexMatrix(): FloatArray = if (useSecondCamera) texMatrix else texMatrix2

    private fun activeCameraTex(): Int = if (useSecondCamera && cameraTexId2 != 0) cameraTexId2 else cameraTexId
    private fun activeTexMatrix(): FloatArray = if (useSecondCamera && cameraTexId2 != 0) texMatrix2 else texMatrix
    private var overlayTexId = 0

    // 相机着色器
    private var cPosition = -1
    private var cTexCoord = -1
    private var cQuadScale = -1
    private var cTexMatrix = -1
    private var cRotation = -1
    private var cMirror = -1
    private var cFlipV = -1
    private var cBlur = -1

    /** 切换镜头过渡时的模糊强度（以 texel 为单位） */
    @Volatile var transitionBlur = 0f

    /** 前置取景需要竖直翻转，保证与成片方向一致 */
    var flipVertical = false
    private var cTexCamera = -1
    private var cTexOverlay = -1
    private var cHasOverlay = -1
    private var cAlpha = -1
    private var cBlendMode = -1
    private var cTexel = -1
    private var cZoom = -1
    private var cPreviewZoom = -1
    private var cOffset = -1

    // 成片合成着色器
    private var pPosition = -1
    private var pTexCoord = -1
    private var pQuadScale = -1
    private var pTexBase = -1
    private var pTexOverlay = -1
    private var pAlpha = -1
    private var pBlendMode = -1
    private var pZoom = -1
    private var pOffset = -1
    private var pHasOverlay = -1

    private var viewWidth = 1
    private var viewHeight = 1

    private val texMatrix = FloatArray(16)
    private var lastScaleX = 1f
    private var lastScaleY = 1f
    private var newFrameAvailable = false

    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null

    /** 提供给 CameraX 的相机预览 Surface */
    val surface: Surface? get() = cameraSurface
    private val mainHandler = Handler(Looper.getMainLooper())

    private var blendRequest: BlendRequest? = null
    private var drawCount = 0
    private var frameCount = 0

    private val quad: FloatBuffer = ByteBuffer
        .allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 1f,
                    1f, -1f, 1f, 1f,
                    -1f, 1f, 0f, 0f,
                    1f, 1f, 1f, 0f
                )
            )
            position(0)
        }

    fun setOverlayBitmap(bitmap: Bitmap?) {
        synchronized(this) {
            overlayBitmap = bitmap
            overlayDirty = true
            hasOverlay = bitmap != null
        }
    }

    fun resetTransform() {
        zoom = 1f
        offsetX = 0f
        offsetY = 0f
    }

    /**
     * 把取景框内的归一化坐标（左上角为原点）反算成相机传感器的归一化坐标，
     * 用于点按对焦/测光。算法与顶点着色器内的 uv 变换完全一致，因此不会出现映射偏差。
     */
    fun sensorUvForView(nx: Float, ny: Float): FloatArray? {
        if (viewWidth <= 0 || viewHeight <= 0) return null
        val u = (nx - 0.5f) / lastScaleX + 0.5f
        val v = 0.5f - (ny - 0.5f) / lastScaleY
        var x = activeTexMatrix()[0] * u + activeTexMatrix()[4] * v + activeTexMatrix()[12]
        var y = activeTexMatrix()[1] * u + activeTexMatrix()[5] * v + activeTexMatrix()[13]
        if (mirror) x = 1f - x
        return floatArrayOf(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
    }

    /** 相机预览流的缓冲区尺寸（必须是该流支持的尺寸，否则预览会拉伸/降级） */
    fun setPreviewBufferSize(width: Int, height: Int) {
        runCatching { cameraSurfaceTexture?.setDefaultBufferSize(width, height) }
    }

    fun setCameraFrameSize(width: Int, height: Int) {
        cameraWidth = width
        cameraHeight = height
        // 关键：SurfaceTexture 的缓冲尺寸必须等于相机实际输出尺寸，
        // 否则相机帧会被写进默认尺寸（1x1 或旧尺寸）的缓冲，再被拉伸到全屏 → 画面发糊/马赛克
        runCatching { cameraSurfaceTexture?.setDefaultBufferSize(width, height) }
    }

    /** 全分辨率合成第一张 + 第二张，回调在主线程拿到结果。 */
    fun blendPhotos(
        base: Bitmap,
        overlay: Bitmap,
        mode: Int,
        alpha: Float,
        zoom: Float,
        offsetX: Float,
        offsetY: Float,
        callback: (Bitmap) -> Unit
    ) {
        synchronized(this) {
            blendRequest = BlendRequest(base, overlay, mode, alpha, zoom, offsetX, offsetY, callback)
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)

        cameraProgram = GlUtil.createProgram(
            GlUtil.readRawText(context, com.doubleexposure.R.raw.camera_vertex_shader),
            GlUtil.readRawText(context, com.doubleexposure.R.raw.camera_fragment_shader)
        )
        photoProgram = GlUtil.createProgram(
            GlUtil.readRawText(context, com.doubleexposure.R.raw.vertex_shader),
            GlUtil.readRawText(context, com.doubleexposure.R.raw.fragment_shader)
        )

        cPosition = GLES20.glGetAttribLocation(cameraProgram, "aPosition")
        cTexCoord = GLES20.glGetAttribLocation(cameraProgram, "aTexCoord")
        cQuadScale = GLES20.glGetUniformLocation(cameraProgram, "uQuadScale")
        cTexMatrix = GLES20.glGetUniformLocation(cameraProgram, "uTexMatrix")
        cRotation = GLES20.glGetUniformLocation(cameraProgram, "uRotation")
        cMirror = GLES20.glGetUniformLocation(cameraProgram, "uMirror")
        cFlipV = GLES20.glGetUniformLocation(cameraProgram, "uFlipV")
        cBlur = GLES20.glGetUniformLocation(cameraProgram, "uBlur")
        cTexCamera = GLES20.glGetUniformLocation(cameraProgram, "uTexCamera")
        cTexOverlay = GLES20.glGetUniformLocation(cameraProgram, "uTexOverlay")
        cHasOverlay = GLES20.glGetUniformLocation(cameraProgram, "uHasOverlay")
        cAlpha = GLES20.glGetUniformLocation(cameraProgram, "uAlpha")
        cBlendMode = GLES20.glGetUniformLocation(cameraProgram, "uBlendMode")
        cTexel = GLES20.glGetUniformLocation(cameraProgram, "uTexel")
        cZoom = GLES20.glGetUniformLocation(cameraProgram, "uZoom")
        cPreviewZoom = GLES20.glGetUniformLocation(cameraProgram, "uPreviewZoom")
        cOffset = GLES20.glGetUniformLocation(cameraProgram, "uOffset")

        pPosition = GLES20.glGetAttribLocation(photoProgram, "aPosition")
        pTexCoord = GLES20.glGetAttribLocation(photoProgram, "aTexCoord")
        pQuadScale = GLES20.glGetUniformLocation(photoProgram, "uQuadScale")
        pTexBase = GLES20.glGetUniformLocation(photoProgram, "uTexBase")
        pTexOverlay = GLES20.glGetUniformLocation(photoProgram, "uTexOverlay")
        pAlpha = GLES20.glGetUniformLocation(photoProgram, "uAlpha")
        pBlendMode = GLES20.glGetUniformLocation(photoProgram, "uBlendMode")
        pZoom = GLES20.glGetUniformLocation(photoProgram, "uZoom")
        pOffset = GLES20.glGetUniformLocation(photoProgram, "uOffset")
        pHasOverlay = GLES20.glGetUniformLocation(photoProgram, "uHasOverlay")

        val textures = IntArray(3)
        GLES20.glGenTextures(3, textures, 0)
        cameraTexId = textures[0]
        overlayTexId = textures[1]
        cameraTexId2 = textures[2]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, activeCameraTex())
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId2)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
        )

        val existing = cameraSurfaceTexture
        if (existing != null) {
            // EGL 上下文重建（如前后台切换）：把已有 SurfaceTexture 重新绑定到新上下文的纹理，
            // 保持同一个 Surface 不变，这样 CameraX 不需要重新下发。
            runCatching { existing.attachToGLContext(cameraTexId) }
            existing.setOnFrameAvailableListener({
                newFrameAvailable = true
                blankUntilFrame = false
                onFrameAvailable?.invoke()
                onCameraFrameArrived?.invoke()
            }, mainHandler)
            return
        }

        val texture = SurfaceTexture(cameraTexId)
        texture.setOnFrameAvailableListener({
            newFrameAvailable = true
            blankUntilFrame = false
            frameCount++
            onFrameAvailable?.invoke()
            onCameraFrameArrived?.invoke()
        }, mainHandler)

        cameraSurfaceTexture = texture
        cameraSurface = Surface(texture)
        overlayDirty = true

        val surface = cameraSurface
        mainHandler.post { surface?.let { onCameraSurfaceReady?.invoke(it) } }
    }

    /** 进后台时丢掉相机 Surface，回前台由 onSurfaceCreated 重新建一张并重开相机 */
    fun dropCameraSurface() {
        view?.queueEvent {
            runCatching { cameraSurface?.release() }
            runCatching { cameraSurfaceTexture?.release() }
            cameraSurface = null
            cameraSurfaceTexture = null
        }
    }

    /** 切换镜头时重建相机 Surface，旧的 SurfaceTexture 释放后重新挂一张新的 */
    fun recreateCameraSurface(w: Int, h: Int, onReady: (Surface) -> Unit) {
        view?.queueEvent {
            val oldTexture = cameraSurfaceTexture
            runCatching { cameraSurface?.release() }
            runCatching { oldTexture?.release() }
            cameraSurfaceTexture = null
            cameraSurface = null

            blankUntilFrame = true
            val texture = SurfaceTexture(cameraTexId)
            texture.setDefaultBufferSize(w, h)
            texture.setOnFrameAvailableListener({
                newFrameAvailable = true
                blankUntilFrame = false
                frameCount++
                onFrameAvailable?.invoke()
                onCameraFrameArrived?.invoke()
            }, mainHandler)
            cameraSurfaceTexture = texture
            val surf = Surface(texture)
            cameraSurface = surf
            mainHandler.post { onReady(surf) }
        }
    }

    /** 建第二路（潜望）相机的 Surface，常驻出流，切换只换纹理 */
    fun recreateCamera2Surface(w: Int, h: Int, onReady: (Surface) -> Unit) {
        view?.queueEvent {
            runCatching { cameraSurface2?.release() }
            runCatching { cameraSurfaceTexture2?.release() }
            cameraSurface2 = null
            cameraSurfaceTexture2 = null
            val texture = SurfaceTexture(cameraTexId2)
            texture.setDefaultBufferSize(w, h)
            texture.setOnFrameAvailableListener({
                newFrameAvailable2 = true
                onCameraFrameArrived?.invoke()
            }, mainHandler)
            cameraSurfaceTexture2 = texture
            val surf = Surface(texture)
            cameraSurface2 = surf
            mainHandler.post { onReady(surf) }
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (cameraProgram == 0) return

        val surfaceTexture = cameraSurfaceTexture
        if (surfaceTexture != null) {
            if (newFrameAvailable) {
                try {
                    surfaceTexture.updateTexImage()
                    surfaceTexture.getTransformMatrix(texMatrix)
                } catch (e: Exception) {
                    android.util.Log.d("DE-GL", "updateTexImage fail: " + e.message)
                }
                newFrameAvailable = false
            }
        }
        val st2 = cameraSurfaceTexture2
        if (st2 != null && newFrameAvailable2) {
            try {
                st2.updateTexImage()
                st2.getTransformMatrix(texMatrix2)
            } catch (e: Exception) {
                android.util.Log.d("DE-GL", "updateTexImage2 fail: " + e.message)
            }
            newFrameAvailable2 = false
        }
        // 换镜头后新纹理还没出帧：直接黑屏，避免看到上一颗镜头的残留画面
        if (blankUntilFrame) return

        if (overlayDirty) {
            val bitmap = synchronized(this) { overlayBitmap }
            if (bitmap != null) {
                uploadTexture2D(overlayTexId, bitmap)
            }
            overlayDirty = false
        }

        drawCameraWithOverlay()
        handleCaptureRequest()
        handleBlendRequest()
        drawCount++
    }

    // -------------------------------------------------- 抓帧（按快门时直接从取景画面取一帧）

    private val captureQueue = ArrayDeque<(Bitmap?) -> Unit>()

    /** 请求在下一帧把当前取景画面渲染成位图（不包含叠加底图），GL 线程内完成，毫秒级 */
    fun requestCapture(callback: (Bitmap?) -> Unit) {
        synchronized(this) { captureQueue.addLast(callback) }
    }

    private fun handleCaptureRequest() {
        val cb: ((Bitmap?) -> Unit)?
        synchronized(this) {
            cb = if (captureQueue.isEmpty()) null else captureQueue.removeFirst()
        }
        cb?.invoke(renderCaptureFrame())
    }

    private fun renderCaptureFrame(): Bitmap? {
        if (cameraWidth <= 0 || cameraHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) return null
        val portraitW = kotlin.math.min(cameraWidth, cameraHeight)
        val portraitH = kotlin.math.max(cameraWidth, cameraHeight)
        val screenAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val outW = portraitW
        val outH = (portraitW / screenAspect).toInt().coerceAtMost(portraitH)
        if (outW <= 0 || outH <= 0) return null

        val texId = IntArray(1)
        val fbo = IntArray(1)
        GLES20.glGenTextures(1, texId, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId[0])
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, outW, outH, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glGenFramebuffers(1, fbo, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texId[0], 0
        )
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val matrixRotates = kotlin.math.abs(activeTexMatrix()[1]) > 0.5f
        val ownDegrees = rotationOverrideDegrees ?: cameraRotationDegrees
        val rotationRadians = if (matrixRotates) 0f else Math.toRadians(ownDegrees.toDouble()).toFloat()
        val rotated = matrixRotates || (kotlin.math.abs((ownDegrees % 180f).toDouble()) > 45.0)
        val imageAspect = if (rotated) {
            cameraHeight.toFloat() / cameraWidth.toFloat()
        } else {
            cameraWidth.toFloat() / cameraHeight.toFloat()
        }
        val outAspect = outW.toFloat() / outH.toFloat()
        val scaleX: Float
        val scaleY: Float
        if (imageAspect > outAspect) {
            scaleX = imageAspect / outAspect
            scaleY = 1f
        } else {
            scaleX = 1f
            scaleY = outAspect / imageAspect
        }

        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glUseProgram(cameraProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, activeCameraTex())
        GLES20.glUniform1i(cTexCamera, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexId)
        GLES20.glUniform1i(cTexOverlay, 1)
        GLES20.glUniformMatrix4fv(cTexMatrix, 1, false, activeTexMatrix(), 0)
        GLES20.glUniform1f(cRotation, rotationRadians)
        GLES20.glUniform1f(cMirror, if (mirror) 1f else 0f)
        GLES20.glUniform1f(cFlipV, if (flipVertical) 1f else 0f)
        GLES20.glUniform1f(cBlur, transitionBlur)
        GLES20.glUniform2f(cQuadScale, scaleX, scaleY)
        GLES20.glUniform1f(cHasOverlay, 0f)
        GLES20.glUniform1f(cAlpha, 0f)
        GLES20.glUniform1f(cBlendMode, 0f)
        GLES20.glUniform2f(cTexel, 1f / cameraWidth.coerceAtLeast(1), 1f / cameraHeight.coerceAtLeast(1))
        GLES20.glUniform1f(cZoom, if (zoom < 1f) 1f else zoom)
        GLES20.glUniform1f(cPreviewZoom, if (previewZoom < 1f) 1f else previewZoom)
        GLES20.glUniform2f(cOffset, offsetX, offsetY)

        GLES20.glEnableVertexAttribArray(cPosition)
        quad.position(0)
        GLES20.glVertexAttribPointer(cPosition, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(cTexCoord)
        quad.position(2)
        GLES20.glVertexAttribPointer(cTexCoord, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(cPosition)
        GLES20.glDisableVertexAttribArray(cTexCoord)
        GLES20.glFinish()

        val buf = ByteBuffer.allocateDirect(outW * outH * 4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, outW, outH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        buf.rewind()

        val pixels = IntArray(outW * outH)
        for (i in 0 until outW * outH) {
            val r = buf.get().toInt() and 0xFF
            val g = buf.get().toInt() and 0xFF
            val b = buf.get().toInt() and 0xFF
            val a = buf.get().toInt() and 0xFF
            pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        val raw = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        raw.setPixels(pixels, 0, outW, 0, 0, outW, outH)
        val upright = Bitmap.createBitmap(
            raw, 0, 0, outW, outH, Matrix().apply { postScale(1f, -1f) }, true
        )
        if (upright !== raw) raw.recycle()

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glDeleteFramebuffers(1, fbo, 0)
        GLES20.glDeleteTextures(1, texId, 0)
        return upright
    }

    // -------------------------------------------------- 预览：相机 + 底图

    private fun drawCameraWithOverlay() {
        val matrixRotates = kotlin.math.abs(activeTexMatrix()[1]) > 0.5f
        val ownDegrees = rotationOverrideDegrees ?: cameraRotationDegrees
        val rotationRadians = if (matrixRotates) 0f else Math.toRadians(ownDegrees.toDouble()).toFloat()
        val rotated = matrixRotates || (kotlin.math.abs((ownDegrees % 180f).toDouble()) > 45.0)
        val imageAspect = if (rotated) {
            cameraHeight.toFloat() / cameraWidth.toFloat()
        } else {
            cameraWidth.toFloat() / cameraHeight.toFloat()
        }
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()

        // 铺满屏幕（居中裁切）
        val scaleX: Float
        val scaleY: Float
        if (imageAspect > viewAspect) {
            scaleX = imageAspect / viewAspect
            scaleY = 1f
        } else {
            scaleX = 1f
            scaleY = viewAspect / imageAspect
        }

        lastScaleX = scaleX
        lastScaleY = scaleY

        GLES20.glViewport(0, 0, viewWidth, viewHeight)
        GLES20.glUseProgram(cameraProgram)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, activeCameraTex())
        GLES20.glUniform1i(cTexCamera, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexId)
        GLES20.glUniform1i(cTexOverlay, 1)

        GLES20.glUniformMatrix4fv(cTexMatrix, 1, false, activeTexMatrix(), 0)
        GLES20.glUniform1f(cRotation, rotationRadians)
        GLES20.glUniform1f(cMirror, if (mirror) 1f else 0f)
        GLES20.glUniform1f(cFlipV, if (flipVertical) 1f else 0f)
        GLES20.glUniform1f(cBlur, transitionBlur)
        GLES20.glUniform2f(cQuadScale, scaleX, scaleY)
        GLES20.glUniform1f(cHasOverlay, if (hasOverlay) 1f else 0f)
        GLES20.glUniform1f(cAlpha, alpha)
        GLES20.glUniform1f(cBlendMode, blendMode.toFloat())
        GLES20.glUniform2f(
            cTexel,
            1f / cameraWidth.coerceAtLeast(1),
            1f / cameraHeight.coerceAtLeast(1)
        )
        GLES20.glUniform1f(cZoom, if (zoom < 1f) 1f else zoom)
        GLES20.glUniform2f(cOffset, offsetX, offsetY)

        GLES20.glEnableVertexAttribArray(cPosition)
        quad.position(0)
        GLES20.glVertexAttribPointer(cPosition, 2, GLES20.GL_FLOAT, false, 16, quad)

        GLES20.glEnableVertexAttribArray(cTexCoord)
        quad.position(2)
        GLES20.glVertexAttribPointer(cTexCoord, 2, GLES20.GL_FLOAT, false, 16, quad)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        // 换路叠化：上一路画面盖在上面，透明度线性降到 0
        if (fadeStartNs > 0L) {
            val elapsed = (System.nanoTime() - fadeStartNs) / 1_000_000f
            val a = 1f - elapsed / fadeDurMs
            if (a <= 0f) {
                fadeStartNs = 0L
            } else if (otherCameraTex() != 0) {
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFunc(GLES20.GL_CONSTANT_ALPHA, GLES20.GL_ONE_MINUS_CONSTANT_ALPHA)
                GLES20.glBlendColor(0f, 0f, 0f, a)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, otherCameraTex())
                GLES20.glUniform1i(cTexCamera, 0)
                GLES20.glUniformMatrix4fv(cTexMatrix, 1, false, otherTexMatrix(), 0)
                GLES20.glUniform1f(cHasOverlay, 0f)
                GLES20.glUniform1f(cAlpha, 0f)
                GLES20.glEnableVertexAttribArray(cPosition)
                quad.position(0)
                GLES20.glVertexAttribPointer(cPosition, 2, GLES20.GL_FLOAT, false, 16, quad)
                GLES20.glEnableVertexAttribArray(cTexCoord)
                quad.position(2)
                GLES20.glVertexAttribPointer(cTexCoord, 2, GLES20.GL_FLOAT, false, 16, quad)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GLES20.glDisableVertexAttribArray(cPosition)
                GLES20.glDisableVertexAttribArray(cTexCoord)
                GLES20.glDisable(GLES20.GL_BLEND)
            }
        }

        GLES20.glDisableVertexAttribArray(cPosition)
        GLES20.glDisableVertexAttribArray(cTexCoord)
    }

    // -------------------------------------------------- 成片：两张静态图合成

    private fun handleBlendRequest() {
        val request = synchronized(this) {
            blendRequest.also { blendRequest = null }
        } ?: return

        val result = renderBlendToBitmap(request)
        if (result != null) {
            mainHandler.post { request.callback(result) }
        }

        // 恢复屏幕绘制状态
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
    }

    private fun renderBlendToBitmap(request: BlendRequest): Bitmap? {
        val base = request.base
        val width = base.width
        val height = base.height

        val textures = IntArray(2)
        GLES20.glGenTextures(2, textures, 0)
        uploadTexture2D(textures[0], base)
        uploadTexture2D(textures[1], request.overlay)

        val targetTexture = IntArray(1)
        GLES20.glGenTextures(1, targetTexture, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, targetTexture[0])
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

        val framebuffer = IntArray(1)
        GLES20.glGenFramebuffers(1, framebuffer, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer[0])
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, targetTexture[0], 0
        )

        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glDeleteFramebuffers(1, framebuffer, 0)
            GLES20.glDeleteTextures(3, intArrayOf(textures[0], textures[1], targetTexture[0]), 0)
            return null
        }

        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(photoProgram)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[0])
        GLES20.glUniform1i(pTexBase, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[1])
        GLES20.glUniform1i(pTexOverlay, 1)

        GLES20.glUniform2f(pQuadScale, 1f, 1f)
        GLES20.glUniform1f(pAlpha, request.alpha)
        GLES20.glUniform1f(pBlendMode, request.mode.toFloat())
        GLES20.glUniform1f(pZoom, if (request.zoom < 1f) 1f else request.zoom)
        GLES20.glUniform2f(pOffset, request.offsetX, request.offsetY)
        GLES20.glUniform1f(pHasOverlay, 1f)

        GLES20.glEnableVertexAttribArray(pPosition)
        quad.position(0)
        GLES20.glVertexAttribPointer(pPosition, 2, GLES20.GL_FLOAT, false, 16, quad)

        GLES20.glEnableVertexAttribArray(pTexCoord)
        quad.position(2)
        GLES20.glVertexAttribPointer(pTexCoord, 2, GLES20.GL_FLOAT, false, 16, quad)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(pPosition)
        GLES20.glDisableVertexAttribArray(pTexCoord)

        val pixelBuffer = ByteBuffer.allocateDirect(width * height * 4)
            .order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuffer)
        pixelBuffer.rewind()

        val pixels = IntArray(width * height)
        for (i in 0 until width * height) {
            val r = pixelBuffer.get().toInt() and 0xFF
            val g = pixelBuffer.get().toInt() and 0xFF
            val b = pixelBuffer.get().toInt() and 0xFF
            val a = pixelBuffer.get().toInt() and 0xFF
            pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }

        val raw = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        raw.setPixels(pixels, 0, width, 0, 0, width, height)

        val flipped = Bitmap.createBitmap(
            raw, 0, 0, width, height,
            Matrix().apply { postScale(1f, -1f) },
            true
        )
        if (flipped !== raw) raw.recycle()

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glDeleteFramebuffers(1, framebuffer, 0)
        GLES20.glDeleteTextures(3, intArrayOf(textures[0], textures[1], targetTexture[0]), 0)

        return flipped
    }

    private fun uploadTexture2D(textureId: Int, bitmap: Bitmap) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
    }

    private data class BlendRequest(
        val base: Bitmap,
        val overlay: Bitmap,
        val mode: Int,
        val alpha: Float,
        val zoom: Float,
        val offsetX: Float,
        val offsetY: Float,
        val callback: (Bitmap) -> Unit
    )
}
