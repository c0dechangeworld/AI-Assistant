@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
)

package com.example.ide.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size as GeometrySize
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.agent.AgentStreamEvent
import com.example.core.agent.subagent.SubAgentRequest
import com.example.core.agent.subagent.SubAgentType
import com.example.core.message.Role
import com.example.core.session.SessionUsage
import com.example.core.session.StoredMessage
import com.example.core.context.ContextUsage
import com.example.core.context.TokenCounter
import com.example.ide.settings.GeneralSettings
import com.example.ide.settings.LlmSettings
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ApplicationManager.getApplication
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import kotlinx.coroutines.delay
import org.jetbrains.jewel.bridge.JewelComposePanel
import org.jetbrains.jewel.intui.markdown.bridge.ProvideMarkdownStyling
import org.jetbrains.jewel.intui.markdown.bridge.create
import org.jetbrains.jewel.intui.markdown.bridge.styling.create
import org.jetbrains.jewel.markdown.Markdown
import org.jetbrains.jewel.markdown.rendering.MarkdownBlockRenderer
import org.jetbrains.jewel.markdown.rendering.MarkdownStyling
import javax.swing.JComponent

// ---------------------------------------------------------------------------
// 子代理会话窗口（编辑器页）
// ---------------------------------------------------------------------------

/**
 * 子代理会话页：头部、消息列与输入区。
 *
 * 布局与主对话同一套组件（[ItemContent] / [ProcessGroupBlock] / [RoundChangeBlock]），
 * 所以思考块、工具卡、折叠组、最终回复的长相与主对话完全一致，没有第二套样式要维护。
 *
 * 输入区是真的可以用的：一条消息交给 [SubAgentSessionService.send]，
 * 它会重接同一个子代理（内存里有活会话就用它，重启后用落盘历史重建）继续执行。
 * 现阶段子代理大多是一次性任务，追问主要用来看「这一步到底查了什么」；
 * 等 executor 变成可交互角色，这个输入框不需要再改。
 */
internal class SubAgentChatPanel(
    private val project: Project,
    transcriptId: String,
    /** 派发参数里的类型：自动打开时 header 还没落盘，先靠它把角色名与空态说对。 */
    typeHint: String? = null,
) {

    private val model = SubAgentChatModel(project, transcriptId, typeHint)

    val component: JComponent = JewelComposePanel {
        // 样式工厂在主面板的伴生对象里：两处必须共用同一份定义。
        val styling = remember { ChatComposePanel.buildMarkdownStyling() }
        // 与主对话同一个行内渲染器：文件引用仍是可点的 chip，代码名词仍是橙色等宽。
        val renderer = remember(styling) {
            MarkdownBlockRenderer.create(styling, emptyList(), InlineCodeChipRenderer())
        }
        ProvideMarkdownStyling(project, styling, markdownBlockRenderer = renderer) {
            // 字号跟随「设置 → 通用」：同一个对话正文在两处不能是两个字号。
            val baseDensity = LocalDensity.current
            val fontScale = GeneralSettings.getInstance().chatFontScale
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, baseDensity.fontScale * fontScale),
            ) {
                SubAgentScreen(model, styling, renderer)
            }
        }
    }.apply {
        background = JBColor.PanelBackground
        isOpaque = true
        // 焦点要能真进到 Compose 场景里：ComposePanel 的 setFocusable 会同步给它内部的内容组件，
        // 只把组件交给 IDE、不标可聚焦的话，requestFocusInWindow 会被直接拒掉。
        firstComposePanel(this)?.isFocusable = true
        // 编辑器页关闭即释放组合：否则每开一次子代理窗口都会留一份渲染（同设置页的做法）。
        (this as? java.awt.Container)?.components?.forEach { child ->
            (child as? androidx.compose.ui.awt.ComposePanel)?.isDisposeOnRemove = true
        }
    }

    /**
     * 编辑器页的焦点入口：里面那层 Compose 面板。
     *
     * 外层 JPanel 不可聚焦，交给 IDE 也接不住键盘；而返回 null 就是日志里那条
     * 「Cannot focus editor (preferredFocusedComponent is null)」的来源——打开子代理页后
     * Tab、方向键、Esc 全都没有去处。Compose 面板由 Jewel 在构造时挂上，
     * 但为了不在时序上赌一把，每次都重新往下找。
     */
    val focusTarget: JComponent
        get() = firstComposePanel(component) ?: component

    fun dispose() = model.dispose()
}

