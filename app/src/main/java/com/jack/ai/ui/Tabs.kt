package com.jack.ai.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * 底部标签栏能放的页面。chat 一直在第一个、拿不掉；其余的在侧边栏里长按拖进「底栏」或拖出去。
 * id 存在设置里（Settings.tabBar），所以别改名。
 */
/**
 * 侧边栏和底栏的入口：6 个分组。资料、记忆、工具箱里各有几页（[SubPage]），进去后底下一排子标签切换。
 * 以前每页一个入口（资料库、文件库、表格……），存着的旧 id 在 [of] 里认到它所在的分组。
 */
enum class KaviTab(val id: String, val label: String, val icon: ImageVector) {
    CHAT("chat", "聊天", AppIcons.Chat),
    DATA("data", "资料", AppIcons.Folder),
    MEMORY("memory", "记忆", AppIcons.Moon),
    BROWSER("browser", "浏览器", AppIcons.Globe),
    ROUTINES("routines", "提醒和任务", Icons.Default.Notifications),
    TOOLS("tools", "工具箱", Icons.Default.Build);

    /** 底栏图标下面那行小字：太长的缩短，免得挤。 */
    val barLabel: String get() = if (this == ROUTINES) "提醒" else label

    /** 这个分组里有哪几页；只有一页（或者不是页面，比如浏览器）的是空的。 */
    val pages: List<SubPage> get() = SubPage.entries.filter { it.group == this }

    companion object {
        /** 底栏最多几格（含聊天）：再多手机上就挤了。 */
        const val MAX = 5
        val DEFAULT = listOf("data", "memory", "browser", "routines")

        /** 旧版每页一个入口时存下的 id → 现在的分组。 */
        private val OLD = mapOf("library" to DATA, "files" to DATA, "tables" to DATA, "downloads" to DATA,
            "review" to MEMORY, "skills" to TOOLS, "apps" to TOOLS, "games" to TOOLS)

        fun of(id: String) = entries.firstOrNull { it.id == id } ?: OLD[id]

        /** 这个版本有的（正式版没有浏览器）。 */
        fun available(t: KaviTab) = t != BROWSER || com.jack.ai.Edition.browser

        /** 底栏上的：聊天在前，后面是设置里存的（空的就用默认），旧 id 认成分组、去重、去掉这个版本没有的，最多 [MAX] 格。 */
        fun bar(saved: List<String>?): List<KaviTab> {
            val ids = saved ?: DEFAULT
            return (listOf(CHAT) + ids.mapNotNull { of(it) }.filter { it != CHAT && available(it) }.distinct()).take(MAX)
        }

        /** 没放进底栏的，按用户在侧边栏里拖好的顺序（[order]）；没排过的跟在后面，按默认顺序。 */
        fun others(saved: List<String>?, order: List<String> = emptyList()): List<KaviTab> {
            val on = bar(saved).toSet()
            val rest = entries.filter { it !in on && available(it) }
            val ord = order.mapNotNull { of(it)?.id }.distinct()
            return rest.sortedBy { t -> ord.indexOf(t.id).let { if (it < 0) ord.size + rest.indexOf(t) else it } }
        }
    }
}

/** 分组里的一页。id 和以前单独做入口时一样（通知、快捷方式、Kavi 的设置工具还认这些 id）。 */
enum class SubPage(val id: String, val label: String, val group: KaviTab) {
    LIBRARY("library", "资料库", KaviTab.DATA),
    FILES("files", "文件", KaviTab.DATA),
    TABLES("tables", "表格", KaviTab.DATA),
    DOWNLOADS("downloads", "下载", KaviTab.DATA),
    MEMORY("memory", "记忆", KaviTab.MEMORY),
    REVIEW("review", "复习卡片", KaviTab.MEMORY),
    SKILLS("skills", "技能", KaviTab.TOOLS),
    APPS("apps", "应用库", KaviTab.TOOLS),
    GAMES("games", "游戏", KaviTab.TOOLS);

