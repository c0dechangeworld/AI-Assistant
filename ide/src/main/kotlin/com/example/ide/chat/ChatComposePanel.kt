@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.text.ExperimentalTextApi::class,
)

package com.example.ide.chat

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size as GeometrySize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.agent.AgentStreamEvent
import com.example.core.agent.PlanApproval
import com.example.core.agent.TaskShapePolicy
import com.example.core.agent.subagent.SubAgentRequest
import com.example.core.agent.subagent.SubAgentType
import com.example.core.llm.LlmClients
import com.example.core.llm.LlmConfig
import com.example.core.llm.LlmRetryNotice
import com.example.core.llm.LlmUsage
import com.example.core.llm.LlmProtocol
import com.example.core.message.HumanMessage
import com.example.core.message.Message
import com.example.core.message.Role
import com.example.core.tool.ToolFileChange
import com.example.core.tool.ToolIcons
import com.example.core.tool.ToolSpec
import com.example.core.session.ChatSessionStore
import com.example.core.session.SessionChangeState
import com.example.core.session.SessionMeta
import com.example.core.session.SessionSummary
import com.example.core.session.SessionUsage
import com.example.core.session.StoredFileChange
import com.example.core.session.StoredMessage
import com.example.core.session.StoredUsage
import com.example.core.session.toMessage
import com.example.core.session.toStored
import com.example.ide.agent.AgentPoolService
import com.example.ide.agent.DispatchSignals
import com.example.core.context.ContextUsage
import com.example.core.context.HistorySummarizer
import com.example.core.context.InputGuard
import com.example.core.context.TokenCounter
import com.example.ide.context.ConversationContextBuilder
import com.example.ide.context.MemoryExtractor
import com.example.ide.context.TurnContextBuilder
import com.example.ide.session.ChatSessionStoreService
import com.example.ide.tools.AskUserTool
import com.example.ide.tools.ImageSupport
import com.example.ide.tools.TodoWriteTool
import com.example.ide.tools.isThrowawayProbe
import com.example.ide.tools.readFileText
import com.example.ide.tools.writableFiles
import com.example.ide.ui.SvgIcon
import com.example.ide.ui.themeColor
import com.example.ide.settings.FavoriteItem
import com.example.ide.settings.FavoriteStore
import com.example.ide.settings.GeneralSettings
import com.example.ide.settings.LlmConfigurable
import com.example.ide.settings.LlmSettings
import com.intellij.icons.AllIcons
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.editor.DiffViewerVirtualFile
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.impl.EditorHistoryManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.application.ApplicationManager.getApplication
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import com.intellij.openapi.progress.Task
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.jewel.bridge.JewelComposePanel
import org.jetbrains.jewel.intui.markdown.bridge.ProvideMarkdownStyling
import org.jetbrains.jewel.intui.markdown.bridge.create
import org.jetbrains.jewel.intui.markdown.bridge.styling.create
import org.jetbrains.jewel.markdown.InlineMarkdown
import org.jetbrains.jewel.markdown.Markdown
import org.jetbrains.jewel.markdown.MarkdownBlock
import org.jetbrains.jewel.markdown.rendering.DefaultInlineMarkdownRenderer
import org.jetbrains.jewel.markdown.rendering.InlinesStyling
import org.jetbrains.jewel.markdown.rendering.MarkdownBlockRenderer
import org.jetbrains.jewel.markdown.rendering.MarkdownStyling
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.image.BufferedImage
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt
import javax.swing.JComponent
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.SwingUtilities
import javax.swing.filechooser.FileNameExtensionFilter

/**
 * Compose + Jewel 渲染的对话面板。
 *
 * 数据层由 ChatSessionStore / AgentPoolService / LlmSettings 提供，
 * 视图层用 Compose，从而获得完整的排版能力（行距、行内代码胶囊、表格、代码块）。
 */
class ChatComposePanel(private val project: Project) {

    private val model = ChatModel(project)

