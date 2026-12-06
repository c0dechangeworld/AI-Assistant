@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
)

package com.example.ide.chat

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size as GeometrySize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.session.ChatSessionStore
import com.example.core.session.SessionMeta
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId


/**
 * 历史会话浮层。
 *
 * 结构：遮罩 → 卡片（标题行 + 搜索框 + 会话列表 + 底部提示）。
 * 视觉沿用输入区弹层：卡片 14dp 圆角 + 1dp 主题边框，列表项 6dp 圆角、悬停 rowHoverColor，
 * 当前会话用强调色标题，与标签栏的选中态一致。
 * 删除是行尾的一次点击，不做二次确认：会话都还在本地，误删的代价比多点一次低。
 */
@Composable
internal fun SessionHistoryOverlay(model: ChatModel) {
    var query by remember { mutableStateOf("") }
    // 标题行的「全部删除」二次确认态：点一次换成「删除全部 / 取消」。
    // 单个会话不确认（误删代价小），一次性清空则值得多问一句。
    var confirmingAll by remember { mutableStateOf(false) }
    val keyword = query.trim()
    val listed = model.historySessions
        .filter { keyword.isEmpty() || it.title.contains(keyword, ignoreCase = true) }
    val activeId = model.activeSession.id
    // 展开即把焦点交给搜索框：输几个字就能把长列表收窄，不用先点一下输入框。
    // 等一帧再请求：焦点节点要等布局完成才绑定，过早请求会把按键留给下面的输入框。
    val searchFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { searchFocus.requestFocus() }
    }
    // 遮罩与卡片各持一份 interactionSource：卡片必须自己消费掉点击，
    // 否则点列表空白处会穿到遮罩上，把浮层关掉。
    val scrimInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.22f))
            // 点遮罩关闭：与其它浮层同一套习惯，标题行右侧还留了一个「×」。
            .clickable(
                interactionSource = scrimInteraction,
                indication = null,
                onClick = model::closeHistory,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .padding(24.dp)
                .fillMaxWidth()
                .widthIn(max = 560.dp)
                .heightIn(max = 620.dp)
                .clip(RoundedCornerShape(14.dp))
                .shadow(12.dp, RoundedCornerShape(14.dp))
                .background(fieldBackground)
                .border(1.dp, borderColor, RoundedCornerShape(14.dp))
                .clickable(
                    interactionSource = cardInteraction,
                    indication = null,
                    onClick = {},
                )
                // Esc 关闭：与输入区其它浮层一致；焦点在搜索框时事件沿焦点链冒到这里。
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                        model.closeHistory()
                        true
                    } else {
                        false
                    }
                }
                .padding(top = 12.dp, bottom = 8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(start = 14.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    "历史会话",
                    style = TextStyle(fontSize = 13.sp, color = textPrimary, fontWeight = FontWeight.SemiBold),
                )
                Spacer(Modifier.width(8.dp))
                BasicText(
                    "${model.historySessions.size} 个",
                    style = TextStyle(fontSize = 11.sp, color = textMuted),
                )
                Spacer(Modifier.weight(1f))
                // 「全部删除」只在有历史时出现：列表为空时这个按钮没有任何意义。
                if (model.historySessions.isNotEmpty()) {
                    if (confirmingAll) {
                        BasicText(
                            text = "删除全部？",
                            style = TextStyle(fontSize = 11.sp, color = contextDangerColor),
                        )
                        TooltipBox("删除全部历史会话") {
                            BasicText(
                                text = "删除",
                                style = TextStyle(
                                    fontSize = 11.sp,
                                    color = contextDangerColor,
                                    fontWeight = FontWeight.Medium,
                                ),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .clickable {
                                        confirmingAll = false
                                        model.deleteAllHistorySessions()
                                    }
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                        TooltipBox("取消删除") {
                            BasicText(
                                text = "取消",
                                style = TextStyle(fontSize = 11.sp, color = textMuted),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .clickable { confirmingAll = false }
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    } else {
                        TooltipBox("删除全部历史会话") {
                            BasicText(
                                text = "全部删除",
                                style = TextStyle(fontSize = 11.sp, color = textMuted),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .clickable { confirmingAll = true }
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(2.dp))
                }
                TooltipBox("关闭历史提问") {
                    BasicText(
                        text = "×",
                        style = TextStyle(fontSize = 14.sp, color = textMuted),
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .clickable { model.closeHistory() }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(chipBackground)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                if (query.isEmpty()) {
                    BasicText("按标题搜索", style = TextStyle(fontSize = 12.sp, color = textMuted))
                }
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = TextStyle(fontSize = 12.sp, color = textPrimary),
                    cursorBrush = SolidColor(textPrimary),
                    modifier = Modifier.fillMaxWidth().focusRequester(searchFocus),
                )
            }
            Spacer(Modifier.height(8.dp))
            if (listed.isEmpty()) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 16.dp)) {
                    BasicText(
                        text = if (model.historySessions.isEmpty()) {
                            "还没有历史会话"
                        } else {
                            "没有匹配「$keyword」的会话"
                        },
                        style = TextStyle(fontSize = 12.sp, color = textPrimary),
                    )
                    Spacer(Modifier.height(3.dp))
                    BasicText(
                        text = "每次提问都按会话存在本地，重启后仍能从这里打开。",
                        style = TextStyle(fontSize = 10.sp, lineHeight = 14.sp, color = textMuted),
                    )
                }
            } else {
                // fill = false：列表短时卡片只占内容高度，不把浮层掉成满屏空白。
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    itemsIndexed(listed, key = { _, meta -> meta.id }) { _, meta ->
                        SessionHistoryRow(
                            title = meta.title.ifBlank { ChatSessionStore.DEFAULT_TITLE },
                            detail = sessionMetaDetail(meta),
                            active = meta.id == activeId,
                            onOpen = { model.openHistorySession(meta.id) },
                            onDelete = { model.deleteHistorySession(meta.id) },
                        )
                    }
                }
            }
            BasicText(
                text = "点击切换会话，右侧可删除",
                style = TextStyle(fontSize = 10.sp, color = textMuted),
                modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 6.dp),
            )
        }
    }
}

