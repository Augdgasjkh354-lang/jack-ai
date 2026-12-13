package com.jack.ai.api

import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import java.io.IOException
import java.io.OutputStream
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

/**
 * 跟随重定向时别把手动拼的 Cookie 带到别的站：OkHttp 只剥离跨站的 Authorization，不剥 Cookie。
 * 应用拦截器只跑一次，记下最初的站；网络拦截器每次跳转都跑，站变了、或者从 https 降级成 http，就摘掉 Cookie。
 */
internal data class CookieOriginTag(val host: String, val scheme: String)
internal fun OkHttpClient.Builder.guardCookieOnRedirect(): OkHttpClient.Builder =
    addInterceptor { chain ->
        val req = chain.request()
        chain.proceed(req.newBuilder().tag(CookieOriginTag::class.java, CookieOriginTag(req.url.host, req.url.scheme)).build())
    }.addNetworkInterceptor { chain ->
        val req = chain.request()
        val origin = req.tag(CookieOriginTag::class.java)
        val hostChanged = origin != null && origin.host != req.url.host
        val downgraded = origin != null && origin.scheme == "https" && req.url.scheme == "http"
        if (hostChanged || downgraded) chain.proceed(req.newBuilder().removeHeader("Cookie").build())
        else chain.proceed(req)
    }

/** 有长度上限地读完：分块传输时 contentLength 是 -1，不能只看头；超了返回 null，让调用方按自己的错处理。 */
internal fun readBoundedBytes(body: okhttp3.ResponseBody, limit: Long): ByteArray? {
    val buf = Buffer()
    body.source().use { src ->
        while (true) {
            val n = src.read(buf, 8192)
            if (n == -1L) break
            if (buf.size > limit) return null
        }
    }
    return buf.readByteArray()
}

/**
 * Kavi 浏览器里点下载链接：用网页的 Cookie（登录过的网站照样能下）和浏览器同一条线路（自动 / 走代理 / 直连）去下。
 * 这里只管网络和起名字；存到哪（手机的「下载」文件夹或对话文件夹）由调用方决定。
 */
object BrowserDownload {
    /** 超过这个大小先问；超过 HARD_LIMIT 不下（和 GitHub 下载一样）。 */
    const val ASK_ABOVE = 500L * 1024 * 1024
    const val HARD_LIMIT = 2L * 1024 * 1024 * 1024

    class DownloadException(message: String) : Exception(message)

    /** 网页要下载的一个文件（还没开始下）。size < 0 表示网站没说多大。byUser：用户开着浏览器时点的（弹窗问用户），否则等 Kavi 确认。 */
    /** tab：哪个标签页里点的（网页自己生成的 blob: 文件只能在那一页里读出来），-1 = 不知道。 */
    data class Pending(val url: String, val name: String, val mime: String, val size: Long, val userAgent: String, val referer: String,
                       val byUser: Boolean = false, val tab: Int = -1)

    /** 起文件名：先看 Content-Disposition（filename* 优先），再看网址最后一段，都没有就按类型起一个。 */
    fun nameFor(url: String, disposition: String?, mime: String?): String {
        val d = disposition.orEmpty()
        val star = Regex("""filename\*\s*=\s*([^']*)'[^']*'([^;]+)""", RegexOption.IGNORE_CASE).find(d)?.let {
            runCatching { URLDecoder.decode(it.groupValues[2].trim().trim('"'), it.groupValues[1].ifBlank { "UTF-8" }) }.getOrNull()
        }
        val plain = Regex("""filename\s*=\s*"?([^";]+)"?""", RegexOption.IGNORE_CASE).find(d)?.groupValues?.get(1)?.trim()
        val fromUrl = url.substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/')
            .let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            .takeIf { it.isNotBlank() && '.' in it }
        var name = (star ?: plain ?: fromUrl ?: "下载").replace(Regex("""[\\/:*?"<>|\n\r\t]"""), "_").trim().trimStart('.').take(120)
        if (name.isBlank()) name = "下载"
        if ('.' !in name) EXT[mime?.substringBefore(';')?.trim()?.lowercase()]?.let { name += ".$it" }
        return name
    }

