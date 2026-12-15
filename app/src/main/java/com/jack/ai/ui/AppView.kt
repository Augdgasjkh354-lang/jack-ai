package com.jack.ai.ui

import com.jack.ai.data.MiniApps
import com.jack.ai.data.AppSnapshot
import kotlinx.coroutines.cancel
import androidx.compose.runtime.*
import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.jack.ai.data.GeneratedFile
import com.jack.ai.data.Verify
import java.io.ByteArrayInputStream
import java.io.File
import com.jack.ai.data.backgroundEndpoint
import com.jack.ai.data.backgroundModelKey
import com.jack.ai.data.endpoint
import com.jack.ai.data.modelChoices
import kotlinx.coroutines.launch
import kotlinx.serialization.json.put

/** 手指正按在小工具的网页上：这时横着划是在拖滑块，不是要开侧边栏。 */
object AppTouch {
    @Volatile var active = false
}

/** 小工具存的数据放在对话文件夹的 .appdata 里，跟着文件夹一起备份。 */
private fun dataFile(app: File) = MiniApps.data(app)

/**
 * 网页里能调用的 jack.save / jack.load，以及上报高度和报错。
 * 这些方法在 WebView 的后台线程上被调用，改界面状态要切回主线程。
 */
internal class AppBridge(
    private val app: File,
    private val onHeight: (Int) -> Unit,
    private val onError: (String) -> Unit,
    private val ctx: android.content.Context? = null,
    /** 把一段 JS 放回网页里跑（回 jack.ask 的结果）。 */
    private val eval: (String) -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    /**
     * jack.ask 的上下文：按 seat 分开（牌桌上每个对手一份，互不相通），只往后加（缓存接得上）；
     * 这个 seat 的 system 或模型换了就重来。
     */
    private val snapshot = AppSnapshot(dataFile(app))
    @Volatile var active = true
    fun close() { active = false; snapshot.close(); scope.cancel() }
    private val minds = HashMap<String, Pair<String, com.jack.ai.data.games.GameMind>>()
    private val inFlight = java.util.concurrent.atomic.AtomicInteger()

    /**
     * 网页里的 jack.ask(话, {system, keep}) → 后台模型回一段话。小游戏里 Kavi 当对手、出题、猜词用它。
     * 不开思考、输出限短；同时最多两个在问，再多的直接回「太快了」。用量记在「游戏 · 小游戏」。
     */
    @JavascriptInterface
    fun ask(id: String, prompt: String, opts: String) {
        if (!active) return done(id, false, "页面已暂停")
        val c = ctx ?: return done(id, false, "这里不能问 Kavi")
        if (inFlight.incrementAndGet() > 2) { inFlight.decrementAndGet(); return done(id, false, "问得太快了，等上一个回完") }
        scope.launch {
            try {
                val o = runCatching { org.json.JSONObject(opts) }.getOrNull() ?: org.json.JSONObject()
                val system = o.optString("system").take(4000).ifBlank { "你在一个手机小游戏里陪用户玩。回答简短，照游戏要的格式回。" }
                val keep = o.optBoolean("keep", true)
                val max = o.optInt("max", 300).coerceIn(16, 800)
                val settings = com.jack.ai.data.Store(c).loadSettings()
                // 指定了模型（设置里能用的那些）就用它，不带主模型的备用；没指定用后台模型
                val model = o.optString("model")
                val ep = (if (model.isNotBlank() && settings.modelChoices().any { it.key == model })
                    settings.endpoint(model)?.takeIf { it.apiKey.isNotBlank() }?.copy(fallbacks = emptyList()) else null)
                    ?: settings.backgroundEndpoint()
                    ?: return@launch done(id, false, "还没设置能用的模型")
                val label = "游戏 · " + app.nameWithoutExtension
                val seat = o.optString("seat")
                val m = if (!keep) null else synchronized(minds) {
                    val sig = system + "\u0000" + ep.key
                    minds[seat]?.takeIf { it.first == sig }?.second
                        ?: com.jack.ai.data.games.GameMind(c, ep, system, label, maxTurns = 60).also { minds[seat] = sig to it }
                }
                // 上下文太长要整段换新时，游戏给的前情（对各人的了解、最近的亮牌），换新后接着用，不至于全忘
                val recap = o.optString("recap").take(3000)
                val text = if (m != null) m.ask(prompt.take(6000), maxTokens = max, json = o.optBoolean("json", false), recap = { recap })
                else com.jack.ai.api.DeepSeekClient(com.jack.ai.data.Store(c).usage(label)).complete(ep,
                    listOf(kotlinx.serialization.json.buildJsonObject { put("role", "system"); put("content", system) },
                        kotlinx.serialization.json.buildJsonObject { put("role", "user"); put("content", prompt.take(6000)) }),
                    maxTokens = max, jsonMode = o.optBoolean("json", false))
                done(id, true, text.trim())
            } catch (e: Exception) {
                done(id, false, e.message ?: "出错了")
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

    /** 网页里的 jack.models()：设置里能用的模型（给游戏挑对手用的模型），def 是后台模型。 */
    @JavascriptInterface
    fun models(): String {
        val c = ctx ?: return "{\"list\":[],\"def\":\"\"}"
        val s = com.jack.ai.data.Store(c).loadSettings()
        val list = org.json.JSONArray()
        s.modelChoices().forEach { m -> list.put(org.json.JSONObject().put("key", m.key).put("label", m.label).put("provider", m.group)) }
        return org.json.JSONObject().put("list", list).put("def", s.backgroundModelKey().orEmpty()).toString()
    }

    private fun done(id: String, ok: Boolean, text: String) {
        val js = "window.jack&&jack._done(${org.json.JSONObject.quote(id)},$ok,${org.json.JSONObject.quote(text)})"
        main.post { eval(js) }
    }

    @JavascriptInterface
    fun save(json: String): Boolean {
        return runCatching { snapshot.write(json) }.onFailure { error("未保存：" + it.message) }.isSuccess
    }

    @JavascriptInterface
    fun load(): String = runCatching {
        snapshot.read { raw ->
            if (app.parentFile?.parentFile?.parentFile?.name == "miniapps") com.jack.ai.data.AppStudio(app).migrate(raw) else raw
        }
    }.onFailure { error("读不到存档，已暂停写入") }.getOrDefault("")

    @JavascriptInterface
    fun unreadable() {
        snapshot.unreadable()
        error("存档格式有误，已暂停写入")
    }

    @JavascriptInterface
    fun height(px: Int) { main.post { onHeight(px) } }

    @JavascriptInterface
    fun error(message: String) { main.post { onError(message.take(300)) } }
}

/** 放在网页最前面：提供 jack.save / jack.load，报错和内容高度报给 App。 */
private const val SHIM = """<script>
if(window.kaviFull){
  const audio=new Set();
  if(window.AudioContext){
    window.AudioContext=class extends window.AudioContext{
      constructor(...args){super(...args);audio.add(this)}
      close(){audio.delete(this);return super.close()}
    };
  }
  const resumeAudio=new Set();
  const delayed=new Map(), later=window.setTimeout.bind(window), clear=window.clearTimeout.bind(window);
  let paused=false;
  window.setTimeout=function(fn,ms,...args){
    if(typeof fn!=='function')return later(fn,ms,...args);
    const id=later(()=>{if(paused)delayed.set(id,()=>fn(...args));else fn(...args)},ms);
    return id;
  };
  window.clearTimeout=id=>{delayed.delete(id);clear(id)};
  const tick=window.setInterval.bind(window);
  window.setInterval=(fn,ms,...args)=>typeof fn==='function'?tick(()=>{if(!paused)fn(...args)},ms):tick(fn,ms,...args);
  const frame=window.requestAnimationFrame.bind(window);
  window.requestAnimationFrame=fn=>frame(t=>{if(paused)delayed.set('f'+t+delayed.size,()=>frame(fn));else fn(t)});
  addEventListener('kaviPause',()=>{
    paused=true;
    for(const a of audio)if(a.state==='running'){resumeAudio.add(a);a.suspend()}
  });
  addEventListener('kaviResume',()=>{
    paused=false;
    for(const a of resumeAudio)if(a.state==='suspended')a.resume();
    resumeAudio.clear();
    const pending=Array.from(delayed.values());delayed.clear();pending.forEach(fn=>later(fn,0))});
}
window.jack={records:function(op,id,v,n){return JSON.parse(AppRecords.request(op,id||0,v||"",n||0))},save:function(o){try{return JackBridge.save(JSON.stringify(o))}catch(e){JackBridge.error("存档格式不正确");return false}},load:function(){try{var s=JackBridge.load();return s?JSON.parse(s):null}catch(e){JackBridge.unreadable();return null}},
_n:0,_cb:{},ask:function(p,o){return new Promise(function(res,rej){var id='q'+(++jack._n);jack._cb[id]=[res,rej];try{JackBridge.ask(id,String(p),JSON.stringify(o||{}))}catch(e){delete jack._cb[id];rej(e)}})},
models:function(){try{return JSON.parse(JackBridge.models())}catch(e){return {list:[],def:''}}},
_done:function(id,ok,t){var c=jack._cb[id];if(!c)return;delete jack._cb[id];if(ok)c[0](t);else c[1](new Error(t))}};
jack.load();
window.addEventListener('error',function(e){try{JackBridge.error((e.message||'出错了')+(e.lineno?'（第 '+e.lineno+' 行）':''))}catch(_){}});
(function(){if(window.kaviFull)return;var last=0;function h(){try{var v=Math.ceil(document.documentElement.scrollHeight);if(v!==last){last=v;JackBridge.height(v)}}catch(e){}}
window.addEventListener('load',h);setInterval(h,700);})();
</script>"""

/** 把 SHIM 塞进 <head> 开头；没有 head 就放在最前面。没写 viewport 的补一个，不然手机上会按电脑宽度缩小显示。 */
internal fun withShim(html: String, before: String = "", after: String = ""): String {
    val viewport = if (Regex("<meta[^>]+viewport", RegexOption.IGNORE_CASE).containsMatchIn(html)) ""
        else "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
    val at = Regex("<head[^>]*>", RegexOption.IGNORE_CASE).find(html)?.range?.let { it.last + 1 } ?: 0
    // 一次拼好，避免大页面先复制正文，再为注入策略和游戏脚本复制整页。
    return buildString(html.length + viewport.length + before.length + SHIM.length + after.length) {
        append(html, 0, at)
        append(viewport).append(before).append(SHIM).append(after)
        append(html, at, html.length)
    }
}

private const val GAME_SDK = """<meta name="kavi-sdk" content="1">"""

@JvmOverloads
internal fun runtimePage(ctx: android.content.Context, file: File, installed: Boolean, inline: Boolean, diagnostics: Boolean = false): String {
    val html = runCatching { file.readText() }.getOrDefault("<p>小工具文件已被删除</p>")
    val policy = if (installed) """<meta http-equiv="Content-Security-Policy" content="default-src 'self' data: blob:; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; frame-src 'none'; object-src 'none'; form-action 'none'; worker-src blob:">""" else ""
    val flags = if (inline) "" else "<script>window.kaviFull=true</script>"
    val sdk = if (installed && !inline && html.take(4096).contains(GAME_SDK)) {
        val js = ctx.assets.open("games/sdk-v1.js").bufferedReader().use { it.readText() }
        "<script>$js</script>"
    } else ""
    val ai = if (installed && !inline) {
        val js = ctx.assets.open("games/ai-v1.js").bufferedReader().use { it.readText() }
        "<script>$js</script>"
    } else ""
    val probe = if (diagnostics) StudioDiagnostics.script else ""
    return withShim(html, policy + flags + probe, ai + sdk)
}

/** 自动检查和试用按同一视口规则、透明底和资源策略绘制；页面来源、设备接口和存档由各自宿主决定。 */
@SuppressLint("SetJavaScriptEnabled")
internal fun WebView.configureMiniApp(installed: Boolean) {
    settings.javaScriptEnabled = true
    if (installed) {
        settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        settings.useWideViewPort = false // 按容器的 CSS 宽度排版，不启用桌面宽视口
    }
    settings.domStorageEnabled = true
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    settings.setGeolocationEnabled(false)
    settings.mediaPlaybackRequiresUserGesture = true
    setBackgroundColor(android.graphics.Color.TRANSPARENT)
}

internal fun miniAppMime(file: File): String = when (val ext = file.extension.lowercase()) {
    "js", "mjs" -> "text/javascript"
    "css" -> "text/css"
    "wasm" -> "application/wasm"
    "svg" -> "image/svg+xml"
    "json" -> "application/json"
    else -> android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
}

/**
 * 显示一个小工具。inline 时高度跟着网页内容走（最高 maxHeightDp，超出就在里面滚动）；全屏时铺满。
 * 联网只放行几个前端库 CDN；点外部链接用浏览器打开；不能读手机文件。
 */
@SuppressLint("ClickableViewAccessibility")
@Composable
fun AppWebView(
    file: File, modifier: Modifier = Modifier, inline: Boolean = true, maxHeightDp: Int = 560,
    paused: Boolean = false, onReady: () -> Unit = {},
    onTrialView: ((Pair<WebView, List<String>>?) -> Unit)? = null, onError: (String) -> Unit = {},
) {
    var heightPx by remember(file.path) { mutableIntStateOf(0) }
    val context = LocalContext.current
    val installed = MiniApps.installed(context, file)
    val trialView = onTrialView?.takeIf { !inline && MiniApps.preview(context, file) }
    val source = remember(file) { if (installed) com.jack.ai.data.AppStudio(file).source() else file }
    val dir = source.parentFile!!
    val home = file.parentFile!!.parentFile!!
    val base = if (installed) "https://a-${home.name}.jack.local/" else "https://app.jack.local/"
    val page by produceState<String?>(null, file, inline) {
        if (installed && !source.isFile) {
            onError("这个版本缺少入口，请关闭后在应用工作室恢复历史版本")
            return@produceState
        }
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runtimePage(context, source, installed, inline, diagnostics = trialView != null)
        }
    }
    val content = page ?: return
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var canBack by remember { mutableStateOf(false) }
    var browser by remember { mutableStateOf<WebView?>(null) }
    var bridge by remember { mutableStateOf<AppBridge?>(null) }
    var aiBridge by remember { mutableStateOf<StudioAiBridge?>(null) }
    val records = remember(file) { if (installed) AppRecords(File(home, "records.db")) else null }
    var device by remember { mutableStateOf<GameDevice?>(null) }
    val registered = device
    DisposableEffect(registered) {
        if (registered != null) context.applicationContext.registerComponentCallbacks(registered)
        onDispose { if (registered != null) context.applicationContext.unregisterComponentCallbacks(registered) }
    }
    var background by remember { mutableStateOf(false) }
    LaunchedEffect(paused, background, browser) {
        val web = browser ?: return@LaunchedEffect
        bridge?.active = !paused && !background
        if (paused || background) {
            aiBridge?.reset()
            web.evaluateJavascript("window.dispatchEvent(new Event('kaviPause'));document.querySelectorAll('audio,video').forEach(m=>m.pause())", null)
            web.onPause()
        } else {
            web.onResume()
            web.evaluateJavascript("window.dispatchEvent(new Event('kaviResume'))", null)
        }
    }
    DisposableEffect(owner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> background = true
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> background = false
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); aiBridge?.close(); bridge?.close(); records?.close() }
    }
    androidx.activity.compose.BackHandler(enabled = !inline && canBack) { browser?.goBack() }
    // 网页报的是 CSS 像素，加了 viewport 之后它就等于 dp
    val sized = if (inline) modifier.fillMaxWidth().height(heightPx.toFloat().coerceIn(160f, maxHeightDp.toFloat()).dp)
    else modifier.fillMaxSize()
    AndroidView(
        modifier = sized,
        factory = { ctx ->
            WebView(ctx).apply {
                configureMiniApp(installed)
                val web = this
                browser = web
                if (installed && content.contains(GAME_SDK)) {
                    val native = GameDevice(web, MiniApps.originalWind(file))
                    device = native
                    addJavascriptInterface(native, "KaviDevice")
                }
                records?.let { addJavascriptInterface(it, "AppRecords") }
                val api = AppBridge(file, { heightPx = it }, onError,
                    // 只有内置原版能继续用旧小游戏接口。工作室正式版和试用不能绕过逐次授权及预算。
                    if (installed && (MiniApps.preview(ctx, file) || !MiniApps.originalWind(file))) null else ctx.applicationContext
                ) { js -> if (browser === web) web.evaluateJavascript(js, null) }
                bridge = api
                addJavascriptInterface(api, "JackBridge")
                val modelBridge = if (installed && !inline && !MiniApps.preview(ctx, file)) {
                    StudioAiBridge.install(web, base.trimEnd('/'), home.name, MiniApps.title(file)) {
                        browser === web && web.isAttachedToWindow && api.active &&
                            owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                    }
                } else null
                aiBridge = modelBridge
                web.tag = modelBridge
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                        if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) onError("${m.message()}（第 ${m.lineNumber()} 行）".take(300))
                        return true
                    }
                }
                webViewClient = object : WebViewClient() {
                    private val failures = if (trialView != null) mutableListOf<String>() else null
                    private fun failure(request: WebResourceRequest, reason: String) {
                        if (failures != null && failures.size < 8) {
                            failures += "资源$reason：" + StudioDiagnostics.resource(request.url.toString())
                        }
                    }
                    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                        failure(request, " HTTP ${response.statusCode}")
                    }
                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                        failure(request, "错误 ${error.errorCode}")
                        super.onReceivedError(view, request, error)
                    }
                    // 网页进程没了（崩溃或内存紧被收回，和 Kavi 浏览器共用一个进程）：丢掉这个网页窗口，不接住的话整个 App 会被系统关掉
                    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                        trialView?.invoke(null)
                        browser = null
                        device = null
                        modelBridge?.close()
                        api.close()
                        onError("页面已被系统回收，请重新打开")
                        return view.dropAfterRendererGone()
                    }
                    override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                        modelBridge?.reset()
                        failures?.clear()
                        trialView?.invoke(null)
                    }
                    override fun onPageFinished(view: WebView, url: String) {
                        if (view === browser && url.startsWith(base)) trialView?.invoke(view to failures.orEmpty())
                        onReady()
                    }
                    override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) { canBack = view.canGoBack() }
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        val url = request.url
                        if (url.scheme == "data" || url.scheme == "blob") return null
                        if (installed && url.toString().startsWith(base)) {
                            val path = url.path.orEmpty().removePrefix("/")
                            val resource = runCatching { File(dir, path).canonicalFile }.getOrNull()
                            if (resource != null && path.split('/').none { it.startsWith(".") } && resource.path.startsWith(dir.canonicalPath + "/") && resource.isFile) {
                                val type = miniAppMime(resource)
                                runCatching { resource.inputStream() }.getOrNull()?.let { return WebResourceResponse(type, null, it) }
                            }
                        }
                        if (!installed && url.scheme == "https" && url.host in Verify.APP_HOSTS) return null
                        // 其余联网一律拦下：小工具不该偷偷往外发数据
                        return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                    }

                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val url = request.url
                        if (url.toString().startsWith(base) && url.fragment != null) return false
                        if (installed) return true
                        if (url.scheme == "http" || url.scheme == "https") Links.open(ctx, url.toString())
                        return true
                    }
                }
                setOnTouchListener { _, e ->
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> AppTouch.active = true
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> AppTouch.active = false
                    }
                    false
                }
                loadDataWithBaseURL(base, content, "text/html", "utf-8", if (trialView != null) base else null)
            }
        },
        onRelease = { web ->
            (web.tag as? StudioAiBridge)?.close()
            if (browser === web) { trialView?.invoke(null); browser = null }
            web.destroy()
        },
    )
}

