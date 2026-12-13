package com.jack.ai

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.jack.ai.data.background.BackgroundPolicy

/** 只随已获准的前台工作存在。系统信号可以缩短或收回锁，但不会刷新任务最后进展时间。 */
internal class WorkWake(private val ctx: Context, private val changed: () -> Unit) {
    private val power = ctx.getSystemService(PowerManager::class.java)
    private var lock: PowerManager.WakeLock? = null
    private var until = 0L
    private var lease = 0L
    private val unregister = mutableListOf<() -> Unit>()

    fun observe() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = changed()
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        runCatching {
            ContextCompat.registerReceiver(ctx, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            unregister += { ctx.unregisterReceiver(receiver) }
        }
        if (Build.VERSION.SDK_INT >= 29 && power != null) runCatching {
            val listener = PowerManager.OnThermalStatusChangedListener { changed() }
            power.addThermalStatusListener(listener)
            unregister += { power.removeThermalStatusListener(listener) }
        }
        unregister += BackgroundPolicy.register(ctx, changed)
        sample()
    }

    fun sample() {
        lease = runCatching { BackgroundPolicy.evaluate(ctx).wakeMillis }.getOrDefault(0L)
    }

    /** 到期后不靠定时器续锁。只有实际流式输出、工具进度或步骤切换会推进 deadline。 */
    fun update(lastProgress: Long?) {
        val now = SystemClock.elapsedRealtime()
        val deadline = (lastProgress ?: 0L) + lease
        if (lease == 0L || lastProgress == null || deadline <= now) {
            release()
            return
        }
        if (lock?.isHeld == true && deadline >= until && deadline - until < lease / 3) return
        runCatching {
            val w = lock ?: power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Kavi:work")
                ?.apply { setReferenceCounted(false) }?.also { lock = it } ?: return
            w.acquire(deadline - now)
            until = deadline
        }.onFailure { release() }
    }

    private fun release() {
        runCatching { lock?.takeIf { it.isHeld }?.release() }
        until = 0L
    }

    fun close() {
        release()
        unregister.forEach { runCatching(it) }
        unregister.clear()
    }
}