    private val EXT = mapOf(
        "application/pdf" to "pdf", "application/zip" to "zip", "application/vnd.android.package-archive" to "apk",
        "image/jpeg" to "jpg", "image/png" to "png", "image/gif" to "gif", "image/webp" to "webp", "text/plain" to "txt",
        "text/csv" to "csv", "application/json" to "json", "video/mp4" to "mp4", "audio/mpeg" to "mp3",
        "application/msword" to "doc", "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
        "application/x-7z-compressed" to "7z", "application/x-rar-compressed" to "rar", "application/gzip" to "gz",
        "image/svg+xml" to "svg", "image/avif" to "avif", "image/bmp" to "bmp", "video/webm" to "webm", "video/quicktime" to "mov",
        "video/x-flv" to "flv", "audio/mp4" to "m4a", "audio/aac" to "aac", "audio/ogg" to "ogg", "audio/wav" to "wav", "audio/flac" to "flac",
        "application/vnd.ms-excel" to "xls", "application/vnd.ms-powerpoint" to "ppt", "application/epub+zip" to "epub",
        "application/vnd.apple.mpegurl" to "m3u8", "application/x-mpegurl" to "m3u8",
    )

    /** 线路照浏览器的设置；走代理时代理起不来就失败，不偷偷直连（Net.selectorFor 负责）。 */
    private fun client(route: String): OkHttpClient = sharedHttp.newBuilder()
        .proxySelector(Net.selectorFor(route))
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .guardCookieOnRedirect()
        .build()