/** 找面板里的 Compose 面板：Jewel 的外层是普通 JPanel，真正接键盘的是它挂上去的那一层。 */
internal fun firstComposePanel(root: JComponent): JComponent? {
    val queue = ArrayDeque<java.awt.Component>()
    queue.add(root)
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        if (current is androidx.compose.ui.awt.ComposePanel) return current
        (current as? java.awt.Container)?.components?.forEach(queue::add)
    }
    return null
}

/**
 * 子代理窗口的状态：从落盘记录恢复历史，再从服务的事件流继续往下写。
 *
 * 与主对话的 `ChatModel` 分开：这里没有会话标签、模式、引用、图片与排队，
 * 只有「一个子代理的一段对话」，用一个会拖入整套主对话状态的模型反而更容易出错。
 */
private class SubAgentChatModel(
    val project: Project,
    val id: String,
    /** 派发参数里的类型：meta 还没落盘时，头部与空态字靠它。 */
    val typeHint: String? = null,
) : SubAgentSessionService.Listener {

    private val service = SubAgentSessionService.getInstance(project)

    val items = mutableStateListOf<UiItem>()

    /** 是否有一轮在跑：决定头部是否转圈、底部是否显示「执行中」。 */
    var running by mutableStateOf(service.isRunning(id))

    /** 最近一轮的失败原因；成功完成后清空。 */
    var error by mutableStateOf<String?>(null)

    /** 会话身份（类型 / 任务 / 是否只读）；打开时先读一次，首份事件到达时再补一次。 */
    var meta by mutableStateOf(service.meta(id))

    /**
     * 编排器下发给这个子代理的任务全文（首条 user 记录的内容）。
     *
     * 顶部区域展示的就是这一份原文：窗口只读，用户看到的就是「它当初被告知了什么」。
     * 不用重新拼提示词：落盘的那条就是真正发出去的那份，提示词结构以后改了也对得上。
     */
    var briefing by mutableStateOf(loadBriefing())
        private set

    /**
     * 顶部任务卡是否展开。
     *
     * 默认折叠：只露开头几行，长任务一旦铺开就会把下方过程区挤没，一打开窗口先看到的
     * 也应该不是任务全文。但折叠必须留出路：头部那个「展开任务」把它换成全文，
     * 展开后仍限高、可在卡片内滚动——不能变成另一种「看不全」。
     */
    var briefExpanded by mutableStateOf(false)

    /**
     * 上下文用量：打开时按历史估算一次（后台算），之后每轮从服务读取估算 + 实测的最新快照。
     *
     * 与主对话共用 [ContextProgressRing]：预算取当前设置的窗口大小、分词器取当前模型的编码，
     * 子代理与主对话本来就是同一份模型配置。数字由服务端在与主对话同一处记账并落盘
     * （见 `SubAgentSessionService`），这里只负责把它们搬上界面。
     */
    var usage by mutableStateOf<ContextUsage?>(null)

    /** 翻页按钮「向下」的请求：+1 表示回到底部并恢复跟随。 */
    var scrollToBottomTick by mutableStateOf(0)

    /** 翻页按钮「向上」的请求：+1 表示回到任务开头（消息列看到它变化就去滚）。 */
    var scrollToTopTick by mutableStateOf(0)
        private set

    // 一轮的流式记账：事件回调已在 EDT（服务负责切线程），状态直接在回调里改。
    private var round = 0
    private var thinkingItem: UiItem.Thinking? = null
    private var textItem: UiItem.Assistant? = null
    private val thinkingBuffer = StringBuilder()
    private val textBuffer = StringBuilder()
    private val toolItems = HashMap<String, UiItem.Tool>()

    init {
        items += subAgentUiItems(service.records(id))
        ensureBriefing()
        // 先按落盘快照恢复：重启、重开窗口看到的都是上次那个数字。
        usage = service.usage(id)?.toContextUsage()
        service.attach(id, this)
        // 没有快照，或快照里缺估算（旧版本只写过实测两项）时补算一次：
        // 悬停卡片与环的估算侧都靠它，缺了就只能显示 0。
        if ((usage?.estimatedTokens ?: 0) <= 0) {
            refreshEstimate()
        }
    }

    /** 读历史、跑分词都在后台：窗口先出来，估算到了再填进去。 */
    private fun refreshEstimate() {
        ApplicationManager.getApplication().executeOnPooledThread {
            val estimated = runCatching { service.estimateTokens(id) }.getOrDefault(0)
            ApplicationManager.getApplication().invokeLater {
                if (estimated <= 0) return@invokeLater
                // 只补估算：实测两项是服务端的真数字，不能被本地估算盖掉。
                val current = usage
                usage = if (current == null) {
                    contextUsage(estimated)
                } else if (current.estimatedTokens <= 0) {
                    current.copy(estimatedTokens = estimated)
                } else {
                    current
                }
            }
        }
    }

    fun dispose() = service.detach(id, this)

    /** 翻页按钮「向上」：回到任务开头（消息列负责滚动）。 */
    fun scrollToTop() {
        scrollToTopTick++
    }

    /** 预算与分词器现取：与主对话同口径，换了模型后环的分母不会对不上。 */
    private fun contextUsage(estimatedTokens: Int): ContextUsage =
        SessionUsage(estimatedTokens = estimatedTokens).toContextUsage()

    /** 落盘快照 → 展示用量：估算/实测用落盘值，预算与分词器按当前设置重算。 */
    private fun SessionUsage.toContextUsage(): ContextUsage {
        val settings = LlmSettings.getInstance().settings
        return ContextUsage(
            estimatedTokens = estimatedTokens,
            measuredTokens = measuredTokens,
            measuredCompletionTokens = measuredCompletionTokens,
            measuredAgainstEstimate = measuredAgainstEstimate,
            budgetTokens = settings.activeContextLength().coerceAtLeast(1),
            encoding = TokenCounter.encodingLabelFor(settings.getActiveModel().name),
        )
    }

    override fun onEvent(event: AgentStreamEvent) {
        ensureBriefing()
        when (event) {
            is AgentStreamEvent.LlmCallStarted -> {
                running = true
                round = event.round
                // 新一轮开头：服务已经把「这一轮要发出去多少」估算好了，换掉上一轮的实测值，
                // 否则等待模型响应的那段时间里，环上还是上一轮的数字。
                if (event.round <= 1) refreshUsage()
                thinkingBuffer.setLength(0)
                textBuffer.setLength(0)
                thinkingItem = null
                textItem = null
            }
            is AgentStreamEvent.ThinkingToken -> {
                thinkingBuffer.append(event.text)
                val target = thinkingItem ?: UiItem.Thinking("", round).also {
                    thinkingItem = it
                    items += it
                }
                target.text = thinkingBuffer.toString()
            }
            is AgentStreamEvent.Token -> {
                textBuffer.append(event.text)
                val target = textItem ?: UiItem.Assistant("", round).also {
                    it.isFinal = false
                    textItem = it
                    items += it
                }
                target.text = textBuffer.toString()
            }
            is AgentStreamEvent.LlmCallFinished -> {
                // 有工具调用：这段文字只是过程说明；没有：它就是最终返回。
                textItem?.isFinal = !event.hasToolCalls
                // 与主对话同一手感：这段思考的流结束就把用户展开的卡片收起（只可能是在流式期间展开的）。
                thinkingItem?.expanded = false
                if (event.hasToolCalls) textBuffer.setLength(0)
                // 实测值到达：服务已把「估算 + 这次实测」写进快照（估算与偏差都只有在
                // 那次请求发出前算出来的值才可比，见 SubAgentSessionService.persistMeasuredUsage），
                // 这里直接读回，这一屏才不会只剩一个孤零零的实测数字。
                if ((event.usage?.promptTokens ?: 0) > 0) refreshUsage()
            }
            is AgentStreamEvent.ToolCallStarted -> {
                val tool = UiItem.Tool(event.name, event.arguments, round, event.callId)
                toolItems[keyOf(event.callId, event.name)] = tool
                items += tool
            }
            is AgentStreamEvent.ToolExecuted -> {
                val target = toolItems.remove(keyOf(event.callId, event.name))
                target?.result = event.content
                target?.ok = event.ok
                if (event.changes.isNotEmpty()) {
                    target?.changes = subAgentChanges(project, event.name, event.changes)
                }
            }
            is AgentStreamEvent.Complete -> {
                running = false
                // 窗口可能是正文已经流完之后才打开（或中途才订阅上）的：那几段 Token 不会再重放，
                // 落盘的 assistant 记录又是这次收尾才写出来。先用收尾结果把正文补齐，
                // 否则窗口会一直缺最后那段回复——只有关掉重开（按落盘记录重建）才看得见。
                settleAnswer(event.result.answer)
                // 回复底部的 token / 耗时 chip：与主对话一致，报的是整轮消耗。
                // 数字由服务在同一轮里累加并随回答落盘，这里只负责挂到刚流式写完的那条回答上。
                val answer = textItem
                if (answer != null && answer.isFinal && answer.text.isNotBlank()) {
                    service.answerUsage(id)?.let { saved ->
                        answer.tokens = saved.completionTokens
                        answer.promptTokens = saved.promptTokens
                        answer.seconds = saved.seconds
                        answer.usage = saved.toLlmUsageOrNull()
                    }
                }
                // 轮末的快照已经是「落定历史」的估算 + 本轮实测：这才是下一轮开始前的真实水位。
                refreshUsage()
            }
            else -> Unit
        }
    }

    override fun onFinished(error: String?) {
        running = false
        // 失败/取消时本轮可能一次实测都没有：快照里至少还留着发送前的估算，换上去别让环停在旧值。
        refreshUsage()
        if (error != null) {
            this.error = error
            // 失败不落盘（没有 assistant 记录可恢复），但当前这一屏必须说清楚为什么停了。
            items += UiItem.Assistant("子代理执行失败：$error")
        }
    }

    /** 把服务端那份用量快照搬上界面；还没有快照时保持原样（绝不把已有的数字抹掉）。 */
    private fun refreshUsage() {
        service.usage(id)?.toContextUsage()?.let { usage = it }
    }

    /**
     * 用收尾结果补齐没走到本窗口的正文。
     *
     * 窗口的正文只来自流式 `Token`，而落盘的那条 assistant 记录要等收尾才写出来：
     * 窗口若是在正文已经流完之后才订阅上的（点开详情时那一轮快写完了），那几段 Token
     * 不会再重放，视图就永远缺最后那段回复——只有关掉重开（按落盘记录重建）才看得见。
     *
     * 判据是「已收到的部分是完整文本的后缀」：流式正文只会连续追加，中途订阅上的话
     * 拿到的正是后几个 token（缓存里只有尾巴）。后缀对上就说明收到过，用完整文本收口；
     * 对不上说明这段结论根本没进过这个窗口，另起一条。
     */
    private fun settleAnswer(full: String) {
        val expected = full.trim()
        if (expected.isEmpty()) return
        val current = textItem
        val received = current?.text?.trim().orEmpty()
        if (current != null && received.isNotEmpty() && expected.endsWith(received)) {
            if (received.length < expected.length) current.text = full
            return
        }
        val item = UiItem.Assistant(full, round).also { it.isFinal = true }
        textItem = item
        items += item
    }

    private fun keyOf(callId: String, name: String): String = callId.ifBlank { "$name#$round" }

    /**
     * 补齐会话身份与任务全文。
     *
     * 自动打开发生在 header 落盘之前：那一刻只有派发参数里的类型可用，顶部区域只能先空着。
     * 首份事件到达时 header 与首条 user 记录已经落盘（见 SubAgentSessionService.ensureSession），
     * 在这里读一次就能把「它究竟被告知了什么」补全；已经拿到就不再读盘。
     */
    private fun ensureBriefing() {
        if (meta != null && briefing.isNotBlank()) return
        meta = service.meta(id) ?: meta
        if (briefing.isBlank()) briefing = loadBriefing()
    }

    /** 首条 user 记录 = 下发给它的任务原文；旧记录里没有这一条时按 header 重拼一份兜底。 */
    private fun loadBriefing(): String {
        val records = runCatching { service.records(id) }.getOrNull().orEmpty()
        records.firstOrNull { it.kind == StoredMessage.KIND_MESSAGE && it.role == Role.USER }
            ?.content
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        return service.meta(id)?.let { subAgentPrompt(it) }.orEmpty()
    }
}