    companion object {
        /** 每个分组上次看的是哪一页：再点这个分组回到那一页。只记在这次运行里。 */
        private val last = HashMap<KaviTab, SubPage>()
        fun lastOf(g: KaviTab): SubPage? = last[g] ?: g.pages.firstOrNull()
        fun remember(p: SubPage) { last[p.group] = p }
    }
}

/** 底栏一格的高：图标加一行小字。 */
private val BAR_CELL_H = 52.dp

/** 页面交替时，两条底栏读同一个位置；中途点别的格子就从当前帧改道。独立浏览器用自己的位置。 */
internal val LocalTabPosition = androidx.compose.runtime.staticCompositionLocalOf<Animatable<Float, AnimationVector1D>?> { null }
private val settle = spring<Float>(dampingRatio = 0.91f, stiffness = 720f)

@Composable
internal fun rememberTabPosition(index: Int): Animatable<Float, AnimationVector1D> {
    val x = remember { Animatable(index.coerceAtLeast(0).toFloat()) }
    val rich = richFx() && !LocalLowRam.current
    LaunchedEffect(index, rich) {
        if (index >= 0) {
            if (rich) x.animateTo(index.toFloat(), settle) else x.snapTo(index.toFloat())
        }
    }
    return x
}

/** 以格宽为单位，跨过交界约 3～4dp 才换格。边界附近手指轻颤不来回切换、震动。 */
internal fun dragSlot(position: Float, previous: Int, last: Int): Int {
    if (previous in 0..last && position >= previous - 0.06f && position <= previous + 1.06f) return previous
    return position.toInt().coerceIn(0, last)
}

/**
 * 底部标签栏：一条玻璃胶囊，格子不多时缩成小胶囊居中（只有两格就不撑满整行）。
 * 选中的那块像一滴水：换格时弹着滑过去，滑的途中横向拉长、纵向压扁一点，到了再回弹成圆的。
 */
