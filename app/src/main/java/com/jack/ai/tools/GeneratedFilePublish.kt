package com.jack.ai.tools

import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ

/** 同目录原子替换：生成失败、磁盘写满和发布前取消都不删除上一份成果。 */
internal fun publishGeneratedFile(file: File, beforePublish: () -> Unit = {}, write: (OutputStream) -> Unit): Boolean {
    val target = file.absoluteFile
    val parent = checkNotNull(target.parentFile)
    if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) throw IOException("无法创建成果目录")
    val tmp = File.createTempFile(".tmp-generated-", ".part", parent)
    try {
        FileOutputStream(tmp).use { raw ->
            val buffered = raw.buffered()
            // Office 的 ZIP 写入器会关掉传入的流；先让它写完尾部，再由这里同步并关闭文件。
            val stream = object : FilterOutputStream(buffered) {
                override fun write(bytes: ByteArray, offset: Int, count: Int) = out.write(bytes, offset, count)
                override fun close() = flush()
            }
            write(stream)
            stream.flush()
            raw.fd.sync()
        }
        beforePublish()
        Files.move(tmp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        return try {
            FileChannel.open(parent.toPath(), READ).use { it.force(true) }
            true
        } catch (_: IOException) {
            // 已经替换，不能按“没有写入”重试；调用者应提示目录同步状态不明。
            false
        }
    } finally {
        tmp.delete()
    }
}
