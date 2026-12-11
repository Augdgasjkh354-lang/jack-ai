package com.jack.ai.ui

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.webkit.JavascriptInterface
import android.webkit.WebView

/** 只提供宿主堆用量和短促的系统触觉反馈。 */
internal class GameDevice(private val web: WebView, private val ai: Boolean) : ComponentCallbacks2 {
    private var lastTick = 0L

    @JavascriptInterface fun canAsk() = ai

    @JavascriptInterface fun heapMiB(): Int {
        val vm = Runtime.getRuntime()
        return ((vm.totalMemory() - vm.freeMemory()) / 1048576).toInt()
    }

    @JavascriptInterface fun tick() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTick < 100) return
        lastTick = now
        web.post {
            if (web.isShown && web.hasWindowFocus()) web.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit
    override fun onLowMemory() = trim()
    override fun onTrimMemory(level: Int) = trim()
    private fun trim() {
        web.post {
            if (web.isAttachedToWindow) web.evaluateJavascript("window.dispatchEvent(new Event('kaviTrim'))", null)
        }
    }
}