@Composable
fun LiquidTabBar(items: List<TabItem>, selected: Int, modifier: Modifier = Modifier, tourKey: String? = null) {
    if (items.size < 2) return
    val colors = MaterialTheme.colorScheme
    val haptics = rememberHaptics()
    val density = LocalDensity.current
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        // 一格最宽 76dp：五格差不多铺满，两三格就是中间一个小胶囊
        val cell: Dp = minOf((maxWidth - 8.dp) / items.size, 76.dp)
        val cellPx = with(density) { cell.roundToPx() }.coerceAtLeast(1).toFloat()
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val target = selected.coerceIn(0, items.lastIndex).toFloat()
        val rich = richFx() && !LocalLowRam.current
        val x = LocalTabPosition.current ?: rememberTabPosition(selected)
        val activeInk = lerp(colors.onSurface, colors.primary, 0.42f)
        val idleInk = lerp(colors.onSurfaceVariant, colors.onSurface, 0.14f)
        val scope = androidx.compose.runtime.rememberCoroutineScope()
        val latest by rememberUpdatedState(items)
        var scrubbing by remember { mutableStateOf(false) }
        var hover by remember { androidx.compose.runtime.mutableIntStateOf(selected) }
        var finger by remember { mutableFloatStateOf(0f) }
        val lift = if (rich) animateFloatAsState(if (scrubbing) 1f else 0f, Springs.fastSpatial(), label = "lens") else null
        fun position() = (if (scrubbing) finger - 0.5f else if (rich) x.value else target).coerceIn(0f, items.lastIndex.toFloat())
        Box(Modifier.width(cell * items.size + 8.dp).then(if (tourKey != null) Modifier.tourTarget(tourKey) else Modifier).glass(CircleShape).padding(4.dp)
            .pointerInput(items.map { it.label }, cellPx, selected, rtl, rich) {
                fun at(px: Float) = if (rtl) items.size - px / cellPx else px / cellPx
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // 横拖一过触摸阈值就接手；轻点交给格子，先竖滑不抢。仍支持按住再慢慢选。
                    var last = down
                    var vertical = false
                    val horizontal = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                        val slop = viewConfiguration.touchSlop
                        do {
                            val changes = awaitPointerEvent(PointerEventPass.Initial).changes
                            if (changes.size != 1) { changes.forEach { it.consume() }; return@withTimeoutOrNull false }
                            last = changes.first()
                            if (last.isConsumed || !last.pressed) return@withTimeoutOrNull false
                            val delta = last.position - down.position
                            vertical = abs(delta.y) > slop && abs(delta.y) >= abs(delta.x)
                            if (vertical) return@withTimeoutOrNull false
                        } while (abs(last.position.x - down.position.x) <= slop)
                        true
                    }
                    // 竖滑时把移动完整留给父层。若没人接管，抬手还在格内也不算点按。
                    if (vertical) {
                        while (awaitPointerEvent(PointerEventPass.Final).changes.none { it.isConsumed }) {
                            val changes = awaitPointerEvent(PointerEventPass.Initial).changes
                            if (changes.size != 1 || !changes.first().pressed) {
                                changes.forEach { it.consume() }
                                break
                            }
                        }
                        return@awaitEachGesture
                    }
                    if (horizontal == false) return@awaitEachGesture
                    if (horizontal == true) last.consume() else haptics.longPress()
                    finger = at(last.position.x)
                    hover = dragSlot(finger, -1, items.lastIndex)
                    scrubbing = true
                    try {
                        // 开始拖动后由底栏先接管抬手；取消、切窗或多指时不跳页，也不让格子再点一次。
                        while (true) {
                            val changes = awaitPointerEvent(PointerEventPass.Initial).changes
                            if (changes.size != 1) { changes.forEach { it.consume() }; break }
                            val change = changes.first()
                            if (change.id != down.id || change.isConsumed) break
                            change.consume()
                            finger = at(change.position.x)
                            val next = dragSlot(finger, hover, items.lastIndex)
                            if (next != hover) { hover = next; haptics.select() }
                            if (!change.pressed) {
                                val end = position()
                                // 先交接手指落点。换页会接管弹簧；独立浏览器不换页，原底栏回到原位。
                                if (rich) scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                                    x.snapTo(end)
                                    x.animateTo(target, settle)
                                }
                                if (hover != selected) latest[hover].onClick()
                                break
                            }
                        }
                    } finally {
                        scrubbing = false
                    }
                }
            }) {
            Box(
                Modifier.width(cell).height(BAR_CELL_H)
                    .graphicsLayer {
                        // 只改绘制层，不随帧重组整条底栏、重测胶囊宽度，也不为每次移动新开协程。
                        val pos = position()
                        translationX = (if (rtl) -cellPx else cellPx) * pos
                        val stretch = if (!rich || scrubbing) 0f else abs(pos - pos.roundToInt()) * 2f
                        val raised = lift?.value?.coerceIn(0f, 1f) ?: 0f
                        scaleX = 1f + 0.12f * stretch + 0.04f * raised
                        scaleY = 1f - 0.04f * stretch + 0.04f * raised
                        alpha = 1f - 0.14f * raised
                    }
                    .shadow(if (isDarkSurface || !rich) 0.dp else 2.dp, CircleShape, clip = false)
                    .clip(CircleShape)
                    .lensFill(),
            )
            Row(Modifier.selectableGroup()) {
                items.forEachIndexed { i, t ->
                    val press = remember { MutableInteractionSource() }
                    val on = if (scrubbing) i == hover else i == selected
                    val ink = if (on) activeInk else idleInk
                    Box(
                        Modifier.width(cell).height(BAR_CELL_H)
                            .then(if (rich) Modifier.pressScale(press, 0.95f) else Modifier).clip(CircleShape)
                            .selectable(selected = i == selected, role = Role.Tab, interactionSource = press, indication = null) {
                                if (scrubbing) return@selectable
                                if (i != selected) haptics.select()
                                t.onClick()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        // 图标下面一行小字：光看月亮、地球猜不出是「记忆」「浏览器」
                        androidx.compose.foundation.layout.Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            // 玻璃滑到图标下面时轻轻托起，长按拖动时也跟手。
                            Icon(t.icon, t.label, Modifier.size(21.dp).graphicsLayer {
                                if (rich) {
                                    val near = (1f - abs(position() - i)).coerceIn(0f, 1f)
                                    translationY = -1.5.dp.toPx() * near
                                    scaleX = 1f + 0.08f * near
                                    scaleY = scaleX
                                }
                            }, tint = ink)
                            Text(t.label, color = ink, fontSize = 11.sp, lineHeight = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                fontWeight = if (on) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal,
                                // 读屏只读图标的描述，这行字别再读一遍
                                modifier = Modifier.padding(top = 2.dp).clearAndSetSemantics {})
                        }
                    }
                }
            }
        }
    }
}

