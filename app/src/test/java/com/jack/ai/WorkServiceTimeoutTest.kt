package com.jack.ai

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Looper
import android.os.PowerManager
import com.jack.ai.tools.TaskCheckpoint
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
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
    private fun screenOff() = RuntimeEnvironment.getApplication().apply {
        shadowOf(getSystemService(PowerManager::class.java)).setIsInteractive(false)
        shadowOf(getSystemService(BatteryManager::class.java)).setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, 80)
        shadowOf(this).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test fun timeoutStopsServiceAndPreventsProgressFromReacquiringWakeLock() {
        val ctx = screenOff()
        val controller = Robolectric.buildService(WorkService::class.java).create()
        val service = controller.get()
        val visible = MainActivity.visible
        try {
            WorkService.start(ctx, "timeout", "任务", true)
            assertFalse(ShadowPowerManager.getLatestWakeLock()?.isHeld == true)
            service.onStartCommand(shadowOf(ctx).nextStartedService, 0, 1)
            val wake = ShadowPowerManager.getLatestWakeLock()
            assertTrue(wake.isHeld)
            service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            assertTrue(shadowOf(service).isStoppedBySelf)
            MainActivity.visible = false
            val blocked = runCatching { runBlocking { WorkService.awaitTurn(ctx, "timeout") } }.exceptionOrNull()
            assertTrue(blocked is TaskCheckpoint.Blocked)
            assertFalse(wake.isHeld)
            WorkService.progress(ctx, "timeout", "任务", "还有进度", true)
            assertFalse(wake.isHeld)
            service.onStartCommand(null, 0, 2)
            assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
            assertNull(shadowOf(ctx.getSystemService(NotificationManager::class.java)).getNotification(WorkTaskNotifications.ID))
            // 重新回到前台、用户发起新任务，系统准入后才可重新拿锁。
            MainActivity.visible = true
            WorkService.start(ctx, "next", "新任务", false)
            service.onStartCommand(shadowOf(ctx).nextStartedService, 0, 3)
            assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        } finally {
            WorkService.finish(ctx, "timeout", "任务", "", true, notifyResult = false)
            WorkService.finish(ctx, "next", "", "", false, notifyResult = false)
            MainActivity.visible = visible
            controller.destroy()
        }
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test fun cancelledStartAcknowledgesForegroundContractWithoutRevivingTaskOrLosingSuccessor() {
        val ctx = screenOff()
        val controller = Robolectric.buildService(WorkService::class.java).create()
        val service = controller.get()
        try {
            val old = WorkService.start(ctx, "ended", "", true)
            val delayed = shadowOf(ctx).nextStartedService
            WorkService.finish(ctx, "ended", "", "", true, notifyResult = false)
            val current = WorkService.start(ctx, "next", "", false)
            val valid = shadowOf(ctx).nextStartedService
            service.onStartCommand(delayed, 0, 1)
            assertEquals(WorkTaskNotifications.ID, shadowOf(service).lastForegroundNotificationId)
            assertTrue(shadowOf(service).isForegroundStopped)
            assertFalse(WorkService.owns("ended", old))
            assertFalse(ShadowPowerManager.getLatestWakeLock()?.isHeld == true)
            assertNull(shadowOf(ctx.getSystemService(NotificationManager::class.java)).getNotification(WorkTaskNotifications.ID))
            service.onStartCommand(valid, 0, 2)
            assertTrue(WorkService.owns("next", current))
            assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        } finally {
            WorkService.finish(ctx, "ended", "", "", true, notifyResult = false)
            WorkService.finish(ctx, "next", "", "", false, notifyResult = false)
            controller.destroy()
        }
    }

    @Test fun pauseAtBoundaryReleasesWakeAndWaitsForExplicitReadmission() = runBlocking {
        val ctx = screenOff()
        val controller = Robolectric.buildService(WorkService::class.java).create()
        val service = controller.get()
        val visible = MainActivity.visible
        try {
            MainActivity.visible = true
            val job = Job()
            val token = WorkService.start(ctx, "a", "", true, canPause = true, ownerJob = job)
            service.onStartCommand(shadowOf(ctx).nextStartedService, 0, 1)
            assertTrue("a" in WorkService.pausableIds.value)
            assertTrue(WorkService.pause(ctx, "a"))
            assertTrue("a" in WorkService.pauseRequestedIds.value)
            assertFalse("a" in WorkService.pausedIds.value)
            assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
            var saved = 0
            val next = async(start = CoroutineStart.UNDISPATCHED) { WorkService.awaitTurn(ctx, "a") { saved++ } }
            assertEquals(1, saved)
            assertTrue("a" in WorkService.pausedIds.value)
            assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
            assertFalse(next.isCompleted)
            assertTrue(WorkService.resume(ctx, "a"))
            assertFalse(next.isCompleted)
            service.onStartCommand(shadowOf(ctx).nextStartedService, 0, 2)
            shadowOf(Looper.getMainLooper()).idle()
            withTimeout(2_000) { next.await() }
            assertTrue(WorkService.pausedIds.value.isEmpty())
            assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
            WorkService.waiting(ctx, "a", true)
            assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
            job.cancel()
            WorkService.waiting(ctx, "a", false)
            assertNull(shadowOf(ctx).nextStartedService)
            val newer = WorkService.start(ctx, "a", "", false)
            WorkService.finish(ctx, "a", "", "", true, notifyResult = false, token = token)
            assertTrue(WorkService.owns("a", newer))
        } finally {
            WorkService.finish(ctx, "a", "", "", true, notifyResult = false)
            MainActivity.visible = visible
            controller.destroy()
        }
    }

    @Test fun serviceProgressNeverContainsArgumentsAndSameHashDoesNotRedirectTaps() {
        val ctx = screenOff()
        val controller = Robolectric.buildService(WorkService::class.java).create()
        val service = controller.get()
        try {
            WorkService.start(ctx, "Aa", "秘密标题", true)
            service.onStartCommand(shadowOf(ctx).nextStartedService, 0, 1)
            WorkService.progress(ctx, "Aa", "秘密标题", "秘密搜索词", true)
            val manager = shadowOf(ctx.getSystemService(NotificationManager::class.java))
            val n = manager.getNotification(WorkTaskNotifications.ID)
            for (v in listOf(n, n.publicVersion)) {
                for (key in listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT))
                    assertFalse(v.extras.getCharSequence(key).toString().contains("秘密"))
            }
            assertTrue(n.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
            WorkService.start(ctx, "BB", "", false)
            assertEquals("${ctx.packageName}.OPEN_RUNNING_TASKS",
                shadowOf(manager.getNotification(WorkTaskNotifications.ID).contentIntent).savedIntent.action)
            WorkService.finish(ctx, "Aa", "", "", true, notifyResult = false)
            assertEquals("Aa", shadowOf(n.contentIntent).savedIntent.getStringExtra("convId"))
            assertEquals("BB", shadowOf(manager.getNotification(WorkTaskNotifications.ID).contentIntent).savedIntent.getStringExtra("convId"))
        } finally {
            WorkService.finish(ctx, "Aa", "", "", true, notifyResult = false)
            WorkService.finish(ctx, "BB", "", "", false, notifyResult = false)
            controller.destroy()
        }
    }
}
