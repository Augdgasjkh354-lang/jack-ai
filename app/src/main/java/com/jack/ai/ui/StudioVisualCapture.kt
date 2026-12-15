package com.jack.ai.ui

import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.webkit.WebView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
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
    val captureAt: StudioCaptureAt = StudioCaptureAt.AFTER_SCRIPT,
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
    if (rect.width == bitmap.width && rect.height == bitmap.height) return encodeStudioBitmap(bitmap)
    val cropped = Bitmap.createBitmap(bitmap, rect.x, rect.y, rect.width, rect.height)
    return try { encodeStudioBitmap(cropped) } finally { if (cropped !== bitmap) cropped.recycle() }
}

private fun encodeStudioBitmap(cropped: Bitmap): String {
    val scale = (1024.0 / maxOf(cropped.width, cropped.height)).coerceAtMost(1.0)
    val scaled = if (scale == 1.0) cropped else Bitmap.createScaledBitmap(cropped, (cropped.width * scale).roundToInt().coerceAtLeast(1), (cropped.height * scale).roundToInt().coerceAtLeast(1), true)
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
    }
}

/** 只在 Image 未关闭时读取。连续像素直接交给 Bitmap；有行尾填充或局部裁剪时复用紧凑缓冲。 */
internal class StudioPixelRows {
    private var packed: ByteBuffer? = null

    fun read(source: ByteBuffer, rowStride: Int, rect: StudioFrameRect): ByteBuffer {
        val input = source.slice()
        val start = rect.y * rowStride + rect.x * 4
        val rowBytes = rect.width * 4
        val size = rowBytes * rect.height
        if (rowStride == rowBytes || rect.height == 1) {
            input.position(start)
            input.limit(start + size)
            return input.slice()
        }
        val pixels = packed?.takeIf { it.capacity() >= size }
            ?: ByteBuffer.allocate(size).also { packed = it }
        pixels.clear()
        // 最后一行不保证带 padding，不读裁剪区以外的像素。
        repeat(rect.height) { y ->
            val pos = start + y * rowStride
            input.limit(pos + rowBytes)
            input.position(pos)
            pixels.put(input)
        }
        pixels.flip()
        return pixels
    }
}

