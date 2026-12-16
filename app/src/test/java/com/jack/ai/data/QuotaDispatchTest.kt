package com.jack.ai.data

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.jack.ai.KaviApp
import com.jack.ai.data.background.BackgroundPolicy
import com.jack.ai.data.integrations.RemoteApprovals
import com.jack.ai.data.integrations.RemoteClient
import com.jack.ai.data.integrations.RemoteMessage
import com.jack.ai.tools.RemoteChat
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = KaviApp::class)
class QuotaDispatchTest {
    @Test fun fullQuotaDoesNotDispatchLightweightOrRemoteModelRequests() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val connection = checkNotNull(manager.activeNetwork)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(manager).setNetworkCapabilities(connection, caps)
        assertTrue(BackgroundPolicy.evaluate(app).allowNetwork)

        MockWebServer().use { endpoint ->
            endpoint.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.path == "/api/device/reply") MockResponse().setBody("""{"ok":true}""")
                    else MockResponse().setBody("data: [DONE]\n\n")
            }
            Store(app).updateSettings {
                it.copy(apiKey = "synthetic-unit-key", baseUrl = endpoint.url("/v1").toString(),
                    quotaFiveHours = 1, quotaWeek = 0L)
            }
            Quota.add(app, 1)
            val routine = Routine(kind = "task", title = "合成任务", hour = 8, minute = 0)
            assertTrue(runCatching { Routines.runTask(app, routine) }.exceptionOrNull() is Quota.Reached)
            assertTrue(runCatching { Routines.runTask(app, routine, watch = true) }.exceptionOrNull() is Quota.Reached)

            val remote = RemoteClient(endpoint.url("/").toString(), "synthetic-remote-key", OkHttpClient())
            RemoteChat.reply(app, remote, RemoteMessage(1L, "synthetic", "合成问题", emptyList()), RemoteApprovals(), {})
            val receipt = checkNotNull(endpoint.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("/api/device/reply", receipt.path)
            assertTrue(receipt.body.readUtf8().contains("5 小时额度用完了"))
            assertEquals(1, endpoint.requestCount) // 唯一请求只是站点的错误回执。
        }
    }
}
