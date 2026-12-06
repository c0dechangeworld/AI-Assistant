@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
)

package com.example.ide.chat

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ide.tools.TodoWriteTool
import com.intellij.openapi.project.Project
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import org.jetbrains.jewel.markdown.rendering.MarkdownBlockRenderer
import org.jetbrains.jewel.markdown.rendering.MarkdownStyling
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.runtime.CompositionLocalProvider
import org.jetbrains.jewel.markdown.Markdown

/**
 * 消息列表里的一个可渲染单元。
 *
 * 引入这层是为了「只影响展示」：session.items 的存储、顺序、数量都不变，
 * 折叠只是把若干条目在渲染时合并成一个单元，历史恢复/切换会话走的是同一条路径。
 */
internal sealed interface RenderUnit {
    /** 该单元最后一条可视条目，供下一条计算轮次标题与阶段分隔线。 */
    val lastItem: UiItem

    /**
     * LazyColumn 的稳定 key。
     *
     * 用条目对象本身（引用身份）而不是下标：切换会话时列表内容整体换掉，
     * 按下标复用会把上一会话的条目状态错配到新会话上，`remember(item.text)`
     * 的 Markdown 缓存也会全部失效重解析。对象身份在会话内稳定，跨会话天然不同。
     */
    val key: Any

    /**
     * 单个条目。
     *
     * [showMeta] 为 false 时正文块不画底部操作行（复制 / 收藏 / 用量 / 耗时）：
     * 那一行会被拆成独立的 [AnswerMeta] 单元，排在本轮的归档卡之后
     * （见 [buildRenderUnits]，归档位置是「最终回复后、消耗时间前」）。
     * 生成中的那一轮一律为 false：整轮收尾后才会由合并把唯一一排挂到最终回答上
     * （见 [suppressRunningTurnMeta]）。
     */
    class Single(
        val item: UiItem,
        val showMeta: Boolean = true,
        /** 这一条是提问卡时：是否禁止它接管上一条回答的操作行（整轮已有更晚的最终回答）。 */
        val suppressPreviousAnswerMeta: Boolean = false,
        /** 这一条是整轮操作行的归属者时，复制/收藏用的整轮正文；null = 用条目自己的 text。 */
        val metaText: String? = null,
    ) : RenderUnit {
        override val lastItem: UiItem get() = item
        override val key: Any get() = item
    }

    /**
     * 最终回答底部的操作行（复制 / 收藏 / 用量 / 耗时）。
     *
     * 单独成单元是为了让「子代理 / 本轮变更 / 任务进度」三张归档卡插进
     * 正文与它之间，而不是被它挡在下面。
     *
     * [copyText] 是整轮正文（各段最终回答拼接）：同一轮里可能先有一段报告、再提问、
     * 最后才是结论，复制/收藏要以整轮为单位，而不是只拿最后一段。
     */
    class AnswerMeta(
        val item: UiItem.Assistant,
        val owner: UiItem.User,
        val copyText: String = item.text,
    ) : RenderUnit {
        override val lastItem: UiItem get() = item
        // 与这条回答自己的 Single 单元必须区分：两者同时在列里。
        override val key: Any get() = AnswerMetaKey(item)
    }

    /**
     * 回答 ask_user 之后那一段的间距。
     *
     * 回答本身不画气泡（答案已经在提问卡里），「停下来问」与「回答后继续」之间就少了一道
     * 可见的分隔，下一段内容会紧贴着提问卡的操作行。这里补一段空单元把两者拉开。
     * 它不表示新一轮——回答不开启新一轮（见 [UiItem.User.startsRound]）。
     */
    class TurnGap(val owner: UiItem.User) : RenderUnit {
        override val lastItem: UiItem get() = owner
        override val key: Any get() = TurnGapKey(owner)
    }

    /**
     * 本段的过程内容：思考、过程说明、工具调用，合并为一个折叠组（总览卡）。
     *
     * 一轮里模型可以停下来提问多次，回答不开启新一轮（见 startsRound）：
     * buildRenderUnits 会在回答处分段 flush，**每段各出一张总览卡**，不跨段合并——
     * 那一段的过程与调用/工具次数只属于它自己（见 [withTurnMetaMerged]）。
     */
    class Process(
        val items: List<UiItem>,
        val owner: UiItem.User,
        val summary: String,
    ) : RenderUnit {
        override val lastItem: UiItem get() = items.last()
        // 同一轮可能有多段过程组（每次停下来提问切一段），key 按「归属提问 + 本段第一条」
        // 生成，两段之间才不撞 key。
        // 再包一层：这条提问自己也是一个 Single 单元、key 就是它本身，
        // 两个单元同时可见时裸用 owner 会撞 key（LazyColumn 抛异常，整列空白）。
        override val key: Any get() = ProcessKey(owner, items.first())
    }

    /**
     * 一轮结束时归档的文件变更：默认折叠成一行，展开后逐文件查看 Diff。
     *
     * 会话一结束（生成停止）就并入消息流，不再等下一轮；当前轮生成中仍由输入框上方的卡片负责。
     * 刚结束的这一轮里还没确认的文件，在这张卡上仍可保留 / 撤销。
     */
    class RoundChanges(
        val owner: UiItem.User,
        val changes: List<FileChangeUi>,
        private val anchor: UiItem,
    ) : RenderUnit {
        override val lastItem: UiItem get() = anchor
        // 一轮只有一条归档：用归属提问 + 锚点当 key，与同轮的 Process 单元天然区分（类型不同）。
        // 带上锚点是因为同一轮可能被切段多次（中途停下来提问），每段各有自己的归档。
        override val key: Any get() = RoundChangesKey(owner, anchor)
    }

    /**
     * 一轮结束时归档的子代理：默认折叠成一行，展开后看当时派了哪几类、各自结果。
     *
     * 与 [RoundChanges] 同一时机（会话结束即归档）：生成中仍由输入框上方的卡片负责。
     */
    class RoundSubAgents(
        val owner: UiItem.User,
        val agents: List<SubAgentUi>,
        private val anchor: UiItem,
    ) : RenderUnit {
        override val lastItem: UiItem get() = anchor
        // 同样带上锚点：中途停下来提问会让同一轮切出多段，每段各有一条归档。
        override val key: Any get() = RoundSubAgentsKey(owner, anchor)
    }

    /**
     * 一轮结束时归档的任务进度：默认折叠成一行（完成 N/M），展开后逐条回看。
     *
     * 计划原文留在该轮的计划卡上，这里只记「当时推到哪一步」。
     * 只归档收尾的计划：没走完的计划还挂在输入框上方，归档就是重复
     * （见 [buildRenderUnits]，判据是 `allSettled()`）。
     */
    class RoundProgress(
        val owner: UiItem.User,
        val plan: List<TodoWriteTool.Item>,
        private val anchor: UiItem,
    ) : RenderUnit {
        override val lastItem: UiItem get() = anchor
        override val key: Any get() = RoundProgressKey(owner, anchor)
    }

    /** Process 的 key 包装：同一轮的提问气泡是 Single、key 为这条 User，两者必须能区分。 */
    private data class ProcessKey(val owner: UiItem.User, val first: UiItem)

    /** RoundChanges 的 key 包装：同一轮的提问气泡与 Process 也以归属提问为身份，必须能区分。 */
    private data class RoundChangesKey(val owner: UiItem.User, val anchor: UiItem)