/** 私有虚拟显示器只输出自己的窗口，不镜像实体屏幕。走 WebView 合成器，而非软件 Canvas。 */
internal class StudioRenderSurface(
    context: Context, private val width: Int, private val height: Int, dpi: Int, background: Int = Color.WHITE,
) : AutoCloseable {
    private val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
    private var display: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private val displayContext: Context
    private var capturing: Job? = null
    @Volatile private var closed = false

    private class Request(val rect: StudioFrameRect?) {
        val result = CompletableDeferred<Bitmap?>()
    }

    // 读 Image、复用像素和释放都在同一队列进行。编码时仍可排空后续帧，不阻塞动画。
    private val thread = HandlerThread("Kavi Studio readback").apply { start() }
    private val handler = Handler(thread.looper)
    private val readback = handler.asCoroutineDispatcher()
    private val rows = StudioPixelRows()
    private var pending: Request? = null
    private var cached: Bitmap? = null

    init {
        try {
            val manager = context.getSystemService(DisplayManager::class.java)
            val vd = manager.createVirtualDisplay(
                "Kavi Studio test", width, height, dpi, reader.surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
            ) ?: error("此设备无法创建工作室测试显示器")
            display = vd
            val p = object : Presentation(context, vd.display, com.jack.ai.R.style.Theme_JackAI) {}
            presentation = p
            p.window!!.apply {
                addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or WindowManager.LayoutParams.FLAG_FULLSCREEN)
                decorView.setBackgroundColor(background)
            }
            displayContext = p.context
            reader.setOnImageAvailableListener(::onImage, handler)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun onImage(source: ImageReader) {
        if (closed) return
        val request = pending
        runCatching {
            val image = source.acquireLatestImage() ?: return
            val bitmap = image.use {
                if (request == null || !request.result.isActive) return
                val rect = request.rect ?: return@use null
                val plane = image.planes[0]
                check(plane.pixelStride == 4 && plane.rowStride >= width * 4) { "测试显示器返回了不支持的像素格式" }
                val pixels = rows.read(plane.buffer, plane.rowStride, rect)
                val target = cached?.takeIf { it.width == rect.width && it.height == rect.height } ?: run {
                    cached?.recycle()
                    Bitmap.createBitmap(rect.width, rect.height, Bitmap.Config.ARGB_8888).also { cached = it }
                }
                target.copyPixelsFromBuffer(pixels)
                target
            }
            pending = null
            request?.result?.complete(bitmap)
        }.onFailure {
            pending = null
            request?.result?.completeExceptionally(it)
        }
    }

    fun webView() = WebView(displayContext)

    fun show(view: WebView) {
        val p = checkNotNull(presentation)
        p.setContentView(view)
        p.show()
        p.window!!.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
    }

    private suspend fun awaitDraw(view: WebView) {
        val drawn = CompletableDeferred<Unit>()
        val callback = Runnable { drawn.complete(Unit) }
        val tree = view.viewTreeObserver
        if (Build.VERSION.SDK_INT >= 29) {
            tree.registerFrameCommitCallback(callback)
            try {
                view.invalidate()
                drawn.await()
            } finally {
                if (tree.isAlive) tree.unregisterFrameCommitCallback(callback)
            }
        } else {
            // 26–28 没有提交回调，只能在绘制遍历后再清队列，不能证明硬件提交时刻。
            val listener = ViewTreeObserver.OnDrawListener { view.post(callback) }
            tree.addOnDrawListener(listener)
            try {
                view.invalidate()
                drawn.await()
            } finally {
                if (tree.isAlive) tree.removeOnDrawListener(listener)
            }
        }
    }

    private suspend fun nextFrame(view: WebView, rect: StudioFrameRect?): Bitmap? {
        val request = Request(rect)
        try {
            withContext(readback) {
                reader.acquireLatestImage()?.close()
                pending = request
            }
            view.invalidate()
            return request.result.await()
        } finally {
            request.result.cancel()
        }
    }

    suspend fun capture(view: WebView, region: StudioVisualRegion?, viewportWidth: Double, viewportHeight: Double): String = coroutineScope {
        check(!closed && capturing == null) { "测试渲染窗口已关闭或正在截图" }
        val rect = studioFrameRect(width, height, viewportWidth, viewportHeight, region)
        capturing = coroutineContext.job
        try {
            val ready = CompletableDeferred<Unit>()
            view.postVisualStateCallback(0L, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) { ready.complete(Unit) }
            })
            view.invalidate()
            check(withTimeoutOrNull(3500) { ready.await() } != null) { "等待 WebView 合成画面超时" }
            check(view.isAttachedToWindow && view.isHardwareAccelerated && view.width == width && view.height == height) {
                "测试 WebView 未填满私有渲染窗口，无法可靠截图"
            }
            val bitmap = withTimeoutOrNull(3000) {
                awaitDraw(view)
                // 提交不代表已显示。丢弃清队列后第一张可能还在途的旧帧，再重新排空并请求截图。
                nextFrame(view, null)
                nextFrame(view, rect)
            } ?: error("未收到测试 WebView 的渲染帧")
            withContext(Dispatchers.Default) { encodeStudioBitmap(bitmap) }
        } finally {
            capturing = null
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        val job = capturing
        job?.cancel()
        runCatching { presentation?.dismiss() }
        runCatching { display?.release() }
        // 取消与编码可能同时发生。等编码结束再排队释放，绝不在读取像素时关闭 ImageReader。
        if (job == null) releaseReader() else job.invokeOnCompletion { releaseReader() }
    }

    private fun releaseReader() {
        handler.post {
            try {
                pending = null
                cached?.recycle()
                cached = null
                runCatching { reader.setOnImageAvailableListener(null, null) }
                runCatching { reader.close() }
            } finally {
                thread.quitSafely()
            }
        }
    }
}
