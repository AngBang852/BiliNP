package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.view.View
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner

/**
 * 官方 Material 3 Expressive 底栏（2026-12-24）。
 *
 * 直接使用 `androidx.compose.material3.HorizontalFloatingToolbar`（Shevery 用的同一套官方组件），
 * 药丸指示器单独一层，位置与宽度都用同一条 spring 插值 —— 切换时是**滑过去**并把文字撑开，
 * 不存在原生 View 里那种「被 FrameLayout 测量轮次打回、看着像瞬移/被裁」的问题。
 *
 * 动效参数：`dampingRatio = 0.85 / stiffness = 120`，比官方 Spatial spring 的「慢」档（300）更慢一档。
 */
internal class ExpressiveComposeDock(
    private val ctx: Context,
    private val tabs: List<Tabs.Tab>,
    private val selected: () -> Tabs.Tab,
    private val onPick: (Tabs.Tab) -> Unit,
) {
    private val owner = DockComposeOwner().also { it.attach() }
    private val indexState = androidx.compose.runtime.mutableIntStateOf(tabs.indexOf(selected()))

    fun build(): View = ComposeView(ctx).apply {
        // 普通 Activity 没有 ComponentActivity 的自动注入：两个 owner 挂到窗口根 View，
        // ComposeView 在 attach 时才能拿到 lifecycle（否则 WindowRecomposer 直接抛空）。
        (ctx as? android.app.Activity)?.window?.decorView?.let { root ->
            (root as View).setViewTreeLifecycleOwner(owner)
            (root as View).setViewTreeSavedStateRegistryOwner(owner)
        }
        updateColors()
        setContent {
            val scheme = if (UiTheme.isDark(ctx)) {
                androidx.compose.material3.darkColorScheme(
                    primary = ComposeDockColors.primary,
                    onPrimary = ComposeDockColors.onPrimary,
                    primaryContainer = ComposeDockColors.container,
                    onPrimaryContainer = Color(UiTheme.text(ctx)),
                    surfaceContainer = ComposeDockColors.container,
                    onSurface = Color(UiTheme.text(ctx)),
                    onSurfaceVariant = Color(UiTheme.textDim(ctx)),
                )
            } else {
                androidx.compose.material3.lightColorScheme(
                    primary = ComposeDockColors.primary,
                    onPrimary = ComposeDockColors.onPrimary,
                    primaryContainer = ComposeDockColors.container,
                    onPrimaryContainer = Color(UiTheme.text(ctx)),
                    surfaceContainer = ComposeDockColors.container,
                    onSurface = Color(UiTheme.text(ctx)),
                    onSurfaceVariant = Color(UiTheme.textDim(ctx)),
                )
            }
            MaterialTheme(colorScheme = scheme) {
                DockContent(
                    tabs = tabs,
                    selectedIndex = indexState,
                    onPick = { i -> indexState.intValue = i; onPick(tabs[i]) },
                )
            }
        }
    }

    /** 主题色/深浅色变化后由 DockBar 调一次：更新 State 会触发 Compose 重组。 */
    fun updateColors() {
        ComposeDockColors.primary = Color(UiTheme.primary(ctx))
        ComposeDockColors.onPrimary = Color(UiTheme.onPrimary(ctx))
        ComposeDockColors.container = Color(UiTheme.secondaryContainer(ctx))
        ComposeDockColors.idle = Color(UiTheme.withAlpha(UiTheme.textDim(ctx), 0xB4))
    }

    /** 外部切换 tab 时同步高亮。 */
    fun setSelected(index: Int) {
        if (index >= 0) indexState.intValue = index
    }

    fun close() {
        owner.dispose()
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DockContent(
    tabs: List<Tabs.Tab>,
    selectedIndex: androidx.compose.runtime.MutableIntState,
    onPick: (Int) -> Unit,
) {
    val current = selectedIndex.intValue
    val primary = ComposeDockColors.primary
    val onPrimary = ComposeDockColors.onPrimary
    val idle = ComposeDockColors.idle

    val iconSize = 24.dp
    val padH = 14.dp
    val gap = 4.dp
    val barHeight = 48.dp
    val baseWidth = padH * 2 + iconSize
    val motion = spring<Dp>(dampingRatio = 0.85f, stiffness = 120f)

    // 每一项的标签宽度各自 spring：新选中项从 0 长到文字宽，旧选中项同时缩回 0。
    val labelWidths = tabs.mapIndexed { i, tab ->
        animateDpAsState(
            targetValue = if (i == current) labelWidthDp(tab) else 0.dp,
            animationSpec = spring(dampingRatio = 0.85f, stiffness = 120f),
            label = "labelWidth$i",
        ).value
    }

    // 药丸位置/宽度：单独一层，按选中项在行内的起点与宽度做 spring 插值 → 切换时滑过去。
    val targetX = labelWidths.take(current).fold(0.dp) { acc, w -> acc + baseWidth + w + gap }
    val targetW = baseWidth + (labelWidths.getOrElse(current) { 0.dp })
    val pillX by animateDpAsState(targetValue = targetX, animationSpec = motion, label = "pillX")
    val pillW by animateDpAsState(targetValue = targetW, animationSpec = motion, label = "pillW")

    Box(Modifier.fillMaxHeight(), contentAlignment = Alignment.Center) {
        HorizontalFloatingToolbar(
            expanded = true,
            // 官方 Expressive 的 vibrant 配色：容器 primaryContainer、内容 onPrimaryContainer。
            colors = androidx.compose.material3.FloatingToolbarDefaults.vibrantFloatingToolbarColors(
                toolbarContainerColor = ComposeDockColors.container,
                toolbarContentColor = onPrimary,
            ),
        ) {
            Box(contentAlignment = Alignment.CenterStart) {
                // 药丸层（在图标文字之下）
                Box(
                    Modifier
                        .offset(x = pillX)
                        .width(pillW)
                        .height(barHeight)
                        .background(primary, CircleShape),
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(gap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    tabs.forEachIndexed { index, tab ->
                        val selected = index == current
                        Box(
                            modifier = Modifier
                                .height(barHeight)
                                .width(baseWidth + labelWidths[index])
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) { if (!selected) { selectedIndex.intValue = index; onPick(index) } },
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(start = padH),
                            ) {
                                TabGlyph(tab, if (selected) onPrimary else idle, iconSize)
                                if (labelWidths[index] > 0.dp) {
                                    Row(Modifier.width(labelWidths[index])) {
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = tabLabel(tab),
                                            color = onPrimary,
                                            fontSize = 18.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                        )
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

/** 四个 tab 都是 2 个汉字；按字号估算展开宽度，避免为测量文字引 TextMeasurer。 */
private fun labelWidthDp(tab: Tabs.Tab): Dp = (tabLabel(tab).length * 18 + 10).dp

private fun tabLabel(tab: Tabs.Tab): String = if (tab == Tabs.Tab.HOME) "首页" else tab.label

@Composable
private fun TabGlyph(tab: Tabs.Tab, color: Color, size: Dp) {
    // 沿用原生 DockSymbol 的 24 单位几何，在 Compose 侧用 Path 画一遍，不引 drawable 资源。
    Canvas(Modifier.size(size)) {
        val u = this.size.minDimension / 24f
        val stroke = Stroke(width = 2f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path()
        when (tab) {
            Tabs.Tab.HOME -> {
                path.moveTo(3f * u, 10f * u); path.lineTo(12f * u, 2.5f * u); path.lineTo(21f * u, 10f * u)
                path.moveTo(5.5f * u, 9f * u); path.lineTo(5.5f * u, 21f * u)
                path.lineTo(18.5f * u, 21f * u); path.lineTo(18.5f * u, 9f * u)
                drawPath(path, color, style = stroke)
            }
            Tabs.Tab.FEATURE -> for (x in 0..1) for (y in 0..1) {
                drawRoundRect(
                    color = color,
                    topLeft = Offset((3 + 10 * x) * u, (3 + 10 * y) * u),
                    size = Size(8f * u, 8f * u),
                    cornerRadius = CornerRadius(2.3f * u),
                    style = stroke,
                )
            }
            Tabs.Tab.LOG -> {
                drawRect(color, Offset(5f * u, 3f * u), Size(14f * u, 18f * u), style = stroke)
                for (i in 0..2) {
                    drawLine(
                        color,
                        Offset(8f * u, (8f + i * 3.8f) * u),
                        Offset((if (i == 2) 14f else 16f) * u, (8f + i * 3.8f) * u),
                        strokeWidth = 2f * u,
                        cap = StrokeCap.Round,
                    )
                }
            }
            Tabs.Tab.SETTING -> {
                val cx = 12f * u; val cy = 12f * u
                var first = true
                for (i in 0..7) {
                    val base = i * 45f
                    for ((deg, r) in listOf(
                        base - 14f to 7.2f, base - 9f to 10.2f, base + 9f to 10.2f,
                        base + 14f to 7.2f, base + 22.5f to 7.2f,
                    )) {
                        val a = Math.toRadians(deg.toDouble())
                        val px = cx + (r * u) * kotlin.math.cos(a).toFloat()
                        val py = cy + (r * u) * kotlin.math.sin(a).toFloat()
                        if (first) { path.moveTo(px, py); first = false } else path.lineTo(px, py)
                    }
                }
                path.close()
                drawPath(path, color, style = stroke)
                drawCircle(color, radius = 3.2f * u, center = Offset(cx, cy), style = stroke)
            }
        }
    }
}

/** Compose 侧用到的颜色。用 Compose State 保存：主题色/深浅色一变就自动重组，底栏颜色实时跟随。 */
private object ComposeDockColors {
    var primary by androidx.compose.runtime.mutableStateOf(Color(0xFF007AFF))
    var onPrimary by androidx.compose.runtime.mutableStateOf(Color.White)
    var container by androidx.compose.runtime.mutableStateOf(Color(0xFFE8E8ED))
    var idle by androidx.compose.runtime.mutableStateOf(Color(0xFF8E8E93))
}

/** ComposeView 放进普通 View 树需要手动提供的两个 owner。 */
private class DockComposeOwner : LifecycleOwner, SavedStateRegistryOwner {
    private val controller = SavedStateRegistryController.create(this)
    override val lifecycle: LifecycleRegistry = LifecycleRegistry(this)
    override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry

    fun attach() {
        controller.performRestore(null)
        lifecycle.currentState = Lifecycle.State.RESUMED
    }

    fun dispose() {
        lifecycle.currentState = Lifecycle.State.DESTROYED
    }
}
