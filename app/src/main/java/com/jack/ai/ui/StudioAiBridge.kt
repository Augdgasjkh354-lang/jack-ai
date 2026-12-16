package com.jack.ai.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.jack.ai.api.StudioAiTransport
import com.jack.ai.api.StreamEvent
import com.jack.ai.data.Endpoint
import com.jack.ai.data.Store
import com.jack.ai.data.StudioAiLedger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.math.ceil

/** 只接正式应用自己的顶层页面，不把模型接口注册为跨 frame 的 JavascriptInterface。 */
internal class StudioAiBridge private constructor(
    private val activity: Activity,
    private val appId: String,
    private val label: String,
    private val visible: () -> Boolean,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ledger = StudioAiLedger(activity.applicationContext)
    private val store = Store(activity.applicationContext)
    private var job: Job? = null
    private var activeId: String? = null
    private var dispatched = false
    private var activeReply: ((Boolean) -> Unit)? = null
    private var allowed: Map<String, Endpoint>? = null // 每次打开生成独立的模型编号，不暴露设置里的服务编号
    private var dialog: AlertDialog? = null
    private var closed = false

    fun reset() {
        allowed = null
        activeReply?.invoke(dispatched)
        resetRequest()
    }

    fun close() {
        closed = true
        reset()
        scope.cancel()
    }

    private fun ready() = !closed && !activity.isFinishing && !activity.isDestroyed && visible()

    private fun receive(raw: String, reply: JavaScriptReplyProxy) {
        val input = if (raw.length <= MAX_PACKET) StudioAiTransport.packet(raw) else null
        val id = input?.optString("id") ?: return
        if (!ID.matches(id)) return
        fun emit(body: JSONObject) { if (!closed) runCatching { reply.postMessage(body.put("id", id).toString()) } }
        fun error(code: String, message: String, charged: Boolean = false) = emit(
            JSONObject().put("type", "error").put("error", JSONObject().put("code", code)
                .put("message", message).put("possibleCharge", charged))
        )
        fun done(value: JSONObject) = emit(JSONObject().put("type", "done").put("result", value))
        val action = input.optString("action")
        if (action == "cancel") {
            if (id == activeId) {
                error("cancelled", if (dispatched) "已停止等待，服务方可能已经计费" else "已取消", dispatched)
                resetRequest()
            }
            return
        }
        if (!ready()) return error("unavailable", "只在前台打开的正式工作室应用中可用")
        if (job?.isActive == true) return error("busy", "上一条模型请求还没结束")
        activeId = id
        dispatched = false
        activeReply = { charged ->
            error("cancelled", if (charged) "已停止等待，服务方可能已经计费" else "已取消", charged)
        }
        var reservedKey: String? = null
        job = scope.launch {
            try {
                when (action) {
                    "models" -> {
                        val models = models()
                        if (models.isEmpty()) return@launch error("unavailable", "没有可用于工作室且能核算预算的模型")
                        val prior = allowed
                        val selected = if (prior == null) select(models)?.associateBy { java.util.UUID.randomUUID().toString() }
                            else prior.filterValues { it in models }
                        if (!ready()) return@launch error("unavailable", "工作室页面已关闭或暂停")
                        if (selected == null) return@launch error("denied", "没有授权模型列表")
                        allowed = selected
                        done(JSONObject().put("models", JSONArray().apply {
                            selected.forEach { (id, ep) -> put(JSONObject().put("id", id).put("name", ep.model)
                                .put("tools", true).put("json", true)) }
                        }))
                    }
                    "usage" -> {
                        if (allowed.isNullOrEmpty()) return@launch error("denied", "请先在宿主中授权模型")
                        val (spent, tokens) = withContext(Dispatchers.IO) { ledger.spent(appId) to ledger.usage(appId) }
                        done(JSONObject().put("spentMicros", spent).put("dailyMicros", StudioAiLedger.APP_DAILY_MICROS)
                            .put("currency", "CNY")
                            .put("promptTokens", tokens.promptTokens.takeIf { tokens.reported > 0 } ?: JSONObject.NULL)
                            .put("completionTokens", tokens.completionTokens.takeIf { tokens.reported > 0 } ?: JSONObject.NULL)
                            .put("reportedCalls", tokens.reported)
                            .put("unreportedCalls", tokens.unreported))
                    }
                    "generate" -> {
                        val key = input.optString("requestKey")
                        if (!REQUEST_KEY.matches(key)) return@launch error("invalid_request", "缺少有效的请求编号")
                        val model = input.optString("model")
                        val ep = allowed?.get(model)
                            ?: return@launch error("denied", "请先通过模型列表授权所选模型")
                        val fresh = models().singleOrNull { it.key == ep.key }
                        if (fresh != ep) return@launch error("unavailable", "模型配置已改变，请重开应用重新授权")
                        val connected = activity.getSystemService(ConnectivityManager::class.java)?.activeNetwork != null
                        if (!connected) return@launch error("offline", "当前没有可用网络")
                        val prepared = withContext(Dispatchers.Default) { StudioAiTransport.prepare(ep, input) }
                        val ceiling = ceil(prepared.reserveYuan * MICROS).toLong()
                        if (ceiling !in 1..StudioAiLedger.APP_DAILY_MICROS)
                            return@launch error("budget", "这次预留费用超过单应用日限额")
                        val approved = confirm(ep, input, ceiling, prepared.maxOutputTokens)
                        if (!approved || !ready()) return@launch error("denied", "没有确认这次模型请求")
                        if (models().singleOrNull { it.key == ep.key } != ep)
                            return@launch error("unavailable", "模型配置已改变，这次未发送")
                        val reservation = withContext(Dispatchers.IO) { ledger.reserve(appId, key, ceiling) }
                        when (reservation) {
                            StudioAiLedger.Result.DUPLICATE -> return@launch error("duplicate", "该请求编号已登记，不会再次发送；若上次中断，请核对服务方账单", true)
                            StudioAiLedger.Result.BUDGET -> return@launch error("budget", "日预算不足，这次未发送")
                            StudioAiLedger.Result.RESERVED -> reservedKey = key
                        }
                        if (models().singleOrNull { it.key == ep.key } != ep || !ready()) {
                            settle(key, 0)
                            reservedKey = null
                            return@launch error("unavailable", "模型配置或页面已改变，这次未发送")
                        }
                        dispatched = true
                        // 回调可能在 IO 线程；事件按序交还主线程，并核对仍是这个页面请求。
                        val result = withTimeoutOrNull(60_000) {
                            StudioAiTransport.generate(prepared) { delta ->
                                scope.launch {
                                    if (activeId == id && ready()) emit(JSONObject().put("type", "delta").put("text", delta))
                                }
                            }
                        } ?: return@launch error("ambiguous", "模型请求超时，服务方可能已经计费；未自动重发", true)
                        val amount = result.costYuan?.takeIf { it.isFinite() && it >= 0.0 }?.let { ceil(it * MICROS).toLong() }
                        if (amount != null || result.usage != null) settle(key, amount, result.usage)
                        if (ready()) done(result.body)
                    }
                    else -> error("invalid_request", "未知的工作室模型操作")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: StudioAiTransport.Failure) {
                val amount = e.costYuan?.takeIf { it.isFinite() && it >= 0.0 }?.let { ceil(it * MICROS).toLong() }
                if (dispatched && (e.code == "invalid_response" || e.code == "truncated") && (amount != null || e.usage != null))
                    reservedKey?.let { runCatching { settle(it, amount, e.usage) } }
                when (e.code) {
                    "offline" -> {
                        reservedKey?.let { runCatching { settle(it, 0) } }
                        error("offline", "未能连到模型服务，这次未发送")
                    }
                    "rejected" -> error(e.code, "模型服务拒绝了这次请求；未自动重发", dispatched)
                    "invalid_response", "truncated" ->
                        error(e.code, "模型响应格式无效或达到输出上限；未自动重发", dispatched)
                    "unavailable" -> error(e.code, "该模型当前不可用")
                    "invalid_request" -> error(e.code, "请求内容、工具或输出格式不符合限制")
                    else -> error("ambiguous", "模型未返回可用结果，服务方可能已经计费；未自动重发", dispatched)
                }
            } catch (e: Exception) {
                if (dispatched) error("ambiguous", "模型请求未确认完成，服务方可能已经计费；未自动重发", true)
                else error("unavailable", "宿主未能核验模型或预算，这次未发送")
            } finally {
                if (activeId == id) { activeId = null; activeReply = null; dispatched = false }
            }
        }
    }

    private fun resetRequest() {
        activeId = null
        activeReply = null
        dispatched = false
        job?.cancel()
        job = null
        dialog?.dismiss()
        dialog = null
    }

    private suspend fun models() = withContext(Dispatchers.IO) { StudioAiTransport.models(store.loadSettings()) }

    private suspend fun settle(key: String, amount: Long?, usage: StreamEvent.Usage? = null) =
        withContext(NonCancellable + Dispatchers.IO) {
            ledger.finish(appId, key, amount, usage?.promptTokens, usage?.completionTokens)
        }

    private suspend fun select(models: List<Endpoint>): List<Endpoint>? = if (!ready()) null else withTimeoutOrNull(60_000) {
        suspendCancellableCoroutine { cont ->
            val selected = BooleanArray(models.size)
            val ui = AlertDialog.Builder(activity)
                .setTitle("允许「$label」使用哪些模型？")
                .setMultiChoiceItems(models.map { it.hostLabel() }.toTypedArray(), selected) { _, index, checked -> selected[index] = checked }
                .setNegativeButton("不允许") { _, _ -> if (cont.isActive) cont.resume(null) }
                .setPositiveButton("仅本次打开") { _, _ ->
                    if (cont.isActive) cont.resume(models.filterIndexed { i, _ -> selected[i] }.takeIf { it.isNotEmpty() })
                }.create()
            show(ui) { if (cont.isActive) cont.resume(null) }
            cont.invokeOnCancellation { activity.runOnUiThread { ui.dismiss() } }
        }
    }

    private suspend fun confirm(ep: Endpoint, input: JSONObject, ceiling: Long, output: Int): Boolean =
        if (!ready()) false else withTimeoutOrNull(60_000) {
            suspendCancellableCoroutine { cont ->
                val cost = java.math.BigDecimal.valueOf(ceiling, 6).stripTrailingZeros().toPlainString()
                val visiblePayload = JSONObject().put("messages", input.optJSONArray("messages"))
                    .put("tools", input.optJSONArray("tools")).toString(2)
                val ui = AlertDialog.Builder(activity).setTitle("允许「$label」调用模型？")
                    .setMessage("模型：${ep.hostLabel()}\n费用预算预留：¥$cost，最多 $output 个输出 Token。\n" +
                        "每日预算：此应用 ¥2，全部应用 ¥10，UTC 0 点重置。断线或取消后可能仍计费。\n" +
                        "下列数据会发送给模型服务方。模型只返回内容或操作建议，不执行游戏操作。\n\n$visiblePayload")
                    .setNegativeButton("取消") { _, _ -> if (cont.isActive) cont.resume(false) }
                    .setPositiveButton("确认发送") { _, _ -> if (cont.isActive) cont.resume(true) }.create()
                show(ui) { if (cont.isActive) cont.resume(false) }
                cont.invokeOnCancellation { activity.runOnUiThread { ui.dismiss() } }
            }
        } ?: false

    private fun Endpoint.hostLabel() = model.filterNot { it.isISOControl() }.take(120) +
        " · " + (android.net.Uri.parse(baseUrl).host?.take(160) ?: "地址不可见")

    private fun show(ui: AlertDialog, dismissed: () -> Unit) {
        dialog = ui
        ui.setOnDismissListener {
            if (dialog === ui) dialog = null
            dismissed()
        }
        ui.show()
    }

    companion object {
        private const val MAX_PACKET = 48_000
        private const val MICROS = 1_000_000
        private val ID = Regex("a[0-9a-f]{32}")
        private val REQUEST_KEY = Regex("[A-Za-z0-9][A-Za-z0-9_-]{15,79}")
        private const val CHANNEL = "KaviAiNative"

        fun install(web: WebView, origin: String, appId: String, label: String, visible: () -> Boolean): StudioAiBridge? {
            val activity = web.context.activity() ?: return null
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return null
            val bridge = StudioAiBridge(activity, appId, label.replace(Regex("\\s+"), " ").take(50), visible)
            WebViewCompat.addWebMessageListener(web, CHANNEL, setOf(origin)) { _, message, source, isMain, reply ->
                if (isMain && message.type == WebMessageCompat.TYPE_STRING && source.toString().trimEnd('/') == origin)
                    message.data?.let { bridge.receive(it, reply) }
            }
            return bridge
        }

        private fun Context.activity(): Activity? = when (this) {
            is Activity -> this
            is ContextWrapper -> baseContext.takeUnless { it === this }?.activity()
            else -> null
        }
    }
}
