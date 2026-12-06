@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
)

package com.example.ide.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.tool.ToolIcons
import com.example.ide.ui.SvgIcon
import com.example.ide.settings.FavoriteStore
import com.intellij.ui.JBColor
import kotlinx.coroutines.delay
import org.jetbrains.jewel.markdown.Markdown
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import javax.swing.JLabel


/**
 * 与消息列表选区隔离的 Popup。
 *
 * Popup 拥有独立的 layout 层级，但 CompositionLocal 会继承外层 SelectionContainer
 * 的 registrar。若沿用，卡片文本会注册到外层选区，拖选消息时 SelectionManager
 * 跨层级对 selectable 排序会抛 "layouts are not part of the same hierarchy"。
 * 这里用一个独立的 SelectionContainer 为子树提供专属 registrar，
 * 使卡片内容不进入外层消息的选区。
 */
@Composable
internal fun SelectionIsolatedPopup(
    popupPositionProvider: PopupPositionProvider,
    onDismissRequest: () -> Unit,
    content: @Composable () -> Unit,
) {
    Popup(popupPositionProvider = popupPositionProvider, onDismissRequest = onDismissRequest) {
        SelectionContainer { content() }
    }
}


/** 悬停卡片定位：优先贴在 chip 正上方并水平居中，上方放不下时翻到下方，左右留安全边距。 */
internal class HoverCardPositionProvider(private val gapPx: Int) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val maxX = maxOf(gapPx, windowSize.width - popupContentSize.width - gapPx)
        val x = (anchorBounds.left + (anchorBounds.width - popupContentSize.width) / 2)
            .coerceIn(gapPx, maxX)
        val above = anchorBounds.top - popupContentSize.height - gapPx
        val y = if (above >= gapPx) {
            above
        } else {
            (anchorBounds.bottom + gapPx)
                .coerceAtMost(maxOf(gapPx, windowSize.height - popupContentSize.height - gapPx))
        }
        return IntOffset(x, y)
    }
}

/** 悬停提示的停留时长：太短会在扫过一排图标时连成一片，太长又像点了没反应。 */
internal const val TOOLTIP_DELAY_MILLIS = 420L

/**
 * 图标 / 动作按钮的悬停提示：鼠标在按钮上停住一小会儿，才在它上方浮出一行说明。
 *
 * 不复用 Compose 的 `TooltipArea`（已废弃），而是复用 [SelectionIsolatedPopup] +
 * [HoverCardPositionProvider]：位置、留白与粘贴模式、上下文额度环的悬停卡片一致。
 * 提示层不接指针事件，鼠标从按钮移到提示上也不会被顶掉；[text] 为空时直接透传内容。
 */
@Composable
internal fun TooltipBox(text: String?, enabled: Boolean = true, content: @Composable () -> Unit) {
    if (text.isNullOrBlank() || !enabled) {
        content()
        return
    }
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var shown by remember { mutableStateOf(false) }
    // 悬停够久才弹：快速扫过整排工具按钮时不会一路弹出提示。
    LaunchedEffect(hovered, text) {
        if (hovered) {
            delay(TOOLTIP_DELAY_MILLIS)
            shown = true
        } else {
            shown = false
        }
    }
    val density = LocalDensity.current
    val gapPx = with(density) { 6.dp.roundToPx() }
    val positionProvider = remember(gapPx) { HoverCardPositionProvider(gapPx) }
    Box(Modifier.hoverable(interaction)) {
        content()
        if (shown) {
            SelectionIsolatedPopup(
                popupPositionProvider = positionProvider,
                onDismissRequest = { shown = false },
            ) {
                val shape = RoundedCornerShape(6.dp)
                Box(
                    Modifier
                        .widthIn(max = 240.dp)
                        .shadow(6.dp, shape)
                        .clip(shape)
                        .background(fieldBackground)
                        .border(1.dp, borderColor, shape)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    BasicText(text = text, style = TextStyle(fontSize = 11.sp, color = textPrimary))
                }
            }
        }
    }
}

/** 千分位格式化；负值（未知）显示占位符，避免出现 0 这种误导性数字。 */

internal object MetaIcons {
    private const val STROKE = """fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round""""

    const val DATABASE = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" $STROKE><ellipse cx="12" cy="5.5" rx="7.5" ry="3"/><path d="M4.5 5.5v13c0 1.66 3.36 3 7.5 3s7.5-1.34 7.5-3v-13"/><path d="M4.5 12c0 1.66 3.36 3 7.5 3s7.5-1.34 7.5-3"/></svg>"""

    const val CLOCK = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" $STROKE><circle cx="12" cy="12" r="8.5"/><path d="M12 7.5V12l3.2 2"/></svg>"""
}

