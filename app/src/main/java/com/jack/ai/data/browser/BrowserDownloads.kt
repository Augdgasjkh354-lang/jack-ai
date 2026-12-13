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
        val pausable = request.url.startsWith("http", true)
        /** 拿到的是网页不是文件就停下（Kavi 按网址下载时用）。 */
        var rejectPage = false
    }
    val tasks = mutableStateListOf<Task>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var app: Context
    val active get() = tasks.count { it.state == State.RUNNING || it.state == State.QUEUED }

    fun enqueue(ctx: Context, p: BrowserDownload.Pending, target: (String, String) -> Downloads.Target, progress: (String) -> Unit = {}): Task {
        app = ctx.applicationContext
        val tab = if (p.tab < 0) JackBrowser.tab else JackBrowser.tabs.find { it.id == p.tab }
            ?: throw BrowserDownload.DownloadException("下载来源页已关闭，请重新选择")
        val cookie = if (p.url.startsWith("http", true)) runCatching { JackBrowser.cookiesOf(tab).getCookie(p.url) }.getOrNull() else null
        val task = Task(tab.incognito, cookie, JackBrowser.routeFor(ctx), p.copy(tab = tab.id), target, progress)
        task.control.restart = { scope.launch { task.message = "网站不支持续传，已从头下载" } }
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
        task.control.restart = { scope.launch { task.message = "网站不支持续传，已从头下载" } }
        tasks.add(task)
        pump()
        return task
    }
    fun needsPage(id: Int) = tasks.any { it.request.tab == id && it.request.url.startsWith("blob:", true) && !it.result.isCompleted }

    fun closePrivateTab(id: Int) {
        // 已开始的下载可以完成。暂停的任务失去继续入口时，丢弃未完成的临时文件。
        tasks.filter { it.incognito && it.request.tab == id }.forEach { t ->
            if (t.state == State.PAUSED || t.pauseRequested) cancel(t)
            if (t.result.isCompleted) tasks.remove(t)
        }
    }

    private fun pump() {
        BrowserQueue.starts(tasks.map { it.state }).forEach { index ->
            val t = tasks[index]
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
                    t.saved = saved; t.state = State.COMPLETE; t.result.complete(saved)
                    if (JackBrowser.userViewing && t.request.byUser) JackBrowser.tabs.find { it.id == t.request.tab }?.saved = saved
                } catch (e: Exception) {
                    when {
                        t.cancelled -> {
                            withContext(NonCancellable + Dispatchers.IO) { t.destination?.sink?.discard() }
                            t.state = State.CANCELLED
                            t.result.completeExceptionally(BrowserDownload.DownloadException("下载已取消"))
                        }
                        t.pauseRequested && e is BrowserDownload.Interrupted -> t.state = State.PAUSED
                        else -> {
                            t.state = State.FAILED; t.message = e.message ?: "下载失败"
                            t.result.completeExceptionally(e)
                            t.destination = null; t.control.offset = 0; t.control.validator = null
                        }
                    }
                } finally {
                    t.job = null
                    if (t.incognito && t.result.isCompleted && JackBrowser.tabs.none { it.id == t.request.tab }) tasks.remove(t)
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
            if (t.pausable) t.state = State.PAUSED
            else {
                t.state = State.FAILED
                t.result.completeExceptionally(BrowserDownload.DownloadException(reason))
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
        if (t.state == State.RUNNING) { t.pauseRequested = true; t.control.interrupt() }
        else { t.state = BrowserQueue.pause(t.state); pump() }
    }
    fun resume(t: Task) {
        if (t.job != null || t.state != State.PAUSED) return
        t.message = ""
        t.state = BrowserQueue.resume(t.state); pump()
    }
    fun cancel(t: Task) {
        if (t.state == State.COMPLETE || t.state == State.CANCELLED) return
        t.cancelled = true
        if (t.job != null) { t.control.interrupt(); if (!t.pausable) t.job?.cancel() }
        else {
            scope.launch(Dispatchers.IO) { t.destination?.sink?.discard() }
            t.state = State.CANCELLED
            t.result.completeExceptionally(BrowserDownload.DownloadException("下载已取消"))
            pump()
        }
    }
}
