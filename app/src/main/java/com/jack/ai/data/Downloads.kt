package com.jack.ai.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.jack.ai.api.BrowserDownload
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlinx.serialization.Serializable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 下载记录里的一条：下载记录页列出来，能打开、分享、重下。uri 是 content:// 或 file://；path 是存在对话文件夹里时的路径。 */
@Serializable
data class DownloadRecord(val name: String, val uri: String, val path: String? = null, val where: String, val url: String = "",
                          val size: Long = 0, val mime: String = "", val at: Long = System.currentTimeMillis())

/**
 * 下载的东西存到哪：对话文件夹（Kavi 之后能读、能处理，聊天里显示成卡片），
 * 或者手机的「下载/Kavi」文件夹（文件管理器、相册、别的 App 都找得到）。
 */
object Downloads {
    /** 存好的一个文件。file 只有存进对话文件夹（或老系统的 App 下载目录）时才有。 */
    data class Saved(val name: String, val uri: Uri, val mime: String, val where: String, val file: File? = null)

    /** 一个去处：sink 交给 BrowserDownload 写，写完调 finish 拿结果。 */
    class Target(val sink: BrowserDownload.Sink, val finish: () -> Saved)

    const val PHONE_FOLDER = "Kavi"
    const val PHONE_WHERE = "手机的「下载/$PHONE_FOLDER」文件夹"

    /** 没写完的文件不出现在对话、项目或备份中，取消也不能删到同名的其他成果。 */
    internal class PendingFile(private val dir: File, private val name: String, scratch: File) : BrowserDownload.Sink {
        private val part = File.createTempFile(".tmp-download-", ".part", scratch.apply { mkdirs() })

        override fun open(append: Boolean): OutputStream = FileOutputStream(part, append)
        override fun openAt(offset: Long): OutputStream {
            val stream = FileOutputStream(part, offset > 0)
            try {
                if (stream.channel.size() != offset) throw IOException("下载暂存文件已变化")
                return stream
            } catch (failure: Throwable) {
                stream.close()
                throw failure
            }
        }
        override fun discard() { part.delete() }

        fun <T> publish(prepare: (File) -> T): T {
            try {
                FileChannel.open(part.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
                return synchronized(Downloads) {
                    val target = Workspace.uniqueFile(dir, name)
                    val result = prepare(target)
                    // 同一卷新建目录项不能覆盖已有文件。部分旧版外部存储不支持硬链接，退回无覆盖移动。
                    try {
                        Files.createLink(target.toPath(), part.toPath())
                    } catch (e: Exception) {
                        if (e !is IOException && e !is UnsupportedOperationException) throw e
                        Files.move(part.toPath(), target.toPath())
                    }
                    result
                }
            } finally {
                discard()
            }
        }
    }

    /** 存进某个文件夹（同名加编号）。 */
    fun toDir(ctx: Context, dir: File, name: String, mime: String): Target {
        val stage = if (dir.absolutePath.startsWith(ctx.filesDir.absolutePath + File.separator)) ctx.cacheDir else dir
        val sink = PendingFile(dir, name, stage)
        return Target(sink) {
            sink.publish { f ->
                Saved(f.name, androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f), mime, "对话文件夹", f)
            }
        }
    }

    /**
     * 存到手机的「下载/Kavi」（sub 不为空就再建一层，比如一页的图片放一起）。Android 10 以上走 MediaStore，不用存储权限；
     * 更老的系统存到 App 自己的下载目录。
     */
    fun toPhone(ctx: Context, name: String, mime: String, sub: String = ""): Target {
        val app = ctx.applicationContext
        val folder = PHONE_FOLDER + sub.takeIf { it.isNotBlank() }?.let { "/" + Workspace.safeName(it) }.orEmpty()
        if (Build.VERSION.SDK_INT < 29) {
            val dir = File(app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), sub.takeIf { it.isNotBlank() }?.let { Workspace.safeName(it) }.orEmpty())
            val t = toDir(app, dir, name, mime)
            return Target(t.sink) { t.finish().copy(where = "Kavi 的下载目录（Android/data/${app.packageName}/files/Download）") }
        }
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, Workspace.safeName(name))
            put(MediaStore.Downloads.MIME_TYPE, mime.ifBlank { "application/octet-stream" })
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + folder)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("没能在「下载」文件夹里建文件")
        val sink = object : BrowserDownload.Sink {
            override fun open(append: Boolean): OutputStream =
                resolver.openOutputStream(uri, if (append) "wa" else "wt") ?: throw IOException("打不开要写的文件")
            override fun openAt(offset: Long): OutputStream {
                if (offset > 0 && resolver.openFileDescriptor(uri, "r")?.use { it.statSize } != offset)
                    throw IOException("下载暂存文件已变化")
                return open(offset > 0)
            }
            private var publishing = false
            @Synchronized override fun discard() {
                if (!publishing) runCatching { resolver.delete(uri, null, null) }
            }
            @Synchronized fun publish() {
                // 一旦发出发布请求，取消或回执丢失都不能删除可能已经交给用户的文件。
                publishing = true
                if (resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) != 1)
                    throw IOException("未确认文件已保存，请先检查下载目录")
            }
        }
        return Target(sink) {
            sink.publish()
            // 成功发布后再查显示名失败，不能把已写好的文件报为失败。
            val shown = runCatching {
                resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull() ?: name
            Saved(shown, uri, mime, "手机的「下载/$folder」文件夹")
        }
    }

    /** 「用 Kavi 下载」分享进来时替用户发的那句话。 */
    fun shareRequest(text: String): String {
        val link = Regex("""https?://[^\s，。、"'<>]+""").find(text)?.value
        return "帮我把这个分享里的视频或文件下载下来，存到手机（to=phone）。" +
            (if (link != null) "链接：$link\n" else "") +
            "是视频页面就用浏览器打开后 download_media；直接是文件就用 download_file。下好了告诉我存在哪。\n\n分享的原文：\n" + text.take(2000)
    }

    // download_file 要等领取结果后才记账，不能拿队列完成数当记录版本。
    private val revision = MutableStateFlow(0L)
    internal val historyRevision = revision.asStateFlow()

    /** 记进下载记录（网址是 blob: / data: 的不记网址，重下不了）。 */
    fun log(ctx: Context, saved: Saved, url: String) = runCatching {
        Store(ctx.applicationContext).addDownloads(listOf(DownloadRecord(saved.name, saved.uri.toString(), saved.file?.absolutePath, saved.where,
            url.takeIf { it.startsWith("http", true) }.orEmpty(), saved.file?.length() ?: 0, saved.mime)))
    }.onSuccess { revision.update { it + 1 } }

    /** 已经在手边的文件（拼好的视频之类）拷到手机「下载/Kavi」。 */
    fun copyToPhone(ctx: Context, f: File, mime: String, sub: String = ""): Saved {
        val t = toPhone(ctx, f.name, mime, sub)
        try {
            t.sink.open(false).use { o -> f.inputStream().use { it.copyTo(o, 64 * 1024) } }
        } catch (e: Exception) {
            t.sink.discard(); throw e
        }
        return t.finish()
    }
}
