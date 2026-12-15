package com.jack.ai.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.MimeTypeMap
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.coroutines.resume

/**
 * 写网页时让 Kavi 自己打开看一眼（check_page）：在看不见的 WebView 里打开文件夹里的网页，
 * 收集控制台的报错和输出、没加载上的文件；可以跑一段测试脚本（点按钮、填输入框、读结果）；最后按手机屏幕截一张图。
 * 文件夹里的文件从 https://page.jack.local/ 读（页面里的相对路径照常能用），别的网址（CDN 上的库）照常联网。
 */
object PageCheck {
    const val HOST = "page.jack.local"
    /** 按手机屏幕的大小排版（CSS 像素）。 */
    private const val CSS_W = 412
    private const val CSS_H = 860
    private const val MAX_LOG = 60

    class Result(val log: List<String>, val failed: List<String>, val info: String, val scriptResult: String?, val shot: String?, val blank: Boolean,
        val visual: StudioVisualResult? = null, val visualError: String? = null)

    /** 文件夹里的相对路径对应的文件；跑到文件夹外面的不给。 */
    internal fun resolve(dir: File, path: String): File? {
        val root = dir.canonicalFile
        val f = File(root, path.removePrefix("/").ifEmpty { "index.html" }).canonicalFile
        return f.takeIf { it.path.startsWith(root.path + File.separator) && it.isFile }
    }

    /** 测试脚本包一层：可以 await，返回值转成 JSON 存起来，出错记下错误。 */
    internal fun wrap(script: String): String =
        "window.__jackCheck=undefined;(async()=>{try{const v=await (async()=>{\n$script\n})();" +
            "window.__jackCheck=JSON.stringify({ok:v===undefined?null:v})}catch(e){window.__jackCheck=JSON.stringify({error:String(e&&e.stack||e)})}})();"

    private val studioRenderer = Mutex()

    internal suspend fun runStudio(ctx: Context, dir: File, page: File, script: String, options: StudioVisualOptions?): Result =
        if (options == null) runPage(ctx, dir, page, script, 800, 1, 500, true, null)
        else studioRenderer.withLock {
            runPage(ctx, dir, page, script, options.waitMs, options.frames, options.intervalMs, true, options)
        }

    /** 兼容 check_page 的拼图结果。 */
    suspend fun run(ctx: Context, dir: File, page: File, script: String?, waitMs: Long = 1500, frames: Int = 1, intervalMs: Long = 500, trial: Boolean = false): Result =
        runPage(ctx, dir, page, script, waitMs, frames, intervalMs, trial, null)

