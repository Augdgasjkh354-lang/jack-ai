package com.jack.ai.api

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class BrowserDownloadTest {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val seen = mutableListOf<Map<String, String>>()
    private var body = ByteArray(300_000) { (it % 251).toByte() }
    private var dropFirst = false
    /** 服务器支不支持断点续传（认不认 Range）。 */
    private var ranges = false
    @Volatile private var fault = ""
    private var type = "application/octet-stream"

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                s.use { sock ->
                    val input = sock.getInputStream().buffered()
                    val headers = mutableMapOf<String, String>()
                    fun line(): String { val b = ByteArrayOutputStream(); while (true) { val c = input.read(); if (c < 0 || c == '\n'.code) break; if (c != '\r'.code) b.write(c) }; return b.toString("UTF-8") }
                    headers["_line"] = line()
                    while (true) { val h = line(); if (h.isEmpty()) break; val i = h.indexOf(':'); headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim() }
                    synchronized(seen) { seen += headers }
                    val out = sock.getOutputStream()
                    val from = if (ranges) headers["range"]?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0 else 0
                    if (fault == "redirect" && from > 0 && headers["_line"]!!.startsWith("GET /file.zip ")) {
                        out.write("HTTP/1.1 302 Found\r\nLocation: /other.zip\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                        return@use
                    }
                    val status = if (from > 0) "206 Partial Content" else "200 OK"
                    val start = if (fault == "offset") from + 1 else from
                    val etag = when {
                        fault == "missing" -> ""
                        fault == "changed" && from > 0 -> "ETag: \"v2\"\r\n"
                        else -> "ETag: \"v1\"\r\n"
                    }
                    val range = if (from > 0) "Content-Range: bytes $start-${body.size - 1}/${body.size}\r\n" else ""
                    out.write("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size - from}\r\n${range}${etag}Connection: close\r\n\r\n".toByteArray())
                    if (dropFirst) { dropFirst = false; out.write(body, from, 1000); out.flush(); return@use }
                    val bytes = if (headers["_line"]!!.startsWith("GET /other.zip ")) ByteArray(body.size) { 42 } else body
                    out.write(bytes, from, bytes.size - from); out.flush()
                }
            }
        }
    }

    @After
    fun stop() { server.close(); Net.setConfig(Net.Config()) }

    private fun pending(path: String = "/file.zip") =
        BrowserDownload.Pending("http://127.0.0.1:${server.localPort}$path", "file.zip", "application/zip", body.size.toLong(), "TestUA", "https://example.com/page")

    @Test
    fun names() {
        assertEquals("报告 2026.pdf", BrowserDownload.nameFor("https://x.com/d?id=1", "attachment; filename*=UTF-8''%E6%8A%A5%E5%91%8A%202026.pdf", null))
        assertEquals("a.zip", BrowserDownload.nameFor("https://x.com/dl", "attachment; filename=\"a.zip\"", null))
        assertEquals("sing-box.tar.gz", BrowserDownload.nameFor("https://github.com/r/releases/download/v1/sing-box.tar.gz?x=1", null, null))
        assertEquals("下载.pdf", BrowserDownload.nameFor("https://x.com/get", null, "application/pdf; charset=binary"))
        // 文件名里的路径分隔符一律换掉，不会写到别的目录
        assertEquals("_etc_passwd", BrowserDownload.nameFor("https://x.com/a", "attachment; filename=\"/etc/passwd\"", null))
        assertTrue(!BrowserDownload.nameFor("https://x.com/a", "attachment; filename=\"../../x\"", null).contains("/"))
    }

    @Test
    fun fetchesWithCookieRefererAndReportsProgress() {
        val out = ByteArrayOutputStream()
        var last = 0L
        val n = BrowserDownload.fetch(pending(), "session=abc", BrowserNet.AUTO, BrowserDownload.HARD_LIMIT, open = { out }, reset = { out.reset() },
            progress = { got, _ -> last = got })
        assertEquals(body.size.toLong(), n)
        assertTrue(out.toByteArray().contentEquals(body))
        assertEquals(body.size.toLong(), last)
        val h = seen.last()
        assertEquals("session=abc", h["cookie"]); assertEquals("TestUA", h["user-agent"]); assertEquals("https://example.com/page", h["referer"])
    }

    @Test
    fun retriesOnceAfterADroppedConnection() {
        dropFirst = true
        val out = ByteArrayOutputStream()
        val n = BrowserDownload.fetch(pending(), null, BrowserNet.AUTO, BrowserDownload.HARD_LIMIT, open = { out }, reset = { out.reset() })
        assertEquals(body.size.toLong(), n)
        assertTrue(out.toByteArray().contentEquals(body))
        assertEquals(2, seen.size)
    }

    /** 存进内存的去处，记下有没有被续写过。 */
    private class Mem : BrowserDownload.Sink {
        val out = ByteArrayOutputStream()
        var appends = 0
        var discarded = false
        override fun open(append: Boolean): java.io.OutputStream { if (append) appends++ else out.reset(); return out }
        override fun discard() { discarded = true }
    }

    @Test
    fun resumesFromWhereItBroke() {
        ranges = true; dropFirst = true
        val m = Mem()
        var named = ""
        val r = BrowserDownload.download(pending().copy(name = ""), null, BrowserNet.AUTO, BrowserDownload.HARD_LIMIT, { n, _ -> named = n; m })
        assertEquals(body.size.toLong(), r.bytes)
        assertTrue(m.out.toByteArray().contentEquals(body))
        assertEquals(1, m.appends)
        // 第二次只要后面的，带着 If-Range 确认文件没换
        assertEquals("bytes=1000-", seen.last()["range"]); assertEquals("\"v1\"", seen.last()["if-range"])
        assertEquals("file.zip", named)
    }

    @Test
    fun refusesMismatchedRangeOrChangedVersionBeforeAppend() {
        body = ByteArray(4096); ranges = true
        for (mode in listOf("offset", "changed")) {
            val m = Mem()
            val before = seen.size
            dropFirst = true; fault = mode
            val failure = runCatching {
                BrowserDownload.download(pending(), null, BrowserNet.AUTO, BrowserDownload.HARD_LIMIT, { _, _ -> m })
            }.exceptionOrNull()
            assertTrue("$mode: $failure", failure is BrowserDownload.DownloadException)
            assertTrue(m.discarded)
            assertEquals(0, m.appends)
            assertEquals(1000, m.out.size())
            assertEquals(before + 2, seen.size)
        }
    }

    @Test
    fun sameTagOnADifferentRedirectTargetCannotValidateTheOriginalPrefix() {
        body = ByteArray(4096); ranges = true; dropFirst = true; fault = "redirect"
        val m = Mem()
        val failure = runCatching {
            BrowserDownload.download(pending(), null, BrowserNet.AUTO, BrowserDownload.HARD_LIMIT, { _, _ -> m })
        }.exceptionOrNull()
        assertTrue("A tag need only be unique within one resource: $failure", failure is BrowserDownload.DownloadException)
        assertTrue(m.discarded)
        assertEquals(0, m.appends)
        assertEquals(3, seen.size)
        assertTrue(seen.last()["_line"]!!.startsWith("GET /other.zip "))
    }

    @Test
    fun restartWithoutValidatorNeverStitchesDifferentObjects() {
        ranges = true; dropFirst = true; fault = "missing"
        val m = Mem()
        val r = BrowserDownload.download(pending(), null, BrowserNet.AUTO, BrowserDownload.HARD_LIMIT, { _, _ -> m })
        assertTrue(m.out.toByteArray().contentEquals(body))
        assertEquals(body.size.toLong(), r.bytes)
        assertEquals(0, m.appends)
        assertEquals(2, seen.size)
        assertTrue("range" !in seen.last())
    }

    @Test
    fun storageFailureIsTerminalAndDoesNotCauseNetworkRetry() {
        body = ByteArray(4096); ranges = true
        for (stage in listOf("open", "write", "close")) {
            val control = BrowserDownload.Control()
            var discarded = 0
            val before = seen.size
            val target = object : BrowserDownload.Sink {
                override fun open(append: Boolean): java.io.OutputStream {
                    if (stage == "open") throw java.io.IOException("synthetic open")
                    return object : java.io.OutputStream() {
                        override fun write(b: Int) { if (stage == "write") throw java.io.IOException("synthetic full") }
                        override fun close() { if (stage == "close") throw java.io.IOException("synthetic flush") }
                    }
                }
                override fun discard() { discarded++ }
            }
            val failure = runCatching {
                BrowserDownload.download(pending(), null, BrowserNet.AUTO, BrowserDownload.HARD_LIMIT, { _, _ -> target }, control = control)
            }.exceptionOrNull()
            assertTrue("$stage: $failure", failure is BrowserDownload.DownloadException && failure.cause is java.io.IOException)
            assertEquals(before + 1, seen.size)
            assertEquals(1, discarded)
            assertEquals(0L, control.offset)
            assertEquals(null, control.call)
        }
    }

    @Test
    fun pauseRetainsOnlyConfirmedPrefixAndBadResumeDiscardsThatSameDestination() {
        body = ByteArray(4096) { (it % 251).toByte() }; ranges = true
        for (mode in listOf("", "changed")) {
            val control = BrowserDownload.Control()
            val m = Mem()
            val target = object : BrowserDownload.Sink {
                override fun open(append: Boolean) = object : java.io.FilterOutputStream(m.open(append)) {
                    override fun write(bytes: ByteArray, off: Int, len: Int) {
                        out.write(bytes, off, len)
                        if (!append) control.interrupt()
                    }
                }
                override fun discard() = m.discard()
            }
            fun transfer() = BrowserDownload.download(pending(), null, BrowserNet.AUTO, BrowserDownload.HARD_LIMIT,
                { _, _ -> target }, control = control)
            dropFirst = true; fault = mode
            assertTrue(runCatching { transfer() }.exceptionOrNull() is BrowserDownload.Interrupted)
            assertTrue(!m.discarded)
            assertTrue(control.offset in 1L..1000L)
            assertEquals(m.out.size().toLong(), control.offset)
            assertEquals(null, control.call)
            control.interrupted = false
            val result = runCatching { transfer() }
            if (mode.isEmpty()) {
                assertEquals(body.size.toLong(), result.getOrThrow().bytes)
                assertTrue(m.out.toByteArray().contentEquals(body))
                assertTrue(!m.discarded)
            } else {
                assertTrue(result.exceptionOrNull() is BrowserDownload.DownloadException)
                assertTrue(m.discarded)
                assertEquals(0L, control.offset)
            }
        }
    }

    @Test
    fun startsOverWhenTheSiteCannotResume() {
        ranges = false; dropFirst = true
        val m = Mem()
        val r = BrowserDownload.download(pending(), null, BrowserNet.AUTO, BrowserDownload.HARD_LIMIT, { _, _ -> m })
        assertEquals(body.size.toLong(), r.bytes)
        assertTrue(m.out.toByteArray().contentEquals(body))
        assertEquals(0, m.appends)
    }

    @Test
    fun pagesAreNotFiles() {
        type = "text/html; charset=utf-8"
        val m = Mem()
        val e = runCatching { BrowserDownload.download(pending(), null, BrowserNet.AUTO, BrowserDownload.HARD_LIMIT, { _, _ -> m }, rejectPage = true) }.exceptionOrNull()
        assertTrue(e.toString(), e is BrowserDownload.PageException)
        assertTrue(BrowserDownload.isPage("application/xhtml+xml"))
    }

    @Test
    fun dataUrls() {
        val (mime, bytes) = BrowserDownload.decodeData("data:text/csv;base64," + java.util.Base64.getEncoder().encodeToString("a,b\n1,2".toByteArray()))!!
        assertEquals("text/csv", mime); assertEquals("a,b\n1,2", String(bytes))
        assertEquals("你好 x", String(BrowserDownload.decodeData("data:,%E4%BD%A0%E5%A5%BD%20x")!!.second))
        val m = Mem()
        var named = ""
        BrowserDownload.download(pending().copy(url = "data:application/json;base64,e30=", name = ""), null, BrowserNet.AUTO, 1000, { n, _ -> named = n; m })
        assertEquals("下载.json", named); assertEquals("{}", m.out.toString())
        assertEquals(0, seen.size)
    }

    @Test
    fun limitsAndOddLinks() {
        val e = runCatching { BrowserDownload.fetch(pending(), null, BrowserNet.AUTO, 1000, open = { ByteArrayOutputStream() }, reset = {}) }.exceptionOrNull()
        assertTrue(e?.message.orEmpty(), e?.message.orEmpty().contains("上限"))
        val b = runCatching { BrowserDownload.fetch(pending().copy(url = "blob:https://x.com/123"), null, BrowserNet.AUTO, 1000, open = { ByteArrayOutputStream() }, reset = {}) }.exceptionOrNull()
        assertTrue(b?.message.orEmpty(), b?.message.orEmpty().contains("暂时存不下来"))
    }

    @Test
    fun forcedProxyWithoutProxyFailsInsteadOfGoingDirect() {
        // 浏览器选了「全部走代理」但代理没开：下载失败，不偷偷直连（用一个外网地址，本机地址永远直连）
        Net.setConfig(Net.Config(enabled = false))
        val p = pending().copy(url = "http://example.invalid/file.zip")
        val e = runCatching { BrowserDownload.fetch(p, null, BrowserNet.PROXY, 1000, open = { ByteArrayOutputStream() }, reset = {}) }.exceptionOrNull()
        assertTrue(e.toString(), e is java.io.IOException)
        assertEquals(0, seen.size)
    }
}
