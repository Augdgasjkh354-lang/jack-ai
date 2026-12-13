package com.jack.ai.data.integrations

import com.jack.ai.data.SafeFile
import com.jack.ai.data.background.ExitKind
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs

/** 唯一允许记录的事件；不接收请求、站点、文件名、配对信息或异常文字。 */
internal enum class HostTrialEvent(val label: String) {
    SERVICE_START("服务启动"), SERVICE_RESTORED("服务恢复"), SERVICE_EXIT("服务退出"),
    USER_STOP("用户停用远程"), NETWORK("网络信号变化"), POLICY("后台策略变化"),
    THERMAL("温控保护"), STORAGE("存储保护"), BATTERY("低电量保护"),
    ACK_UNKNOWN("签收结果未核实"), TASK_START("任务开始"), TASK_DONE("任务完成"),
    TASK_FAILED("任务失败"), TASK_UNCERTAIN("任务结果不明"),
    BEGIN("测试开始"), END("到达测试时限"), FINISH("提前结束"), INTERRUPTED("跨重启或时基不明，已中断"),
    NO_PERMISSION("测试已撤销"), CLOCK("系统时间发生跳变"), LOST("取件失败"), BACK("再次取件成功"),
    EXIT_SYSTEM("上次进程被系统回收"), EXIT_USER("上次进程有用户停止记录"),
    EXIT_UPGRADE("应用已升级"), EXIT_UNKNOWN("进程重新启动，原因未知"), CHANGE("网络状态改变"),
}

internal enum class TrialNetwork(val label: String) {
    NONE("无默认网络"), UNVERIFIED("未验证互联网"), WIFI("Wi-Fi"), MOBILE("移动"), VPN("VPN"), OTHER("其他"),
}

internal enum class TrialMetric(val label: String) {
    BATTERY("电量 %"), TEMP("电池温度 0.1°C"), PLUG("插电 0/1"), CHARGING("系统报告充电 0/1"),
    THERMAL("系统温控等级"), FREE_RAM("系统可用内存 MiB"), HEAP("本进程托管堆已用 MiB"),
    DISK("应用分区可用 MiB"), FD("本进程文件描述符数"),
}

internal data class TrialVitals(val network: TrialNetwork?, val metrics: Map<TrialMetric, Int>)

// 常见区间每 10 毫秒一档，长尾逐步放宽；只公布分位数上界，不冒充精确采样。
private val bounds = (10..1000 step 10).map { it.toLong() } +
    (1050..3000 step 50).map { it.toLong() } + listOf(3500L, 4000L, 5000L, 7500L, 10000L, 15000L, 30000L, 60000L, Long.MAX_VALUE)

@Serializable private data class MetricRange(
    val first: Int, var last: Int = first, var low: Int = first, var high: Int = first, var samples: Int = 0,
) {
    fun add(value: Int) {
        samples++
        last = value
        low = minOf(low, value)
        high = maxOf(high, value)
    }
}

@Serializable private data class TrialPoint(val offset: Long, val event: HostTrialEvent, val net: TrialNetwork?) {
    fun line() = "+${offset / 1000}s  ${event.label}" + (net?.let { " · ${it.label}" } ?: "")
}