    /** 同上的归档单元 key：类型不同即可，一轮最多各一条（同一轮多段时再按锚点区分）。 */
    private data class RoundSubAgentsKey(val owner: UiItem.User, val anchor: UiItem)

    private data class RoundProgressKey(val owner: UiItem.User, val anchor: UiItem)

    private data class AnswerMetaKey(val item: UiItem.Assistant)

    private data class TurnGapKey(val owner: UiItem.User)
}

/**
 * 把条目流切成「提问 / 过程折叠组 / 最终回复」三类单元。
 *
 * 判定边界：一条**开启新一轮**的用户提问之后、下一条同样性质的提问之前为一轮；
 * 轮内 isFinal 的助手正文是最终回复，保持可见，其余（思考、过程说明、工具调用、步骤提示）
 * 在同一段里进同一个组，不拆成多块；回答 ask_user 处的分段各自成组，不跨段合并。
 * streaming 为 true 时最后一轮不折叠——生成过程中必须实时可见。
 *
 * 一轮 = 用户发一次请求 → 模型给出最终回复。ask_user 的回答不算新一轮
 * （见 [UiItem.User.startsRound]）：那一轮还没给出最终回复，归档要等真正的收尾。
 * 计划卡只在写出来的那一轮露一次面（见 [keepPlanCards]），之后的实时进度
 * 由输入框上方的待办卡承担；计划收尾后同样归档成一张折叠卡。
 *
 * 归档时机：**会话一结束（生成停止）就并入消息流**，不等下一轮；正在生成的那一轮
 * 仍由输入框上方的三张卡负责。三张归档卡的位置固定在「最终回复之后、操作行之前」
 * （见 [RenderUnit.AnswerMeta]）；以提问卡收尾的轮次没有可锚定的最终回复，归档追加在段末。
 *
 * 操作行时机：只在**整轮收尾后**出现。生成期间循环可能还在继续（后面还有工具调用、
 * 还有提问卡要答），此刻任何一段正文都不算这一轮的结论（见 [suppressRunningTurnMeta]）。
 *
 * @param archiveSource 归档采集用的完整条目流（未经 [keepPlanCards] 过滤）。进度归档必须
 *   看到那些被滤掉的进度更新，只靠 [items] 只能拿到「刚写出来」的那一份。
 */
internal fun buildRenderUnits(
    items: List<UiItem>,
    streaming: Boolean,
    archiveSource: List<UiItem> = items,
): List<RenderUnit> {
    if (items.isEmpty()) return emptyList()
    val result = ArrayList<RenderUnit>(items.size)
    val buffer = ArrayList<UiItem>()
    var owner: UiItem.User? = null

    /**
     * 产出一段内容。
     *
     * @param roundOver true = 这一段确实是一轮的结尾（下一条是新的提问）；false = 正在跑的当前轮。
     *   两种都会在「生成已停」时归档，区别只是归档锚点：轮末那段一定已结束。
     * @param live true = 正在生成的那一段：不折叠，过程要实时可见。
     */
    fun flush(roundOver: Boolean, live: Boolean) {
        if (buffer.isEmpty()) return
        if (streaming && live) {
            buffer.forEach { result += RenderUnit.Single(it) }
            buffer.clear()
            return
        }
        // 失败/取消的轮次：提示本身就是 isFinal 的助手正文（默认值），
        // 因此走 finalAnswers 分支保持可见，不会被过程组吞掉。
        // ask_user 是「在等你回答」的控件，不是可收起的执行细节：
        // 折进过程组会让问题随组一起消失。它保持独立，并且与最终回复一起按原始顺序输出：
        // 计划待确认的兜底卡片是正文之后才补上来的（见 ReActAgent 的 autoAsked），
        // 固定「提问在前」会把它排到结论上面，看起来像先问再解释。
        // 计划卡同理：它是「要用户确认的那份清单」，折进过程组就等于让用户盲确认。
        // 只有 [keepPlanCards] 留下的那几张会走到这里，每轮最多一张。
        fun escapesFold(item: UiItem): Boolean =
            item.isFinalAnswer() ||
                (item is UiItem.Tool && (item.name == "ask_user" || item.commandApproval != null)) ||
                (item is UiItem.Tool && item.name == TODO_WRITE_TOOL)

        val visible = buffer.filter { escapesFold(it) }
        val finalAnswers = buffer.filter { it.isFinalAnswer() }
        val process = buffer.filterNot { escapesFold(it) }
        // 提问卡本身也是一次模型调用（问题就写在那次调用的入参里），但它不进过程组。
        // 不把它的轮次补进摘要，就会出现「5 次模型调用」后面紧跟一行孤立的「第 6 轮」：
        // 摘要按过程条目数轮次，而这一次调用除提问卡外没有任何条目。
        // 放行到组外的计划卡同样是一次工具调用：不算进「N 次工具调用」就会少报。
        val offFold = visible.filterIsInstance<UiItem.Tool>()
        val askRounds = offFold.map { it.round }
        val user = owner
        if (process.isNotEmpty()) {
            // 没有提问的残缺段落不折叠，避免出现没有归属的摘要行。
            if (user != null) {
                // 只出正文的那一次调用没有任何过程条目，不把它的轮次补进来就会少算一次。
                val answerRound = finalAnswers.maxOfOrNull { it.round } ?: 0
                result += RenderUnit.Process(
                    process,
                    user,
                    processSummary(
                        process,
                        answerRound,
                        askRounds.maxOrNull() ?: 0,
                        offFold.size,
                    ),
                )
            } else {
                process.forEach { result += RenderUnit.Single(it) }
            }
        }
        // 本轮的三张汇总卡（子代理 / 本轮变更 / 任务进度）先算出来，再决定插在哪：
        // 一轮结束（模型给出最终回复）就并入消息流，位置固定在「最终回复之后、操作行之前」。
        // 只是停下来提问不算收尾——那一轮会在用户回答后继续，归档要等真正的最终回复，
        // 否则进度 / 变更会挂在半轮上（用户看到的就是「刚回答完就冒出上一轮的归档」）。
        // 数据从 archiveSource 里按归属提问切出完整一轮：显示用的 buffer 已经被
        // [keepPlanCards] 滤掉了进度更新，只看它会把「做到哪一步」归档成「刚写出来」。
        // 子代理的改动不进来：它在自己的卡片里单独回看，混进来会被当成「本轮变更」。
        val archiveUnits = ArrayList<RenderUnit>(3)
        val roundItems = user?.let { roundItemsOf(it, archiveSource) }
        // 判「这一轮结束了没有」只看这一段自己的结尾：buffer 的最后一条是模型的最终回复。
        // 不能拿正轮切片（archiveSource）的最后一条判——重算时那个切片里已经有后面轮到的条目，
        // 会在回答处提前把整轮归档掉。
        val finished = roundOver ||
            (!streaming && buffer.lastOrNull()?.let { it is UiItem.Assistant && it.isFinal } == true)
        if (user != null && roundItems != null && finished) {
            val anchor = buffer.last()
            val agents = archivedSubAgentsOf(roundItems)
            val archived = ArrayList<FileChangeUi>()
            roundItems.filterIsInstance<UiItem.Tool>()
                .filter { it.name != SUBAGENT_TOOL }
                .forEach { mergeChanges(archived, it.changes) }
            // 只有收尾的计划才归档：还没走完的那份正是输入框上方进度卡展示的东西，
            // 再贴一行「任务进度 · 0/N · <第一条>」就是同一份清单的第二份拷贝（见 allSettled）。
            val plan = archivedPlanOf(roundItems).takeIf { it.allSettled() }
            if (agents.isNotEmpty()) archiveUnits += RenderUnit.RoundSubAgents(user, agents, anchor)
            if (archived.isNotEmpty()) archiveUnits += RenderUnit.RoundChanges(user, archived, anchor)
            if (plan != null) archiveUnits += RenderUnit.RoundProgress(user, plan, anchor)
        }
        // 同一轮只有一条最终回答拥有操作行：最后那条不是框架提示的最终回答。
        // 提问前那段正文也是 isFinal（否则会被折进过程组），但整轮只留最后一处操作行。
        val metaOwner = visible.asReversed().firstOrNull {
            it is UiItem.Assistant && it.isFinal && !it.isNotice
        } as? UiItem.Assistant
        // 整轮可复制/收藏的正文：各段最终回答按顺序拼接（不含框架说明）。
        val turnText = visible.filterIsInstance<UiItem.Assistant>()
            .filter { it.isFinal && !it.isNotice && it.text.isNotBlank() }
            .joinToString("\n\n") { it.text }
        val copyText = turnText.ifBlank { metaOwner?.text.orEmpty() }
        // 归档卡插在整轮归属者与它的操作行之间：正文 → 子代理 / 变更 / 进度 → 操作行。
        val mergeArchives = archiveUnits.isNotEmpty() && metaOwner != null && user != null
        visible.forEachIndexed { index, item ->
            val cutMeta = mergeArchives && item === metaOwner
            // 非归属者的最终回答不画自己的操作行（整轮只有一排）。
            val intermediateFinal = item is UiItem.Assistant && item.isFinal && !item.isNotice &&
                item !== metaOwner
            // 提问卡只在「上一条最终回答就是整轮归属者」时接管操作行：
            // 后面已经有新的最终回答时它让位，避免同一轮出现两排。
            val previousFinal = visible.getOrNull(index - 1) as? UiItem.Assistant
            val takesOverMeta = item is UiItem.Tool && item.name == "ask_user" &&
                previousFinal != null && previousFinal === metaOwner
            result += RenderUnit.Single(
                item,
                // 框架说明自带一行复制没有意义，也不该抢操作行。
                showMeta = !cutMeta && !intermediateFinal &&
                    !(item is UiItem.Assistant && item.isNotice),
                suppressPreviousAnswerMeta = item is UiItem.Tool && item.name == "ask_user" &&
                    !takesOverMeta,
                // 操作行归这一条、或它下面的提问卡接管时，复制/收藏都取整轮正文。
                metaText = if (item === metaOwner || takesOverMeta) copyText else null,
            )
            if (cutMeta && metaOwner != null && user != null) {
                result += archiveUnits
                result += RenderUnit.AnswerMeta(metaOwner, user, copyText)
            }
        }
        // 这一轮没有可锚定的最终回复（例如以提问卡收尾）：归档照旧追加在段末。
        if (archiveUnits.isNotEmpty() && !mergeArchives) result += archiveUnits
        buffer.clear()
    }

    items.forEachIndexed { _, item ->
        if (item is UiItem.User && item.startsRound()) {
            // 真正的新一轮：先把上一轮归档掉，再换归属。
            flush(roundOver = true, live = false)
            result += RenderUnit.Single(item)
            owner = item
        } else if (item is UiItem.User) {
            // 回答 ask_user 不是新一轮（这一轮还没有最终回复）：先把已到的内容就地收一段，
            // 但**不归档、不换归属**——进度与变更仍属于这一轮。
            flush(roundOver = false, live = false)
            // 答案本身不画气泡（快照在提问卡上）：没带图片时留一段间距，
            // 让「停下来问」与「回答后继续」看得出分界。
            if (item.images.isNotEmpty()) {
                result += RenderUnit.Single(item)
            } else {
                result += RenderUnit.TurnGap(item)
            }
        } else {
            buffer += item
        }
    }
    flush(roundOver = false, live = true)
    // 一轮可能在「回答 ask_user」处被切段 flush：操作行/整轮正文必须按整轮再合并一次，
    // 否则前半段的卡片会保住自己那排，最终回答又出一排。
    val merged = result.mergePerTurnMeta()
    // 生成中的那一轮还没走完 ReAct 循环：合并只看得见当下已有的条目，中途某段正文会
    // 暂时当上「最后一条最终回答」而拿到操作行。等收尾再出——否则每段正文/每张答过的
    // 提问卡后面都冒一排复制/收藏，看起来像这一轮已经结束了。
    return if (streaming) merged.suppressRunningTurnMeta() else merged
}

