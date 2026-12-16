package com.jack.ai.data.browser

import android.content.Context
import androidx.compose.runtime.*
import com.jack.ai.BrowserDownloadService
import com.jack.ai.api.BrowserDownload
import com.jack.ai.api.BrowserQueue
import com.jack.ai.api.BrowserQueue.State
import com.jack.ai.ui.JackBrowser
import kotlinx.coroutines.*
import com.jack.ai.data.Downloads
import com.jack.ai.data.background.BackgroundBlock
import com.jack.ai.ui.routeFor
import com.jack.ai.ui.storeDirect

/** 浏览器和 Kavi 共用的下载队列，页面离开后继续工作。 */
object BrowserDownloads {
    class Task(val incognito: Boolean, val cookie: String?, val route: String, val request: BrowserDownload.Pending, val target: (String, String) -> Downloads.Target, val progress: (String) -> Unit) {
        val id = java.util.UUID.randomUUID().toString()
        var state by mutableStateOf(State.QUEUED)
        var got by mutableLongStateOf(0)
        var total by mutableLongStateOf(request.size)
        var speed by mutableLongStateOf(0)
        var message by mutableStateOf("")
        var saved by mutableStateOf<Downloads.Saved?>(null)
        val result = CompletableDeferred<Downloads.Saved>()
        val control = BrowserDownload.Control()
        var destination: Downloads.Target? = null
        var job: Job? = null
        var pauseRequested = false
        var cancelled = false
        internal var tabClosed = false
        val pausable = request.url.startsWith("http", true)
        /** 拿到的是网页不是文件就停下（Kavi 按网址下载时用）。 */
        var rejectPage = false
    }
    // 常驻列表只持有还能运行的任务。终态不留请求、Cookie、进度回调或异常对象。
    val tasks = mutableStateListOf<Task>()
    internal class Finished(t: Task) {
        val privateTab = t.request.tab.takeIf { t.incognito }
        val name = (t.saved?.name ?: t.request.name).take(160)
        val uri = t.saved?.uri
        val mime = t.saved?.mime?.take(255)
        val message = t.message
    }
    private const val RECENT_LIMIT = 48
    private const val RESTARTED = "网站不支持续传，已从头下载"
    private val recent = mutableStateListOf<Finished>()
    internal val failedCount get() = recent.count { it.privateTab == null && it.uri == null }
    internal fun finished(privateTab: Int?, includeCompleted: Boolean) =
        recent.filter { it.privateTab == privateTab && (includeCompleted || it.uri == null) }.asReversed()
    internal fun dismiss(item: Finished) { recent.remove(item) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var app: Context
    val active get() = tasks.count { it.state == State.RUNNING || it.state == State.QUEUED }

    fun enqueue(ctx: Context, p: BrowserDownload.Pending, target: (String, String) -> Downloads.Target, progress: (String) -> Unit = {}): Task {
        app = ctx.applicationContext
        val tab = if (p.tab < 0) JackBrowser.tab else JackBrowser.tabs.find { it.id == p.tab }
            ?: throw BrowserDownload.DownloadException("下载来源页已关闭，请重新选择")
        val cookie = if (p.url.startsWith("http", true)) runCatching { JackBrowser.cookiesOf(tab).getCookie(p.url) }.getOrNull() else null
        val task = Task(tab.incognito, cookie, JackBrowser.routeFor(ctx), p.copy(tab = tab.id), target, progress)
        task.control.restart = { scope.launch { task.message = RESTARTED } }
        tasks.add(task)
        pump()
        return task
    }
    /**
     * Kavi 按网址直接下（download_file）：不看浏览器当前标签页，Cookie 和线路由调用方给。
     * 记进下载列表由调用方自己做（这里按「不记」传给 storeDirect，免得记两次）。在主线程调。
     */
    fun enqueueDirect(ctx: Context, p: BrowserDownload.Pending, cookie: String?, route: String,
                      target: (String, String) -> Downloads.Target, progress: (String) -> Unit = {}): Task {
        app = ctx.applicationContext
        val task = Task(false, cookie, route, p, target, progress)
        task.rejectPage = true
        task.control.restart = { scope.launch { task.message = RESTARTED } }
        tasks.add(task)
        pump()
        return task
    }
    fun needsPage(id: Int) = tasks.any { it.request.tab == id && it.request.url.startsWith("blob:", true) && !it.result.isCompleted }

    // 主线程：先移出运行队列，再唤醒等待者，结果仍由调用方在原来的 result 上领取。
    private fun finish(t: Task, saved: Downloads.Saved? = null, error: Exception? = null, blocked: Boolean = false) {
        if (!tasks.remove(t)) return
        t.saved = saved
        t.state = when {
            saved != null -> State.COMPLETE
            error != null -> State.FAILED
            else -> State.CANCELLED
        }
        // 原始异常可能含网址、请求头或临时路径。面板只用固定文案，等待者仍拿到原异常。
        t.message = when {
            error == null -> if (t.message == RESTARTED) RESTARTED else ""
            blocked -> BackgroundBlock.entries.firstOrNull { it.reason == error.message }?.reason ?: "后台下载受限，请打开 Kavi 后重试"
            error is BrowserDownload.PageException -> "这个网址打开是网页，不是文件"
            error is java.net.UnknownHostException -> "找不到下载网站，请检查网络"
            error is java.net.SocketTimeoutException -> "连接下载网站超时"
            error.message?.startsWith("网站拒绝了下载") == true -> "网站拒绝了下载，请检查登录状态"
            error.message?.startsWith("续传") == true -> "无法安全续传，请重新下载"
            else -> "下载失败，请检查网络和存储空间"
        }
        if (!t.tabClosed && t.state != State.CANCELLED) {
            // 普通与无痕分开限额，避免无痕下载挤掉普通记录。完整的下载记录仍由 Downloads.log 管理。
            if (recent.count { (it.privateTab != null) == t.incognito } >= RECENT_LIMIT)
                recent.removeAt(recent.indexOfFirst { (it.privateTab != null) == t.incognito })
            recent.add(Finished(t))
        }
        if (saved != null) t.result.complete(saved)
        else t.result.completeExceptionally(error ?: BrowserDownload.DownloadException("下载已取消"))
    }

    fun closePrivateTab(id: Int) {
        recent.removeAll { it.privateTab == id }
        // 已开始的下载可以完成。暂停的任务失去继续入口时，丢弃未完成的临时文件。
        val closed = tasks.filter { it.incognito && it.request.tab == id }
        closed.forEach { it.tabClosed = true }
        closed.filter { it.state == State.PAUSED || it.pauseRequested }.forEach(::cancel)
    }

    private fun pump() {
        // 主线程立即启动的任务可能同步失败，下一项不能再用移动前的索引。
        BrowserQueue.starts(tasks.map { it.state }).map { tasks[it] }.forEach { t ->
            if (t.state != State.QUEUED) return@forEach
            BrowserDownloadService.backgroundBlock(app, network = t.pausable)?.let { reason ->
                interruptBackground(reason) { it.pausable == t.pausable }
                if (tasks.any { it.state == State.QUEUED }) pump()
                return
            }
            t.state = State.RUNNING
            t.control.interrupted = false
            t.pauseRequested = false
            if (!BrowserDownloadService.start(app) && !BrowserDownloadService.visibleInKavi(app)) {
                interruptBackground("系统未允许启动后台下载，请打开 Kavi 后继续")
                return
            }
            t.job = scope.launch {
                var lastTime = System.currentTimeMillis()
                var lastBytes = t.got
                try {
                    val saved = JackBrowser.storeDirect(t.request, { name, mime ->
                        t.destination ?: t.target(name, mime).also { t.destination = it }
                    }, { text -> t.progress(text) }, t.control, t.incognito || t.rejectPage, t.cookie, t.route, t.rejectPage) { got, total ->
                        val now = System.currentTimeMillis()
                        val speed = (got - lastBytes).coerceAtLeast(0) * 1000 / (now - lastTime).coerceAtLeast(1)
                        lastTime = now; lastBytes = got
                        scope.launch {
                            t.got = got; t.total = total; t.speed = speed
                            BrowserDownloadService.changed()
                        }
                    }
                    finish(t, saved)
                    if (JackBrowser.userViewing && t.request.byUser) JackBrowser.tabs.find { it.id == t.request.tab }?.saved = saved
                } catch (e: Exception) {
                    when {
                        t.cancelled -> {
                            // 切回已取消的主线程协程时仍可能抛 CancellationException。
                            try { withContext(NonCancellable + Dispatchers.IO) { discard(t.destination?.sink) } }
                            finally { finish(t) }
                        }
                        t.pauseRequested && e is BrowserDownload.Interrupted -> t.state = State.PAUSED
                        else -> {
                            t.destination = null; t.control.offset = 0; t.control.validator = null
                            finish(t, error = e)
                        }
                    }
                } finally {
                    t.job = null
                    pump()
                    BrowserDownloadService.changed(transition = true)
                }
            }
        }
    }

    internal fun interruptBackground(reason: String, applies: (Task) -> Boolean = { true }) {
        // 先冻结排队项；中断正在传输的任务时，finally 不会马上提起下一项。
        val live = tasks.filter { applies(it) && (it.state == State.QUEUED || (it.state == State.RUNNING && it.job == null)) }
        for (t in live) {
            t.message = reason
            when {
                t.tabClosed -> discardPending(t)
                t.pausable -> t.state = State.PAUSED
                else -> finish(t, error = BrowserDownload.DownloadException(reason), blocked = true)
            }
        }
        tasks.filter { it.state == State.RUNNING && applies(it) }.forEach { t ->
            t.message = reason
            if (t.pausable) pause(t) else cancel(t)
        }
        BrowserDownloadService.changed(transition = true)
    }
    fun pause(t: Task) {
        if (!t.pausable) return
        if (t.tabClosed) return cancel(t)
        if (t.state == State.RUNNING) { t.pauseRequested = true; t.control.interrupt() }
        else { t.state = BrowserQueue.pause(t.state); pump() }
    }
    fun resume(t: Task) {
        if (t.job != null || t.state != State.PAUSED) return
        t.message = ""
        t.state = BrowserQueue.resume(t.state); pump()
    }
    private fun discard(sink: BrowserDownload.Sink?) {
        // 临时文件清理失败也不能让取消及等待结果的对话悬空。
        runCatching { sink?.discard() }
    }
    private fun discardPending(t: Task) {
        t.destination?.sink?.let { sink -> scope.launch(Dispatchers.IO) { discard(sink) } }
        finish(t)
    }
    fun cancel(t: Task) {
        if (t.result.isCompleted) return
        t.cancelled = true
        if (t.job != null) { t.control.interrupt(); if (!t.pausable) t.job?.cancel() }
        else {
            discardPending(t)
            pump()
            BrowserDownloadService.changed(transition = true)
        }
    }
}