@Serializable private class TrialState(
    val minutes: Int, val origin: Long, val boot: Int?, var wall: Long,
    var observed: Long = 0, var screenOff: Boolean? = null, var offMs: Long = 0, var onMs: Long = 0,
    var finished: Boolean = false, var attempts: Int = 0, var successes: Int = 0,
    var lastOk: Long = 0, var longestGap: Long = 0, var failedSince: Long? = null,
    var longestFailure: Long = 0, var maxLatency: Long = 0, val histogram: IntArray = IntArray(bounds.size),
    var probes: Int = 0, var echoed: Int = 0, var restarts: Int = 0, var lastSample: Long = 0,
    var network: TrialNetwork? = null, val metrics: MutableMap<TrialMetric, MetricRange> = mutableMapOf(),
    var pending: Int? = null, var pendingAt: Long = 0,
    val counts: MutableMap<HostTrialEvent, Int> = mutableMapOf(),
    val recent: MutableList<TrialPoint> = mutableListOf(), var checkpointErrors: Int = 0,
) {
    val duration: Long get() = minutes * 60_000L

    fun note(event: HostTrialEvent, net: TrialNetwork? = null) {
        counts[event] = (counts[event] ?: 0) + 1
        if (recent.size >= 64) recent.removeAt(0)
        recent.add(TrialPoint(observed, event, net))
    }

    fun sample(reading: TrialVitals) {
        if (network != reading.network) {
            network = reading.network
            note(HostTrialEvent.CHANGE, network)
        }
        for ((key, value) in reading.metrics) metrics.getOrPut(key) { MetricRange(value) }.add(value)
        lastSample = observed
    }

    fun heartbeat(ok: Boolean, latency: Long) {
        attempts++
        if (!ok) {
            if (failedSince == null) {
                failedSince = observed
                note(HostTrialEvent.LOST)
            }
            return
        }
        successes++
        val bin = bounds.binarySearch(latency).let { if (it >= 0) it else -it - 1 }
        histogram[bin]++
        maxLatency = maxOf(maxLatency, latency)
        longestGap = maxOf(longestGap, observed - lastOk)
        lastOk = observed
        failedSince?.let {
            note(HostTrialEvent.BACK)
            longestFailure = maxOf(longestFailure, observed - it)
        }
        failedSince = null
    }

    fun percentile(percent: Int): Long? {
        if (successes == 0) return null
        val rank = (percent * successes.toLong() + 99) / 100
        var cumulative = 0
        for (i in histogram.indices) {
            cumulative += histogram[i]
            if (cumulative >= rank) return minOf(bounds[i], maxLatency)
        }
        return null
    }

    fun summary(elapsed: Long, saved: Boolean) = HostTrialSummary(
        !finished, duration, elapsed, offMs, attempts, successes, percentile(95),
        maxOf(longestGap, elapsed - lastOk), restarts, saved, recent.lastOrNull()?.event?.label.orEmpty(),
        recent.asReversed().take(8).map { it.line() },
    )
}

/** 只存最近一次测试。固定容量聚合 + 最近 64 次事件；普通心跳每分钟至多一个检查点。 */
internal class HostTrialLog(root: File) {
    private val file = File(root, "host-trial-v1")
    // 先撤销旁路标记。即使磁盘写满、终止检查点失败，也不能在下次启动时重新开启探测。
    private val armed = File(root, "host-trial-active")
    private var trial: TrialState? = null
    private var saved = true
    private var checkpointAt = 0L

    fun reopen(now: Long, boot: Int?, wall: Long, reason: (Long) -> ExitKind) {
        if (!file.isFile || file.length() !in 1L..65_536L) return
        val s = runCatching { Json.decodeFromString<TrialState>(SafeFile.readText(file)) }.getOrNull() ?: return
        if (s.minutes !in HostTrial.minutes || s.origin < 0 || s.observed !in 0..s.duration ||
            s.recent.size > 64 || s.histogram.size != bounds.size || s.successes !in 0..s.attempts) return
        trial = s
        if (s.finished) return
        if (runCatching { armed.length() in 1..20 && SafeFile.readText(armed) == s.origin.toString() }.getOrDefault(false).not()) {
            end(s, HostTrialEvent.NO_PERMISSION)
            return
        }
        // 跨系统重启不可用手机日期补齐；记录最后可证实的时长，要求重新开始。
        if (boot == null || s.boot != boot || now - s.origin < s.observed) {
            end(s, HostTrialEvent.INTERRUPTED)
            return
        }
        if (!active(now)) return
        s.observed = now - s.origin
        s.screenOff = null
        s.restarts++
        val previous = s.wall
        s.wall = wall
        s.note(when (reason(previous)) {
            ExitKind.USER -> {
                end(s, HostTrialEvent.EXIT_USER)
                return
            }
            ExitKind.SYSTEM -> HostTrialEvent.EXIT_SYSTEM
            ExitKind.UPGRADE -> HostTrialEvent.EXIT_UPGRADE
            ExitKind.UNKNOWN -> HostTrialEvent.EXIT_UNKNOWN
        })
        save(s)
    }

