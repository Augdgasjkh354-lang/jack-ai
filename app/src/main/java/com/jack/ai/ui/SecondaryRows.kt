package com.jack.ai.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 二级页和面板共用的列表边距、分组标题和图标底。 */
internal val listGutter: Dp
    @Composable get() = if (LocalConfiguration.current.screenWidthDp < 360) 16.dp else 20.dp

@Composable
internal fun ListGroupHeading(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall,
        fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun ListGlyph(icon: ImageVector, tint: Color = MaterialTheme.colorScheme.primary,
                      wash: Color = tint.copy(alpha = 0.10f)) {
    Box(Modifier.size(36.dp).background(wash, Radii.s), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(20.dp), tint = tint)
    }
}
