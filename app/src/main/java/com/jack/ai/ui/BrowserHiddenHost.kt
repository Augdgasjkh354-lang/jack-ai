package com.jack.ai.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay

/**
 * Kavi 在操作浏览器、而回答里的实时画面（[BrowserLive]）不在屏幕上时（滑走了，或这条回答还没用到浏览器），
 * 网页窗口放在这里：没放进任何界面的网页窗口截不出图、网页也不好好跑。
 *
 * 以前这里是聊天页右上角的一个悬浮小窗，会盖住回答；现在只留一个看不见的落点（整屏大小排版，只露出 1dp），
 * 要看 Kavi 在干什么就看回答里的实时画面，滑上去就有。
 */
@Composable
fun BrowserHiddenHost(modifier: Modifier = Modifier, working: Boolean = true, convId: String = "") {
    // 闲置首页不初始化浏览器，也不用每半秒查一次后台标签页。
    if (!working) return
    val b = JackBrowser
    if (b.inlineHosts > 0) return
    val last = b.agentAt
    if (last == 0L) return
    // 网页窗口不是 Compose 状态。先订阅代次，异步唤醒或重建之后也能重新挂载。
    val generation = b.hostGen
    var now by remember(last) { mutableLongStateOf(System.currentTimeMillis()) }
    if (!b.agentActive(now)) return
    LaunchedEffect(last) {
        while (true) { delay(5_000); now = System.currentTimeMillis() }
    }
    val ctx = LocalContext.current
    // 从实时画面切回来时先取对话自己的标签页，别先把别人的网页搬过来一帧。
    fun ownTab() = com.jack.ai.tools.BrowserLock.tabForConv(convId)?.takeIf { it.web != null }
    var agentTab by remember(convId, generation) { mutableStateOf(ownTab()) }
    LaunchedEffect(convId, generation) {
        while (true) { delay(500); agentTab = ownTab() }
    }
    // 用户正开着浏览器页看这一页：不从它那里拿走（拿走的话浏览器页只剩一块空底），等用户离开浏览器页再来要
    if (!b.chatMayHost(agentTab?.web ?: b.tab.web)) return
    val dm = ctx.resources.displayMetrics
    val density = LocalDensity.current
    val fullW = with(density) { dm.widthPixels.toDp() }
    val fullH = with(density) { dm.heightPixels.toDp() }
    Box(modifier.size(1.dp).clipToBounds()) {
        val own = agentTab
        key(generation, own) {
            AndroidView(
                factory = { own?.web?.let { w -> (w.parent as? android.view.ViewGroup)?.removeView(w); w } ?: b.claim(ctx) },
                modifier = Modifier.wrapContentSize(Alignment.TopStart, unbounded = true).requiredSize(fullW, fullH),
            )
            DisposableEffect(Unit) { onDispose { b.release(ctx, handBack = false) } }
        }
    }
}
