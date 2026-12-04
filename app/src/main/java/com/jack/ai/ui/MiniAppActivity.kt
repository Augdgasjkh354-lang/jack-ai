package com.jack.ai.ui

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

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val file = if (inApp) intent.getStringExtra(EXTRA_PATH)?.let(::File)?.takeIf { it.isFile && it.name.endsWith(".html", true) }
            else safeFile(this, intent.getStringExtra(EXTRA_PATH))
        val settings = Store(this).loadSettings()
        setContent {
            JackTheme(settings.themeMode, settings.accent, settings.fontScale, settings.appIcon, settings.fontChoice, richFx = settings.richMotion) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    if (file == null) Text("这个小工具找不到了（可能对话被删了或文件改了名）。可以回到 Kavi 里重新放一次。", Modifier.padding(androidx.compose.ui.unit.Dp(24f)))
                    else Scaffold(topBar = {
                        TopAppBar(
                            title = { Text(file.name.removeSuffix(".html"), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                            navigationIcon = { if (inApp) IconButton(onClick = { finish() }) { Icon(Icons.Default.Close, "关闭") } },
                            actions = {
                                if (inApp) {
                                    // 放到桌面：以后点桌面图标直接打开这个小工具
                                    TextButton(onClick = {
                                        if (!pin(this@MiniAppActivity, file)) android.widget.Toast.makeText(this@MiniAppActivity, "这个桌面不支持放快捷方式", android.widget.Toast.LENGTH_SHORT).show()
                                    }) { Text("放到桌面") }
                                    TextButton(onClick = {
                                        shareFile(this@MiniAppActivity, com.jack.ai.data.GeneratedFile(file.name, file.absolutePath, "text/html", file.length()))
                                    }) { Text("分享") }
                                }
                            },
                        )
                    }) { p ->
                        AppWebView(file, Modifier.padding(p).fillMaxSize(), inline = false)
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
            return f.takeIf { it.path.startsWith(base) && it.isFile && it.name.endsWith(".html", true) }
        }

        /** 请桌面放一个图标；桌面不支持时返回 false。 */
        fun pin(ctx: Context, file: File): Boolean {
            if (!ShortcutManagerCompat.isRequestPinShortcutSupported(ctx)) return false
            val intent = Intent(ctx, MiniAppActivity::class.java).setAction(Intent.ACTION_VIEW)
                .putExtra(EXTRA_PATH, file.absolutePath).addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            val info = ShortcutInfoCompat.Builder(ctx, "app-" + file.absolutePath.hashCode().toUInt().toString(16))
                .setShortLabel(file.name.removeSuffix(".html").take(20))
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
