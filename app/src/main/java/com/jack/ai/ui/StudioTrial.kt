package com.jack.ai.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.webkit.WebView
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jack.ai.data.AppStudio
import com.jack.ai.data.MiniApps
import kotlinx.coroutines.*
import java.io.File
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/** 工具只能领取用户确认过的一帧；不会持有 WebView，也不能操控试用页。 */
internal object StudioTrial {
    private const val TTL = 5 * 60_000L
    class Session(val app: AppStudio, val revision: String, val page: File, val conversation: String)
    private class Grant(val owner: Session, val shot: StudioVisualResult, val expires: Long)
    private var active: Session? = null
    private var grant: Grant? = null
    private var pending by mutableStateOf<File?>(null)

    @Synchronized fun open(ctx: Context, studio: AppStudio, token: String, page: File) {
        clear()
        active = null
        if (!MiniApps.preview(ctx, page) || page.name != studio.entry.name || token != studio.revision) return
        val conversation = runCatching { studio.chat.readText() }.getOrNull().orEmpty()
        if (conversation.isNotBlank()) active = Session(studio, token, page, conversation)
    }

    @Synchronized fun session(page: File) = active?.takeIf { it.page == page }

    @Synchronized fun close(page: File) {
        if (active?.page == page) active = null
    }

    private fun clear() {
        grant = null
        pending = null
    }

    @Synchronized fun pendingFor(studio: AppStudio) = pending == studio.entry && SystemClock.elapsedRealtime() < (grant?.expires ?: 0)

    @Synchronized fun revoke(studio: AppStudio) {
        if (pending == studio.entry) clear()
    }

    @Synchronized fun clearIfChanged(studio: AppStudio) {
        if (pending == studio.entry && grant?.owner?.revision != studio.revision) clear()
    }

    fun current(ctx: Context, owner: Session) =
        AppStudio.bound(ctx, owner.conversation)?.entry == owner.app.entry && owner.app.revision == owner.revision

    @Synchronized fun approve(owner: Session, frame: StudioVisualResult) {
        check(active === owner) { "试用已结束，请重新截图" }
        active = null
        pending = owner.app.entry
        grant = Grant(owner, frame, SystemClock.elapsedRealtime() + TTL)
        // 定时器只引用会话身份，提前领取或撤销时不会继续持有图片。
        Handler(Looper.getMainLooper()).postDelayed({
            synchronized(this) { if (grant?.owner === owner) clear() }
        }, TTL)
    }

    fun take(ctx: Context, studio: AppStudio, conversation: String): StudioVisualResult {
        val p = synchronized(this) {
            grant?.takeIf { it.owner.app.entry == studio.entry && it.owner.conversation == conversation }
        } ?: error("没有已授权的试用截图，请在此应用的「试用草稿」中点「截图给 AI」并确认")
        val valid = current(ctx, p.owner)
        return synchronized(this) {
            check(grant === p) { "截图已撤销、过期或已领取" }
            clear()
            check(valid && SystemClock.elapsedRealtime() < p.expires) { "截图已过期，或草稿、开发对话已改变，请重新截图" }
            p.shot
        }
    }
}

