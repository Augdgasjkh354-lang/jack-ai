package com.jack.ai.ui

import android.content.Context
import com.jack.ai.data.SafeFile
import com.jack.ai.data.Secrets
import com.jack.ai.data.integrations.RemoteClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException

/** 使用与实际请求相同的 URL 解析器。路径变化不更换身份，协议、主机名或端口变化均隔离。 */
internal fun remoteOrigin(address: String): String? {
    val url = address.toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) return null
    return url.newBuilder().encodedPath("/").build().toString()
}

/**
 * 首次认领在站点生效后可能丢响应。只暂存当前候选，原连接不会因一次失败的认领丢失。
 * 候选必须加密、绑定目标来源；绝不把前一个站点的密钥发给新站点。
 */
internal object RemoteClaim {
    private fun file(ctx: Context) = File(ctx.noBackupFilesDir, "remote-claim-pending")

    @Synchronized fun prepare(ctx: Context, origin: String): String {
        val file = file(ctx)
        if (file.isFile) {
            val stored = Secrets.open(SafeFile.readText(file))
            if (stored.isBlank()) throw IOException("无法解密上次认领凭据，请检查密钥库")
            if (stored.substringBefore('\n') == origin) {
                return stored.substringAfter('\n', "").ifEmpty { throw IOException("认领凭据不完整") }
            }
        }
        val fresh = RemoteClient.newKey()
        val identity = "$origin\n$fresh"
        val encrypted = Secrets.seal(identity)
        if (encrypted == identity) throw IOException("无法安全保存认领凭据，请检查密钥库")
        SafeFile.writeText(file, encrypted)
        return fresh
    }

    @Synchronized fun completed(ctx: Context, origin: String, key: String) {
        val file = file(ctx)
        if (file.isFile && runCatching { Secrets.open(SafeFile.readText(file)) }.getOrNull() == "$origin\n$key") file.delete()
    }
}
