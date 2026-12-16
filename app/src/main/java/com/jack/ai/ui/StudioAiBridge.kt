package com.jack.ai.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.util.JsonReader
import android.util.JsonToken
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader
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
    private class Call(val id: String, val cancelled: (Boolean) -> Unit) {
        var job: Job? = null
        var networkStarted = false
    }

    private var active: Call? = null
    private var allowed: Map<String, Endpoint>? = null // 每次打开生成独立的模型编号，不暴露设置里的服务编号
    private var grantExpired = false
    private var dialog: AlertDialog? = null
    private var closed = false

    fun reset() {
        grantExpired = grantExpired || allowed != null
        allowed = null
        stop()
    }

    fun close() {
        closed = true
        reset()
        scope.cancel()
    }

    private fun ready() = !closed && !activity.isFinishing && !activity.isDestroyed && visible()
    private fun online() = activity.getSystemService(ConnectivityManager::class.java)?.activeNetwork != null

    private fun receive(raw: String, reply: JavaScriptReplyProxy) {
        val input = if (raw.length <= MAX_PACKET) StudioAiTransport.packet(raw) else null
        val id = (input?.opt("id") as? String ?: studioRejectedPacketId(raw))?.takeIf(STUDIO_AI_ID::matches) ?: return
        fun emit(body: JSONObject) { if (!closed) runCatching { reply.postMessage(body.put("id", id).toString()) } }
        fun error(code: String, message: String, charged: Boolean = false) = emit(
            JSONObject().put("type", "error").put("error", JSONObject().put("code", code)
                .put("message", message).put("possibleCharge", charged))
        )
        fun done(value: JSONObject) = emit(JSONObject().put("type", "done").put("result", value))
        fun duplicate(receipt: StudioAiLedger.Receipt?) {
            val message = when (receipt?.state) {
                StudioAiLedger.State.PREPARED -> "该编号的原请求正在准备，不会重复发送"
                StudioAiLedger.State.NOT_SENT -> "原请求已确认未发送，不会自动重发"
                StudioAiLedger.State.SETTLED -> if (receipt.amountMicros == 0L) "服务方已回报零费用，不会重复发送"
                    else "服务方已回报费用，不会重复发送"
                StudioAiLedger.State.ESTIMATED -> "原请求已有费用估算，不会重复发送"
                StudioAiLedger.State.DISPATCHED, null -> "原请求可能已发送，不会重发；请核对服务方账单"
            }
            error("duplicate", message, receipt?.possibleCharge ?: true)
        }
        fun budget() = error("budget", "日预算不足，这次未发送；可减少输入或输出上限后再确认")
        fun noGrant() = if (grantExpired) error("grant_expired", "临时授权已过期，请在下次主动操作时重新选择模型")
            else error("denied", "请先通过模型列表授权所选模型")
        if (input == null) {
            if (active?.id != id) error("invalid_request", "请求格式无效或超过长度、嵌套限制，未发送")
            return
        }
        val action = input.optString("action")
        if (action == "cancel") {
            if (id == active?.id) stop()
            return
        }
        if (!ready()) return error("unavailable", "只在前台打开的正式工作室应用中可用")
        if (active != null) {
            if (active?.id != id) error("busy", "上一条模型请求还没结束")
            return
        }
        val call = Call(id) { charged ->
            error("cancelled", if (charged) "已停止等待，服务方可能已经计费" else "已取消，未发送", charged)
        }
        active = call
        var reservedKey: String? = null
        call.job = scope.launch {
            try {
                when (action) {
                    "models" -> {
                        if (!online()) return@launch error("offline", "当前没有可用网络")
                        val models = models()
                        if (models.isEmpty()) return@launch error("unavailable", "没有可用于工作室且能核算预算的模型")
                        if (input.optBoolean("reselect", false)) {
                            allowed = null
                            grantExpired = false
                        }
                        val prior = allowed
                        val selected = if (prior == null) select(models)?.associateBy { java.util.UUID.randomUUID().toString() }
                            else prior.filterValues { it in models }
                        if (!ready()) return@launch error("unavailable", "工作室页面已关闭或暂停")
                        if (selected == null) return@launch error("denied", "没有授权模型列表")
                        if (selected.isEmpty()) {
                            allowed = null
                            grantExpired = true
                            return@launch noGrant()
                        }
                        allowed = selected
                        grantExpired = false
                        done(JSONObject().put("models", JSONArray().apply {
                            selected.forEach { (modelId, ep) ->
                                put(JSONObject().put("id", modelId).put("name", ep.model).put("tools", true).put("json", true))
                            }
                        }))
                    }
                    "usage" -> {
                        if (allowed.isNullOrEmpty()) return@launch noGrant()
                        val snapshot = withContext(Dispatchers.IO) { ledger.daySnapshot(appId) }
                        val tokens = snapshot.usage
                        done(JSONObject().put("spentMicros", snapshot.totalMicros).put("dailyMicros", StudioAiLedger.APP_DAILY_MICROS)
                            .put("currency", "CNY")
                            .put("settledMicros", snapshot.settledMicros).put("estimatedMicros", snapshot.estimatedMicros)
                            .put("reservedMicros", snapshot.reservedMicros).put("ambiguousMicros", snapshot.ambiguousMicros)
                            .put("notSentCalls", snapshot.notSentCalls)
                            .put("promptTokens", tokens.promptTokens.takeIf { tokens.reported > 0 } ?: JSONObject.NULL)
                            .put("completionTokens", tokens.completionTokens.takeIf { tokens.reported > 0 } ?: JSONObject.NULL)
                            .put("reportedCalls", tokens.reported).put("unreportedCalls", tokens.unreported))
                    }
                    "generate" -> {
                        val key = input.optString("requestKey")
                        if (!REQUEST_KEY.matches(key)) return@launch error("invalid_request", "缺少有效的请求编号")
                        if (!online()) {
                            if (!allowed.isNullOrEmpty()) {
                                val prior = withContext(Dispatchers.IO) { ledger.receipt(appId, key) }
                                if (prior != null) return@launch duplicate(prior)
                            }
                            return@launch error("offline", "当前没有可用网络")
                        }
                        val ep = allowed?.get(input.optString("model")) ?: return@launch noGrant()
                        if (models().singleOrNull { it.key == ep.key } != ep) {
                            allowed = null
                            grantExpired = true
                            return@launch noGrant()
                        }
                        val prepared = withContext(Dispatchers.Default) { StudioAiTransport.prepare(ep, input) }
                        val ceiling = micros(prepared.reserveYuan) ?: return@launch budget()
                        if (ceiling !in 1..StudioAiLedger.APP_DAILY_MICROS) return@launch budget()
                        val preflight = withContext(Dispatchers.IO) { ledger.preflight(appId, key, ceiling) }
                        when (preflight.block) {
                            StudioAiLedger.Result.DUPLICATE -> return@launch duplicate(preflight.receipt)
                            StudioAiLedger.Result.BUDGET -> return@launch budget()
                            else -> Unit
                        }
                        if (!confirm(ep, input, ceiling, prepared.maxOutputTokens) || !ready())
                            return@launch error("denied", "没有确认这次模型请求")
                        // 只在确实取得这次预占后才可释放；IO 返回时即使被取消也不能丢掉归属。
                        val reservation = studioReserveOnce(
                            reserve = { withContext(Dispatchers.IO) { ledger.reserve(appId, key, ceiling) } },
                            own = { reservedKey = key },
                        )
                        currentCoroutineContext().ensureActive()
                        when (reservation) {
                            StudioAiLedger.Result.DUPLICATE -> return@launch duplicate(withContext(Dispatchers.IO) { ledger.receipt(appId, key) })
                            StudioAiLedger.Result.BUDGET -> return@launch budget()
                            StudioAiLedger.Result.RESERVED -> Unit
                        }
                        if (!ready() || !online()) return@launch error("offline", "页面或网络已不可用，这次未发送")
                        if (models().singleOrNull { it.key == ep.key } != ep) {
                            allowed = null
                            grantExpired = true
                            return@launch noGrant()
                        }
                        val fenced = withContext(Dispatchers.IO) { ledger.markDispatched(appId, key) }
                        currentCoroutineContext().ensureActive()
                        if (!fenced || active !== call || !ready()) return@launch error("unavailable", "请求或页面已改变，这次未发送")
                        call.networkStarted = true
                        val wantsDeltas = input.optBoolean("wantsDeltas", true)
                        val result = withTimeoutOrNull(60_000) {
                            StudioAiTransport.generate(prepared) { delta ->
                                if (wantsDeltas) scope.launch {
                                    if (active === call && ready()) emit(JSONObject().put("type", "delta").put("text", delta))
                                }
                            }
                        } ?: return@launch error("ambiguous", "模型请求超时，服务方可能已经计费；未自动重发", true)
                        val amount = micros(result.costYuan)
                        if (amount != null || result.usage != null) settle(key, amount, result.usage, result.providerReportedCost)
                        if (active === call && ready()) done(result.body)
                    }
                    else -> error("invalid_request", "未知的工作室模型操作")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: StudioAiTransport.Failure) {
                val amount = micros(e.costYuan)
                if (call.networkStarted && e.code in setOf("invalid_response", "truncated") && (amount != null || e.usage != null))
                    reservedKey?.let { runCatching { settle(it, amount, e.usage, e.providerReportedCost) } }
                if (e.code == "offline") reservedKey?.let { runCatching { notSent(it) } }
                if (active !== call) return@launch
                when (e.code) {
                    "offline" -> error("offline", "未能连到模型服务，这次未发送")
                    "rejected" -> error(e.code, "模型服务拒绝了这次请求；未自动重发", call.networkStarted)
                    "invalid_response", "truncated" ->
                        error(e.code, "模型响应无效或不完整；未自动重发", call.networkStarted)
                    "unavailable" -> error(e.code, "该模型当前不可用", call.networkStarted)
                    "invalid_request" -> error(e.code, "请求内容、工具或输出格式不符合限制", call.networkStarted)
                    else -> error("ambiguous", "模型未返回可用结果，服务方可能已经计费；未自动重发", call.networkStarted)
                }
            } catch (_: Exception) {
                if (active === call) {
                    if (call.networkStarted) error("ambiguous", "模型请求未确认完成，服务方可能已经计费；未自动重发", true)
                    else error("unavailable", "宿主未能核验模型或预算，这次未发送")
                }
            } finally {
                if (!call.networkStarted) reservedKey?.let { runCatching { notSent(it) } }
                if (active === call) active = null
            }
        }
    }

    private fun stop() {
        val call = active
        active = null
        call?.cancelled?.invoke(call.networkStarted)
        call?.job?.cancel()
        dialog?.dismiss()
        dialog = null
    }

    private suspend fun models() = withContext(Dispatchers.IO) { StudioAiTransport.models(store.loadSettings()) }
    private fun micros(yuan: Double?) = yuan?.takeIf { it.isFinite() && it >= 0.0 }?.let { ceil(it * MICROS).toLong() }
    private suspend fun notSent(key: String) = withContext(NonCancellable + Dispatchers.IO) {
        ledger.markNotSent(appId, key, allowDispatched = true)
    }

    private suspend fun settle(key: String, amount: Long?, usage: StreamEvent.Usage?, providerReportedCost: Boolean) =
        withContext(NonCancellable + Dispatchers.IO) {
            ledger.finish(appId, key, amount, usage?.promptTokens, usage?.completionTokens,
                providerReportedCost = amount != null && providerReportedCost)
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

private val STUDIO_AI_ID = Regex("a[0-9a-f]{32}")

/** 只认 SDK 放在信封首字段的短编号；严格正文解析失败时也能回参数错误，不借此接收正文。 */
internal fun studioRejectedPacketId(raw: String): String? = runCatching {
    JsonReader(StringReader(raw.take(128))).use { reader ->
        reader.beginObject()
        if (!reader.hasNext() || reader.nextName() != "id" || reader.peek() != JsonToken.STRING) null
        else reader.nextString().takeIf(STUDIO_AI_ID::matches)
    }
}.getOrNull()

/** 落盘成功与记录归属不可被取消隔开；归属只授予这次真正取得预占的调用。 */
internal suspend fun studioReserveOnce(
    reserve: suspend () -> StudioAiLedger.Result, own: () -> Unit,
): StudioAiLedger.Result = withContext(NonCancellable) {
    reserve().also { if (it == StudioAiLedger.Result.RESERVED) own() }
}
