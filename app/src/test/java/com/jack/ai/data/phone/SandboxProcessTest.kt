package com.jack.ai.data.phone

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SandboxProcessTest {
    @Test fun cancellationAfterForkBeforeStartupResultStillStopsTheChild() = runBlocking {
        val forked = CountDownLatch(1)
        val returnChild = CountDownLatch(1)
        val child = object : Process() {
            @Volatile var running = true
            override fun destroy() { running = false }
            override fun isAlive() = running
            override fun waitFor() = 0
            override fun waitFor(timeout: Long, unit: TimeUnit) = !running
            override fun exitValue() = if (running) throw IllegalThreadStateException() else 0
            override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun getOutputStream() = ByteArrayOutputStream()
        }
        var reachedRun = false
        val worker = async(Dispatchers.Default) {
            withOwnedSandboxProcess(start = {
                forked.countDown()
                check(returnChild.await(5, TimeUnit.SECONDS))
                child
            }) { reachedRun = true }
        }
        try {
            assertTrue(forked.await(5, TimeUnit.SECONDS))
            worker.cancel()
        } finally { returnChild.countDown() }
        worker.join()
        assertFalse(reachedRun)
        assertFalse(child.isAlive)
    }
}