/** 聊天里的小工具卡片：标题、全屏、分享，下面就是能直接操作的网页；出错时显示错误和「让 Kavi 修」。 */
@Composable
fun AppCard(f: GeneratedFile, onFix: ((String) -> Unit)?) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val file = File(f.path)
    var full by remember { mutableStateOf(false) }
    val origin = rememberAppOrigin()
    var options by remember { mutableStateOf<androidx.core.app.ActivityOptionsCompat?>(null) }
    fun expand() { options = origin?.options(); full = true }
    var error by remember(f.path) { mutableStateOf<String?>(null) }
    // 改过文件或者全屏里用过之后重新加载，显示最新的内容和数据
    var reload by remember { mutableIntStateOf(0) }
    if (!file.exists()) {
        Text("小工具「${f.name}」已被删除", color = colors.outline)
        return
    }
    Surface(
        shape = Radii.m,
        color = colors.surfaceContainerLowest,
        border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
        modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth().onGloballyPositioned { origin?.coordinates = it },
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 14.dp, end = 4.dp)) {
                Text(f.name.removeSuffix(".html"), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                TextButton(onClick = ::expand) { Text("全屏") }
                TextButton(onClick = { shareFile(ctx, f) }) { Text("分享") }
            }
            val game by produceState<Boolean?>(null, f.path, reload) {
                value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { MiniApps.game(file) }.getOrDefault(true) }
            }
            if (game == true) TextButton(onClick = ::expand) { Text("进入游戏 →") }
            if (game == false && !full) key(f.path, file.lastModified(), reload) {
                AppWebView(file, Modifier.padding(horizontal = 4.dp), onError = { error = it })
            }
            error?.let { e ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 14.dp, end = 4.dp)) {
                    Text("出错：$e", Modifier.weight(1f), color = colors.error, style = MaterialTheme.typography.bodySmall,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (onFix != null) TextButton(onClick = {
                        onFix("小工具「${f.name}」运行时出错：$e\n请用 edit_file 修好它的底稿。")
                        error = null
                    }) { Text("让 Kavi 修") }
                }
            }
            Spacer(Modifier.size(6.dp))
        }
    }
    if (full) AppViewerResult(file, options) { full = false; reload++ }
}

/**
 * 全屏用小工具：开一个独立的页面（和放到桌面打开的是同一个），关掉后回调 [onDismiss]。
 * 以前用对话框，新版安卓上对话框窗口量不准高度，德州扑克底部的操作栏总被挡住一截。
 */
@Composable
fun AppViewer(file: File, onDismiss: () -> Unit) {
    AppViewerResult(file) { onDismiss() }
}

@Composable
internal fun AppViewerResult(file: File, options: androidx.core.app.ActivityOptionsCompat? = null, onDismiss: (Boolean) -> Unit) {
    val ctx = LocalContext.current
    val dismiss by androidx.compose.runtime.rememberUpdatedState(onDismiss)
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) { dismiss(it.resultCode == android.app.Activity.RESULT_OK) }
    androidx.compose.runtime.LaunchedEffect(file.absolutePath) {
        runCatching { launcher.launch(MiniAppActivity.viewIntent(ctx, file), options) }.onFailure { dismiss(false) }
    }
}
