package com.jack.ai.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.core.app.ActivityOptionsCompat
import java.io.File

/** 点击时才读坐标，滚动时不更新组合。只从露在窗口内的部分展开。 */
internal class AppOrigin(private val view: android.view.View) {
    var coordinates: LayoutCoordinates? = null

    fun options(): ActivityOptionsCompat? {
        val rect = coordinates?.takeIf { it.isAttached }?.boundsInWindow() ?: return null
        if (rect.width < 1f || rect.height < 1f) return null
        val offset = IntArray(2)
        view.getLocationInWindow(offset)
        return ActivityOptionsCompat.makeScaleUpAnimation(view, rect.left.toInt() - offset[0],
            rect.top.toInt() - offset[1], rect.width.toInt(), rect.height.toInt())
    }
}

@Composable
internal fun rememberAppOrigin(): AppOrigin? {
    if (!richFx()) return null
    val view = LocalView.current
    return remember(view) { AppOrigin(view) }
}

internal data class AppLaunch(val file: File, val options: ActivityOptionsCompat? = null)

@Composable
internal fun ToolCard(onClick: (ActivityOptionsCompat?) -> Unit, tint: Color = MaterialTheme.colorScheme.primary, content: @Composable () -> Unit) {
    val origin = rememberAppOrigin()
    val sheen = if (origin == null) Modifier else Modifier.background(Brush.linearGradient(listOf(
        tint.copy(alpha = if (isDarkSurface) 0.13f else 0.08f), Color.Transparent, tint.copy(alpha = 0.025f),
    )))
    Card(onClick = { onClick(origin?.options()) }, modifier = Modifier.fillMaxWidth()
        .onGloballyPositioned { origin?.coordinates = it }) {
        Box(Modifier.fillMaxWidth().then(sheen)) { content() }
    }
}

/** 本次浏览保留原来的位置，新增的排在前面，移除的自然消失。下次进入重新按最近使用排序。 */
internal fun List<File>.keepToolOrder(previous: List<File>): List<File> {
    if (previous.isEmpty()) return this
    val order = previous.withIndex().associate { it.value to it.index }
    return sortedBy { order[it] ?: -1 }
}