/**
 * 去掉「正在生成的那一轮」上的操作行（复制 / 收藏 / 用量 / 耗时）。
 *
 * 一轮的终点只有收尾时才确定：中途那段正文后面可能还有工具调用、还有提问卡要答。
 * 所以生成期间整轮都不认操作行归属，等 [buildRenderUnits] 的 streaming 变 false
 * （循环结束）再由整轮合并把唯一一排挂到最终回答上。
 *
 * 以「最后一条开启新一轮的提问」为界：更早的轮次已经收尾，那一排必须留着。
 */
private fun List<RenderUnit>.suppressRunningTurnMeta(): List<RenderUnit> {
    val start = indexOfLast {
        it is RenderUnit.Single && (it.item as? UiItem.User)?.startsRound() == true
    }
    if (start < 0) return this
    return mapIndexedNotNull { index, unit ->
        when {
            index <= start -> unit
            unit is RenderUnit.Single -> RenderUnit.Single(
                unit.item,
                showMeta = false,
                // 提问卡也不能趁生成期间接管上一段正文的操作行。
                suppressPreviousAnswerMeta = true,
                metaText = null,
            )
            // 生成中的轮次不会有归档，也就不会有独立的操作行单元；真有就一并吞掉。
            unit is RenderUnit.AnswerMeta -> null
            else -> unit
        }
    }
}

/**
 * 按「开启新一轮的提问」把单元切回一整轮，再合并操作行归属。
 *
 * [buildRenderUnits] 为了流式与归档会在回答处分段 flush；分段时看不到后半段的最终回答，
 * 归属只能事后按整轮再算一遍。
 */
private fun List<RenderUnit>.mergePerTurnMeta(): List<RenderUnit> {
    val starts = indices.filter { index ->
        val unit = this[index]
        unit is RenderUnit.Single && (unit.item as? UiItem.User)?.startsRound() == true
    }
    if (starts.isEmpty()) return withTurnMetaMerged()
    val out = ArrayList<RenderUnit>(size + 4)
    if (starts.first() > 0) out += subList(0, starts.first()).withTurnMetaMerged()
    starts.forEachIndexed { index, start ->
        val end = starts.getOrNull(index + 1) ?: size
        out += subList(start, end).withTurnMetaMerged()
    }
    return out
}

/**
 * 整轮合并：操作行只留一条（最后那条非框架提示的最终回答）。
 *
 * 提问前那段正文也是 isFinal（否则会被折进过程组），但它只是同一轮的过程；
 * 复制/收藏取整轮正文（各段最终回答按顺序拼接），提问卡只在归属者就是它上一条回答时接管。
 *
 * 过程组（总览卡）不合并：每次停下来提问都是一次执行的收尾，那一段的过程、调用次数、
 * 工具次数都归它自己的卡；把两段并成一张会把「问」和「答」之间的分界抹掉。
 */