    /**
     * 子代理会话窗口（编辑器页）没有面板实例，却必须和主对话共用同一份 Markdown 排版，
     * 所以把工厂放进伴生对象：两处的正文、工具卡、代码块才会是同一套字号与配色。
     */
    internal companion object {

    /**
     * 覆盖 Jewel 默认的 Markdown 样式，目标是「层级清晰 + 重点可见 + 长回复好读」：
     * - 标题：字号逐级收敛（H1 16 → H6 12）、字重区分，H3 与正文同字号时改用强调色建立层级；
     * - 正文：13sp / 21sp 行高，块间距 8dp，段与段之间留出呼吸；
     * - 列表：编号与圆点复用正文行高保证基线对齐，条目间距 4dp，圆点用强调色的浅一档；
     * - 强调：加粗用 Bold（中文字体通常只有 Regular/Bold 两档），行内代码用等宽 + 浅底胶囊；
     * - 引用：强调色竖条 + 弱化文字，模型用 `>` 写的结论/风险会被突出；
     * - 代码块：等宽字体 + 圆角浅底 + 描边，保留语言标识。
     *
     * 注意：这个方法必须在首次渲染时调用（remember），不能在成员初始化阶段调用。
     * 它内部要走 skiko 的字体加载，而 toolwindow 注册时 skiko 的原生库还没初始化，
     * 提前调用会抛 ExceptionInInitializerError。
     */
    internal fun buildMarkdownStyling(): MarkdownStyling {
        // 正文/标题使用系统 UI 的中文字面（见 chatTextFontFamily）。
        // 不能直接用 FontFamily.Default：在 macOS 上它会落到 skiko 的系统回退字体，
        // 中文比浏览器/原生渲染更粗、字面更宽，和参考稿的 PingFang SC 观感对不上。
        val bodyFont = chatTextFontFamily
        // 行距对齐参考稿：13sp 正文配 21sp 行高（≈1.6 倍），比原来的 20sp 更松一档。
        // 列表的圆点/序号必须复用同一条 TextStyle：Jewel 的列表项是顶部对齐的 Row，
        // 只有字号与行高都和首行正文一致，标记才会落在同一条基线上。
        val bodyTextStyle = TextStyle(
            fontFamily = bodyFont,
            fontSize = CHAT_BODY_FONT_SIZE.sp,
            lineHeight = CHAT_BODY_LINE_HEIGHT.sp,
        )
        // 行内样式统一入口：标题的字号/字重只能靠「换掉 textStyle 的 inlines」来表达
        // （原因见下方 heading 处的注释），所以把构建过程抽成函数，正文与各级标题共用一份定义。
        fun inlinesWith(textStyle: TextStyle): InlinesStyling = InlinesStyling.create(
            textStyle = textStyle,
            // 与「过程说明」区共用同一份定义，两处的代码名词才会看起来是同一个东西。
            inlineCode = inlineCodeStyle,
            // 链接样式本身就是 chip，而不是「先画链接、再由渲染器换皮」：
            // Compose 渲染链接时会把整段链接的 SpanStyle 换成 LinkAnnotation 里那套
            // （TextAnnotatorScope.replaceStyle），所以这一层才是最终生效的样式。
            // 它同时兜住另一种链接——模型自己写出来的 `[xxx](url)`：
            // 那些链接不会被 [FilePathLinks] 改写（避免嵌套），但仍必须长得一样、不带下划线。
            link = referenceChipStyle,
            linkHovered = referenceChipHoveredStyle,
            linkPressed = referenceChipPressedStyle,
            linkFocused = referenceChipStyle,
            emphasis = SpanStyle(fontStyle = FontStyle.Italic),
            // 加粗必须同时显式绑定中文字面：
            // 只写 fontWeight 时，字重是在「段落基础字体」上解析的；一旦段落用的是系统回退字体
            // （中文没有 Bold 字面），英文能用回退字体的 Bold、中文却静默降级成 Regular，
            // 于是出现「英文加粗、中文没加粗」。这里把 family 一起钉死到正文字体
            // （macOS 的 PingFang SC 在 weight 700 上能解析到真实粗体字面）。
            // 颜色不覆盖：加粗沿用正文色（主题前景色，浅色主题下即近黑），保持黑白灰的干净观感。
            strongEmphasis = SpanStyle(
                fontFamily = bodyFont,
                fontWeight = FontWeight.Bold,
            ),
        )
        // 正文段落、列表项、标题都从这一份派生：字号/行高只有一个出处。
        val inlines = inlinesWith(bodyTextStyle)
        val codeTextStyle = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            lineHeight = 19.sp,
        )
        return MarkdownStyling.create(
            baseTextStyle = bodyTextStyle,
            editorTextStyle = codeTextStyle,
            inlinesStyling = inlines,
            // 块间距 12dp：正文里唯一的「大间隔」，段落↔段落、段落↔列表、列表↔收尾段都靠它换气。
            // 列表内部另有 itemVerticalSpacing（8dp），三档间距（行距 21sp : 条间 8dp : 块间 12dp）
            // 拉开之后，「换行 / 换条 / 换小节」才是三种可辨认的节奏。
            blockVerticalSpacing = 12.dp,
            paragraph = MarkdownStyling.Paragraph.create(inlinesStyling = inlines),
            // 标题层级：字号逐级收敛 + 字重区分；H3 与正文同字号，靠字重建立层级，
            // 这样 `### 已落地的改动` 这类小标题在长回复里能被一眼扫到。
            //
            // 字重只能经 inlinesStyling 传：bridge 的 `H1..H6.create(baseTextStyle = …)` 收下参数后
            // 直接丢弃（字节码里只有 null 检查，随后就是 `new H3(inlinesStyling, …)`，baseTextStyle
            // 一次都没读），而 H1..H6 类本身也只有 inlinesStyling 一个样式字段。继续传 baseTextStyle
            // 写 Bold 会静默失效——现象就是「标题字号对、字重却还是常规」，正文 `**小节名**`
            // 升级来的 ### 看起来和正文一样。
            heading = MarkdownStyling.Heading.create(
                h1 = MarkdownStyling.Heading.H1.create(
                    // 标题里的行内代码也要用同一套橙色：不显式传时 Jewel 会用主题默认的
                    // 等宽样式（正文色），同一个代码名词在标题里就变回灰的了。
                    inlinesStyling = inlinesWith(
                        bodyTextStyle.copy(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Bold),
                    ),
                    padding = PaddingValues(top = 12.dp, bottom = 4.dp),
                ),
                h2 = MarkdownStyling.Heading.H2.create(
                    inlinesStyling = inlinesWith(
                        bodyTextStyle.copy(fontSize = 14.sp, lineHeight = 22.sp, fontWeight = FontWeight.Bold),
                    ),
                    padding = PaddingValues(top = 10.dp, bottom = 3.dp),
                ),
                h3 = MarkdownStyling.Heading.H3.create(
                    inlinesStyling = inlinesWith(
                        bodyTextStyle.copy(
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = markdownHeadingAccentColor,
                        ),
                    ),
                    padding = PaddingValues(top = 8.dp, bottom = 2.dp),
                ),
                h4 = MarkdownStyling.Heading.H4.create(
                    inlinesStyling = inlinesWith(
                        bodyTextStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                    ),
                    padding = PaddingValues(top = 6.dp, bottom = 1.dp),
                ),
                h5 = MarkdownStyling.Heading.H5.create(
                    inlinesStyling = inlinesWith(
                        bodyTextStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                    ),
                    padding = PaddingValues(top = 4.dp),
                ),
                h6 = MarkdownStyling.Heading.H6.create(
                    inlinesStyling = inlinesWith(
                        bodyTextStyle.copy(fontSize = 12.sp, color = textMuted),
                    ),
                    padding = PaddingValues(top = 4.dp),
                ),
            ),
            blockQuote = MarkdownStyling.BlockQuote.create(
                padding = PaddingValues(start = 12.dp, top = 3.dp, bottom = 3.dp),
                lineWidth = 3.dp,
                // 竖条用正文色的半透明：`>` 写的结论/警告仍能靠竖条定位，但不引入蓝色。
                lineColor = textPrimary.copy(alpha = 0.45f),
                textColor = textMuted,
            ),
            // 分割线：上下各留 10dp，作为长回复里的"章节换气"，比纯空行更明确。
            thematicBreak = MarkdownStyling.ThematicBreak.create(
                padding = PaddingValues(vertical = 10.dp),
                lineWidth = 1.dp,
                lineColor = borderColor,
            ),
            code = MarkdownStyling.Code.create(
                fenced = MarkdownStyling.Code.Fenced.create(
                    textStyle = codeTextStyle,
                    padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    shape = RoundedCornerShape(8.dp),
                    background = codeBlockBackground,
                    borderWidth = 1.dp,
                    borderColor = codeBlockBorder,
                    fillWidth = true,
                    scrollsHorizontally = true,
                    // 语言标识贴左上角，像 IDE 内嵌代码块那样小字提示，而不是丢掉。
                    infoTextStyle = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = textMuted,
                    ),
                    infoPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    infoPosition = MarkdownStyling.Code.Fenced.InfoPosition.TopStart,
                ),
                indented = MarkdownStyling.Code.Indented.create(
                    textStyle = codeTextStyle,
                    shape = RoundedCornerShape(8.dp),
                    background = codeBlockBackground,
                    borderWidth = 1.dp,
                    borderColor = codeBlockBorder,
                    fillWidth = true,
                    scrollsHorizontally = true,
                ),
            ),
            list = MarkdownStyling.List.create(
                // 列表项的正文样式必须显式指定：不传会落到桥接主题默认值（IDE UI 字体），
                // 和正文不是同一款字体，字重回退时也更难看出加粗。
                baseTextStyle = bodyTextStyle,
                ordered = MarkdownStyling.List.Ordered.create(
                    // 序号用正文色 + Medium，避免和正文一样灰、失去层级；字面与正文完全一致。
                    numberStyle = bodyTextStyle.copy(
                        fontWeight = FontWeight.Medium,
                        color = textPrimary,
                    ),
                    numberContentGap = 8.dp,
                    numberMinWidth = 20.dp,
                    // 条目间距 8dp：单条在窄面板里常折成 2~4 行，条间距必须明显大于行内留白，
                    // 否则「换条」和「换行」看起来一样，整段会粘连成一整片（4dp 时就是这个效果）。
                    itemVerticalSpacing = 8.dp,
                    itemVerticalSpacingTight = 4.dp,
                    padding = PaddingValues(start = 4.dp),
                ),
                unordered = MarkdownStyling.List.Unordered.create(
                    // 用与正文同字号、同行高的 “•”：圆点自身的字面设计就在首行中线附近，
                    // 指标一致后才会和文字垂直居中对齐（之前 10sp + 20sp 行高会让圆点偏高）。
                    bullet = '•',
                    // 圆点用正文色的弱一档：列表仍有层级节奏，同时保持整篇单色。
                    bulletStyle = bodyTextStyle.copy(color = textPrimary.copy(alpha = 0.7f)),
                    bulletContentGap = 9.dp,
                    // 与有序列表同一口径，见上方 itemVerticalSpacing 的说明。
                    itemVerticalSpacing = 8.dp,
                    itemVerticalSpacingTight = 4.dp,
                    padding = PaddingValues(start = 4.dp),
                ),
            ),
        )
    }
    }

    val component: JComponent = JewelComposePanel(focusOnClickInside = true) {
        // Jewel 的 Markdown 组件要求上层提供 MarkdownStyling（桥接 IDE 主题），
        // 不提供会在首帧渲染时抛 "No MarkdownStyling defined"。
        val styling = remember { buildMarkdownStyling() }
        // 只换行内渲染器：让行内代码带左右内边距，其余块级/行内行为保持默认。
        // 外面再套一层「加入输入框」：最终回答里的每一段都能整段搬进输入框继续追问。
        val blockRenderer = remember(styling) {
            AddableBlockRenderer(
                delegate = MarkdownBlockRenderer.create(styling, emptyList(), InlineCodeChipRenderer()),
                onAdd = model::addAnswerText,
            )
        }
        ProvideMarkdownStyling(project, styling, markdownBlockRenderer = blockRenderer) {
            // 对话页面整体字号（设置 → 通用）：只放大 sp 的缩放系数，density 原样不动，
            // 所以间距、卡片宽度、图标这些 dp 尺寸不受影响，布局不会跟着走形。
            // 包在最外层：正文、输入框、工具卡片、计划列表、历史浮层一起缩放。
            val baseDensity = LocalDensity.current
            val fontScale = GeneralSettings.getInstance().chatFontScale
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, baseDensity.fontScale * fontScale),
            ) {
                ChatScreen(this@ChatComposePanel, model, styling, blockRenderer)
            }
        }
    }.apply {
        background = JBColor.PanelBackground
        isOpaque = true
        // Jewel 默认不把点击转成 AWT 焦点：点输入框时 Compose 自己拿到焦点、编辑器仍持有键盘焦点，
        // 于是两处同时闪光标，敲字全进编辑器。这里让内部 ComposePanel 可聚焦，
        // focusOnClickInside 的 requestFocus 与 Compose 的 FocusRequester 才都能真正生效。
        firstComposePanel(this)?.isFocusable = true
    }

    /** ToolWindow 激活时的焦点落点：交给内部 Compose 面板，而不是留在编辑器。 */
    val focusTarget: JComponent
        get() = firstComposePanel(component) ?: component

    fun newSession() = model.newSession()

    /**
     * 编辑器右键菜单入口：把选中的代码交给当前会话。
     *
     * @param snippet 点击菜单瞬间抓到的选区快照；发送时优先于实时采集的编辑器选区。
     * @param prompt 非空时直接发送这条提问；为空时只把文件引用放进输入框，等用户补充问题。
     * @param editMode true 表示切到 Craft 模式（允许改代码）。
     */
    fun submitSelection(snippet: CodeSelection, prompt: String?, editMode: Boolean) =
        model.submitSelection(snippet, prompt, editMode)

    /**
     * 工具窗「历史会话」入口：展开面板内的历史浮层。
     *
     * 不用 JBPopup：那里只能放一排纯文本标签，看不到会话时间与规模，也没法就地删除。
     */
    fun showHistory() = model.openHistory()

    fun openSettings() {
        ShowSettingsUtil.getInstance().showSettingsDialog(project, "Praxis")
    }

    /** 直接打开设置里的「模型设置」页，供输入区下拉框的「自定义模型」入口使用。 */
    fun openModelSettings() {
        ShowSettingsUtil.getInstance().showSettingsDialog(project, LlmConfigurable::class.java)
    }

}