    fun start(minutes: Int, now: Long, boot: Int?, wall: Long, off: Boolean?, sample: TrialVitals, pending: Int? = null): Boolean {
        if (minutes !in HostTrial.minutes || active(now)) return false
        val s = TrialState(minutes, now, boot, wall, screenOff = off, pending = pending?.takeIf { it >= 0 })
        s.sample(sample)
        s.note(HostTrialEvent.BEGIN)
        // 新记录替换前若写失败，上一次完整报告仍可导出。
        if (!runCatching {
                SafeFile.writeText(armed, now.toString())
                SafeFile.writeText(file, Json.encodeToString(s))
            }.isSuccess) return false
        trial = s
        saved = true
        checkpointAt = 0
        return true
    }

    private fun save(s: TrialState): Boolean {
        checkpointAt = s.observed
        saved = runCatching { SafeFile.writeText(file, Json.encodeToString(s)) }.isSuccess
        if (!saved) s.checkpointErrors++
        return saved
    }

    private fun end(s: TrialState, reason: HostTrialEvent): Boolean {
        s.finished = true
        s.note(reason)
        runCatching { armed.delete() }
        return save(s)
    }

    fun active(now: Long): Boolean {
        val s = trial ?: return false
        if (s.finished) return false
        val offset = now - s.origin
        if (offset < s.observed) {
            end(s, HostTrialEvent.INTERRUPTED)
            return false
        }
        if (offset >= s.duration) {
            s.observed = s.duration
            end(s, HostTrialEvent.END)
            return false
        }
        return true
    }

    fun stop(now: Long): Boolean {
        val s = trial ?: return false
        if (!active(now)) return saved
        s.observed = now - s.origin
        return end(s, HostTrialEvent.FINISH)
    }

    fun pending(now: Long, count: Int) {
        val s = trial ?: return
        if (!active(now)) return
        s.pending = count.takeIf { it >= 0 }
        s.pendingAt = now - s.origin
    }

    fun observe(
        now: Long, wall: Long, off: Boolean?, event: HostTrialEvent? = null, pulse: Boolean? = null,
        latency: Long = 0, probe: Boolean? = null, queuedAt: Long? = null, read: () -> TrialVitals,
    ) {
        val s = trial ?: return
        if (!active(now) || (queuedAt != null && queuedAt < s.origin)) return
        val offset = now - s.origin
        val delta = offset - s.observed
        s.observed = offset
        if (abs((wall - s.wall) - delta) > 30_000L) s.note(HostTrialEvent.CLOCK)
        s.wall = wall
        // 只计算同一进程内，两次相邻观测均为非交互态的短区间。AOD 不等于面板关机。
        if (delta <= 65_000L && s.screenOff == off) {
            if (off == true) s.offMs += delta
            if (off == false) s.onMs += delta
        }
        s.screenOff = off
        if (event == HostTrialEvent.USER_STOP) {
            end(s, event)
            return
        }
        if (event != null) s.note(event)
        // 启动前已发出的在途取件，不参与本次统计。
        if (pulse != null && latency in 0..offset) s.heartbeat(pulse, latency)
        if (probe != null) {
            s.probes++
            if (probe) s.echoed++
        }
        if (offset - s.lastSample >= 60_000 || (event == HostTrialEvent.NETWORK && offset - s.lastSample >= 1_000)) s.sample(read())
        if (offset - checkpointAt >= 60_000 || event == HostTrialEvent.SERVICE_EXIT ||
            event == HostTrialEvent.SERVICE_RESTORED) save(s)
    }

    fun summary(now: Long): HostTrialSummary? {
        active(now)
        val s = trial ?: return null
        return s.summary(if (s.finished) s.observed else now - s.origin, saved)
    }

