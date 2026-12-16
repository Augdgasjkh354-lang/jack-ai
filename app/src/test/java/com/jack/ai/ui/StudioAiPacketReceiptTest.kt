package com.jack.ai.ui

import android.app.Application
import com.jack.ai.api.StudioAiTransport
import com.jack.ai.data.StudioAiLedger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, manifest = Config.NONE)
class StudioAiPacketReceiptTest {
    @Test fun overDepthCanBeRejectedUsingOnlyTheOuterSdkId() {
        val id = "a" + "1".repeat(32)
        val packet = """{"id":"$id","tools":""" + "[".repeat(28) + "1" + "]".repeat(28) + "}"
        assertNull(StudioAiTransport.packet(packet))
        assertEquals(id, studioRejectedPacketId(packet))
        assertNull(studioRejectedPacketId("""{"tools":{"id":"$id"}}"""))
        assertNull(studioRejectedPacketId("""{"id":"x","other":{"id":"$id"}}"""))
    }

    @Test fun cancellationWhileBookingKeepsReleaseOwnershipButNeverPermitsSending() = runBlocking {
        val recording = CompletableDeferred<Unit>()
        val recorded = CompletableDeferred<Unit>()
        var owned = false
        var sent = false
        val call = launch {
            studioReserveOnce({
                recording.complete(Unit)
                recorded.await()
                StudioAiLedger.Result.RESERVED
            }, { owned = true })
            currentCoroutineContext().ensureActive()
            sent = true
        }
        recording.await()
        call.cancel()
        recorded.complete(Unit)
        call.join()
        assertTrue(owned)
        assertFalse(sent)
        studioReserveOnce({ StudioAiLedger.Result.DUPLICATE }) { throw AssertionError("重复请求不能释放原请求的额度") }
        Unit
    }
}