/**
 * 子代理首条 user 消息的正文：直接用派发时拼提示词的那份代码（见 SubAgentRequest.prompt）。
 *
 * 不在这里重拼一遍：重构了提示词结构而忘了同步，屏幕上给的就是一份假的「发给了什么」。
 */
private fun subAgentPrompt(meta: SubAgentTranscriptMeta): String =
    SubAgentRequest(
        type = SubAgentType.fromId(meta.type) ?: SubAgentType.EXPLORER,
        task = meta.task,
        context = meta.context,
        files = meta.files,
        verify = meta.verify,
        step = meta.step,
    ).prompt()

/**
 * 落盘记录 → 消息条目（与主对话 `restore` 同一口径）。
 *
 * 子代理没有图片，跳过这一项不会丢信息；用量照主对话同一套字段恢复：
 * 回复底部的 token / 耗时 chip 重开窗口后必须还是派发时那两个数，而不是又变回「只有复制」。
 */
private fun subAgentUiItems(records: List<StoredMessage>): List<UiItem> {
    val items = ArrayList<UiItem>(records.size)
    records.forEach { record ->
        when (record.kind) {
            StoredMessage.KIND_THINKING ->
                items += UiItem.Thinking(record.content.orEmpty(), record.round)
            StoredMessage.KIND_TOOL ->
                items += UiItem.Tool(
                    record.toolName.orEmpty(),
                    record.toolArgs.orEmpty(),
                    record.round,
                    record.toolCallId.orEmpty(),
                ).also {
                    it.result = record.content
                    it.ok = record.ok
                    it.changes = record.changes.mapNotNull { change -> change.toUi() }
                }
            StoredMessage.KIND_PROCESS_TEXT ->
                items += UiItem.Assistant(record.content.orEmpty(), record.round).also { it.isFinal = false }
            else -> when (record.role) {
                Role.USER -> items += UiItem.User(record.content.orEmpty())
                Role.ASSISTANT -> if (record.toolCalls.isEmpty() && !record.content.isNullOrBlank()) {
                    items += UiItem.Assistant(record.content.orEmpty(), record.round).also { answer ->
                        // 落过用量的回答：把 chip 的数字原样恢复（与主对话 restore 同一条路）。
                        record.usage?.let { saved ->
                            answer.tokens = saved.completionTokens
                            answer.promptTokens = saved.promptTokens
                            answer.seconds = saved.seconds
                            answer.usage = saved.toLlmUsageOrNull()
                        }
                    }
                }
                else -> Unit
            }
        }
    }
    return items
}

