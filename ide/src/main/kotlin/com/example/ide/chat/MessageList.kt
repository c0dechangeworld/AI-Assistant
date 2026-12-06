@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
)

package com.example.ide.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import org.jetbrains.jewel.markdown.rendering.MarkdownBlockRenderer
import org.jetbrains.jewel.markdown.rendering.MarkdownStyling
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.key
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
@Composable
internal fun MessageList(
    model: ChatModel,
    units: List<RenderUnit>,
    listState: LazyListState,
    modifier: Modifier,
    styling: MarkdownStyling,
    renderer: MarkdownBlockRenderer,
) {
    val session = model.activeSession
    if (session.items.isEmpty()) {
        Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            BasicText(
                text = "开始新的对话：描述问题，或让我读取/修改代码",
                style = TextStyle(fontSize = 12.sp, color = textMuted),
            )
        }
        return
    }
    // 贴底的目标下标要跟着内容增长：长生命周期的效果不能捕获一轮之前的 units。
    val lastUnitIndex by rememberUpdatedState(units.lastIndex)
    /**
     * 是否已经完成首次贴底。
     *
     * 首帧布局完成前不知道视口高度，先画再滚会看到「停在半空 → 跳到底」；
     * 所以在贴底前先把消息列隐藏（仍然参与布局与测量），贴好再放出来。
     * 打开会话、重启恢复、从历史里重新打开，看到的都是「一打开就在底部」。
     */
    var pinnedToBottom by remember(listState) { mutableStateOf(false) }
    // 尾条是流式回复时，文本长度变化也要跟随滚动，否则新 token 会跑到视口外。
    val tailLength = (session.items.lastOrNull { it is UiItem.Assistant } as? UiItem.Assistant)?.text?.length ?: 0
    // 是否自动跟随到底部：只有用户停留在底部时才跟随。
    // 不能用 canScrollForward 直接判断——内容一增长它立刻变 true，会误判成「用户上翻了」。
    var autoFollow by remember(listState) { mutableStateOf(true) }
    LaunchedEffect(listState) {
        // 滚动结束时再判定是否贴底：滚动过程中 canScrollForward 还在变化，容易误判。
        // 程序化滚到底部结束时 canScrollForward=false，不会误关跟随。
        //
        // 只认「滚动过又停下」这一种结束：切换会话时新列表会先报一次「不在滚动」，
        // 那时它刚按最后一项定位、canScrollForward 仍为 true，拿它判定会把新会话
        // 误标成「用户上翻了」，后半程就不再贴底——看起来就是切过去没跳到底部。
        var wasScrolling = false
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (scrolling) {
                wasScrolling = true
            } else if (wasScrolling) {
                wasScrolling = false
                autoFollow = !listState.canScrollForward
            }
        }
    }
    // 发送新消息后强制回到底部，保证自己刚发出的提问和流式回答可见。
    val scope = rememberCoroutineScope()
    // 提问卡片的两种回答入口（点选项 / 卡片里自由输入）共用一份实例：
    // 每次重组都新建会让卡片无条件重组，正在写的回答会被打断。
    val askUser = remember(model) {
        AskUserActions(
            choose = { option, callId -> model.answerQuestion(option, callId) },
            submit = { text, callId -> model.submitAnswer(text, callId) },
        )
    }
    // 危险命令的决定不经过输入框：点按钮就把结果送回正在挂起的 agent。
    val approvals = remember(model) { CommandApprovalActions(model::decideCommandApproval) }
    val scrollToBottom: suspend () -> Unit = { listState.scrollToTrueBottom(lastUnitIndex) }
    // 布局就绪的信号：既要有内容，也要有量出来的视口高度。
    // 切会话时视口高度往往与上一个会话相同，snapshotFlow 不会发射新值，
    // 只靠「高度变化」触发会让新会话整段没人贴底。
    val awaitLayout: suspend () -> Unit = {
        snapshotFlow { lastUnitIndex to listState.layoutInfo.viewportSize.height }
            .first { (last, height) -> last >= 0 && height > 0 }
        // 就绪的那一帧只完成了「最后一项」的测量，补一帧再滚才是完整高度。
        withFrameNanos { }
    }
    // 首次贴底是否已经做完。切会话时三条 effect 都会醒来，而每次 scrollToBottom 最多要
    // 8 帧「测量 + 补滚」；三条一起跑就是三倍的帧等待，实测凑出 300ms 的「点了没反应」。
    // 只让视口那条负责首次贴底，其余两条在它完成之前直接返回。
    var pinnedOnce by remember(listState) { mutableStateOf(false) }
    // 视口高度是第一帧布局之后才有的值：过早调用 scrollBy 会被当时的测量结果夹成 0，
    // 于是停在「最后一条的顶部」——最后一条越长，看起来越像「没到底」。
    // 这里把「视口高度变成非零」当作布局就绪的信号，每次变化（含首次）都重新贴底，
    // 拖大拖小工具窗时也能继续跟着底部。
    LaunchedEffect(listState) {
        snapshotFlow { listState.layoutInfo.viewportSize.height }.collect { height ->
            if (height <= 0) return@collect
            // 布局就绪的第一次无条件贴底：切会话时 autoFollow 可能刚被上一段的滚动判定
            // 改掉，而『刚打开这一页』不存在『用户上翻过』这回事。
            val first = !pinnedToBottom
            if (first) autoFollow = true
            // 先放出内容，再补滚：贴底要等末项测量完，实测 20~40ms（2~3 帧）。
            // 以前把 alpha 绑在「贴底完成」上，这段等待就表现成切会话时的整块空白；
            // 初始 index 已经指着最后一条，早一帧显示看到的是这条消息本身，不是列表顶部。
            pinnedToBottom = true
            if (autoFollow) scrollToBottom()
            pinnedOnce = true
        }
    }
    // 兜底：进度环、面板切换等极端情况下视口可能长时间量不到高度，
    // 宁可显示在当前位置，也不能让消息区一直空白。
    LaunchedEffect(listState) {
        delay(PIN_TIMEOUT_MILLIS)
        pinnedToBottom = true
    }
    LaunchedEffect(session.id, model.scrollToBottomTick) {
        autoFollow = true
        // 切会话时这条与视口那条会同时醒来：首次贴底交给视口那条（它才是布局就绪的信号），
        // 这里只处理「用户点回到底部按钮」——那时 pinnedOnce 早已为 true。
        if (!pinnedOnce) return@LaunchedEffect
        // 切会话/发送新消息时列表可能还没测量：等到「有内容且量出视口高度」再贴底，
        // 否则越界距离会被当时的 0 高度夹掉，停在最后一项的顶部（长回复就像没到底）。
        awaitLayout()
        scrollToBottom()
    }
    // 流式输出增长会改变内容高度，跟随贴底。
    // 这里不把 session.id 当 key：切会话由上面那条 effect 负责，它已经等到布局就绪再贴底；
    // 两条一起在这里竞争反而会让切换那一帧落到「末项顶部」（内容 key 恰好也变了的时候）。
    // 但布局仍要等：内容增长后末项还没被测量，scrollToBottom 会停在它的顶部。
    LaunchedEffect(listState, units.size, tailLength) {
        if (!autoFollow) return@LaunchedEffect
        // 切会话时 listState 换成新实例，这条也会重启：首次贴底同样交给视口那条，
        // 否则又是「8 帧 × 三条」的帧等待。
        if (!pinnedOnce) return@LaunchedEffect
        awaitLayout()
        scrollToBottom()
    }
    // 历史提问跳转：平滑滚到目标提问，并短暂高亮做定位反馈。
    LaunchedEffect(model.historyJumpTick) {
        val target = model.historyJumpTarget ?: return@LaunchedEffect
        // 提问永远在折叠组之外，是独立的 Single 单元。
        val index = units.indexOfFirst { it is RenderUnit.Single && it.item === target }
        if (index < 0) return@LaunchedEffect
        // 跳转是「往回看」：先关掉自动跟随，避免之后的内容增长把人拽回底部。
        autoFollow = false
        listState.animateScrollToItem(index)
        target.highlighted = true
        delay(QUESTION_HIGHLIGHT_MILLIS)
        target.highlighted = false
        // 该轮的归档变更清单在回答之后：高亮结束再把还没露出来的那个滚进视野，
        // 已整块可见的不动，避免把刚定位到的提问又顶出屏幕。
        // （计划不用找：它就在这一轮的计划卡里，已经紧跟在提问后面。）
        val archived = units.withIndex()
            .filter { (_, unit) -> unit is RenderUnit.RoundChanges && unit.owner === target }
            .map { it.index }
        val hidden = archived.firstOrNull { index ->
            listState.layoutInfo.visibleItemsInfo.none {
                it.index == index && it.offset + it.size <= listState.layoutInfo.viewportEndOffset
            }
        }
        if (hidden != null) listState.animateScrollToItem(hidden)
        // 高亮结束后若已停在底部，恢复自动跟随。
        autoFollow = !listState.canScrollForward
    }
    // 折叠块的展开都是往自己下方追加内容：块贴着视口底边时，新增的行整段落在外，
    // 看起来就是「点了没反应」。点击那一刻不需要记什么状态，展开后只需保证
    // 「这一块的底边在视口内」：差多少就补滚多少，块在中间时不会把它顶到顶上去。
    val revealAfterExpand: (index: Int) -> Unit = { index ->
        scope.launch {
            // 展开后的高度要先进入布局，才量得出溢出多少；等过两个帧开始，
            // 中间那一帧刚好完成重组与测量。
            withFrameNanos { }
            withFrameNanos { }
            val info = listState.layoutInfo
            val item = info.visibleItemsInfo.firstOrNull { it.index == index }
            if (item == null) {
                // 块已经滚出视口（右侧/上方内容增长时可能出现）：直接定位到它。
                listState.animateScrollToItem(index)
            } else {
                val overflow = item.offset + item.size - info.viewportEndOffset
                if (overflow > 0) listState.animateScrollBy(overflow.toFloat())
            }
        }
    }
    LazyColumn(
        state = listState,
        // 贴底完成前不画内容：写 alpha 而不是跳过组合，列表仍需参与测量才知道真实高度。
        modifier = modifier.fillMaxSize().graphicsLayer {
            alpha = if (pinnedToBottom) 1f else 0f
        },
        contentPadding = PaddingValues(horizontal = chatContentPadding, vertical = 8.dp),
        // 内容不足一屏时整体贴底，消除底部空白；超过一屏时退化为普通顶部对齐。
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom),
        // 限制快速滑动的惯性，避免加速度过大时一冲到列表顶部。
        flingBehavior = BoundedFlingBehavior(),
    ) {
        // 带稳定 key：切换会话时整列内容换掉，按下标复用会把上一会话的条目状态错配过来，
        // 条目内的 remember(item.text) 缓存也随之全部失效、Markdown 重解析一遍。
        itemsIndexed(units, key = { _, unit -> unit.key }) { index, unit ->
            // 折叠组之后的条目要接住组内最后一条的上下文，轮次标题与阶段分隔线才不会错位。
            val previous = units.getOrNull(index - 1)?.lastItem
            // 下一条也要看一眼：回答后面紧跟提问卡时，操作行由那张卡接手（见 ItemContent）。
            val next = units.getOrNull(index + 1)?.lastItem
            // 消息列统一收敛到 chatContentMaxWidth 并居中：提问气泡、回答正文、工具/变更卡片
            // 共用一条列宽，宽屏下不会出现「正文居中、气泡贴面板最右」的错位。
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = chatContentMaxWidth).fillMaxWidth()) {
                    when (unit) {
                        is RenderUnit.Single -> ItemContent(
                            unit.item,
                            previous,
                            model.project,
                            styling,
                            renderer,
                            askUser,
                            approvals,
                            next,
                            // 归档卡插在正文与操作行之间时，操作行由后面的 AnswerMeta 单元画。
                            showMeta = unit.showMeta,
                            suppressPreviousAnswerMeta = unit.suppressPreviousAnswerMeta,
                            metaText = unit.metaText,
                            onRetry = model::retryTurn,
                        )
                        is RenderUnit.AnswerMeta -> AnswerMetaRow(
                            unit.item,
                            Modifier.padding(start = 8.dp),
                            text = unit.copyText,
                            onRetry = model::retryTurn,
                        )
                        // 回答气泡不画时，用它把「停下来问」与「回答后继续」拉开一点。
                        // 列表本身在两侧各留 8dp（verticalArrangement），这里只补 2dp：
                        // 回答完的卡片收成一行摘要，再垫一大段空白会让人以为对话断开了。
                        is RenderUnit.TurnGap -> Spacer(Modifier.height(2.dp))
                        is RenderUnit.Process -> ProcessGroupBlock(
                            unit,
                            previous,
                            model.project,
                            styling,
                            renderer,
                            askUser,
                            approvals,
                            onRetry = model::retryTurn,
                        ) {
                            val expand = !unit.owner.processExpanded
                            unit.owner.processExpanded = expand
                            if (expand) revealAfterExpand(index)
                        }
                        is RenderUnit.RoundChanges -> {
                            // 只有当前轮（刚结束的这一轮）的归档还带着待确认文件：
                            // 保留/撤销的动作随卡片一起搬进消息流，输入框上方那张才敢整块撤掉。
                            val session = model.activeSession
                            val current = unit.owner === roundOwner(session.items)
                            RoundChangeBlock(
                                unit,
                                model.project,
                                model,
                                pending = if (current) {
                                    session.pendingChanges.mapTo(HashSet()) { it.absolutePath }
                                } else {
                                    emptySet()
                                },
                                settled = if (current) session.settledChanges.toMap() else emptyMap(),
                            ) { expand ->
                                unit.owner.roundChangesExpanded = expand
                                if (expand) revealAfterExpand(index)
                            }
                        }
                        is RenderUnit.RoundSubAgents -> RoundSubAgentsBlock(unit, model.project) { expand ->
                            unit.owner.roundSubAgentsExpanded = expand
                            if (expand) revealAfterExpand(index)
                        }
                        is RenderUnit.RoundProgress -> RoundProgressBlock(unit) { expand ->
                            unit.owner.roundProgressExpanded = expand
                            if (expand) revealAfterExpand(index)
                        }
                    }
                }
            }
        }
    }
}