/** 消息区通用操作图标：复制，以及复制成功后的对勾。 */
internal object ActionIcons {
    private const val STROKE = """fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round""""

    const val COPY = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" $STROKE><rect x="8.5" y="8.5" width="12" height="12" rx="2.5"/><path d="M15.5 5.5v-.6a2 2 0 0 0-2-1.9H6a2 2 0 0 0-2 2V12a2 2 0 0 0 2 2h.6"/></svg>"""

    const val CHECK = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" $STROKE><path d="m5 12.5 4.7 4.7L19 7.6"/></svg>"""

    /** 加入输入框：箭头落进方框，表示「把这一段搬下去」。 */
    const val APPEND = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" $STROKE><rect x="4" y="4" width="16" height="16" rx="3.5"/><path d="M12 8.5v7"/><path d="m9 12.5 3 3 3-3"/></svg>"""

    /** 取消某一条：收藏列表里的删除，比垃圾桶轻，不会和工具图标混。 */
    const val CLOSE = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" $STROKE><path d="m6.5 6.5 11 11"/><path d="m17.5 6.5-11 11"/></svg>"""

    /**
     * 本轮上下文：一只眼睛，点开看这一轮实际拼给模型的现场快照。
     *
     * 眼白用三段显式 `C` 而不是圆弧或 `S`：插件自带的 SvgIcon 在圆弧转贝塞尔时会留缺口，
     * 12dp 下就成了一圈毛边。写死控制点后，Chrome 与 SvgIcon 两边的渲染结果一致。
     */
    const val CONTEXT = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" $STROKE><path d="M2.9 12C5.5 6.9 8.6 5.3 12 5.3c3.4 0 6.5 1.6 9.1 6.7-2.6 5.1-5.7 6.7-9.1 6.7-3.4 0-6.5-1.6-9.1-6.7z"/><circle cx="12" cy="12" r="2.7"/></svg>"""

    /** 重试：一圈带箭头的回环，表示「再来一次」。 */
    const val RETRY = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" $STROKE><path d="M20 12a8 8 0 1 1-2.4-5.7"/><path d="M20 4.5V10h-5.5"/></svg>"""
}

/** 复制成功后的对勾停留时长；短到不干扰阅读，又足够让人看到反馈。 */
internal const val COPY_FEEDBACK_MILLIS = 1200L

/**
 * 通用「复制」按钮：把整块原文放进剪贴板，点击后短暂变成对勾。
 *
 * 拖选复制只适合截取片段；正文、工具入参与输出这类整块内容用这个按钮一键带走，
 * 复制的是原始文本（Markdown 源码、JSON 入参、命令输出），不是界面上的渲染结果。
 *
 * 默认只在所属内容被悬停时显示（[visible]）：一屏里同时挂着七八个复制图标会盖过内容本身，
 * 鼠标指向哪一块，才把这一块的按钮点亮。隐藏时仍然占位，
 * 出现/消失不会把同一行里的文字挤得左右跳动。
 */
@Composable
internal fun CopyIconButton(
    text: String,
    modifier: Modifier = Modifier,
    size: Dp = 13.dp,
    visible: Boolean = true,
    tooltip: String = "复制",
) {
    val clipboard = LocalClipboardManager.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(COPY_FEEDBACK_MILLIS)
            copied = false
        }
    }
    TooltipBox(tooltip, enabled = visible) {
        Box(
            modifier
                // 只是变透明，尺寸不变：布局位置固定，悬停前后的文字位置完全一致。
                .alpha(if (visible) 1f else 0f)
                .clip(RoundedCornerShape(4.dp))
                .background(if (hovered) chipBackground else Color.Transparent)
                // 隐藏时也不接指针：不能让人点到看不见的按钮。
                .then(if (visible) Modifier.hoverable(interaction) else Modifier)
                .then(
                    if (visible) {
                        Modifier.clickable {
                            clipboard.setText(AnnotatedString(text))
                            copied = true
                        }
                    } else {
                        Modifier
                    },
                )
                .padding(3.dp),
        ) {
            SvgGlyph(
                svg = if (copied) ActionIcons.CHECK else ActionIcons.COPY,
                size = size,
                tint = if (copied) textPrimary else textMuted,
            )
        }
    }
}

/**
 * 星标：点一下就把这段文本收进收藏夹，再点一次取消。
 *
 * 最终回答底部与复制按钮并排常驻：收藏是本轮最值得留下的东西，藏在悬停里就找不到入口了。
 * 用户消息下方那一行则和复制按钮一样跟着悬停出现（传 `visible`），显隐规则保持一致。
 * 已收藏时星标填上强调色，一眼能看出这段是不是已经在列表里。
 */