    /**
     * 下载到 out。cookie 是这个网址在浏览器里的 Cookie。progress(已下字节, 总字节或 -1)。
     * 超过 limit 停下抛错；断了重试一次（重试前 reset() 让调用方清空已写的）。返回字节数。
     */
    fun fetch(req: Pending, cookie: String?, route: String, limit: Long, open: () -> OutputStream, reset: () -> Unit,
              progress: (Long, Long) -> Unit = { _, _ -> }): Long {
        val scheme = req.url.substringBefore(':').lowercase()
        if (scheme != "http" && scheme != "https") throw DownloadException(
            if (scheme == "blob" || scheme == "data") "这是网页自己生成的文件（$scheme:），暂时存不下来" else "不支持这种下载地址（$scheme:）")
        var last: IOException? = null
        repeat(2) { attempt ->
            if (attempt > 0) reset()
            try {
                val r = Request.Builder().url(req.url)
                    .header("User-Agent", req.userAgent.ifBlank { "Mozilla/5.0" })
                    .apply {
                        if (!cookie.isNullOrBlank()) header("Cookie", cookie)
                        if (req.referer.startsWith("http")) header("Referer", req.referer)
                    }.build()
                client(route).newCall(r).execute().use { resp ->
                    if (!resp.isSuccessful) throw DownloadException("网站拒绝了下载（${resp.code}）" + if (resp.code == 403 || resp.code == 401) "，可能要先在浏览器里登录" else "")
                    val body = resp.body ?: throw IOException("没有内容")
                    val total = body.contentLength()
                    if (total > limit) throw DownloadException("文件有 ${sizeText(total)}，超过了 ${sizeText(limit)} 的上限")
                    var got = 0L
                    var lastReport = 0L
                    body.byteStream().use { input ->
                        open().use { o ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                got += n
                                if (got > limit) throw DownloadException("下载超过了 ${sizeText(limit)} 的上限，已停下")
                                o.write(buf, 0, n)
                                if (got - lastReport > 256 * 1024) { lastReport = got; progress(got, total) }
                            }
                        }
                    }
                    progress(got, total)
                    return got
                }
            } catch (e: DownloadException) {
                throw e
            } catch (e: IOException) {
                last = e
            }
        }
        throw last ?: IOException("下载失败")
    }

    /** 下载的去处：知道了文件名和类型才建（对话文件夹里的文件，或手机「下载」里的一项）。 */
    interface Sink {
        /** append=true：断点续传，接着已经写的往后写；false 从头写。 */
        fun open(append: Boolean): OutputStream
        /** 续传时，能检查本地长度的去处必须确认还在原来的位置。 */
        fun openAt(offset: Long): OutputStream = open(offset > 0)
        /** 没下成：删掉写了一半的。 */
        fun discard()
    }

    data class Result(val name: String, val mime: String, val bytes: Long)

    /** 网址是网页（HTML）不是文件时抛这个，调用方据此告诉模型换办法。 */
    class PageException(val url: String) : Exception("这个网址打开是网页，不是文件")

    /** 暂停时保留去处、偏移和校验标识，取消时由队列删文件。 */
    class Control {
        @Volatile var interrupted = false
        @Volatile var call: okhttp3.Call? = null
        var offset = 0L
        var total = -1L
        var validator: String? = null
        var restart: () -> Unit = {}
        internal var pausedSink: Sink? = null
        internal var resource: okio.ByteString? = null
        fun interrupt() { interrupted = true; call?.cancel() }
    }
    class Interrupted : Exception()

    /** 不能把磁盘满、目标失效等本地错误当作断网续传。写入失败时文件可能只接收了部分字节。 */
    private inline fun <T> store(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw DownloadException("无法写入下载文件，请检查存储空间和文件权限").also { it.initCause(e) }
    }

    private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)

    /** 不把不同版本、错误位置或长度不明的分段拼成一个看似成功的文件。 */
    private fun resumeEnd(resp: okhttp3.Response, offset: Long, total: Long, validator: String?): Pair<Long, Long> {
        val parts = resp.header("Content-Range")?.let { contentRange.matchEntire(it.trim()) }?.groupValues
        val start = parts?.get(1)?.toLongOrNull()
        val end = parts?.get(2)?.toLongOrNull()
        val size = parts?.get(3)?.toLongOrNull()
        val length = resp.body?.contentLength() ?: -1
        if (offset <= 0 || start != offset || end == null || size == null || end < offset || end >= size ||
            (total >= 0 && total != size) || (length >= 0 && length != end - offset + 1) ||
            validator == null || validator != resp.header("ETag")) {
            throw DownloadException("续传的文件版本或位置不一致，请重新下载")
        }
        return (end + 1) to size
    }

    /**
     * 下载一个文件，断了从断的地方接着下（网站支持的话，最多接 3 次；不支持就从头再来一次）。
     * name 不为空就用它，否则按网站给的名字起。rejectPage：拿到的是网页就停下（抛 PageException）。
     * sink(文件名, 类型) 在拿到第一个回应后才调，只调一次。
     */
    fun download(req: Pending, cookie: String?, route: String, limit: Long, sink: (String, String) -> Sink,
                 rejectPage: Boolean = false, progress: (Long, Long) -> Unit = { _, _ -> }, control: Control? = null): Result {
        if (req.url.startsWith("data:", true)) {
            val d = decodeData(req.url) ?: throw DownloadException("这个 data: 地址解不开")
            if (d.second.size > limit) throw DownloadException("文件有 ${sizeText(d.second.size.toLong())}，超过了 ${sizeText(limit)} 的上限")
            val name = req.name.ifBlank { nameFor("", null, d.first) }
            val s = sink(name, d.first)
            try { s.open(false).use { it.write(d.second) } } catch (e: Exception) { s.discard(); throw e }
            progress(d.second.size.toLong(), d.second.size.toLong())
            return Result(name, d.first, d.second.size.toLong())
        }
        val scheme = req.url.substringBefore(':').lowercase()
        if (scheme != "http" && scheme != "https") throw DownloadException(
            if (scheme == "blob") "这是网页自己生成的文件（blob:），要在 Kavi 浏览器里存" else "不支持这种下载地址（$scheme:）")
        var out: Sink? = null
        var name = ""
        var mime = ""
        var got = control?.offset ?: 0L
        var total = control?.total ?: -1L
        // 续传时用来确认文件没变（网站给了才有）
        var validator: String? = control?.validator
        var resource = control?.resource
        var resumes = 0
        var restarted = false
        while (true) {
            val r = Request.Builder().url(req.url)
                .header("Accept-Encoding", "identity")
                .header("User-Agent", req.userAgent.ifBlank { "Mozilla/5.0" })
                .apply {
                    if (!cookie.isNullOrBlank()) header("Cookie", cookie)
                    if (req.referer.startsWith("http")) header("Referer", req.referer)
                    if (got > 0) validator?.let { header("Range", "bytes=$got-"); header("If-Range", it) }
                }.build()
            try {
                if (control?.interrupted == true) throw Interrupted()
                val call = client(route).newCall(r)
                control?.call = call
                if (control?.interrupted == true) { call.cancel(); throw Interrupted() }
                call.execute().use { resp ->
                    if (!resp.isSuccessful) throw DownloadException("网站拒绝了下载（${resp.code}）" + if (resp.code == 403 || resp.code == 401) "，可能要先在浏览器里登录" else "")
                    val body = resp.body ?: throw IOException("没有内容")
                    val type = resp.header("Content-Type").orEmpty()
                    if (rejectPage && isPage(type)) throw PageException(resp.request.url.toString())
                    // 强 ETag 只在同一个资源内标识版本。跳转目标不同不能拼接；不保存含签名的地址。
                    val current = Buffer().writeUtf8(resp.request.url.toString()).sha256()
                    if (resp.code == 206 && current != resource) throw DownloadException("续传目标已变化，请重新下载")
                    val partial = if (resp.code == 206) resumeEnd(resp, got, total, validator) else null
                    resource = current
                    if (out == null) {
                        mime = type.substringBefore(';').trim().lowercase().ifBlank { req.mime }.ifBlank { "application/octet-stream" }
                        name = req.name.ifBlank { nameFor(resp.request.url.toString(), resp.header("Content-Disposition"), mime) }
                            .let { n -> if ('.' !in n) EXT[mime]?.let { "$n.$it" } ?: n else n }
                        out = store { sink(name, mime) }
                    }
                    // 无强校验标识时只允许从头下载；同一秒内内容可能更新多次。
                    validator = resp.header("ETag")?.takeIf { it.length >= 2 && it.first() == '"' && it.last() == '"' }
                    if (partial == null) {
                        if (got > 0) control?.restart?.invoke()
                        got = 0
                        total = body.contentLength()
                    } else total = partial.second
                    control?.let { it.offset = got; it.total = total; it.validator = validator; it.resource = current }
                    if (total > limit) throw DownloadException("文件有 ${sizeText(total)}，超过了 ${sizeText(limit)} 的上限")
                    var lastReport = got
                    body.byteStream().use { input ->
                        val o = store { out!!.openAt(got) }
                        try {
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (control?.interrupted == true) throw Interrupted()
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n > limit - got) throw DownloadException("下载超过了 ${sizeText(limit)} 的上限，已停下")
                                if (partial != null && got + n > partial.first) throw DownloadException("续传内容超出声明范围")
                                store { o.write(buf, 0, n) }
                                got += n
                                control?.offset = got
                                if (got - lastReport > 256 * 1024) { lastReport = got; progress(got, total) }
                            }
                        } finally {
                            // 网络读取和本地关闭都出错时，以本地失败为准，不续写未知长度的文件。
                            store { o.close() }
                        }
                    }
                    // 网站说了多大却没给够：当成断了
                    if (total > 0 && got < total) throw IOException("下载到一半断了（${sizeText(got)} / ${sizeText(total)}）")
                    progress(got, total)
                    control?.pausedSink = null
                    control?.resource = null
                    return Result(name, mime, got)
                }
            } catch (e: Exception) {
                if (e is Interrupted || (e is IOException && control?.interrupted == true)) {
                    if (out != null) control?.pausedSink = out
                    throw Interrupted()
                }
                if (e is IOException) {
                    if (got > 0 && validator != null && resumes < 3) { resumes++; continue }
                    if (!restarted) { restarted = true; validator = null; continue }
                }
                (out ?: control?.pausedSink)?.discard()
                control?.let { it.pausedSink = null; it.offset = 0; it.total = -1; it.validator = null; it.resource = null }
                throw e
            } finally {
                control?.call = null
            }
        }
    }

    /** 先问一声多大、是什么（HEAD）：(字节数或 -1, 类型)。网站不支持 HEAD 就返回 (-1, "")，照样能下。 */
    fun head(req: Pending, cookie: String?, route: String): Pair<Long, String> = runCatching {
        val r = Request.Builder().url(req.url).head()
            .header("User-Agent", req.userAgent.ifBlank { "Mozilla/5.0" })
            .apply {
                if (!cookie.isNullOrBlank()) header("Cookie", cookie)
                if (req.referer.startsWith("http")) header("Referer", req.referer)
            }.build()
        client(route).newBuilder().callTimeout(20, TimeUnit.SECONDS).build().newCall(r).execute().use { resp ->
            if (!resp.isSuccessful) -1L to "" else (resp.header("Content-Length")?.toLongOrNull() ?: -1L) to resp.header("Content-Type").orEmpty()
        }
    }.getOrDefault(-1L to "")

    /** 网页（不是文件）的类型。 */
    fun isPage(contentType: String): Boolean = contentType.substringBefore(';').trim().lowercase().let { it == "text/html" || it == "application/xhtml+xml" }

    /** data: 地址解成 (类型, 内容)；解不开返回 null。 */
    fun decodeData(url: String): Pair<String, ByteArray>? {
        if (!url.startsWith("data:", true)) return null
        val comma = url.indexOf(',').takeIf { it > 0 } ?: return null
        val meta = url.substring(5, comma)
        val mime = meta.substringBefore(';').trim().lowercase().ifBlank { "text/plain" }
        val raw = url.substring(comma + 1)
        return runCatching {
            mime to if (meta.endsWith(";base64", true)) java.util.Base64.getMimeDecoder().decode(raw)
            else URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8").toByteArray()
        }.getOrNull()
    }

    /** 文件名按类型补扩展名用。 */
    fun extFor(mime: String?): String? = EXT[mime?.substringBefore(';')?.trim()?.lowercase()]

    fun sizeText(bytes: Long): String = com.jack.ai.data.integrations.ToolSizes.text(bytes)
}