@Composable
private fun SubAgentScreen(
    model: SubAgentChatModel,
    styling: MarkdownStyling,
    renderer: MarkdownBlockRenderer,
) {
    // 按轮次与阶段排好序，再据此定位初始可见项（打开即贴底）。
    // 用户侧的消息不上屏：编排器下发的任务已经在顶部灰色区域完整展示（见 [SubAgentHeader]），
    // 再列一遍提问气泡就是同一句话在一屏里出现两次。窗口也因此是只读的。
    val display = orderedItems(model.items)
        .filterNot { it is UiItem.User }
        .filterNot { it is UiItem.Assistant && it.text.isBlank() }
    // 子代理窗口不把过程折成摘要行：它是「看它到底做了什么」的窗口，点胶囊打开就是为了读那段
    // 过程说明与工具卡，而 buildRenderUnits 在轮次结束时会把它们（包括过程说明正文）收进一行
    // 「深度思考 + N 次模型调用」，正文得再点一下才看得到。主对话需要折叠是因为结论之后
    // 还有下一轮；这里没有下一轮要挤，折叠只会把用户刚打开就想看的东西藏起来。
    val units = display.map { RenderUnit.Single(it) }
    // 翻页按钮在底部工具条、消息列在上方：滚动状态只能在这里持有，两边共用。
    val listState = remember(model.id) { LazyListState((units.size - 1).coerceAtLeast(0), 0) }
    Column(Modifier.fillMaxSize().background(panelBackground)) {
        SubAgentHeader(model)
        SubAgentMessageList(model, units, listState, Modifier.weight(1f), styling, renderer)
        val error = model.error
        if (error != null) {
            AgentStatusRow("执行失败：$error")
        } else if (model.running) {
            AgentStatusRow("子代理执行中...")
        }
        SubAgentFooter(model, listState)
    }
}

