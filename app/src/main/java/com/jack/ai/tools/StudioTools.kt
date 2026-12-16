package com.jack.ai.tools

import android.content.Context
import com.jack.ai.data.AppStudio
import com.jack.ai.data.ThemeMode
import com.jack.ai.ui.PageCheck
import com.jack.ai.ui.StudioCaptureAt
import com.jack.ai.ui.StudioTrial
import com.jack.ai.ui.StudioVisualOptions
import com.jack.ai.ui.StudioVisualRegion
import com.jack.ai.ui.StudioVisualResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import org.json.JSONObject
import java.io.File

internal suspend fun AppStudio.checkDraft(ctx: Context, script: String = ""): String =
    checkStudioDraft(ctx, script).summary

private data class StudioCheck(val summary: String, val visual: StudioVisualResult?, val revision: String)

private suspend fun AppStudio.checkStudioDraft(
    ctx: Context, script: String, options: StudioVisualOptions? = null, themeMode: ThemeMode = ThemeMode.SYSTEM,
): StudioCheck = withContext(Dispatchers.IO) {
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
        val r = PageCheck.runStudio(ctx, dir, page, test, options, themeMode)
        val response = JSONObject(r.scriptResult ?: "{}")
        val ok = r.failed.isEmpty() && r.log.none { it.startsWith("[error]") || it.contains("20 秒还没加载完") } &&
            response.has("ok") && response.opt("ok") != false && !response.has("error")
        val summary = buildString {
            appendLine(if (ok) "检查通过" else "检查未通过")
            appendLine(r.info)
            appendLine("脚本结果：${r.scriptResult?.take(600)}")
            (r.failed + r.log).take(12).forEach { appendLine(it) }
            if (options != null) appendLine(r.visualError?.let { "视觉未验证，截图失败：$it" }
                ?: r.visual?.info ?: "视觉未验证，没有取得截图")
        }
        result(token, ok, summary)
        StudioCheck(summary, r.visual, token)
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        val msg = "检查未通过：${e.message}"
        result(token, false, msg)
        StudioCheck(msg, null, token)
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
                appendLine("独立应用采用后全屏可用 jack.ai。只在玩家主动操作时用 await jack.ai.models() 从 {models:[{id,name}]} 取已授权的 id；空列表走本地。jack.ai.generate({model:id,messages,requestKey,responseFormat,tools,maxOutputTokens,onDelta,signal,fallback}) 中，同一玩家动作持久化并复用 requestKey。grant_expired 等玩家主动选择模型，不自动重试；possibleCharge 为 true 时不要重新请求。仅发送经过筛选、玩家同意的必要数据，工具提案须游戏校验，重要操作须玩家确认。检查和试用不调用真实模型，不在页面填 API 密钥。")
                appendLine("""游戏在 head 前4096字符加 <meta name="kavi-sdk" content="1">，宿主自动注入 KaviGame。scene(name,assets=>({step(dt,pad){},draw(t){},button(i){},pause(){},resume(){},exit(){}})) 自动卸载旧场景，assets.image/json/sound(path) 异步加载，assets.signal 用于取消监听。canvas(node,w,h) 返回 ctx 和 point(event)。saves() 只建一次，read(id) 和 write(state,id) 默认 auto，另有 1/2/3。play(频率,秒)、haptic()、stats()、remember(actor,event)。新角色建议用 speak(actor,world,离线回复,{model:id,requestKey,filter:(actor,world)=>必要状态,signal})，禁止传整份存档；旧三参 speak 在复制版或改版只走本地。""")
                appendLine(studio.log.take(800))
                if (StudioTrial.pendingFor(studio)) appendLine("用户已在试用页选好一帧。若需分析，用 check + source:trial，发送前会确认接收模型。")
                succeeded.incrementAndGet()
            }
            "read" -> studio.read(path, args["start"].text().toIntOrNull() ?: 0).also { succeeded.incrementAndGet() }
            "write", "replace" -> {
                require("text" in args)
                val old = if (args["action"].text() == "replace") args["old"].text() else null
                studio.edit(path, args["text"].text(), old)
                StudioTrial.revoke(studio)
                succeeded.incrementAndGet()
                "已改草稿 $path。完成后必须 check，用户在工作室试用和采用。"
            }
            "check" -> {
                val source = args["source"].text().ifEmpty { "test" }
                val script = args["script"].text()
                val options = studioVisualOptions(args)
                if (source == "trial") {
                    require(script.isBlank() && !args.keys.any { it in studioVisualParameters } && args["screenshot"]?.text() != "false") {
                        "真机试用只返回用户在试用页授权的当前画面；脚本和多帧、横竖屏、区域参数用于隔离测试"
                    }
                    studioImageBlockReason()?.let { return@withContext it }
                    val revision = studio.revision
                    val result = StudioTrial.take(app, studio, conv.id)
                    val confirmed = withTimeoutOrNull(120_000) {
                        ui.confirm(
                            "发送这张试用截图给 AI？",
                            "只发送刚才选中的工作室 WebView 画面一次。接收方：${studioImageRecipient()}。",
                            "只发送这一次",
                        )
                    }
                    if (confirmed != true) {
                        rejected.incrementAndGet()
                        return@withContext "未授权发送真机试用截图，图片未提交给模型。若还需要，请用户重新选取。"
                    }
                    check(studio.revision == revision && AppStudio.bound(app, conv.id)?.entry == studio.entry) {
                        "试用草稿或绑定已改变，请重新选取"
                    }
                    queueStudioImages("用户授权试用 · 选定 WebView", result.images, studio, revision)
                    succeeded.incrementAndGet()
                    "来源：用户授权的真机试用（不是自动检查，不执行脚本）。\n${result.info}"
                } else {
                    require(source == "test") { "source 只能是 test 或 trial" }
                    if (options != null) studioImageBlockReason()?.let { return@withContext it }
                    val (summary, visual, revision) = studio.checkStudioDraft(app, script, options, settings.themeMode)
                    if (visual != null) queueStudioImages(
                        if (options?.landscape == true) "隔离自动测试 · 横屏" else "隔离自动测试 · 竖屏",
                        visual.images, studio, revision,
                    )
                    if (summary.startsWith("检查通过") && (options == null || visual != null)) succeeded.incrementAndGet()
                    summary
                }
            }
            else -> "支持 context、read、write、replace、check"
        }
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        "工作室操作失败：${e.message}"
    }
}

