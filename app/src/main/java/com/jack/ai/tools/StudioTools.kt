package com.jack.ai.tools

import android.content.Context
import com.jack.ai.data.AppStudio
import com.jack.ai.ui.PageCheck
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.json.JSONObject
import java.io.File

internal suspend fun AppStudio.checkDraft(ctx: Context, script: String = ""): String = withContext(Dispatchers.IO) {
    val (token, page) = preview(ctx)
    val dir = page.parentFile!!
    try {
        val manifest = File(dir, "manifest.json")
        if (manifest.exists()) {
            require(manifest.length() in 1..65536) { "应用清单不能超过 64 KB" }
            val config = JSONObject(manifest.readText())
            require(config.optString("entry", page.name) == page.name) { "不能改入口文件名" }
            require(!config.has("dataDefaults") || config.optJSONObject("dataDefaults") != null) { "dataDefaults 必须是对象" }
        }
        val test = script.ifBlank {
            """if(!document.body || !document.body.querySelector('*') && !document.body.innerText.trim()) throw Error('页面为空');
               if(!window.jack)throw Error('应用接口不可用');
               return document.querySelectorAll('button,input,a,canvas').length"""
        }
        val r = PageCheck.run(ctx, dir, page, test, waitMs = 800, trial = true)
        val response = JSONObject(r.scriptResult ?: "{}")
        val ok = r.failed.isEmpty() && r.log.none { it.startsWith("[error]") || it.contains("20 秒还没加载完") } &&
            response.has("ok") && response.opt("ok") != false && !response.has("error")
        val summary = buildString {
            appendLine(if (ok) "检查通过" else "检查未通过")
            appendLine(r.info)
            appendLine("脚本结果：${r.scriptResult?.take(600)}")
            (r.failed + r.log).take(12).forEach { appendLine(it) }
        }
        result(token, ok, summary)
        summary
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        val msg = "检查未通过：${e.message}"
        result(token, false, msg)
        msg
    } finally {
        dir.parentFile!!.deleteRecursively()
    }
}

internal suspend fun ToolSession.studioTool(args: JsonObject): String = withContext(Dispatchers.IO) {
    val studio = AppStudio.bound(app, conv.id) ?: return@withContext "请从应用库的独立应用菜单进入应用工作室，点「让 Kavi 改」打开专属对话。"
    val path = args["path"].text()
    try {
        when (args["action"].text()) {
            "context" -> buildString {
                appendLine("入口：${studio.entry.name}，当前版本：${studio.current}。以下为草稿，正式存档不可读。")
                appendLine(studio.summary())
                appendLine("""游戏在 head 前4096字符加 <meta name="kavi-sdk" content="1">，宿主自动注入 KaviGame。scene(name,assets=>({step(dt,pad){},draw(t){},button(i){},pause(){},resume(){},exit(){}})) 自动卸载旧场景，assets.image/json/sound(path) 异步加载，assets.signal 用于取消监听。canvas(node,w,h) 返回 ctx 和 point(event)。saves() 只建一次，read(id) 和 write(state,id) 默认 auto，另有 1/2/3。play(频率,秒)、haptic()、stats()、remember(actor,event)、speak(actor,world,离线回复)。试用和改版后的风屿商行只用离线角色。""")
                appendLine(studio.log.take(800))
            }
            "read" -> studio.read(path, args["start"].text().toIntOrNull() ?: 0)
            "write", "replace" -> {
                require("text" in args)
                val old = if (args["action"].text() == "replace") args["old"].text() else null
                studio.edit(path, args["text"].text(), old)
                "已改草稿 $path。完成后必须 check，用户在工作室试用和采用。"
            }
            "check" -> studio.checkDraft(app, args["script"].text())
            else -> "支持 context、read、write、replace、check"
        }
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        "工作室操作失败：${e.message}"
    }
}
