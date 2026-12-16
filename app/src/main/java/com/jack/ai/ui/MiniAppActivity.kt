package com.jack.ai.ui

import com.jack.ai.R
import com.jack.ai.data.MiniApps
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.*
import androidx.compose.ui.unit.dp
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.ui.Modifier
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.jack.ai.data.Store
import java.io.File

/**
 * 放到桌面的小工具：点桌面上的图标直接打开这个小工具，不用先进聊天找。
 * 思路来自 Momoding 的「小应用放到桌面」（只借思路，没有用它的代码）。
 */
open class MiniAppActivity : ComponentActivity() {
    /** 在 Kavi 里点开的（不是桌面图标）：顶栏多「关闭」「放到桌面」「分享」。 */
    protected open val inApp = false
    private var studio: com.jack.ai.data.AppStudio? = null
    private var trial: File? = null
    private var trialFailed = false
    private var animateReturn = false

    @Suppress("DEPRECATION")
    override fun finish() {
        super.finish()
        if (animateReturn && android.os.Build.VERSION.SDK_INT < 34) {
            overridePendingTransition(R.anim.mini_app_reveal, R.anim.mini_app_exit)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        studio?.running(false)
        if (isFinishing) trial?.let { dir -> kotlin.concurrent.thread { dir.deleteRecursively() } }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val file = if (inApp) intent.getStringExtra(EXTRA_PATH)?.let(::File)?.takeIf { it.isFile && it.name.endsWith(".html", true) }
            else safeFile(this, intent.getStringExtra(EXTRA_PATH))
        if (file != null && MiniApps.installed(this, file)) {
            if (MiniApps.preview(this, file)) trial = file.parentFile!!.parentFile
            else {
                val local = com.jack.ai.data.AppStudio(file)
                if (!local.running(true)) {
                    android.widget.Toast.makeText(this, "工作室正在备份或恢复，请稍后打开", android.widget.Toast.LENGTH_SHORT).show()
                    finish()
                    return
                }
                studio = local
            }
        }
        val preview = if (trial != null && file != null) StudioTrial.session(file) else null
        val game = file != null && runCatching { MiniApps.game(file) }.getOrDefault(false)
        if (file != null && MiniApps.landscape(file)) requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else if (game) requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        val title = file?.let { MiniApps.title(it) }.orEmpty()
        if (file != null) runCatching { MiniApps.recent(file).apply { parentFile?.mkdirs(); writeText("") } }
        val settings = Store(this).loadSettings()
        // 只在 Kavi 内部返回时收起窗口，不接管网页后退、游戏暂停和桌面快捷方式。
        animateReturn = inApp && settings.richMotion && !animationsOff(this)
        if (animateReturn && android.os.Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, R.anim.mini_app_reveal, R.anim.mini_app_exit)
        }
        setContent {
            JackTheme(settings.themeMode, settings.accent, settings.fontScale, settings.appIcon, settings.fontChoice, richFx = settings.richMotion) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    if (file == null) Text("这个小工具找不到了（可能对话被删了或文件改了名）。可以回到 Kavi 里重新放一次。", Modifier.padding(androidx.compose.ui.unit.Dp(24f)))
                    else {
                        var compact by remember { mutableStateOf(game && trial == null) }
                        var paused by remember { mutableStateOf(false) }
                        var error by remember { mutableStateOf<String?>(null) }
                        var reload by remember { mutableIntStateOf(0) }
                        var trialWeb by remember(reload) { mutableStateOf<Pair<android.webkit.WebView, List<String>>?>(null) }
                        fun pause() { paused = true; compact = false }
                        androidx.activity.compose.BackHandler(game && !paused) { pause() }
                        Scaffold(topBar = {
                            if (!compact) TopAppBar(
                                title = { Text(if (trial == null) title else "试用 · $title", maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                                navigationIcon = { IconButton(onClick = { finish() }) { Icon(Icons.Default.Close, "关闭") } },
                                actions = {
                                    if (preview != null && !paused) {
                                        trialWeb?.let { (web, failures) -> key(web) { StudioTrialButton(preview, web, failures) { finish() } } }
                                    }
                                    if (inApp && trial == null && MiniApps.visible(this@MiniAppActivity, file)) {
                                        TextButton(onClick = {
                                            if (!pin(this@MiniAppActivity, file)) android.widget.Toast.makeText(this@MiniAppActivity, "无法放到桌面", android.widget.Toast.LENGTH_SHORT).show()
                                        }) { Text("桌面") }
                                        if (!MiniApps.installed(this@MiniAppActivity, file)) TextButton(onClick = {
                                            shareFile(this@MiniAppActivity, com.jack.ai.data.GeneratedFile(file.name, file.absolutePath, "text/html", file.length()))
                                        }) { Text("分享") }
                                    }
                                    TextButton(onClick = { compact = true; paused = false }) { Text(if (paused) "继续" else "沉浸") }
                                },
                            )
                        }) { p ->
                            Column(Modifier.padding(p).fillMaxSize()) {
                                error?.let { msg ->
                                    Text(msg, color = MaterialTheme.colorScheme.error, maxLines = 2)
                                    Row {
                                        TextButton(onClick = { error = null; reload++ }) { Text("重新打开") }
                                        TextButton(onClick = { error = null }) { Text("知道了") }
                                    }
                                }
                                Box(Modifier.weight(1f)) {
                                    key(reload) { AppWebView(file, Modifier.fillMaxSize(), inline = false, paused = paused,
                                        onTrialView = if (preview == null) null else { web -> trialWeb = web },
                                        onReady = { if (trial != null && !trialFailed) setResult(RESULT_OK) },
                                        onError = {
                                            error = it
                                            if (trial != null) {
                                                trialFailed = true
                                                setResult(RESULT_CANCELED)
                                            }
                                        }) }
                                    if (compact) TextButton(onClick = { if (game) pause() else compact = false },
                                        modifier = Modifier.align(androidx.compose.ui.Alignment.TopEnd)) { Text("•••") }
                                    if (paused) Surface(Modifier.fillMaxSize()) {
                                        Box(contentAlignment = androidx.compose.ui.Alignment.Center) {
                                            Button(onClick = { compact = true; paused = false }) { Text("继续游戏") }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val EXTRA_PATH = "path"

        /** 在 Kavi 里全屏打开（和桌面图标同一个页面，只是留在 Kavi 的任务里，关掉回到原处）。 */
        fun viewIntent(ctx: Context, file: File): Intent =
            Intent(ctx, MiniAppViewActivity::class.java).putExtra(EXTRA_PATH, file.absolutePath)

        /** 只开 Kavi 自己文件夹里的 html（桌面图标里的路径不能拿来读别处的文件）。 */
        fun safeFile(ctx: Context, path: String?): File? {
            val f = path?.let { File(it).canonicalFile } ?: return null
            val base = ctx.filesDir.canonicalPath + File.separator
            return f.takeIf { it.path.startsWith(base) && MiniApps.visible(ctx, it) && it.isFile && it.name.endsWith(".html", true) }
        }

        /** 请桌面放一个图标；桌面不支持时返回 false。 */
        fun pin(ctx: Context, file: File): Boolean {
            if (!MiniApps.visible(ctx, file)) return false
            if (!ShortcutManagerCompat.isRequestPinShortcutSupported(ctx)) return false
            val intent = Intent(ctx, MiniAppActivity::class.java).setAction(Intent.ACTION_VIEW)
                .putExtra(EXTRA_PATH, file.absolutePath).addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            val info = ShortcutInfoCompat.Builder(ctx, "app-" + file.absolutePath.hashCode().toUInt().toString(16))
                .setShortLabel(MiniApps.title(file).take(20))
                .setIcon(IconCompat.createWithResource(ctx, com.jack.ai.R.mipmap.ic_launcher_k))
                .setIntent(intent).build()
            return ShortcutManagerCompat.requestPinShortcut(ctx, info, null)
        }
    }
}

/** 在 Kavi 里点「全屏」打开小工具。不用对话框：对话框窗口在新版安卓上量不准高度，底部会被挡住。 */
class MiniAppViewActivity : MiniAppActivity() {
    override val inApp = true
}