    /** 只由枚举和数字重建。绝不复制私有检查点、绝对时间、系统或任务日志。 */
    fun archive(now: Long): ByteArray? {
        val view = summary(now) ?: return null
        val s = trial ?: return null
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            fun add(name: String, value: String) {
                zip.putNextEntry(ZipEntry(name).apply { time = 315532800000L })
                zip.write(value.toByteArray())
                zip.closeEntry()
            }
            add("report.txt", buildString {
                fun count(event: HostTrialEvent) = s.counts[event] ?: 0
                fun rate(n: Int, d: Int) = if (d == 0) "无样本" else "$n / $d（${n * 1000L / d / 10.0}%）"
                appendLine("Kavi Host · 主机压力测试 v1")
                appendLine("计划 ${s.minutes} 分钟；实际可核对经过 ${view.elapsedMs} ms；${if (view.running) "进行中" else view.lastEvent}")
                appendLine("非交互态估算 ${s.offMs} ms；交互态估算 ${s.onMs} ms；未判定 ${view.elapsedMs - s.onMs - s.offMs} ms。非交互不等于物理黑屏。")
                appendLine("持续在线时间：不可独立证明；未独立核验 ${view.elapsedMs} ms。回执只能证明离散时点，不能证明 iPhone 始终可达。")
                appendLine("已完成取件成功率 ${rate(s.successes, s.attempts)}；首尾在内最大无成功心跳间隔 ${view.maxGapMs} ms（不等同断网）。")
                appendLine("最长取件失败至再次成功或当前：${maxOf(s.longestFailure, view.elapsedMs - (s.failedSince ?: view.elapsedMs))} ms；实际断线时长未知。")
                appendLine("取件耗时（含服务端等待，不是指令送达）：" + listOf(50, 95, 99).joinToString("，") {
                    s.percentile(it)?.let { ms -> "P$it ≤ $ms ms" } ?: "P$it 无样本"
                })
                appendLine("独立合成探测回执成功率（本机观测）${rate(s.echoed, s.probes)}；无样本时须由配对的独立观察端发起探测。")
                appendLine("观测到进程重启 ${s.restarts} 次；原因见事件。仅计本机重新接续的次数，未观测的中断不能反推。")
                appendLine("任务开始 ${count(HostTrialEvent.TASK_START)}、完成 ${count(HostTrialEvent.TASK_DONE)}、失败 ${count(HostTrialEvent.TASK_FAILED)}。")
                appendLine("签收结果未核实 ${count(HostTrialEvent.ACK_UNKNOWN)}、任务结果不明 ${count(HostTrialEvent.TASK_UNCERTAIN)}；请核对原任务，不自动重试。")
                appendLine("最近观测的本机签收台账待核对数：" + (s.pending?.let { "$it（+${s.pendingAt / 1000}s）" } ?: "未知"))
                appendLine("该数字只覆盖采用签收协议的本地台账；签收或执行结果不明时不自动重放。其他未恢复任务须核对原任务。")
                appendLine("不记录任务标识或正文；仅统计窗口内事件，不据汇总推断单条任务已恢复。")
                appendLine("检查点写入失败 ${s.checkpointErrors} 次，最近写入${if (saved) "成功" else "失败"}。突然中断可能丢失最近未落盘样本。")
                appendLine("测试不持有唤醒锁、不主动轮询；按已有事件结算截止点。资源为可得样本的首末与极值，不填补缺口。")
                appendLine("无明确时基或跨设备重启时中断，只保留最后可核对的时长。")
                appendLine()
                appendLine("累计事件（events.csv 只保留最近 64 条）：")
                for ((event, n) in s.counts) appendLine("${event.label}：$n")
            })
            add("events.csv", buildString {
                appendLine("elapsed_ms,event,network")
                for (p in s.recent) appendLine("${p.offset},${p.event.label},${p.net?.label ?: ""}")
            })
            add("resources.csv", buildString {
                appendLine("metric,samples,first,last,min,max")
                for (key in TrialMetric.entries) {
                    val v = s.metrics[key]
                    if (v == null) appendLine("${key.label},0,,,,")
                    else appendLine("${key.label},${v.samples},${v.first},${v.last},${v.low},${v.high}")
                }
            })
            add("pickup-latency.csv", buildString {
                appendLine("upper_ms,count")
                for ((i, n) in s.histogram.withIndex()) if (n > 0) appendLine("${minOf(bounds[i], s.maxLatency)},$n")
            })
        }
        return bytes.toByteArray().takeIf { it.size < 10_000_000 }
    }
}