/**
 * 侧边栏顶上那块：「底栏」和「其他」两组。长按一行拖动，可以排顺序，也能拖过分界线放进或拿出底栏；
 * 底栏满了（[KaviTab.MAX] 格）再放进来，最后一个被挤到「其他」。点一下照常打开。
 */
@Composable
internal fun TabArranger(
    saved: List<String>?,
    badge: (KaviTab) -> String? = { null },
    dot: (KaviTab) -> Boolean = { false },
    onOpen: (KaviTab) -> Unit,
    onSave: (List<String>) -> Unit,
    /** 「其他」那组的顺序（拖过就记下来，不然每次都回到默认顺序）。 */
    order: List<String> = emptyList(),
    onSaveOrder: (List<String>) -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val haptics = rememberHaptics()
    val density = LocalDensity.current
    val rowH = 48.dp
    val rowPx = with(density) { rowH.toPx() }
    // 一个格子一个位置：底栏的（不含聊天）、分界线、其他的。分界线也占一格，拖过它就换组
    val bar = KaviTab.bar(saved).drop(1)
    val rest = KaviTab.others(saved, order)
    val slots: List<KaviTab?> = bar + listOf(null) + rest
    var dragging by remember { mutableStateOf<KaviTab?>(null) }
    var dy by remember { mutableFloatStateOf(0f) }
    val from = slots.indexOf(dragging)
    var to by remember { androidx.compose.runtime.mutableIntStateOf(-1) }
    val rich = richFx() && !LocalLowRam.current

    // 预览、触感和最终保存共用同一个落点。
    fun commit() {
        val d = dragging ?: return
        val from = slots.indexOf(d)
        if (from < 0 || to == from || to !in slots.indices) return
        val list = slots.toMutableList()
        list.removeAt(from)
        list.add(to, d)
        val div = list.indexOf(null)
        var newBar = list.subList(0, div).filterNotNull()
        var newRest = list.subList(div + 1, list.size).filterNotNull()
        if (newBar.size > KaviTab.MAX - 1) {
            newRest = newBar.drop(KaviTab.MAX - 1) + newRest
            newBar = newBar.take(KaviTab.MAX - 1)
        }
        onSaveOrder(newRest.map { it.id })
        onSave(newBar.map { it.id })
    }

    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 28.dp, end = 16.dp, top = 4.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("底栏", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            Text("长按拖动", style = MaterialTheme.typography.labelSmall, color = colors.outline)
        }
        // 聊天固定在第一个
        TabRow(KaviTab.CHAT, null, false, Modifier.height(rowH), onClick = { onOpen(KaviTab.CHAT) })
        Box(Modifier.fillMaxWidth()) {
            slots.forEachIndexed { i, t ->
                // 别的格子给拖着的那个让位：在 from 和 to 之间的整体挪一格
                val shift = when {
                    dragging == null || i == from -> 0f
                    from < to && i in (from + 1)..to -> -rowPx
                    from > to && i in to until from -> rowPx
                    else -> 0f
                }
                val moved = if (rich) animateFloatAsState(shift, Springs.defaultSpatial(), label = "slot") else null
                val isDragged = t != null && t == dragging
                val lifted = if (rich) animateFloatAsState(if (isDragged) 1f else 0f, Springs.fastSpatial(), label = "lift") else null
                val rowMod = Modifier
                    .offset { androidx.compose.ui.unit.IntOffset(0, (i * rowPx + if (isDragged) dy else moved?.value ?: shift).roundToInt()) }
                    .zIndex(if (isDragged) 1f else 0f)
                    .height(rowH)
                    .graphicsLayer {
                        val lift = lifted?.value ?: 0f
                        scaleX = 1f + 0.02f * lift; scaleY = scaleX
                        shape = Radii.m
                        shadowElevation = 5.dp.toPx() * lift.coerceAtLeast(0f)
                    }
                if (t == null) {
                    Row(rowMod.fillMaxWidth().padding(start = 28.dp, end = 16.dp), verticalAlignment = Alignment.Bottom) {
                        Text("其他", Modifier.padding(bottom = 6.dp), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    }
                } else {
                    TabRow(t, badge(t), dot(t), rowMod
                        .pointerInput(t, slots, rowPx) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { haptics.longPress(); dragging = t; dy = 0f; to = i },
                                onDrag = { change, amount ->
                                    change.consume()
                                    dy += amount.y
                                    val next = dragSlot(i + 0.5f + dy / rowPx, to, slots.lastIndex)
                                    if (next != to) { to = next; haptics.select() }
                                },
                                onDragEnd = { commit(); dragging = null; dy = 0f },
                                onDragCancel = { dragging = null; dy = 0f },
                            )
                        }, lifted = isDragged, onClick = { onOpen(t) })
                }
            }
            // 撑起高度（子项都是按偏移摆的）
            Spacer(Modifier.height(rowH * slots.size))
        }
    }
}