/**
 * 历史会话列表的一行：标题 + 时间/规模 + 行尾删除。
 *
 * [active] 为真时整行描边强调色。
 * 删除按钮平时用弱化文字色，悬停才转危险色——一屏几十行全是红字会让人以为每一行都有问题。
 */
@Composable
internal fun SessionHistoryRow(
    title: String,
    detail: String,
    active: Boolean,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(6.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 1.dp)
            .clip(shape)
            .background(if (hovered) rowHoverColor else Color.Transparent)
            .then(if (active) Modifier.border(1.dp, accentColor.copy(alpha = 0.45f), shape) else Modifier)
            .hoverable(interaction)
            .clickable(onClick = onOpen)
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            BasicText(
                text = title,
                style = TextStyle(
                    fontSize = 12.sp,
                    color = if (active) accentColor else textPrimary,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (detail.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                BasicText(
                    text = detail,
                    style = TextStyle(fontSize = 10.sp, color = textMuted),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
TooltipBox("删除这条历史会话") {
            BasicText(
                text = "删除",
                style = TextStyle(
                    fontSize = 11.sp,
                    color = if (hovered) contextDangerColor else textMuted,
                ),
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable(onClick = onDelete)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
    }
}

/** 历史行的第二行：「14:32 · 12 条记录」；两段都为空时整行不渲染。 */
internal fun sessionMetaDetail(meta: SessionMeta): String = listOf(
    sessionTimeLabel(meta.updatedAt),
    if (meta.messageCount > 0) "${meta.messageCount} 条记录" else "",
).filter { it.isNotEmpty() }.joinToString(" · ")

/**
 * 会话时间标签：今天只给时刻，昨天带「昨天」，同年给月日，跨年补年份。
 *
 * 列表按最近更新倒序，扫一眼就能分出「刚才那轮」与「上季度那条」，
 * 不必每行都铺一遍完整日期。
 */
internal fun sessionTimeLabel(millis: Long): String {
    if (millis <= 0L) return ""
    val zone = ZoneId.systemDefault()
    val time = Instant.ofEpochMilli(millis).atZone(zone)
    val today = LocalDate.now(zone)
    val date = time.toLocalDate()
    val clock = "%02d:%02d".format(time.hour, time.minute)
    return when {
        date == today -> clock
        date == today.minusDays(1) -> "昨天 $clock"
        date.year == today.year -> "${date.monthValue}月${date.dayOfMonth}日"
        else -> "${date.year}年${date.monthValue}月${date.dayOfMonth}日"
    }
}

/**
 * 对话进行中的一行状态提示：一个呼吸圆点 + 当前阶段文案。
 * 圆点用弱化的文字色做透明度脉冲，避免整行文字闪烁影响阅读；灰阶脉冲不引入强调色。
 */
@Composable
internal fun AgentStatusRow(label: String) {
    val transition = rememberInfiniteTransition(label = "agent-status")
    val alpha by transition.animateFloat(
        initialValue = 0.28f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 720, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "agent-status-alpha",
    )
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = chatContentPadding, end = chatContentPadding, top = 2.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(6.dp)
                .clip(RoundedCornerShape(percent = 50))
                .background(textMuted.copy(alpha = alpha)),
        )
        Spacer(Modifier.width(8.dp))
        BasicText(
            text = label,
            style = TextStyle(fontSize = 11.sp, color = textMuted),
        )
    }
}

/**
 * 标签标题前的状态图标：agent 跑着转圈，跑完还没看过的会话显示星芒。
 *
 * 与输入区「润色」按钮同一套语言——请求中转圈、空闲时星芒——所以直接复用
 * [PolishingSpinner] 与 [ComposerIcons.SPARKLES]，不另造动画和图标。
 * 判据取 [UiSession.busy] 与 [UiSession.unseenCompletion]：整段对话（含排队的下一条）
 * 彻底结束才落回星芒，中途不闪；星芒只报「有结果等着你看」，看过就消失——
 * 新建的空标签、只留了一条提问的会话、跑完已经看过的会话都没有这一格，
 * 标题直接顶到左边，不凭空留一段空白。
 * 星芒用弱化文字色，当前页提亮到强调色；进行中的转圈用强调色，扫一行就知道谁在跑。
 */
@Composable
private fun SessionTabStatusIcon(
    busy: Boolean,
    selected: Boolean,
) {
    Box(Modifier.size(14.dp)) {
        if (busy) {
            PolishingSpinner(accentColor, 14.dp)
        } else {
            SvgGlyph(
                svg = ComposerIcons.SPARKLES,
                size = 14.dp,
                tint = if (selected) accentColor else textMuted,
            )
        }
    }
}

/** 会话标签标题最多显示的字符数，超出部分用省略号收尾。 */
private const val TAB_TITLE_MAX_CHARS = 18

/**
 * 标签页标题按字符数截断。
 *
 * 只靠行宽 + [TextOverflow.Ellipsis] 截断时，实际显示几个字取决于字体与状态位宽度，
 * 同样都是中文标题有的能放下 12 个、有的只能放 7 个，一排标签参差不齐。
 * 这里先按字符数截齐，再交给文本组件做兜底省略。
 * 按 code point 计数：emoji 之类的代理对不能从中间切开。
 */
internal fun tabTitle(title: String, maxChars: Int = TAB_TITLE_MAX_CHARS): String {
    if (title.codePointCount(0, title.length) <= maxChars) return title
    return title.substring(0, title.offsetByCodePoints(0, maxChars)) + "…"
}

@Composable
internal fun SessionTabs(model: ChatModel) {
    // 右键菜单指向的标签页下标；-1 表示没有打开。
    var menuIndex by remember { mutableStateOf(-1) }
    // 上一次单击的标签与时刻：双击靠这两个值自己判定（理由见下面的 clickable）。
    var lastTapIndex by remember { mutableStateOf(-1) }
    var lastTapAt by remember { mutableStateOf(0L) }
    // 会话数量变化后下标可能失效，避免菜单挂在不存在的标签上（放在 effect 里，不在组合期写状态）。
    LaunchedEffect(model.sessions.size) {
        if (menuIndex >= model.sessions.size) menuIndex = -1
    }
    // 标签行自己的滚动状态：既用来把选中的会话滚进视野，也用来判断「有没有标签被挡住」。
    val tabsState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    // 溢出下拉的展开态；指向箭头按钮自身，弹层贴着它右边缘展开。
    var overflowOpen by remember { mutableStateOf(false) }
    // 没能完整显示的会话下标（升序）。空 = 没有溢出，箭头不出现。
    // 用 derivedStateOf 而不是直接读 layoutInfo：滚动时 layoutInfo 每帧都变，
    // 而这里只关心「哪些标签被挡住」，结果不变就不该触发重组。
    //
    // 判据是「右边缘是否完整落在视口内」，不是「是否出现在 visibleItemsInfo 里」：
    // 只露出左半截的标签同样在 visibleItemsInfo 中，但它的 × 在右端、已被视口裁掉，
    // 按后者判定会让它既没有 × 也不进下拉——正是这个组合造成的「关不掉」。
    val hiddenIndices by remember(model.sessions.size) {
        derivedStateOf {
            val info = tabsState.layoutInfo
            if (info.visibleItemsInfo.isEmpty()) {
                emptyList()
            } else {
                val shown = info.visibleItemsInfo
                    // 左侧被裁掉不影响 ×（× 贴在标签右端），只有右端越界才算被挡住。
                    .filter { it.offset + it.size <= info.viewportEndOffset }
                    .mapTo(HashSet()) { it.index }
                model.sessions.indices.filter { it !in shown }
            }
        }
    }
    // 会话被关掉后下标可能越界：下拉里残留的项要随会话列表一起消失。
    LaunchedEffect(model.sessions.size) {
        if (hiddenIndices.isEmpty()) overflowOpen = false
    }
    Row(
        Modifier
            .fillMaxWidth()
            .height(36.dp)
            .background(tabStripBackground)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 标签多时只让标签区横向滚动，且保持左对齐紧跟内容（fill = false），
        // 标签少时不会把整行撑成两端分布。
        // 用 LazyRow 而不是 Row + horizontalScroll：会话开得多时后者会把所有标签
        // 全部组合一遍，每次切换（activeIndex 变化）整排标签都要重组。
        LazyRow(
            state = tabsState,
            modifier = Modifier.weight(1f, fill = false),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            itemsIndexed(model.sessions, key = { _, session -> session.id }) { index, session ->
                val selected = index == model.activeIndex
                Box {
                    Row(
                        Modifier
                            .padding(end = 2.dp)
                            .height(30.dp)
                            // 宽度上限放在整行上：图标、标题、× 都在这一行里，
                            // 短标题时 × 紧跟标题，长标题才在剩余空间里省略。
                            .widthIn(max = 200.dp)
                            .clip(RoundedCornerShape(8.dp))
                            // 选中页是白卡片，未选中项透出与对话页相同的底色；
                            // 悬停反馈交给标题里的 ×，标签本身不再换底色。
                            .background(if (selected) tabSelectedBackground else Color.Transparent)
                            .drawBehind {
                                if (selected) {
                                    val indicatorHeight = 2.dp.toPx()
                                    drawRect(
                                        color = accentColor,
                                        topLeft = Offset(0f, size.height - indicatorHeight),
                                        size = GeometrySize(size.width, indicatorHeight),
                                    )
                                }
                            }
                            // 右键先切到该标签页，再在标签下方弹出菜单（重命名 / 重新生成标题 / 关闭）。
                            .pointerInput(index, model.sessions.size) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                                            model.switchSession(index)
                                            menuIndex = index
                                            event.changes.forEach { it.consume() }
                                        }
                                    }
                                }
                            }
                            // 双击标签页 = 重命名：与右键菜单里的「重命名…」是同一个入口。
                            // 单击回调必须即时，所以先切会话，再回头判断是不是双击。
                            .clickable {
                                menuIndex = -1
                                val now = System.currentTimeMillis()
                                val doubleTap = index == lastTapIndex &&
                                    now - lastTapAt <= TAB_DOUBLE_TAP_MILLIS
                                lastTapIndex = if (doubleTap) -1 else index
                                lastTapAt = now
                                if (doubleTap) {
                                    model.promptRenameSession(index)
                                } else {
                                    model.switchSession(index)
                                }
                            }
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // 只有进行中、或跑完还没看过的标签才有状态位：前者转圈，后者星芒。
                        // 其余标签（空标签、已看过的）不占这一格，标题直接顶左边。
                        if (session.busy || session.unseenCompletion) {
                            SessionTabStatusIcon(
                                busy = session.busy,
                                selected = selected,
                            )
                            Spacer(Modifier.width(6.dp))
                        }
                        // 必须带 weight：Row 先量非 weight 子项，标题不定宽就会把整行吃满，
                        // 排在它后面的 × 只拿到 0 宽——长标题标签因此完全看不到关闭按钮。
                        // fill = false 让短标题只占自身宽度，× 仍然紧跟标题而不是被推到行尾。
                        BasicText(
                            text = tabTitle(session.title),
                            style = TextStyle(
                                fontSize = 12.sp,
                                color = if (selected) textPrimary else textMuted,
                                fontWeight = FontWeight.Normal,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Spacer(Modifier.width(6.dp))
                        SessionTabCloseButton {
                            menuIndex = -1
                            model.closeSession(index)
                        }
                    }
                    if (menuIndex == index) {
                        SessionTabMenu(
                            onDismiss = { menuIndex = -1 },
                            onRename = {
                                menuIndex = -1
                                model.promptRenameSession(index)
                            },
                            onRegenerate = {
                                menuIndex = -1
                                model.regenerateSessionTitle(index)
                            },
                            onClose = {
                                menuIndex = -1
                                model.closeSession(index)
                            },
                            onCloseLeft = {
                                menuIndex = -1
                                model.closeSessionsLeftOf(index)
                            },
                            onCloseRight = {
                                menuIndex = -1
                                model.closeSessionsRightOf(index)
                            },
                            onCloseAll = {
                                menuIndex = -1
                                model.closeAllSessions()
                            },
                        )
                    }
                }
            }
        }
        // 标签被挡住时才出现：一个向下的箭头，点开列出没显示出来的会话。
        // 放在 LazyRow 之外、行尾：滚动区不把按钮一起带走，它永远贴在右端。
        if (hiddenIndices.isNotEmpty()) {
            Spacer(Modifier.width(4.dp))
            Box {
                ScrollNavButton(
                    svg = ComposerIcons.CHEVRON_DOWN,
                    hint = "还有 ${hiddenIndices.size} 个会话未完整显示",
                    enabled = true,
                    onClick = { overflowOpen = !overflowOpen },
                )
                if (overflowOpen) {
                    // 弹层右对齐箭头：箭头本来就在右端，左对齐会让弹层被窗口右缘夹回去。
                    SessionOverflowMenu(
                        count = hiddenIndices.size,
                        onDismiss = { overflowOpen = false },
                        items = hiddenIndices.mapNotNull { index ->
                            model.sessions.getOrNull(index)?.let { index to it.title }
                        },
                        activeIndex = model.activeIndex,
                        onPick = { index ->
                            overflowOpen = false
                            model.switchSession(index)
                            // 切过去之后把它滚进视野：否则选中的标签仍在屏幕外，
                            // 用户会以为点击没生效（标题栏、消息区都变了，却找不到那个标签）。
                            scope.launch { tabsState.animateScrollToItem(index) }
                        },
                        // 关掉一个会话后下拉保持展开：被挡住的往往是一整排，
                        // 逐个关时不该每关一个就重新点一次箭头。
                        onClose = { index -> model.closeSession(index) },
                    )
                }
            }
        }
    }
}

/**
 * 「还有 N 个会话」的下拉。
 *
 * 只列当前没能完整显示的会话：全部会话都摆出来，等于把标签栏重画一遍，
 * 而这里要回答的恰恰是「我看不全的那几个是哪些」。
 * 包括被视口裁掉右半截的标签——它的 × 在右端，被挡住时和完全在屏幕外一样点不到。
 */
@Composable
internal fun SessionOverflowMenu(
    count: Int,
    items: List<Pair<Int, String>>,
    activeIndex: Int,
    onDismiss: () -> Unit,
    onPick: (Int) -> Unit,
    onClose: (Int) -> Unit,
) {
    ComposerPopup(
        anchorWidth = 0,
        minWidth = 168.dp,
        width = 200.dp,
        above = false,
        onDismissRequest = onDismiss,
        positionProvider = RightAlignedBelowAnchorPositionProvider(),
    ) {
        BasicText(
            text = "还有 $count 个会话",
            style = TextStyle(fontSize = 11.sp, color = textMuted),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        )
        items.forEach { (index, title) ->
            PopupItem(
                text = title,
                selected = index == activeIndex,
                // 下拉里的会话同样要能关：标签被挡在滚动区外时，标签上的 × 根本点不到。
                trailing = { SessionCloseGlyph { onClose(index) } },
                onClick = { onPick(index) },
            )
        }
    }
}

/**
 * 标签上的关闭按钮。
 *
 * 原来是一个 12sp 的「×」字形，热区只有字形本身（约 8×14dp），鼠标稍偏就点不中。
 * 这里改成固定 16dp 的方框：热区是方框整块，图标仍按 10dp 绘制，
 * 视觉大小与原来的「×」基本一致，不会让标签看起来变重。
 * 按钮常驻（浏览器标签式），悬停时补浅底并把图标提亮。
 */
@Composable
internal fun SessionTabCloseButton(onClick: () -> Unit) {
    TooltipBox("关闭会话") {
        SessionCloseGlyph(onClick)
    }
}

/**
 * 关闭按钮的视觉与热区本体（不带提示），标签页与「还有 N 个会话」下拉共用。
 *
 * 原来是一个 12sp 的「×」字形，热区只有字形本身（约 8×14dp），鼠标稍偏就点不中。
 * 这里改成固定 16dp 的方框：热区是方框整块，图标仍按 10dp 绘制，
 * 视觉大小与原来的「×」基本一致，不会让标签看起来变重。
 * 按钮常驻（浏览器标签式），悬停时补浅底并把图标提亮。
 */
@Composable
internal fun SessionCloseGlyph(onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier
            .size(16.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(if (hovered) chipBackground else Color.Transparent)
            .hoverable(interaction)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        SvgGlyph(
            svg = ActionIcons.CLOSE,
            size = 11.dp,
            tint = if (hovered) textPrimary else textMuted,
        )
    }
}

/** 标签页右键菜单：复用输入区弹层的视觉语言（12dp 圆角、1dp 边框、8dp 圆角的项）。 */
@Composable
internal fun SessionTabMenu(
    onDismiss: () -> Unit,
    onRename: () -> Unit,
    onRegenerate: () -> Unit,
    onClose: () -> Unit,
    onCloseLeft: () -> Unit,
    onCloseRight: () -> Unit,
    onCloseAll: () -> Unit,
) {
    ComposerPopup(
        anchorWidth = 0,
        minWidth = 160.dp,
        width = 168.dp,
        above = false,
        onDismissRequest = onDismiss,
    ) {
        PopupItem(text = "重命名…", onClick = onRename)
        PopupItem(text = "重新生成标题", onClick = onRegenerate)
        PopupDivider()
        // 标题写「关闭」而不是「删除」：这里只收起标签，会话仍在「历史会话」里，删不删由那边决定。
        PopupItem(text = "关闭会话", onClick = onClose)
        PopupItem(text = "关闭左侧会话", onClick = onCloseLeft)
        PopupItem(text = "关闭右侧会话", onClick = onCloseRight)
        PopupItem(text = "关闭所有会话", onClick = onCloseAll)
    }
}

/**
 * 把列表贴到真正的底部（主消息列与子代理对话共用）。
 *
 * 为什么不能只做 `scrollToItem(lastIndex)`：最后一项可能比视口高，那只会停在它的**顶部**。
 * 为什么不能 `scrollToItem` 后紧接一次 `scrollBy`：这一帧里末项还没被测量，越界距离会被
 * 夹成 0，`canScrollForward` 也仍是 false——旧实现据此第一轮就退出，长回复看起来就是
 * 「切过去没到底」。
 *
 * 这里的判据是「位置是否还在推进」：先等一帧让末项测出来，再反复补滚，直到某一轮位置
 * 不再变化且已经不能继续前滚。上限 [SCROLL_TO_BOTTOM_MAX_PASSES] 防止恰好停在中途时打转。
 */
internal suspend fun LazyListState.scrollToTrueBottom(lastIndex: Int) {
    if (lastIndex < 0) return
    scrollToItem(lastIndex)
    var previous = -1 to -1
    var stable = 0
    for (pass in 0 until SCROLL_TO_BOTTOM_MAX_PASSES) {
        // 末项没被测量时 scrollBy 会被夹成 0，看上去就像「已经到底」：等它真正量出来再滚。
        // 加超时兜底，避免某项始终不进视口时把贴底流程挂住。
        withTimeoutOrNull(BOTTOM_MEASURE_TIMEOUT_MILLIS) {
            snapshotFlow {
                layoutInfo.visibleItemsInfo.firstOrNull { it.index == lastIndex }?.size ?: 0
            }.first { it > 0 }
        }
        scrollBy(SCROLL_TO_BOTTOM_OVERSCROLL)
        val position = firstVisibleItemIndex to firstVisibleItemScrollOffset
        // 位置连续不变且已经不能继续前滚，才认定到了真正的底部。
        stable = if (position == previous) stable + 1 else 0
        previous = position
        if (stable >= 2 && !canScrollForward) return
        withFrameNanos { }
    }
}

/**
 * 消息流尾部「还在长高」的那段内容的长度，用作跟随贴底 effect 的重启键。
 *
 * 只统计正文会漏掉深度思考：思考块逐 token 增长，但列表条目数与条目对象都不变，
 * 展开态下它的高度一直在长，跟随 effect 不重启就再也贴不到底——看起来就是「输出不滚动」。
 * 折叠的思考块只露一行标题，高度不随文本变，不参与判定，免得每次 flush 都白滚一遍。
 *
 * 取「最后一条正文 / 思考」而不是严格最后一条：工具卡可能排在其后，取到的是已完成的那段，
 * 长度恒定，不会误触发。
 */
internal fun tailGrowthOf(items: List<UiItem>): Int {
    val tail = items.lastOrNull { it is UiItem.Assistant || it is UiItem.Thinking } ?: return 0
    return when (tail) {
        is UiItem.Assistant -> tail.text.length
        is UiItem.Thinking -> if (tail.expanded) tail.text.length else 0
        else -> 0
    }
}