/**
 * 顶部气泡通知：与各处的提示同一套入口，不依赖 ChatModel。
 *
 * [type] 默认 `INFORMATION`：失败与警告类提示（如子代理执行失败）传 `WARNING`，
 * 否则所有气泡长得一样，用户分不出「提示」与「出事了」。
 */
internal fun notifyUser(
    project: Project,
    message: String,
    type: NotificationType = NotificationType.INFORMATION,
) {
    ApplicationManager.getApplication().invokeLater {
        NotificationGroupManager.getInstance()
            .getNotificationGroup("Praxis")
            .createNotification(message, type)
            .notify(project)
    }
}

// ---------------------------------------------------------------------------
// Compose 视图
// ---------------------------------------------------------------------------

/**
 * 子代理窗口顶部任务区的最大高度。
 *
 * 编排器下发的任务原文可能很长（任务 + 计划位置 + 已确认结论 + 相关文件 + 验证要求），
 * 全摊开会把下方过程区挤到看不见；卡片内滚动既能读完整，又不吃掉消息列的高度。
 */
internal val subAgentBriefMaxHeight: Dp = 220.dp

/**
 * 折叠态露出的行数：默认只看开头三行，点「展开任务」才铺开全文。
 *
 * 之前「收起」是限高 220dp + 卡片内滚动，仍然是一整块灰色文本顶在上方，
 * 长任务一进窗口就被它的中途截断版占住。折叠到三行才是真正的收起：
 * 先看到「它在做什么」，要细节再展开。
 */
internal const val SUB_AGENT_BRIEF_COLLAPSED_LINES = 3

/**
 * 一段没有换行的长任务同样算「看不全」：三行等宽 11sp 约 150 个字符，
 * 超过这个字数也要给展开入口，否则被截断的部分在折叠态永远读不到。
 */
internal const val SUB_AGENT_BRIEF_FOLD_CHARS = 150