@Composable
internal fun FavoriteStarButton(text: String, visible: Boolean = true) {
    val store = remember { FavoriteStore.getInstance() }
    // 读的是 Compose 镜像：在别处取消收藏时，这里的星标也要跟着变空心。
    val favorited = store.isFavorite(text)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    TooltipBox(if (favorited) "取消收藏" else "收藏", enabled = visible) {
        Box(
            Modifier
                // 只是变透明，尺寸不变：布局位置固定，悬停前后的文字位置完全一致。
                .alpha(if (visible) 1f else 0f)
                .clip(RoundedCornerShape(4.dp))
                .background(if (hovered && visible) chipBackground else Color.Transparent)
                // 隐藏时也不接指针：不能让人点到看不见的按钮。
                .then(if (visible) Modifier.hoverable(interaction) else Modifier)
                .then(
                    if (visible) {
                        Modifier.clickable { store.toggle(text) }
                    } else {
                        Modifier
                    },
                )
                .padding(3.dp),
        ) {
            SvgGlyph(
                svg = if (favorited) ComposerIcons.STAR_FILLED else ComposerIcons.STAR,
                size = 13.dp,
                tint = if (favorited) accentColor else textMuted,
            )
        }
    }
}


/**
 * 工具图标：用 SvgIcon 把 ToolIcons 里的 SVG 渲染成 2x 位图，再交给 Compose 显示。
 * Compose 没有内置 SVG 支持，这样做既能复用现有的矢量图标，又能在高 DPI 下保持清晰。
 */
@Composable
internal fun ToolIcon(name: String, modifier: Modifier = Modifier) {
    val density = LocalDensity.current
    val px = with(density) { 14.dp.roundToPx() }.coerceAtLeast(14)
    val bitmap = remember(name, px) {
        val svg = ToolPresentation.svg(name)
        if (svg.isBlank()) return@remember null
        val renderSize = px * 2
        val icon = SvgIcon.of(svg, renderSize)
        val image = BufferedImage(renderSize, renderSize, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        // SvgIcon 的 currentColor 取组件前景色，这里用一个临时 JLabel 注入主题色。
        icon.paintIcon(JLabel().apply { foreground = JBColor.foreground() }, g, 0, 0)
        g.dispose()
        image.toComposeImageBitmap()
    }
    if (bitmap != null) {
        Image(bitmap = bitmap, contentDescription = null, modifier = modifier.size(14.dp))
    } else {
        BasicText("•", style = TextStyle(fontSize = 12.sp, color = textMuted))
    }
}


/**
 * 对话区唯一的折叠指示器：折叠时朝右、展开后朝下，切换时带一段短旋转。
 *
 * 之前各处直接排字：“⌄”“›”“⇅” 的字形、基线、字号都跟着字体走，
 * 同一屏里会出现大小不一、方向还说不通（⇅ 表示上下）的箭头。
 * 统一成一枚 SVG：尺寸与颜色由调用方给，旋转负责表达状态。
 */
@Composable
internal fun FoldChevron(expanded: Boolean, size: Dp = 12.dp, tint: Color = textMuted) {
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(durationMillis = 120),
        label = "fold-chevron",
    )
    Box(
        Modifier.size(size).graphicsLayer { rotationZ = rotation },
        contentAlignment = Alignment.Center,
    ) {
        SvgGlyph(ComposerIcons.CHEVRON_RIGHT, size, tint)
    }
}

/** 把 SVG 渲染成位图交给 Compose，按 2x 分辨率绘制以保证高 DPI 下清晰。 */
@Composable
internal fun SvgGlyph(svg: String, size: Dp, tint: Color) {
    val density = LocalDensity.current
    val px = with(density) { size.roundToPx() }.coerceAtLeast(1)
    val argb = tint.toArgb()
    val bitmap = remember(svg, px, argb) { renderSvg(svg, px * 2, argb) }
    if (bitmap != null) {
        Image(bitmap = bitmap, contentDescription = null, modifier = Modifier.size(size))
    }
}

internal fun renderSvg(svg: String, px: Int, argb: Int): ImageBitmap? {
    if (svg.isBlank()) return null
    val icon = SvgIcon.of(svg, px)
    val image = BufferedImage(px, px, BufferedImage.TYPE_INT_ARGB)
    val g = image.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    // SvgIcon 的 currentColor 取组件前景色，这里用临时 JLabel 注入目标颜色。
    icon.paintIcon(JLabel().apply { foreground = java.awt.Color(argb, true) }, g, 0, 0)
    g.dispose()
    return image.toComposeImageBitmap()
}