private fun List<RenderUnit>.withTurnMetaMerged(): List<RenderUnit> {
    val finals = filterIsInstance<RenderUnit.Single>()
        .mapNotNull { it.item as? UiItem.Assistant }
        .filter { it.isFinal && !it.isNotice }
    val owner = finals.lastOrNull() ?: return this
    // 整轮可复制/收藏的正文：各段最终回答按顺序拼接（不含框架说明）。
    val copyText = finals.filter { it.text.isNotBlank() }
        .joinToString("\n\n") { it.text }
        .ifBlank { owner.text }
    // 「提问卡能不能接管上一段正文的操作行」按整轮判：它前面那条必须是归属者。
    var lastFinal: UiItem.Assistant? = null
    return map { unit ->
        when (unit) {
            is RenderUnit.Single -> when (val item = unit.item) {
                is UiItem.Assistant -> {
                    if (item.isFinal && !item.isNotice) lastFinal = item
                    RenderUnit.Single(
                        item,
                        // 框架说明永远不画操作行；非归属者的最终回答也不画（整轮只有一排）。
                        showMeta = when {
                            item.isNotice -> false
                            item.isFinal -> item === owner && unit.showMeta
                            else -> unit.showMeta
                        },
                        suppressPreviousAnswerMeta = unit.suppressPreviousAnswerMeta,
                        metaText = if (item === owner) copyText else null,
                    )
                }
                is UiItem.Tool -> {
                    val takeover = item.name == "ask_user" && lastFinal === owner
                    RenderUnit.Single(
                        item,
                        showMeta = unit.showMeta,
                        suppressPreviousAnswerMeta = if (item.name == "ask_user") {
                            !takeover
                        } else {
                            unit.suppressPreviousAnswerMeta
                        },
                        metaText = if (item.name == "ask_user" && takeover) copyText else null,
                    )
                }
                else -> unit
            }
            is RenderUnit.AnswerMeta -> RenderUnit.AnswerMeta(unit.item, unit.owner, copyText)
            else -> unit
        }
    }
}

/**
 * 归属 [owner] 的这一轮在完整条目流里的全部条目（不含提问本身）。
 *
 * 与 [buildRenderUnits] 里的分段同一口径：下一条**开启新一轮**的提问才是这一轮的终点；
 * 回答 ask_user 的那条消息仍属于同一轮（见 [UiItem.User.startsRound]）。
 * 找不到归属（历史数据与显示列表不同源）时返回空表，归档卡索性不出现。
 */
private fun roundItemsOf(owner: UiItem.User, source: List<UiItem>): List<UiItem> {
    val start = source.indexOfFirst { it === owner }
    if (start < 0) return emptyList()
    val end = (start + 1 until source.size).firstOrNull {
        source[it] is UiItem.User && (source[it] as UiItem.User).startsRound()
    } ?: source.size
    return source.subList(start + 1, end).toList()
}

internal fun UiItem.isFinalAnswer(): Boolean = this is UiItem.Assistant && isFinal

/**
 * 摘要文案：只报有内容的类别，例如「深度思考 + 3 次模型调用 + 5 次工具调用」。
 *
 * 「模型调用」按轮次去重，而不是数中间文本：一轮里可能只思考、只请求工具，
 * 不产出任何中间文本，但每次都是实打实的一次请求。
 *
 * [answerRound] 是最终回答所在的轮次：最后一次调用常常只产出正文（无思考、无工具），
 * 不补进来就会把 7 次调用报成 6 次（重启恢复后尤其明显）。
 *
 * [askRound] 同理：提问卡不属于过程组，但它占用的那次调用照样要算一次。
 *
 * [offFoldTools] 是留在组外但仍算工具调用的卡片数（提问卡、计划卡）：
 * 它们被 [flush] 放行成独立单元，不数进来摘要就会少报。
 */
internal fun processSummary(
    items: List<UiItem>,
    answerRound: Int = 0,
    askRound: Int = 0,
    offFoldTools: Int = 0,
): String {
    val hasThinking = items.any { it is UiItem.Thinking }
    val rounds = items.asSequence().map { it.round }.filter { it > 0 }.toMutableSet()
    if (answerRound > 0) rounds += answerRound
    if (askRound > 0) rounds += askRound
    val calls = rounds.size
    val tools = items.count { it is UiItem.Tool } + offFoldTools
    val parts = ArrayList<String>(3)
    if (hasThinking) parts += "深度思考"
    if (calls > 0) parts += "$calls 次模型调用"
    if (tools > 0) parts += "$tools 次工具调用"
    return if (parts.isEmpty()) "过程内容" else parts.joinToString(" + ")
}

/**
 * 单个消息条目的渲染（提问、最终回复、思考、工具、过程说明共用）。
 *
 * 从 MessageList 里抽出来，是为了让折叠组展开后复用同一套
 * 「轮次标题 + 阶段分隔线」的排版，不出现两套样式。
 */
