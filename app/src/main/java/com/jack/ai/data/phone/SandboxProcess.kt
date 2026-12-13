package com.jack.ai.data.phone

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** fork 成功后立即登记，即使结果回到调用协程之前被取消，仍能停止子进程。 */
internal suspend fun <T> withOwnedSandboxProcess(start: () -> Process, run: suspend (Process) -> T): T {
    var owned: Process? = null
    try {
        currentCoroutineContext().ensureActive()
        val child = withContext(Dispatchers.IO + NonCancellable) { start().also { owned = it } }
        return run(child)
    } finally {
        owned?.let { stopSandboxProcess(it) }
    }
}

internal suspend fun stopSandboxProcess(child: Process) {
    if (!child.isAlive) return
    withContext(NonCancellable + Dispatchers.IO) {
        child.destroy()
        if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly()
    }
}