/** 只记录当前 WebView 自身的绘制指令；不读取 Activity 窗口、工具栏、弹窗或系统屏幕。 */
@Composable
internal fun StudioTrialButton(session: StudioTrial.Session, web: WebView, failures: List<String>, finish: () -> Unit) {
    val ctx = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val graphics = LocalGraphicsContext.current
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val background = MaterialTheme.colorScheme.background
    val scope = rememberCoroutineScope()
    var task by remember { mutableStateOf<Job?>(null) }
    var preview by remember { mutableStateOf<Pair<Bitmap, StudioVisualResult>?>(null) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) { task?.cancel(); preview = null }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    fun run(block: suspend () -> Unit) {
        if (task != null) return
        task = scope.launch(Dispatchers.Main) {
            try {
                check(withContext(Dispatchers.IO) { StudioTrial.current(ctx, session) } &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && StudioTrial.session(session.page) === session) {
                    "草稿、试用或开发对话已改变，请重新打开"
                }
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                preview = null
                Toast.makeText(ctx, e.message ?: "未能截取试用画面", Toast.LENGTH_LONG).show()
            } finally { task = null }
        }
    }

    fun checkView() {
        val base = "https://a-${session.page.parentFile!!.parentFile!!.name}.jack.local/"
        check(web.isAttachedToWindow && web.isShown && web.hasWindowFocus() &&
            web.width > 0 && web.height > 0 && web.url?.startsWith(base) == true) { "试用页不可见或已切换，未截图" }
    }
    suspend fun js(code: String) = suspendCancellableCoroutine<String> { c ->
        web.evaluateJavascript(code) { if (c.isActive) c.resume(it ?: "null") }
    }

    TextButton(busy = task != null, onClick = {
        run {
            checkView()
            withTimeoutOrNull(4_000) {
                js(StudioDiagnostics.start)
                delay(300)
                checkView()
                suspendCancellableCoroutine<Unit> { c ->
                    web.postVisualStateCallback(0L, object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) { if (c.isActive) c.resume(Unit) }
                    })
                    web.invalidate()
                }
            } ?: error("试用页面没有响应，未截图")
            checkView()
            val w = web.width
            val h = web.height
            val scale = (1024f / maxOf(w, h)).coerceAtMost(1f)
            val size = IntSize((w * scale).roundToInt().coerceAtLeast(1), (h * scale).roundToInt().coerceAtLeast(1))
            fun drawPage(canvas: Canvas) {
                canvas.drawColor(background.toArgb())
                canvas.scale(scale, scale)
                canvas.translate(-web.scrollX.toFloat(), -web.scrollY.toFloat())
                web.draw(canvas)
            }
            val hardware = if (web.isHardwareAccelerated) {
                val layer = graphics.createGraphicsLayer()
                try {
                    layer.record(density, direction, size) {
                        drawIntoCanvas { drawPage(it.nativeCanvas) }
                    }
                    withTimeoutOrNull(3_000) { layer.toImageBitmap().asAndroidBitmap() } ?: error("无法读取试用画面")
                } catch (_: IllegalArgumentException) {
                    // 有些系统的窗口支持硬件加速，但图层回读画布不支持 RenderNode。
                    null
                } finally { graphics.releaseGraphicsLayer(layer) }
            } else null
            val bitmap = hardware ?: Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888).also {
                try { drawPage(Canvas(it)) } catch (e: Exception) { it.recycle(); throw e }
            }
            val shot = try {
                // 截取后再创建探测用 WebGL 上下文，避免影响当前帧。
                checkView()
                val d = StudioDiagnostics.parse(withTimeoutOrNull(2_000) { js(StudioDiagnostics.read) })
                val info = buildString {
                    appendLine("用户授权的试用 WebView 单帧（视图 ${w}×${h}px），不是自动检查结果。")
                    if (hardware == null) appendLine("软件绘制，WebGL 等硬件内容可能不完整，请以试用页为准。")
                    appendLine(d.summary)
                    (d.errors + d.failed + failures).distinct().take(12).forEach { appendLine(it) }
                }
                withContext(Dispatchers.Default) {
                    val url = encodeStudioFrame(bitmap, null, w.toDouble(), h.toDouble())
                    val data = Base64.decode(url.substringAfter(','), Base64.DEFAULT)
                    checkNotNull(BitmapFactory.decodeByteArray(data, 0, data.size)) to StudioVisualResult(listOf(url), info)
                }
            } finally { bitmap.recycle() }
            checkView()
            preview = shot
        }
    }) { Text("截图给 AI") }

    preview?.let { (image, result) ->
        fun cancel() { task?.cancel(); preview = null }
        AlertDialog(
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            onDismissRequest = ::cancel,
            title = { Text("允许开发对话查看这张图？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("以下画面可能包含你输入的内容。确认后退出试用，仅本应用的开发对话能在 5 分钟内领取这份截图和诊断一次。发送前还会请你确认接收模型。")
                    Image(image.asImageBitmap(), "将交给模型的试用画面", Modifier.fillMaxWidth().heightIn(max = 260.dp))
                    Text(result.info, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(busy = task != null, onClick = {
                run {
                    StudioTrial.approve(session, result)
                    preview = null
                    finish()
                }
            }) { Text("授权一次") } },
            dismissButton = { TextButton(onClick = ::cancel) { Text("取消") } },
        )
    }
}
