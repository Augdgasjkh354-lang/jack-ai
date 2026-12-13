package com.jack.ai

import com.jack.ai.data.background.BackgroundBlock
import com.jack.ai.data.integrations.RemoteLink

internal const val REMOTE_FRESH_MS = 30_000L

internal fun remoteFreshLink(link: RemoteLink, confirmedAt: Long, now: Long) =
    if (link == RemoteLink.ONLINE && (confirmedAt < 0 || now - confirmedAt !in 0 until REMOTE_FRESH_MS)) RemoteLink.STALE else link

internal fun remoteBlockedLink(block: BackgroundBlock?) = when (block) {
    BackgroundBlock.NETWORK -> RemoteLink.NETWORK
    BackgroundBlock.SCREEN_OFF, BackgroundBlock.METERED -> RemoteLink.PAUSED
    else -> RemoteLink.RESTRICTED
}

/** 以单次取件开始为基准。正常熄屏留 15 秒余量；过期不追发积压的轮次，失败仍退避。 */
internal fun remotePollDelay(fails: Int, busy: Boolean, interactive: Boolean, allowNetwork: Boolean, elapsed: Long = 0): Long {
    if (!allowNetwork) return 60_000L
    if (fails > 0) return minOf(30_000L, 2_000L * (1 shl minOf(fails, 4)))
    val period = when { busy -> 2_000L; interactive -> 5_000L; else -> 15_000L }
    return (period - elapsed.coerceAtLeast(0L)).coerceAtLeast(250L)
}