/** 任务原文是否需要折叠入口：行数超过折叠行数，或一行就超过三行的字数。 */
private fun subAgentBriefFoldable(text: String): Boolean =
    text.length > SUB_AGENT_BRIEF_FOLD_CHARS ||
        text.count { it == '\n' } >= SUB_AGENT_BRIEF_COLLAPSED_LINES

/**
 * 头部：角色名 + 读写权限（仅写类子代理）+ 编排器下发的**完整任务**。
 *
 * 子代理窗口是只读的：用户看不到也改不了对话，所以顶部这块灰卡就是窗口里唯一的
 * 「它被要求做什么、带着什么前提」。以前只截三行 `meta.task`（那只是任务标题的那一行），
 * 计划位置、已确认结论、相关文件与验证要求全部看不到——这就是用户说的「呈现得不完整」。
 * 这里直接读下发时那条 user 记录的原文，默认折叠到 [SUB_AGENT_BRIEF_COLLAPSED_LINES] 行，
 * 头部「展开任务」一键铺开全文（限高、卡片内可滚）——默认收得干净，又不藏着读不到。
 */
@Composable
private fun SubAgentHeader(model: SubAgentChatModel) {
    val meta = model.meta
    // 按钮和卡片必须看同一份全文：只在需要折叠时才出「展开任务」，否则又是一个多余的入口。
    val briefing = model.briefing
    val foldable = subAgentBriefFoldable(briefing)
    val expanded = model.briefExpanded
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = chatContentPadding, end = chatContentPadding, top = 10.dp, bottom = 4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                text = subAgentLabel(meta?.type ?: model.typeHint.orEmpty()),
                style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            // 权限标签体现父会话模式；code-explorer 天生只读，标「可写」会误导，直接不显示。
            if (meta != null && SubAgentType.fromId(meta.type)?.readOnly != true) {
                Spacer(Modifier.width(6.dp))
                BasicText(
                    text = if (meta.parentReadOnly) "只读" else "可写",
                    style = TextStyle(fontSize = 11.sp, color = textMuted),
                )
            }
            Spacer(Modifier.weight(1f))
            // 长任务给一个「展开任务」：默认只露三行，全文的入口就摆在同一行。
            if (foldable) {
                BasicText(
                    text = if (expanded) "收起任务" else "展开任务",
                    style = TextStyle(fontSize = 11.sp, color = accentColor),
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .clickable { model.briefExpanded = !model.briefExpanded }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                )
                Spacer(Modifier.width(6.dp))
            }
            if (model.running) PolishingSpinner(accentColor, 10.dp)
        }
        Spacer(Modifier.height(6.dp))
        if (briefing.isBlank()) {
            // 自动打开发生在 header 落盘之前：先说清在等什么，不要留一块空白。
            BasicText(
                text = if (model.typeHint != null) "等待任务说明..." else "没有找到下发的任务说明",
                style = TextStyle(fontSize = 11.sp, color = textMuted),
            )
            return@Column
        }
        // 折叠态只有几行；展开后仍限高、卡片内滚动：长任务不会把下方过程区挤没。
        val briefScroll = rememberScrollState()
        Box(
            Modifier
                .fillMaxWidth()
                .then(
                    if (expanded) {
                        Modifier.heightIn(max = subAgentBriefMaxHeight).verticalScroll(briefScroll)
                    } else {
                        Modifier
                    },
                )
                .clip(RoundedCornerShape(8.dp))
                .background(composerShell)
                .border(1.dp, borderColor, RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            BasicText(
                text = briefing,
                // 折叠态只露开头几行，超出部分用省略号收尾；展开后不限制行数。
                maxLines = if (expanded) Int.MAX_VALUE else SUB_AGENT_BRIEF_COLLAPSED_LINES,
                overflow = TextOverflow.Ellipsis,
                // 等宽：下发的是 `## 任务` / `## 相关文件` 这类纯文本结构，等宽下层级看得清。
                style = TextStyle(
                    fontSize = 11.sp,
                    lineHeight = 17.sp,
                    fontFamily = FontFamily.Monospace,
                    color = textPrimary.copy(alpha = 0.86f),
                ),
            )
        }
    }
}