private val studioVisualParameters = setOf("wait_ms", "frames", "interval_ms", "orientation", "region", "capture_at")

internal fun studioVisualOptions(args: JsonObject): StudioVisualOptions? {
    val screenshot = args["screenshot"]?.let {
        require(it is JsonPrimitive && !it.isString && it.booleanOrNull != null) { "screenshot 必须是布尔值" }
        it.booleanOrNull
    }
    val hasVisualParameters = args.keys.any { it in studioVisualParameters }
    require(screenshot != false || !hasVisualParameters) { "关闭截图时不能指定截图参数" }
    if (screenshot != true && !hasVisualParameters) return null

    fun number(obj: JsonObject, key: String, range: IntRange, fallback: Int? = null): Int {
        val raw = obj[key] ?: return requireNotNull(fallback) { "缺少 $key" }
        val value = (raw as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        require(value != null && value in range) { "$key 必须是 ${range.first} 到 ${range.last} 的整数" }
        return value
    }
    val landscape = when (args["orientation"].text().ifEmpty { "portrait" }) {
        "portrait" -> false
        "landscape" -> true
        else -> error("orientation 只能是 portrait 或 landscape")
    }
    val region = args["region"]?.let {
        require(it is JsonObject) { "region 必须包含 x、y、width、height" }
        val limit = 0..16384
        StudioVisualRegion(number(it, "x", limit), number(it, "y", limit), number(it, "width", 1..16384), number(it, "height", 1..16384))
    }
    return StudioVisualOptions(
        waitMs = number(args, "wait_ms", 0..10000, 800).toLong(),
        frames = number(args, "frames", 1..4, 1),
        intervalMs = number(args, "interval_ms", 100..3000, 500).toLong(),
        landscape = landscape,
        region = region,
        captureAt = StudioCaptureAt.parse(args["capture_at"].text().ifEmpty { "after_script" }),
    )
}