@Composable
internal fun ItemContent(
    item: UiItem,
    previous: UiItem?,
    project: Project,
    styling: MarkdownStyling,
    renderer: MarkdownBlockRenderer,
    askUser: AskUserActions,
    approvals: CommandApprovalActions,
    /** 同一条消息流里的下一条：判断这段回答后面是否还有一张收尾的提问卡。 */
    next: UiItem? = null,
    /** 是否画正文底部的操作行；false 表示由排在本轮归档卡之后的 AnswerMeta 单元接手。 */
    showMeta: Boolean = true,
    /** 这一条是提问卡时，是否禁止接管上一条回答的操作行（整轮已有更晚的最终回答）。 */
    suppressPreviousAnswerMeta: Boolean = false,
    /** 整轮操作行归属者：复制/收藏用整轮正文（各段最终回答拼接）。 */
    metaText: String? = null,
    /** 「重试」入口：主对话传 [ChatModel.retryTurn]，子代理窗口不传。 */
    onRetry: ((UiItem.Assistant) -> Unit)? = null,
) {
    val previousStage = previous?.let { stageOf(it) }
    val previousRound = previous?.round ?: 0
    val stage = stageOf(item)
    val round = item.round
    val isFinalAnswer = item is UiItem.Assistant && item.isFinal
    // 提问卡是「停下来等回答」的交互控件，不算过程步骤：它可能独占一次模型调用
    //（只发问题，不产思考与正文），按轮次标题渲染会在两段摘要之间冒出一行孤立的「第 6 轮」。
    // 那次调用的轮次已并入上方摘要的「N 次模型调用」，卡片自己不再打标题。
    val isAskUserCard = item is UiItem.Tool && item.name == "ask_user"
    val isApprovalCard = item is UiItem.Tool && item.commandApproval != null
    // 每轮第一项前显示轮次标题；最终返回不参与分块，避免出现多余的轮次标题。
    // 两张交互卡都独占一次工具调用，标题已并入上方摘要，不再各自冒出一行「第 N 轮」。
    val showRoundHeader = !isFinalAnswer && !isAskUserCard && !isApprovalCard && round > 0 && round != previousRound
    // 每个条目是一个独立的选区容器：正文、思考、工具入参/输出都能直接拖选复制，
    // 跨条目不做选区（LazyColumn 里的离屏条目会被回收，跨条目选区无法保持）。
    SelectionContainer {
        // 用一个 Column 包住「轮次标题 + 分隔线 + 阶段小标题 + 内容」，保证纵向堆叠可控。
        // 左侧补 8dp：折叠组摘要行是「边框 + 8dp 内边距」的卡片，正文如果从 0 开始，
        // 文字就会比同一轮里折叠行的文字左出一截，看起来像「正文没有缩进」。
        // 提问卡与计划卡例外：它们和总览、变更这些汇总卡片一样顶到消息列两端，
        // 不跟着摘要行缩 8dp，否则同一列卡片会有一张窄出一截（两张卡还常常前后相邻）。
        val flushToEdges = item is UiItem.Tool &&
            (item.name == "ask_user" || item.name == TODO_WRITE_TOOL || item.commandApproval != null)
        // 回答以提问卡收尾、且整轮的操作行还归这条回答时，复制/用量那行跟着卡片下移，
        // 中间不再夹一排按钮（见 AnswerMetaRow）。
        // 后面已经出现新的最终回答时由整轮归属者接手（见 buildRenderUnits），
        // 否则同一轮会出现两排复制/收藏/用量（token 与耗时本来就是整轮合计）。
        val answerBeforeAsk = (previous as? UiItem.Assistant)
            ?.takeIf {
                !suppressPreviousAnswerMeta && it.isFinal &&
                    item is UiItem.Tool && item.name == "ask_user"
            }
        Column(Modifier.fillMaxWidth().padding(start = if (flushToEdges) 0.dp else 8.dp)) {
            if (showRoundHeader) {
                BasicText(
                    text = "第 $round 轮",
                    style = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = textMuted),
                )
                Spacer(Modifier.height(4.dp))
            }
            // 阶段之间只靠这条分隔线划界，不再补「过程说明 / 工具调用」小标题：
            // 两类内容的长相（淡色中间文本、带图标的工具卡）本身就能区分。
            if (!showRoundHeader && previous != null && previousRound == round &&
                previousStage != null && stage != null && previousStage != stage
            ) {
                StageDivider()
                Spacer(Modifier.height(6.dp))
            }
            when (item) {
                is UiItem.User -> UserBubble(item, project)
                // 空的回答块已在 display 里过滤掉，这里直接渲染。
                is UiItem.Assistant -> AssistantBlock(
                    item,
                    project,
                    styling,
                    renderer,
                    // 后面紧跟提问卡时，操作行交给那张卡画在它自己下面；
                    // 本轮有归档卡时由 AnswerMeta 单元画在归档卡之后。
                    showMeta = showMeta && !(item.isFinal && next.isAskUserCard()),
                    metaText = metaText,
                    onRetry = onRetry,
                )
                is UiItem.Thinking -> ThinkingBlock(item)
                is UiItem.Tool -> {
                    ToolBlock(item, project, askUser, approvals)
                    if (answerBeforeAsk != null) {
                        Spacer(Modifier.height(6.dp))
                        // 缩进 8dp：这行属于正文，与正文左侧对齐，而不是与顶到边的卡片对齐。
                        AnswerMetaRow(
                            answerBeforeAsk,
                            Modifier.padding(start = 8.dp),
                            text = metaText ?: answerBeforeAsk.text,
                            onRetry = onRetry,
                        )
                    }
                }
            }
        }
    }
}

/** 这一条是不是提问卡（ask_user）。 */
private fun UiItem?.isAskUserCard(): Boolean = this is UiItem.Tool && name == "ask_user"

/**
 * 过程折叠块：默认只显示一行摘要，点击整行展开/收起。
 *
 * 展开后内部逐条走 ItemContent，因此轮次标题、阶段分隔线、工具卡片、
 * 复制按钮、diff 卡片全部保持原样，只是被收在同一个容器里。
 */
