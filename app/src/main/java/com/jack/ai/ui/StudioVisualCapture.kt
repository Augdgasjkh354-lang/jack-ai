package com.jack.ai.ui

import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.WindowManager
import android.webkit.WebView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

internal data class StudioVisualRegion(val x: Int, val y: Int, val width: Int, val height: Int)
internal data class StudioVisualOptions(
    val waitMs: Long = 800,
    val frames: Int = 1,
    val intervalMs: Long = 500,
    val landscape: Boolean? = null,
    val region: StudioVisualRegion? = null,
)
data class StudioVisualResult(val images: List<String>, val info: String)

internal data class StudioFrameRect(val x: Int, val y: Int, val width: Int, val height: Int)
internal fun studioFrameRect(
    pxW: Int, pxH: Int, viewportWidth: Double, viewportHeight: Double, region: StudioVisualRegion?,
): StudioFrameRect {
    if (region == null) return StudioFrameRect(0, 0, pxW, pxH)
    val (x, y, width, height) = region
    val right = x.toLong() + width
    val bottom = y.toLong() + height
    require(viewportWidth.isFinite() && viewportWidth > 0 && viewportHeight.isFinite() && viewportHeight > 0) { "无法读取截图视口" }
    require(x >= 0 && y >= 0 && width > 0 && height > 0 && right <= viewportWidth && bottom <= viewportHeight) {
        "截图区域必须完整位于当前可见视口内（CSS 像素）"
    }
    val l = floor(x / viewportWidth * pxW).toInt()
    val t = floor(y / viewportHeight * pxH).toInt()
    val r = ceil(right / viewportWidth * pxW).toInt().coerceAtMost(pxW)
    val b = ceil(bottom / viewportHeight * pxH).toInt().coerceAtMost(pxH)
    return StudioFrameRect(l, t, r - l, b - t)
}

internal fun encodeStudioFrame(bitmap: Bitmap, region: StudioVisualRegion?, viewportWidth: Double, viewportHeight: Double): String {
    val rect = studioFrameRect(bitmap.width, bitmap.height, viewportWidth, viewportHeight, region)
    val cropped = Bitmap.createBitmap(bitmap, rect.x, rect.y, rect.width, rect.height)
    val scale = (1024.0 / maxOf(cropped.width, cropped.height)).coerceAtMost(1.0)
    val scaled = Bitmap.createScaledBitmap(cropped, (cropped.width * scale).roundToInt().coerceAtLeast(1), (cropped.height * scale).roundToInt().coerceAtLeast(1), true)
    try {
        val out = ByteArrayOutputStream()
        for (quality in intArrayOf(86, 72, 55)) {
            out.reset()
            check(scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) { "截图编码失败" }
            if (out.size() <= 512 * 1024) return "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }
        error("截图超过单帧大小上限，请缩小截图区域")
    } finally {
        if (scaled !== cropped) scaled.recycle()
        if (cropped !== bitmap) cropped.recycle()
    }
}

/** 私有虚拟显示器只输出自己的窗口，不镜像实体屏幕。走 WebView 合成器，而非软件 Canvas。 */
internal class StudioRenderSurface(
    context: Context, private val width: Int, private val height: Int, dpi: Int,
) : AutoCloseable {
    private val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
    private var display: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var frame: CompletableDeferred<Bitmap>? = null
    private val handler = Handler(Looper.getMainLooper())
    private val displayContext: Context

    init {
        try {
            val manager = context.getSystemService(DisplayManager::class.java)
            val vd = manager.createVirtualDisplay(
                "Kavi Studio test", width, height, dpi, reader.surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
            ) ?: error("此设备无法创建工作室测试显示器")
            display = vd
            val p = object : Presentation(context, vd.display, android.R.style.Theme_Material_Light_NoActionBar_Fullscreen) {}
            presentation = p
            p.window!!.apply {
                addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or WindowManager.LayoutParams.FLAG_FULLSCREEN)
                decorView.setBackgroundColor(Color.WHITE)
            }
            displayContext = p.context
            reader.setOnImageAvailableListener({ source ->
                runCatching {
                    source.acquireLatestImage()?.use { image ->
                        val result = frame ?: return@use
                        if (result.isCompleted) return@use
                        val plane = image.planes[0]
                        check(plane.pixelStride == 4 && plane.rowStride >= width * 4) { "测试显示器返回了不支持的像素格式" }
                        // ImageReader 不保证最后一行有 padding，逐行只复制有效像素。
                        val pixels = java.nio.ByteBuffer.allocate(width * height * 4)
                        val row = ByteArray(width * 4)
                        val buffer = plane.buffer
                        val start = buffer.position()
                        repeat(height) { y ->
                            buffer.position(start + y * plane.rowStride)
                            buffer.get(row)
                            pixels.put(row)
                        }
                        pixels.rewind()
                        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        try {
                            bitmap.copyPixelsFromBuffer(pixels)
                            if (!result.complete(bitmap)) bitmap.recycle()
                        } catch (e: Exception) {
                            bitmap.recycle()
                            throw e
                        }
                    }
                }.onFailure { frame?.completeExceptionally(it) }
            }, handler)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    fun webView() = WebView(displayContext)

    fun show(view: WebView) {
        val p = checkNotNull(presentation)
        p.setContentView(view)
        p.show()
        p.window!!.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
    }

    suspend fun capture(view: WebView, region: StudioVisualRegion?, viewportWidth: Double, viewportHeight: Double): String {
        val ready = CompletableDeferred<Unit>()
        view.postVisualStateCallback(0L, object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) { ready.complete(Unit) }
        })
        view.invalidate()
        check(withTimeoutOrNull(3500) { ready.await() } != null) { "等待 WebView 合成画面超时" }
        check(view.isAttachedToWindow && view.isHardwareAccelerated && view.width == width && view.height == height) {
            "测试 WebView 未填满私有渲染窗口，无法可靠截图"
        }
        val result = CompletableDeferred<Bitmap>()
        reader.acquireLatestImage()?.close()
        frame = result
        var bitmap: Bitmap? = null
        try {
            // 让合成器提交一张新的 buffer，不能把先前的窗口背景当成截图。
            view.postInvalidateOnAnimation()
            bitmap = withTimeoutOrNull(3000) { result.await() } ?: error("未收到测试 WebView 的渲染帧")
            val captured = bitmap
            return withContext(Dispatchers.Default) { encodeStudioFrame(captured, region, viewportWidth, viewportHeight) }
        } finally {
            frame = null
            if (bitmap == null && result.isCompleted && !result.isCancelled) {
                // await 可能在结果送达的同时被取消，像素仍需回收。
                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                val undelivered = runCatching { result.getCompleted() }.getOrNull()
                undelivered?.recycle()
            }
            result.cancel()
            bitmap?.recycle()
        }
    }

    override fun close() {
        frame?.cancel()
        frame = null
        runCatching { reader.setOnImageAvailableListener(null, null) }
        runCatching { presentation?.dismiss() }
        runCatching { display?.release() }
        reader.close()
    }
}