/** 侧边栏里的一行：图标、名字，有待办的右边标数字或小点。 */
@Composable
private fun TabRow(t: KaviTab, badge: String?, dot: Boolean, modifier: Modifier, lifted: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .padding(horizontal = 12.dp)
            .fillMaxWidth()
            .clip(Radii.m)
            .background(if (lifted) colors.surfaceContainerHigh else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp),
    ) {
        Icon(t.icon, null, Modifier.size(24.dp), tint = colors.onSurface)
        Spacer(Modifier.size(14.dp))
        Text(t.label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
        when {
            badge != null -> Text(badge, style = MaterialTheme.typography.labelMedium, color = colors.onPrimary, fontWeight = FontWeight.Medium,
                modifier = Modifier.clip(CircleShape).background(colors.primary).padding(horizontal = 8.dp, vertical = 1.dp))
            dot -> Box(Modifier.size(8.dp).clip(CircleShape).background(colors.primary))
        }
        if (lifted) Icon(Icons.Default.Menu, null, Modifier.padding(start = 8.dp).size(18.dp), tint = colors.onSurfaceVariant)
    }
}

/**
 * 分组页底下的一排子标签（资料库 · 文件 · 表格 · 下载）：点一下换到那一页。
 * 放在底栏上面、拇指够得着的地方；分组只有一页时不显示。
 */
@Composable
internal fun SubPageBar(current: SubPage, badge: (SubPage) -> String? = { null }, onPick: (SubPage) -> Unit) {
    val pages = current.group.pages
    if (pages.size < 2) return
    val colors = MaterialTheme.colorScheme
    val haptics = rememberHaptics()
    Row(
        Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 12.dp, vertical = 4.dp).clip(CircleShape).background(colors.surfaceContainerHigh).padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        pages.forEach { p ->
            val on = p == current
            val bg = if (on) colors.primary else Color.Transparent
            Row(
                Modifier.weight(1f).height(36.dp).clip(CircleShape).background(bg)
                    .selectable(selected = on, role = Role.Tab) { if (!on) { haptics.tick(); onPick(p) } },
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(p.label, maxLines = 1, style = MaterialTheme.typography.labelLarge, color = if (on) colors.onPrimary else colors.onSurfaceVariant,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
                badge(p)?.let { b ->
                    Text(b, Modifier.padding(start = 4.dp).clip(CircleShape).background(if (on) colors.onPrimary else colors.primary).padding(horizontal = 6.dp),
                        style = MaterialTheme.typography.labelSmall, color = if (on) colors.primary else colors.onPrimary)
                }
            }
        }
    }
}