@Composable
internal fun ProcessGroupBlock(
    unit: RenderUnit.Process,
    previous: UiItem?,
    project: Project,
    styling: MarkdownStyling,
    renderer: MarkdownBlockRenderer,
    askUser: AskUserActions,
    approvals: CommandApprovalActions,
    /**
     * 「重试」入口：展开的过程里也可能出现失败收尾提示，与主列表同一份实现。
     *
     * 放在 [onToggle] 之前：尾随 lambda 绑定的是最后一个参数，位置换了会把展开回调当重试用。
     */
    onRetry: ((UiItem.Assistant) -> Unit)? = null,
    onToggle: () -> Unit,
) {
    val expanded = unit.owner.processExpanded
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Column(Modifier.fillMaxWidth()) {
        ChatCardHeader(
            // 与摘要卡同一行高：这一行和工具卡、思考块排在一起时要上下对齐。
            style = messageRowCardStyle.copy(headerMinHeight = summaryRowHeight),
            modifier = Modifier.fillMaxWidth(),
            interaction = interaction,
            hovered = hovered,
            onClick = onToggle,
            expanded = expanded,
        ) {
            BasicText(
                text = unit.summary,
                style = TextStyle(fontSize = 12.sp, color = textMuted),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        if (expanded) {
            Spacer(Modifier.height(4.dp))
            unit.items.forEachIndexed { index, item ->
                // 组内第一条要接住组外上一条，轮次标题才不会重复或缺失。
                ItemContent(
                    item,
                    if (index > 0) unit.items[index - 1] else previous,
                    project,
                    styling,
                    renderer,
                    askUser,
                    approvals,
                    onRetry = onRetry,
                )
            }
        }
    }
}

/**
 * 一轮结束后归档的变更清单：默认折叠成一行，点开逐文件查看 Diff。
 *
 * 这一轮刚结束时，还没处理的文件仍给「保留 / 撤销」（整理在头条与行内），
 * 所以输入框上方那张卡可以整块并入消息流，不会把撤销入口一起藏掉；
 * 处理过的文件只留结论，更早的轮次两者都不给，只用于回看。
 * 展开状态挂在提问上，离屏回收后依然能保持。
 *
 * 折叠行的点击交给调用方：展开后新增的文件行在下方，需要由消息列表把它们带进视野。
 */
@Composable
internal fun RoundChangeBlock(
    unit: RenderUnit.RoundChanges,
    project: Project,
    /**
     * 提供保留/撤销的会话模型；null = 只回看（子代理窗口、更早的轮次）。
     * 只有 [pending] 非空时才会用到它。
     */
    model: ChatModel? = null,
    /** 仍在等确认的文件（只有当前轮会有）。 */
    pending: Set<String> = emptySet(),
    /** 已处理的结论：true 保留、false 撤销。 */
    settled: Map<String, Boolean> = emptyMap(),
    onToggle: (Boolean) -> Unit,
) {
    val expanded = unit.owner.roundChangesExpanded
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Column(Modifier.fillMaxWidth()) {
        ChatCardHeader(
            style = messageRowCardStyle,
            modifier = Modifier.fillMaxWidth(),
            interaction = interaction,
            hovered = hovered,
            onClick = { onToggle(!expanded) },
            expanded = expanded,
        ) {
            BasicText(
                text = "本轮变更 · ${unit.changes.size} 个文件",
                style = TextStyle(fontSize = 12.sp, color = textMuted),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            // 待确认的文件才给批量动作；都处理过之后头条只剩标题。
            if (pending.isNotEmpty() && model != null) {
                Spacer(Modifier.width(6.dp))
                SummaryActionButton(
                    "保留",
                    background = textPrimary,
                    contentColor = panelBackground,
                    tooltip = "保留本轮的全部文件变更",
                ) {
                    model.keepAllChanges()
                }
                Spacer(Modifier.width(4.dp))
                SummaryActionButton(
                    "撤销",
                    background = revertButtonColor,
                    contentColor = Color.White,
                    tooltip = "撤销本轮的全部文件变更",
                ) {
                    model.revertAllChanges()
                }
                Spacer(Modifier.width(4.dp))
            }
        }
        if (expanded) {
            Spacer(Modifier.height(4.dp))
            // 文件多时限制高度并滚动，避免折叠块展开后把后面的对话挤下去。
            // 滚动状态要拿到手：展开某个文件的内嵌预览时，得把预览带进这块的视口。
            val listScroll = remember { ScrollState(0) }
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 200.dp)
                    .verticalScroll(listScroll),
            ) {
                unit.changes.forEach { change ->
                    val path = change.absolutePath
                    if (model != null && (path in pending || path in settled)) {
                        FileChangeSummaryRow(
                            change = change,
                            model = model,
                            pending = path in pending,
                            kept = settled[path],
                        )
                    } else {
                        RoundChangeRow(change, project, listScroll)
                    }
                }
            }
        }
    }
}

/**
 * 一轮结束后归档的子代理：默认折叠成一行，点开看当时派了哪几类、各自结果。
 *
 * 与 [RoundChangeBlock] 同一形态：只用于回看，胶囊仍可点开各自的会话窗口。
 * 展开状态挂在提问上，离屏回收后依然能保持。
 */
@Composable
internal fun RoundSubAgentsBlock(
    unit: RenderUnit.RoundSubAgents,
    project: Project,
    onToggle: (Boolean) -> Unit,
) {
    val expanded = unit.owner.roundSubAgentsExpanded
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Column(Modifier.fillMaxWidth()) {
        ChatCardHeader(
            style = messageRowCardStyle,
            modifier = Modifier.fillMaxWidth(),
            interaction = interaction,
            hovered = hovered,
            onClick = { onToggle(!expanded) },
            expanded = expanded,
        ) {
            BasicText(
                text = "子代理 · " + subAgentBreakdown(unit.agents),
                style = TextStyle(fontSize = 12.sp, color = textMuted),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        if (expanded) {
            Spacer(Modifier.height(4.dp))
            WrapRow(Modifier.fillMaxWidth()) {
                unit.agents.forEach { SubAgentPill(it, project) }
            }
        }
    }
}

/**
 * 一轮结束后归档的任务进度：默认折叠成一行（完成 N/M），点开逐条回看当时的进度。
 *
 * 计划原文在该轮的计划卡上，这里只回答「当时做到哪一步」；
 * 与输入框上方那张实时进度卡同源（最后一次 `todo_write`），区别只是不再更新。
 * 一步都没推进的轮次不会出现这个块：那一行 0/N 与计划卡说的是同一件事。
 */
@Composable
internal fun RoundProgressBlock(
    unit: RenderUnit.RoundProgress,
    onToggle: (Boolean) -> Unit,
) {
    val expanded = unit.owner.roundProgressExpanded
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val done = unit.plan.doneCount()
    // 折叠行尾部报「当时停在哪」：第一条还没落定的；全部落定后按有无取消项报「全部完成 / 已取消」。
    val current = unit.plan.firstOrNull { !it.state.settled() }?.text?.replace("**", "")
    Column(Modifier.fillMaxWidth()) {
        ChatCardHeader(
            style = messageRowCardStyle,
            modifier = Modifier.fillMaxWidth(),
            interaction = interaction,
            hovered = hovered,
            onClick = { onToggle(!expanded) },
            expanded = expanded,
        ) {
            BasicText(
                text = "任务进度 · $done/${unit.plan.size}",
                style = TextStyle(fontSize = 12.sp, color = textMuted),
                maxLines = 1,
            )
            Spacer(Modifier.width(4.dp))
            BasicText(
                text = "· ${current ?: unit.plan.finishedLabel()}",
                style = TextStyle(fontSize = 12.sp, color = textMuted),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        if (expanded) {
            Spacer(Modifier.height(4.dp))
            // 条目最多 20 条：限高滚动，展开后不会把后面的对话挤下去。
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 200.dp)
                    .verticalScroll(remember { ScrollState(0) }),
            ) {
                unit.plan.forEach { TodoProgressRow(it) }
            }
        }
    }
}

/**
 * 归档变更里的一行：点击查看该文件的差异。
 *
 * 实时轮次有前后全文，默认打开 IDE 的左右对照；传 [inlineOnly]（子代理卡片、
 * 从磁盘恢复的历史记录）时只把 diff 展开在行下方，不打开一对比空内容的 Diff 页。
 *
 * 预览在行下方展开，行本身又被 200dp 的变更列裁着，所以展开后要自己把预览带进 [listScroll] 的视口。
 */
@Composable
internal fun RoundChangeRow(
    change: FileChangeUi,
    project: Project,
    listScroll: ScrollState,
    inlineOnly: Boolean = !change.hasFullText,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    // 没有全文 = 从磁盘恢复的历史记录：只能内嵌预览。
    var expanded by remember { mutableStateOf(false) }
    // 这一行（含展开后的预览）在变更列内容坐标里的底边与预览顶边：列滚到哪里都不影响它们。
    var bottomInContent by remember { mutableStateOf(0f) }
    var previewTop by remember { mutableStateOf(Float.MAX_VALUE) }

    // 预览是追加在行下方的：行贴着 200dp 列的底边时，点开的内容整段落在列视口外，
    // 看起来就像点不动。展开后把这行带进可见范围：只补差额，但绝不越过预览顶边——
    // diff 往往比 200dp 的列高得多，与其滚到末尾看尾巴，不如从开头读。
    LaunchedEffect(expanded) {
        if (!expanded) return@LaunchedEffect
        // 等预览的高度参与布局，量到的底边才是展开后的。
        withFrameNanos { }
        withFrameNanos { }
        val viewport = listScroll.viewportSize
        if (viewport <= 0) return@LaunchedEffect
        val target = minOf(bottomInContent - viewport, previewTop)
        if (target > listScroll.value) listScroll.animateScrollTo(target.toInt())
    }

    fun toggleDiff() {
        if (inlineOnly) expanded = !expanded else openFileDiff(project, change)
    }

    Column(
        Modifier
            .fillMaxWidth()
            .onGloballyPositioned { bottomInContent = it.positionInParent().y + it.size.height },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .background(if (hovered) rowHoverColor else Color.Transparent)
                .hoverable(interaction)
                .clickable { toggleDiff() }
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ToolIcon(change.toolName)
            Spacer(Modifier.width(6.dp))
            BasicText(
                text = change.fileName,
                style = TextStyle(fontSize = 12.sp, color = textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(6.dp))
            BasicText(
                text = change.path,
                style = TextStyle(fontSize = 11.sp, color = textMuted),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (change.added > 0) {
                BasicText(
                    text = "+${change.added}",
                    style = TextStyle(fontSize = 12.sp, color = diffAddColor),
                )
            }
            if (change.removed > 0) {
                Spacer(Modifier.width(4.dp))
                BasicText(
                    text = "-${change.removed}",
                    style = TextStyle(fontSize = 12.sp, color = diffRemoveColor),
                )
            }
            Spacer(Modifier.width(6.dp))
            DiffGlyphButton { toggleDiff() }
        }
        if (expanded) {
            Box(
                Modifier
                    .padding(start = 6.dp, end = 6.dp, bottom = 4.dp)
                    .onGloballyPositioned { previewTop = it.positionInParent().y },
            ) {
                DiffView(change.diff)
            }
        }
    }
}

/**
 * 一条回答内部的三个阶段，枚举顺序即展示顺序：
 * 深度思考 → 过程说明（工具调用前的中间文本）→ 工具调用 → 最终返回。
 */
internal enum class ReplyStage { Thinking, Process, Tool, Answer }

internal fun stageOf(item: UiItem): ReplyStage? = when (item) {
    is UiItem.Thinking -> ReplyStage.Thinking
    is UiItem.Assistant -> if (item.isFinal) ReplyStage.Answer else ReplyStage.Process
    is UiItem.Tool -> ReplyStage.Tool
    is UiItem.User -> null
}

/**
 * 把一轮回答里的条目重排为「按轮分块」：
 * 每个 ReAct 轮次自成一块，块内严格保持 深度思考 → 过程说明 → 工具调用；
 * 收尾内容（最终返回 `isFinal` 与 ask_user 提问卡片）统一排在整段回答的最后，不属于任何轮次块。
 *
 * ask_user 卡片跟着最终返回走：它是用户要动手回答的地方，不能排在结论上面。
 * 两者之间保持原有先后——计划待确认的兜底卡片是模型给完结论才补上来的（见 ReActAgent 的 autoAsked），
 * 固定「提问在前」会把它排到那段结论之上，读起来像先问再解释。
 *
 * 以用户提问为分段边界；块内同阶段保持原有先后顺序（多个工具调用的相对次序不变）。
 */
internal fun orderedItems(items: List<UiItem>): List<UiItem> {
    val result = ArrayList<UiItem>(items.size)
    val segment = ArrayList<UiItem>()

    fun isTail(item: UiItem): Boolean =
        (item is UiItem.Assistant && item.isFinal) || (item is UiItem.Tool && item.name == "ask_user")

    fun flush() {
        if (segment.isEmpty()) return
        segment.filterNot(::isTail)
            .groupBy { it.round }
            .toSortedMap()
            .forEach { (_, roundItems) ->
                ReplyStage.entries.forEach { stage ->
                    roundItems.forEach { item -> if (stageOf(item) == stage) result += item }
                }
            }
        segment.filter(::isTail).forEach { result += it }
        segment.clear()
    }

    items.forEach { item ->
        if (item is UiItem.User) {
            flush()
            result += item
        } else {
            segment += item
        }
    }
    flush()
    return result
}

/**
 * 消息流里保留哪几张计划卡（`todo_write` 工具卡）。
 *
 * 两种模式都走这里：Craft 是模型真的调 `todo_write`，Plan 没有那次调用，
 * 由 [planCardOf] 按编排器事件补出同形条目（见 `planCardOf`）。
 *
 * 一份计划只在它**刚写出来**的那一轮露一次面：`todo_write` 每推进一步都会重发整份清单，
 * 全留下就是同一份计划反复叠出好几张。所以按「计划周期」取一轮里的第一张：
 * - 计划还没走完（上一份还有 `[ ]` / `[~]`）时，后续轮次的写入都只是它的进度更新，一张都不留；
 * - 计划全部勾完（或清空）即为收尾，下一个任务重新出一张。
 * 留下的那张是只读快照：后续进度不改写它（见 [todoItemsOf]），逐项状态停在写下的那一刻；
 * 实时进度在输入框上方的 [TodoProgressCard]，收尾后并入消息流的归档卡。
 * 用户确认之后它自己收起（见 `collapseRoundPlans` / `collapseApprovedPlans`），点开仍可回看。
 *
 * 注意这里只影响渲染：`session.items` 原样保留，[currentRoundPlan] 等
 * 仍从条目里读计划，历史恢复也不受影响。
 */
internal fun keepPlanCards(items: List<UiItem>): List<UiItem> {
    if (items.none { it is UiItem.Tool && it.name == TODO_WRITE_TOOL }) return items
    val kept = planCardIndexes(items)
    return items.filterIndexed { index, item ->
        item !is UiItem.Tool || item.name != TODO_WRITE_TOOL || index in kept
    }
}

/**
 * [keepPlanCards] 保留的那几张计划卡在 [items] 里的下标。
 *
 * 纯函数、只看当前条目状态：工具还在跑（`ok == null`）时先按「计划已写出」算，
 * 执行失败（`ok == false`）则整条不计——同一轮里模型重试写出的那份仍会被当成第一张。
 *
 * 被闸门标成 [UiItem.Tool.planAwaitingApproval] 的那张是新一轮计划的起点：
 * 哪怕上一份还有没勾完的条目，也照常留一张，让用户先看清单、再回答提问卡；
 * 否则提问卡前面空无一物，输入框上方却先冒出「任务进度 / 计划待确认」。
 */
internal fun planCardIndexes(items: List<UiItem>): Set<Int> {
    val kept = HashSet<Int>()
    // 上一份计划还没走完：后续轮次的 todo_write 只是它的进度更新。
    var openPlan = false
    var firstOfRound = -1
    var lastOfRound: List<TodoWriteTool.Item>? = null

    fun closeRound() {
        // 这一轮最后写下的那份已经全部落定（完成 / 取消）＝这份计划收尾，下一个任务重新出卡。
        val last = lastOfRound
        val finished = last != null && last.all {
            it.state == TodoWriteTool.State.DONE || it.state == TodoWriteTool.State.CANCELLED
        }
        if (finished) openPlan = false
        firstOfRound = -1
        lastOfRound = null
    }

    items.forEachIndexed { index, item ->
        when {
            // 只有真正的新一轮才结束一个计划周期：回答 ask_user 仍在同一轮里推进计划。
            item is UiItem.User -> if (item.startsRound()) closeRound()
            item is UiItem.Tool && item.name == TODO_WRITE_TOOL && item.ok != false -> {
                val plan = todoItemsOf(item)
                if (plan.isEmpty()) return@forEachIndexed
                // 这份是重新提交确认的计划：上一份的周期到此为止，本卡另起一张。
                // 标记来自闸门的 PENDING 事件，只认它，避免把措辞变化误判成新计划。
                if (item.planAwaitingApproval) {
                    openPlan = false
                    firstOfRound = -1
                }
                if (firstOfRound < 0) {
                    firstOfRound = index
                    if (!openPlan) {
                        kept += index
                        openPlan = true
                    }
                }
                lastOfRound = plan
            }
        }
    }
    // 当前轮（流式中）也要收口：计划一步做完时不该在下一轮再出一张。
    closeRound()
    return kept
}

/**
 * 当前计划周期里唯一会被 [keepPlanCards] 留下来显示的那张卡。
 *
 * `todo_write` 每推进一步都会重发整份清单，但这些后续调用不该各贴一张卡；真正显示的
 * 是写计划那一轮的第一张。它是只读的确认依据：后续进度只落成新的记录，不会写回它
 * （进度由 [currentRoundPlan] 从最新一条读取）。
 */
internal fun livePlanCardOf(items: List<UiItem>): UiItem.Tool? =
    planCardIndexes(items).lastOrNull()?.let { items.getOrNull(it) as? UiItem.Tool }

/** 阶段之间的细分隔线：比普通间距更明确，又不抢内容。 */
@Composable
internal fun StageDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(borderColor.copy(alpha = 0.55f)),
    )
}

@Composable
internal fun AssistantBlock(
    item: UiItem.Assistant,
    project: Project,
    styling: MarkdownStyling,
    renderer: MarkdownBlockRenderer,
    /** 是否在正文下面画操作行。回答后面紧跟提问卡时由卡片接手（见 [ItemContent]）。 */
    showMeta: Boolean = true,
    /** 复制/收藏用的整轮正文；null = 这条回答自己的 text。 */
    metaText: String? = null,
    /** 「重试」入口；null = 只回看（子代理窗口、历史只读场景）。 */
    onRetry: ((UiItem.Assistant) -> Unit)? = null,
) {
    // 工具调用前的中间文本：排版与正文一致，但不进入最终回答的 Markdown 渲染。
    if (!item.isFinal) {
        // 过程说明只在悬停时才出复制：它是一段段过程文字，常驻图标会把正文淹掉。
        val interaction = remember { MutableInteractionSource() }
        val hovered by interaction.collectIsHoveredAsState()
        // 过程说明：正文级字号/行高/颜色（阶段小标题仍保持小字灰色）。
        // 文本先 trim：模型常在段末带若干空行，BasicText 会照实渲染成一大片留白，
        // 去掉首尾空白后块高就只由实际文字决定。
        val process = item.text.trim()
        // 代码名词与 **加粗** 都在这一层处理：文本未变时不重复解析。
        val processText = remember(process) { processAnnotated(process) }
        Row(Modifier.fillMaxWidth().hoverable(interaction), verticalAlignment = Alignment.Top) {
            BasicText(
                text = processText,
                style = TextStyle(fontSize = 13.sp, lineHeight = 21.sp, color = textPrimary),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(4.dp))
            CopyIconButton(process, size = 12.dp, modifier = Modifier.padding(top = 2.dp), visible = hovered)
        }
        return
    }
    // 内容宽度由 MessageList 统一收敛（chatContentMaxWidth），这里只负责内部排版。
    SelectionContainer {
        Column(Modifier.fillMaxWidth()) {
            // 渲染器不支持 GFM 表格：先把表格降级成列表，避免整段竖线糊成一片。
            // 再把「整行加粗」的小节名升级成 ### 标题，让长回复重新有小节层级。
            // 接着把「文件：/改动：」这类行首标签加粗，模型不写 ** ** 时也能有层级。
            // 以文本为 key 缓存结果，流式刷新时不会每帧重新解析。
            val rendered = remember(item.text) {
                // 最后一步把「文件.kt:行号」「类名.成员」改写成可点击的引用 chip（见 [FilePathLinks]）：
                // 外观由 [InlineCodeChipRenderer.renderLink] 换成文件样式，点击在 IDE 里跳转。
                FilePathLinks.reduce(
                    MarkdownLabelBolder.reduce(
                        MarkdownSectionTitles.reduce(MarkdownTableReducer.reduce(item.text)),
                    ),
                )
            }
            CompositionLocalProvider(LocalComposerAppendable provides true) {
                Markdown(
                    markdown = rendered.ifBlank { " " },
                    modifier = Modifier.fillMaxWidth(),
                    // 自家 scheme 在 IDE 里跳转，http(s) 交给浏览器（之前没有回调，链接点了没反应）。
                    onUrlClick = { url -> FilePathLinks.open(project, url) },
                    // 显式传入样式与渲染器：不依赖 Markdown 默认参数去 CompositionLocal 里找，
                    // 免得某次 Jewel 升级/重载把文件引用退回默认行内代码样式。
                    markdownStyling = styling,
                    blockRenderer = renderer,
                )
            }
            // 底部一行：复制整段回答（Markdown 原文）+ 可选的用量/耗时信息。
            // 这里的复制常驻：最终回答是本轮最值得带走的内容，藏在悬停后容易找不到。
            if (showMeta) {
                Spacer(Modifier.height(6.dp))
                // 整轮正文（各段最终回答拼接）：同一轮只有这一处复制/收藏。
                AnswerMetaRow(item, text = metaText ?: item.text, onRetry = onRetry)
            }
        }
    }
}

/**
 * 最终回答底部的操作行：复制 / 星标 /（失败轮）重试 / 用量 / 耗时。
 *
 * 单独抽出来是因为它不总是贴着正文：回答后面紧跟一张**还没回答**的提问卡（ask_user）时，
 * 这段回答是连着卡片看完的，操作行夹在中间会把「问」和「答」隔开，
 * 于是改由卡片画在它自己下面（见 [ItemContent]）。
 * 卡片答过之后这一段只是本轮的过程，操作行回到最终回答下面——同一轮只留一排。
 */
@Composable
internal fun AnswerMetaRow(
    item: UiItem.Assistant,
    modifier: Modifier = Modifier,
    /** 复制/收藏的正文：整轮各段最终回答拼接；默认只取这条回答自己。 */
    text: String = item.text,
    /**
     * 「重试」入口：由主对话传入（子代理窗口只读，不传）。
     *
     * 只在失败 / 超时 / 被取消的轮次出现（[UiItem.Assistant.finalReply] 为 false 的收尾提示）——
     * 那一轮没有拿到模型的结论，用户多半想再来一次，不该让他把同一句话重新敲一遍。
     */
    onRetry: ((UiItem.Assistant) -> Unit)? = null,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CopyIconButton(text)
        FavoriteStarButton(text)
        if (onRetry != null && item.finalReply == false) {
            MetaChip(icon = ActionIcons.RETRY, label = "重试", onClick = { onRetry(item) })
        }
        if (item.tokens > 0 || item.seconds > 0) {
            TokenUsageChip(
                promptTokens = item.promptTokens,
                completionTokens = item.tokens,
                usage = item.usage,
            )
            if (item.seconds > 0) {
                MetaChip(icon = MetaIcons.CLOCK, label = formatDuration(item.seconds))
            }
        }
    }
}

/** 思考块：折叠态只露一行标题，展开后是模型的过程说明原文。 */
@Composable
internal fun ThinkingBlock(item: UiItem.Thinking) {
    // 标题行的几何必须和工具卡逐项对齐：12sp 文字 + 8/5 内边距 + 6dp 圆角。
    // hover 只能染标题行、不能染正文：之前挂在外层 Column 上，展开后整块发灰，
    // 而工具卡只有首行亮，同一屏里两张卡的高亮条高度和范围都对不上。
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    ChatCardSurface(messageHoverCardStyle) {
        ChatCardHeader(
            style = messageHoverCardStyle,
            modifier = Modifier.fillMaxWidth(),
            interaction = interaction,
            hovered = hovered,
            onClick = { item.expanded = !item.expanded },
            expanded = item.expanded,
        ) {
            BasicText(
                text = "深度思考",
                style = TextStyle(fontSize = 12.sp, color = textMuted),
                modifier = Modifier.weight(1f),
            )
            CopyIconButton(item.text, size = 12.dp, visible = hovered)
        }
        if (item.expanded) {
            Spacer(Modifier.height(6.dp))
            BasicText(
                text = item.text,
                style = TextStyle(
                    fontSize = 11.sp,
                    color = textMuted,
                    // 与正文共用同一中文字面：默认回退字体在 macOS 上中文更粗，和正文观感对不上。
                    fontFamily = chatTextFontFamily,
                    lineHeight = 17.sp,
                ),
                modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 6.dp),
            )
        }
    }
}
