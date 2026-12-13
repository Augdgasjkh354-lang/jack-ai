package com.jack.ai

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import com.jack.ai.chat.ReplyEngine
import com.jack.ai.ui.BrowserCdp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** 进程一起来就装上闪退记录：后台服务、定时任务、无障碍这些不经过主界面的入口闪退了也记得到。 */
class KaviApp : Application(), ViewModelStoreOwner {
    // 回答还通过现有对话状态保存和显示。界面重建时重新订阅同一份状态和确认请求。
    override val viewModelStore = ViewModelStore()
    private val chat = lazy {
        ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory.getInstance(this))[ChatViewModel::class.java]
    }
    internal val chatViewModel: ChatViewModel by chat
    /** 后台通知只看已加载的状态，不能为读隐私设置提前启动主界面。 */
    internal val loadedState: UiState? get() = if (chat.isInitialized()) chat.value.state.value else null
    internal val replyEngine = ReplyEngine(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))

    // 只认真正能操作的前台界面。前台服务、画中画和解锁提示都不能代替它。
    private val resumed = mutableSetOf<Activity>()
    internal val browserInputVisible: Boolean get() = resumed.any { activity ->
        !activity.isFinishing && !activity.isDestroyed && when (activity) {
            is MainActivity -> activity.browserInputAllowed
            is com.jack.ai.ui.BrowserActivity -> activity.browserInputAllowed && !activity.isInPictureInPictureMode
            else -> false
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) {
                resumed.add(activity)
                BrowserDownloadService.policyChanged()
            }
            override fun onActivityPaused(activity: Activity) {
                if (resumed.remove(activity) && !browserInputVisible) BrowserCdp.background()
                BrowserDownloadService.policyChanged()
            }
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) { resumed.remove(activity) }
        })
        CrashLog.install(this)
        val main = android.os.Build.VERSION.SDK_INT < 28 || getProcessName() == packageName
        if (main) com.jack.ai.data.Backup.recover(this)
        // 离线语音识别要知道模型放在哪
        com.jack.ai.api.LocalAsr.init(this)
        // ChatGPT 登录的令牌单独存，前台、后台任务发请求前都要现取
        com.jack.ai.data.integrations.ChatGptAuth.init(this)
        com.jack.ai.data.integrations.ChatGptUsage.init(this)
        // 连接器的登录令牌续过了：存回设置（前台、后台任务都走这里）
        com.jack.ai.data.integrations.McpLogin.save = { s ->
            com.jack.ai.data.Store(this).updateSettings { cur -> cur.copy(mcpServers = cur.mcpServers.map { if (it.id == s.id) it.copy(oauth = s.oauth) else it }) }
        }
        // 上次攒下的闪退报告：后台发到 GitHub Issues。只在主进程发（别的进程也会走到这里，免得重复发）；单元测试里不发
        if (!main || android.os.Build.FINGERPRINT == "robolectric") return
        // 上次是在底层崩掉或卡死被系统杀的（网页组件常这样）：补记下来，主界面打开时弹框、稍后上报
        runCatching { CrashLog.collectExits(this) }
        if (android.os.Build.VERSION.SDK_INT >= 31 && com.jack.ai.data.Store(this).loadSettings().phoneBackground) {
            com.wangzan101.mika.cap.phone.PhoneServices.of(this).shellManager.start()
        }
        // 思路来自 deepseek-ai/deepseek-harness packages/goal/goal-round-driver/，MIT。
        com.jack.ai.data.Goals.recover(this)
        Thread {
            runCatching { CrashLog.upload(this, com.jack.ai.data.Store(this).loadSettings().githubToken) }
        }.apply { isDaemon = true; name = "crash-upload" }.start()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) BrowserCdp.background()
    }
}
