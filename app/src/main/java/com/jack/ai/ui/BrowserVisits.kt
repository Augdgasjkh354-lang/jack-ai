package com.jack.ai.ui

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** 每次浏览器操作只在原来的可交互期间有效。退后台、锁屏即失效，回到前台不复活旧操作。主线程使用。 */
internal class BrowserVisit : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BrowserVisit>
}

// 进入排队或等待授权时就记住当前前台周期，不在等待期间开启调试。
internal class BrowserWindow

internal class BrowserVisits {
    var window = BrowserWindow()
        private set
    private val active = mutableSetOf<BrowserVisit>()

    fun begin(visible: Boolean, parent: BrowserVisit? = null, requested: BrowserWindow? = window) = BrowserVisit().also {
        if (visible && requested === window && (parent == null || valid(parent))) active += it
    }

    fun valid(visit: BrowserVisit?) = visit != null && visit in active
    fun end(visit: BrowserVisit) = active.remove(visit) && active.isEmpty()
    fun revoke() {
        window = BrowserWindow()
        active.clear()
    }
}
