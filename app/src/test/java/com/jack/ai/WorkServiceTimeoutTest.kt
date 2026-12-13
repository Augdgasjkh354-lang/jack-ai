package com.jack.ai

import android.app.Application
import android.content.pm.ServiceInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WorkServiceTimeoutTest {
    @Test fun timeoutStopsServiceAndPreventsProgressFromReacquiringWakeLock() {
        val ctx = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildService(WorkService::class.java).create()
        val service = controller.get()
        try {
            WorkService.start(ctx, "timeout", "任务", true)
            val wake = ShadowPowerManager.getLatestWakeLock()
            assertTrue(wake.isHeld)
            service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertFalse(wake.isHeld)
            WorkService.progress(ctx, "timeout", "任务", "还有进度", true)
            assertFalse(wake.isHeld)
            service.onStartCommand(null, 0, 2)
            assertTrue(wake.isHeld)
        } finally {
            WorkService.finish(ctx, "timeout", "任务", "", true, notifyResult = false)
            controller.destroy()
        }
    }
}