    @SuppressLint("SetJavaScriptEnabled")
    /** [frames] 张截图、每隔 [intervalMs] 拍一张（看动画、游戏到底动没动），并排拼成一张。 */
    private suspend fun runPage(ctx: Context, dir: File, page: File, script: String?, waitMs: Long, frames: Int, intervalMs: Long, trial: Boolean, options: StudioVisualOptions?): Result = withContext(Dispatchers.Main) {
        val log = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val loaded = CompletableDeferred<Unit>()
        val landscape = options?.landscape == true
        val cssW = if (landscape) CSS_H else CSS_W
        val cssH = if (landscape) CSS_W else CSS_H
        // 测试视口采用固定 DPR，便于复现；不冒充真机试用的 DPR。
        val pxW = if (options != null) cssW * 2 else (cssW * ctx.resources.displayMetrics.density.coerceAtLeast(1f)).toInt()
        val pxH = if (options != null) cssH * 2 else (cssH * ctx.resources.displayMetrics.density.coerceAtLeast(1f)).toInt()
        val host = if (trial) "a-${dir.parentFile!!.name}.jack.local" else HOST
        val records = if (trial) AppRecords(File(dir.parentFile, "records.db")) else null
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val api = if (trial) AppBridge(page, {}, { message ->
            main.post { if (log.size < MAX_LOG) log += "[error] ${message.take(500)}" }
        }) else null
        var surface: StudioRenderSurface? = null
        var webView: WebView? = null
        var rendererGone = false
        try {
            if (options != null) surface = StudioRenderSurface(ctx.applicationContext, pxW, pxH, 320)
            val w = (surface?.webView() ?: WebView(ctx.applicationContext)).also { webView = it }
            if (trial) {
                w.addJavascriptInterface(api!!, "JackBridge")
                w.addJavascriptInterface(records!!, "AppRecords")
            }
            suspend fun js(code: String): String = suspendCancellableCoroutine { c -> w.evaluateJavascript(code) { if (c.isActive) c.resume(it ?: "null") } }
            fun str(raw: String) = runCatching { (Json.parseToJsonElement(raw) as? JsonPrimitive)?.content }.getOrNull().orEmpty()
            w.settings.javaScriptEnabled = true
            w.settings.domStorageEnabled = true
            w.settings.allowFileAccess = false
            w.settings.allowContentAccess = false
            w.settings.useWideViewPort = true
            w.setBackgroundColor(Color.WHITE)
            w.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                    if (log.size < MAX_LOG) {
                        val where = (if (trial) StudioDiagnostics.resource(m.sourceId()) else m.sourceId()).substringAfterLast('/').takeIf { it.isNotBlank() }?.let { " ($it:${m.lineNumber()})" }.orEmpty()
                        log += "[${m.messageLevel().name.lowercase()}] ${m.message().take(500)}$where"
                    }
                    return true
                }
            }
            val root = dir.canonicalFile
            w.webViewClient = object : WebViewClient() {
                // 网页进程没了（崩溃或内存紧被收回，和 Kavi 浏览器共用一个进程）：丢掉这个网页窗口，不接住的话整个 App 会被系统关掉
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    rendererGone = true
                    loaded.complete(Unit)
                    return view.dropAfterRendererGone()
                }
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val url = request.url
                    if (url.scheme != "https" || url.host != host || (trial && url.path.orEmpty().split('/').any { it.startsWith(".") })) {
                        if (!trial || url.scheme in setOf("blob", "data")) return null
                        return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", null, "".byteInputStream())
                    }
                    val f = resolve(root, url.path.orEmpty())
                        ?: return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, "".byteInputStream())
                    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase())
                        ?: when (f.extension.lowercase()) { "js", "mjs" -> "application/javascript"; "json" -> "application/json"; else -> "application/octet-stream" }
                    return WebResourceResponse(mime, "utf-8", f.inputStream())
                }
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (failed.size < 20) failed += "${if (trial) StudioDiagnostics.resource(request.url.toString()) else request.url}：${error.description}"
                }
                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, resp: WebResourceResponse) {
                    if (failed.size < 20) failed += "${if (trial) StudioDiagnostics.resource(request.url.toString()) else request.url}：HTTP ${resp.statusCode}"
                }
                override fun onPageFinished(view: WebView, url: String) { loaded.complete(Unit) }
                // 页面里点链接跳去别处：不跟
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                    request.url.host != host || (trial && (request.url.scheme != "https" || request.url.fragment == null))
            }
            w.measure(View.MeasureSpec.makeMeasureSpec(pxW, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(pxH, View.MeasureSpec.EXACTLY))
            w.layout(0, 0, pxW, pxH)
            surface?.show(w)
            if (trial) {
                val html = withContext(Dispatchers.IO) { runtimePage(ctx, page, true, false, diagnostics = true) }
                w.loadDataWithBaseURL("https://$host/", html, "text/html", "utf-8", null)
            } else w.loadUrl("https://$HOST/" + page.relativeTo(root).path.replace(File.separatorChar, '/'))
            if (withTimeoutOrNull(20_000) { loaded.await() } == null) log += "[warning] 20 秒还没加载完，按现在的样子检查"
            check(!rendererGone) { "工作室网页渲染进程已退出" }
            if (trial) withTimeoutOrNull(1200) { js(StudioDiagnostics.start) }
            delay(waitMs.coerceIn(0, 10_000))
            check(!rendererGone) { "工作室网页渲染进程已退出" }
            var scriptResult: String? = null
            if (!script.isNullOrBlank()) {
                scriptResult = withTimeoutOrNull(15_000) {
                    js(wrap(script))
                    var r = ""
                    while (r.isEmpty()) { delay(100); r = str(js("window.__jackCheck||''")) }
                    r
                } ?: "{\"error\":\"测试脚本 15 秒没跑完\"}"
                delay(400)
            }
            check(!rendererGone) { "工作室网页渲染进程已退出" }
            val info = str(withTimeoutOrNull(3000) { js("JSON.stringify({title:document.title,width:document.documentElement.scrollWidth,height:document.documentElement.scrollHeight,text:(document.body&&document.body.innerText||'').length})") } ?: "null")
                .let { runCatching { Json.parseToJsonElement(it) as JsonObject }.getOrNull() }
                ?.let { o -> fun v(k: String) = (o[k] as? JsonPrimitive)?.content.orEmpty()
                    "标题「${v("title")}」，页面 ${v("width")}×${v("height")}（目标屏幕宽 $cssW），正文 ${v("text")} 字" + if ((v("width").toIntOrNull() ?: 0) > cssW + 4) "；比屏幕宽，会出现横向滚动" else "" }
                .orEmpty()
            if (trial) {
                val renderer = surface
                val images = mutableListOf<String>()
                val actual = mutableListOf<Long>()
                val error = if (options != null && renderer != null) try {
                    suspend fun viewport(): org.json.JSONArray {
                        val raw = str(withTimeoutOrNull(1500) {
                            js("JSON.stringify([(window.visualViewport&&visualViewport.width)||innerWidth,(window.visualViewport&&visualViewport.height)||innerHeight])")
                        } ?: "null")
                        return org.json.JSONArray(raw)
                    }
                    val start = SystemClock.elapsedRealtime()
                    repeat(options.frames) { k ->
                        if (k > 0) delay((start + k * options.intervalMs - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                        check(!rendererGone) { "工作室网页渲染进程已退出" }
                        val dims = if (options.region != null) viewport() else null
                        images += renderer.capture(w, options.region, dims?.getDouble(0) ?: 0.0, dims?.getDouble(1) ?: 0.0)
                        actual += SystemClock.elapsedRealtime() - start
                    }
                    null
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    e.message ?: "无法取得测试渲染帧"
                } else null
                val d = StudioDiagnostics.parse(if (rendererGone) "null" else withTimeoutOrNull(1500) { js(StudioDiagnostics.read) } ?: "null")
                val visual = images.takeIf { error == null && it.isNotEmpty() }?.let {
                    StudioVisualResult(it.toList(), "隔离自动测试 · ${if (landscape) "横屏" else "竖屏"} · 帧回读完成时间 +${actual.joinToString(" / +")} ms")
                }
                return@withContext Result(
                    log + d.errors.map { "[error] $it" }, (failed + d.failed).distinct(),
                    listOf(info, d.summary).filter { it.isNotBlank() }.joinToString("\n"),
                    scriptResult, null, false, visual, error,
                )
            }
            val count = frames.coerceIn(1, 4)
            // 一张就 540 宽；几张并排时每张窄一些，拼起来不至于太大
            val tw = if (count == 1) 540 else 300
            val th = (tw.toFloat() * pxH / pxW).toInt()
            val shots = mutableListOf<Bitmap>()
            var blank = true
            repeat(count) { k ->
                if (k > 0) delay(intervalMs.coerceIn(100, 3000))
                val bmp = Bitmap.createBitmap(pxW, pxH, Bitmap.Config.ARGB_8888)
                w.draw(Canvas(bmp))
                if (IntArray(9) { i -> bmp.getPixel(pxW * (i % 3 + 1) / 4, pxH * (i / 3 + 1) / 4) }.distinct().size > 1) blank = false
                shots += Bitmap.createScaledBitmap(bmp, tw, th, true).also { if (it != bmp) bmp.recycle() }
            }
            val sheet = if (count == 1) shots[0] else {
                val gap = 10
                Bitmap.createBitmap(count * tw + (count + 1) * gap, th + 2 * gap, Bitmap.Config.ARGB_8888).also { out ->
                    val c = Canvas(out)
                    c.drawColor(Color.rgb(120, 120, 120))
                    val tagBg = android.graphics.Paint().apply { color = Color.rgb(230, 40, 40) }
                    val tag = android.graphics.Paint().apply { color = Color.WHITE; textSize = 24f; isAntiAlias = true; isFakeBoldText = true }
                    shots.forEachIndexed { i, b ->
                        val x = gap + i * (tw + gap)
                        c.drawBitmap(b, x.toFloat(), gap.toFloat(), null)
                        c.drawRect(x.toFloat(), gap.toFloat(), x + 34f, gap + 32f, tagBg)
                        c.drawText("${i + 1}", x + 10f, gap + 25f, tag)
                    }
                    shots.forEach { it.recycle() }
                }
            }
            val bytes = ByteArrayOutputStream().also { sheet.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
            sheet.recycle()
            Result(log, failed, info, scriptResult, "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP), blank)
        } finally {
            api?.close()
            records?.close()
            surface?.close()
            if (!rendererGone) webView?.let {
                (it.parent as? android.view.ViewGroup)?.removeView(it)
                it.stopLoading()
                it.destroy()
            }
        }
    }
}