/**
 * 输入卡片工具行右侧的翻页按钮：左右排列，向上回最近一次提问，向下回最新内容。
 *
 * 原先浮在消息区右下角，长回答回看时总盖住最后几行；挪到工具行后位置恒定,
 * 不占正文空间，也不会随内容滚走。底色仍用输入卡片同款 fieldBackground + 细描边。
 */
@Composable
internal fun ScrollNavButtons(
    canJumpUp: Boolean,
    canJumpDown: Boolean,
    onJumpUp: () -> Unit,
    onJumpDown: () -> Unit,
    modifier: Modifier = Modifier,
    /** 悬停提示与无障碍标签：主对话回到「最近一次提问」，只读窗口里回到的是「任务开头」。 */
    upHint: String = "回到最近一次提问",
    downHint: String = "回到最新内容",
) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        ScrollNavButton(ComposerIcons.CHEVRON_UP, upHint, canJumpUp, onJumpUp)
        ScrollNavButton(ComposerIcons.CHEVRON_DOWN, downHint, canJumpDown, onJumpDown)
    }
}

/**
 * 翻页按钮向上的目标：本对话最新的一条提问。
 *
 * 提问永远是独立的 Single 单元，直接复用「历史提问跳转」那套滚动 + 短暂高亮，
 * 反馈语言与浮层里点选一致；答完 ask_user 的那句不算——它在消息流里没有单元
 * （答案在卡片上），跳过去只会原地不动。
 */