/**
 * 消息列：每条各自成块（不折叠过程，见 [SubAgentScreen]），因此过程说明、思考与工具卡的正文
 * 打开就在。
 *
 * 滚动策略与主对话一致，因为下面那条工具条的两个翻页按钮就挂在它身上：
 * 首帧贴底（布局就绪后才滚）、停在底部时跟随新内容、手动上翻后不再抢位置、
 * 「向上」回到任务开头、「向下」回到底部。少任何一条，两个按钮就会看起来「按了没反应」：
 * 位置已经到底但 canScrollForward 仍为真，或者上翻一次之后整轮流式输出再也不跟随。
 */
@Composable
private fun SubAgentMessageList(
    model: SubAgentChatModel,
    units: List<RenderUnit>,
    listState: LazyListState,
    modifier: Modifier,
    styling: MarkdownStyling,
    renderer: MarkdownBlockRenderer,
) {
    if (units.isEmpty()) {
        // 三种空态要分开：刚出发（header 还没落盘）、已有会话但还没输出、真的没这份记录——
        // 用户要做的事不一样（等、等、别等了）。
        val text = when {
            model.meta != null -> "这个子代理还没有输出"
            model.typeHint != null -> "子代理启动中..."
            else -> "没有找到这个子代理的会话记录"
        }
        Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            BasicText(
                text = text,
                style = TextStyle(fontSize = 12.sp, color = textMuted),
            )
        }
        return
    }
    var autoFollow by remember(listState) { mutableStateOf(true) }
    // 只认「滚动过又停下」：首帧的“未滚动”不能当成用户上翻，否则永远不会贴底。
    LaunchedEffect(listState) {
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
    // 贴底的目标下标要跟着内容增长：长生命周期的效果不能捕获上一次的 units。
    val lastUnitIndex by rememberUpdatedState(units.lastIndex)
    /**
     * 是否已经完成首次贴底（先隐藏消息列、贴好再放出来）。
     *
     * 首帧布局完成前不知道视口高度，先画再滚会看到「停在半空 → 跳到底」，
     * 而且那时的 scrollBy 会被 0 高度夹掉——停在最后一条的**顶部**，
     * 向下翻页按钮因此永远“差一点到底”（canScrollForward 一直为真）。
     */
    var pinnedToBottom by remember(listState) { mutableStateOf(false) }
    // 尾条是流式回复时，文本长度变化也要跟随滚动，否则新 token 会跑到视口外。
    // 取原始条目里的最后一段回答：orderedItems 的重排不会改变「谁是最后一段」。
    val tailLength = (model.items.lastOrNull { it is UiItem.Assistant } as? UiItem.Assistant)?.text
        ?.length ?: 0
    // 贴底：交给共享实现——它先等末项测出来，再按位置推进与否判断是否真的到底。
    val scrollToBottom: suspend () -> Unit = { listState.scrollToTrueBottom(lastUnitIndex) }
    // 视口高度是第一帧布局之后才有的值：把它变成非零当作「布局就绪」，
    // 每次变化（含首次）重新贴底，拖大拖小窗口时也能继续跟着底部。
    LaunchedEffect(listState) {
        snapshotFlow { listState.layoutInfo.viewportSize.height }.collect { height ->
            if (height <= 0) return@collect
            // 布局就绪的第一次无条件贴底：打开这一页不存在「用户上翻过」这回事。
            if (!pinnedToBottom) autoFollow = true
            if (autoFollow) scrollToBottom()
            pinnedToBottom = true
        }
    }
    // 兜底：窗口在后台标签页时可能长时间量不到高度，宁可显示在当前位置，也不能让消息区一直空白。
    LaunchedEffect(listState) {
        delay(PIN_TIMEOUT_MILLIS)
        pinnedToBottom = true
    }
    // 流式输出增长会改变内容高度，跟随贴底。
    LaunchedEffect(units.size, tailLength) {
        if (autoFollow) scrollToBottom()
    }
    // 翻页按钮「向下」：回到底部并恢复跟随（与发送后贴底同一条通道）。
    LaunchedEffect(listState, model.scrollToBottomTick) {
        autoFollow = true
        // 列表可能还没测量：先等首帧布局落定再贴底，否则越界距离会被当时的 0 高度夹掉。
        withFrameNanos { }
        withFrameNanos { }
        scrollToBottom()
    }
    // 翻页按钮「向上」：回到任务开头（顶部那片下发的任务说明）。
    LaunchedEffect(model.scrollToTopTick) {
        // 跳转是「往回看」：先关掉自动跟随，避免之后的内容增长把人拽回底部。
        autoFollow = false
        listState.animateScrollToItem(0)
    }
    // 子代理没有 ask_user（见 SubAgentType 的工具名单）：两个入口都给“发不出去”，卡片保持只读。
    val askUser = remember { AskUserActions({ _, _ -> false }, { _, _ -> false }) }
    // 子代理不会弹危险命令卡（审批通道只在主对话安装）：保留一个不可点的动作，接口与主列表一致。
    val approvals = remember { CommandApprovalActions { _, _ -> false } }
    LazyColumn(
        state = listState,
        // 贴底完成前不画内容：写 alpha 而不是跳过组合，列表仍需参与测量才知道真实高度。
        modifier = modifier.fillMaxWidth().graphicsLayer {
            alpha = if (pinnedToBottom) 1f else 0f
        },
        contentPadding = PaddingValues(horizontal = chatContentPadding, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom),
        // 限制快速滑动的惯性，避免加速度过大时一冲到列表顶部。
        flingBehavior = BoundedFlingBehavior(),
    ) {
        // 与主消息列同一口径：带稳定 key，避免按下标复用导致条目状态与 Markdown 缓存错配。
        itemsIndexed(units, key = { _, unit -> unit.key }) { index, unit ->
            val previous = units.getOrNull(index - 1)?.lastItem
            // 与主消息列同一口径：回答后面紧跟提问卡时，操作行由那张卡接手（见 ItemContent）。
            val next = units.getOrNull(index + 1)?.lastItem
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
                            showMeta = unit.showMeta,
                            suppressPreviousAnswerMeta = unit.suppressPreviousAnswerMeta,
                            metaText = unit.metaText,
                        )
                        // 子代理窗口的条目全是 Single（没有归档卡），这里只为穷尽分支。
                        is RenderUnit.AnswerMeta -> AnswerMetaRow(
                            unit.item,
                            Modifier.padding(start = 8.dp),
                            text = unit.copyText,
                        )
                        is RenderUnit.TurnGap -> Spacer(Modifier.height(2.dp))
                        is RenderUnit.Process -> ProcessGroupBlock(
                            unit,
                            previous,
                            model.project,
                            styling,
                            renderer,
                            askUser,
                            approvals,
                        ) {
                            unit.owner.processExpanded = !unit.owner.processExpanded
                        }
                        // 子代理的改动不走主对话的待确认列表：这里只回看，不给保留/撤销。
                        is RenderUnit.RoundChanges -> RoundChangeBlock(unit, model.project) { expand ->
                            unit.owner.roundChangesExpanded = expand
                        }
                        is RenderUnit.RoundSubAgents -> RoundSubAgentsBlock(unit, model.project) { expand ->
                            unit.owner.roundSubAgentsExpanded = expand
                        }
                        is RenderUnit.RoundProgress -> RoundProgressBlock(unit) { expand ->
                            unit.owner.roundProgressExpanded = expand
                        }
                    }
                }
            }
        }
    }
}

/**
 * 底部工具条：翻页按钮 + 上下文用量环。
 *
 * 子代理窗口没有输入框：一次派发是一次性任务，用户不在这里和它对话（编排器负责给任务、
 * 收结论）。但回看这段过程仍然需要「回到任务开头 / 回到最新」与剩余预算，所以剥掉输入框，
 * 只留下右侧这一行控制件。
 */
@Composable
private fun SubAgentFooter(model: SubAgentChatModel, listState: LazyListState) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 没有过程可看时两个按钮都不可用，干脆不画，空窗口不摆两个灰块。
        if (model.items.isNotEmpty()) {
            ScrollNavButtons(
                // 「向上」不叫「回到最近一次提问」：窗口里没有提问，回到的是顶部那片任务说明。
                canJumpUp = listState.canScrollBackward,
                canJumpDown = listState.canScrollForward,
                onJumpUp = { model.scrollToTop() },
                onJumpDown = { model.scrollToBottomTick++ },
                upHint = "回到任务开头",
            )
            Spacer(Modifier.width(4.dp))
        }
        ContextProgressRing(model.usage)
    }
}