internal fun latestQuestionOf(items: List<UiItem>): UiItem.User? =
    orderedItems(items).filterIsInstance<UiItem.User>()
        .lastOrNull { !it.answering || it.images.isNotEmpty() }

/**
 * 单个翻页按钮：24dp 小方块，与工具行图标按钮同一套状态语言。
 *
 * 不可用时只降透明度、照旧占位：两个按钮的位置固定，不会因为「到底了」就少一个，
 * 鼠标不用重新找目标。
 */
@Composable
internal fun ScrollNavButton(
    svg: String,
    hint: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(6.dp)
    TooltipBox(hint) {
        Box(
            Modifier
                .size(24.dp)
                .shadow(if (hovered && enabled) 3.dp else 0.dp, shape)
                .clip(shape)
                .background(
                    when {
                        !enabled -> fieldBackground.copy(alpha = 0.55f)
                        hovered -> rowHoverColor
                        else -> fieldBackground.copy(alpha = 0.92f)
                    },
                )
                .border(1.dp, borderColor, shape)
                .hoverable(interaction)
                .clickable(
                    enabled = enabled,
                    interactionSource = interaction,
                    indication = null,
                    onClickLabel = hint,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            SvgGlyph(
                svg,
                12.dp,
                when {
                    !enabled -> textMuted.copy(alpha = 0.35f)
                    hovered -> textPrimary
                    else -> textMuted
                },
            )
        }
    }
}
