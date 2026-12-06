@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
)

package com.example.ide.chat

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Size as GeometrySize
import androidx.compose.ui.input.key.key
import com.example.core.agent.AgentStreamEvent
import com.example.core.agent.CommandApprovalRequest
import com.example.core.agent.CommandDecision
import com.example.core.agent.PlanApproval
import com.example.core.llm.LlmRetryNotice
import com.example.core.llm.LlmUsage
import com.example.core.message.Message
import com.example.core.session.StoredFileChange
import com.example.core.session.StoredMessage
import com.example.core.session.StoredUsage
import com.example.core.session.TurnRecorder
import com.example.ide.context.TurnContextBuilder
import com.example.ide.tools.isThrowawayProbe
import com.intellij.openapi.progress.ProgressIndicator
import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.jewel.markdown.Markdown
import java.util.concurrent.ConcurrentHashMap


// ---------------------------------------------------------------------------
// 状态模型
// ---------------------------------------------------------------------------

/** 一条会话的 UI 态：只保存渲染需要的消息项，持久化仍走 StoredMessage。 */
internal class UiSession(val id: String) {
    var title by mutableStateOf("")

    /** 视图条目，只影响渲染。 */
    val items = mutableStateListOf<UiItem>()

    /** 送给模型的完整对话历史（含工具消息），与 items 分开维护。 */
    val messages = mutableListOf<Message>()

    /**
     * 待确认的文件变更（输入框上方的汇总卡片），按绝对路径合并。
     * 保留/撤销后从这里移除，消息流里的工具条目不受影响。
     */
    val pendingChanges = mutableStateListOf<FileChangeUi>()

    /**
     * 本轮已经处理完的文件：绝对路径 → 是否保留（false 表示已撤销）。
     *
     * 汇总卡片要常驻整轮（与任务进度同一口径），处理过的文件不能再给「保留 / 撤销」，
     * 只留一行结论，所以除了待确认列表还要记住每处改动的处理结果。
     */
    val settledChanges = mutableStateMapOf<String, Boolean>()

    // -----------------------------------------------------------------------
    // 运行状态：每个会话各持一份
    // -----------------------------------------------------------------------
    // 以前这些是 ChatModel 上的全局字段（sending / sendingSessionId / agentPhase），
    // 一次只允许一个会话跑。要支持并发后必须按会话分开：否则切到别的标签页
    // 既看不见自己那轮的状态，也会把自己的状态写到别人的页面上。

    /** 本会话是否有一轮正在执行（流式输出中）。 */
    var generating by mutableStateOf(false)

    /**
     * 当前这一次对话（用户发起 → 模型最终回复）的显式状态。
     *
     * 一次对话可能包含多次执行（ask_user 停下提问、用户回答后接着跑），
     * 阶段、待回答卡片、跨执行轮次与累计用量都收在这里（见 [ConversationTurn]）。
     * null = 还没发起过，或会话是从只剩半截的历史里恢复出来的。
     */
    var activeTurn by mutableStateOf<ConversationTurn?>(null)

    /** 排队等待执行的提问：同一会话可以连续发多条，前一轮结束后自动接上下一条。 */
    val queue = mutableStateListOf<QueuedTurn>()

    /**
     * 队列因「模型正等着用户回答」而暂停。
     *
     * 一轮以 ask_user 收尾时，队列里那些是用户在提问出现之前就写好的：直接放行会让它们
     * 被当成那张卡片的答案发出去（判据见 `awaitingAnswer`），而用户根本没回答过。
     * 暂停后队列原样保留，等用户真的回答、或点「插队」要求先跑某一条，才继续。
     */
    var pausedForAnswer by mutableStateOf(false)

    /**
     * 点「停止」后队列被保留、但不再自动接下一条的暂停态。
     *
     * 与 [pausedForAnswer] 分开：那个是「模型正等用户回答」，文案与解除条件都不同。
     * 用户点排队卡片的「插队」或再发一句即可放行；重启后也从磁盘恢复这一态。
     */
    var queuePausedByStop by mutableStateOf(false)

    /**
     * 本轮正在等用户点按钮的危险命令：请求 id → 决定的 awaited 通道。
     *
     * agent 在发完 [AgentStreamEvent.CommandApprovalRequested] 之后就挂在这里，
     * 卡片按钮只负责 complete；轮末（含用户点停止）统一补一个 CANCEL，
     * 免得 UI 已经切走、挂起的协程却永远等不到决定。
     */
    val commandApprovals = ConcurrentHashMap<String, CompletableDeferred<CommandDecision>>()

    /** 当前所处阶段（仅生成中有值）；消息列表底部与状态行据此显示进度。 */
    var phase by mutableStateOf<AgentPhase?>(null)

    /**
     * agent 报上来的计划审批状态（见 [com.example.core.agent.AgentStreamEvent.PlanStateChanged]）。
     *
     * null = 这一轮还没收到过状态事件。历史会话恢复时不会有事件，此时退回
     * [awaitingApproval] 的旧判据（扫本轮的 ask_user 卡片），标题才不会错。
     * 非 null 时以它为准：它直接来自闸门，比「提问卡片到了没有」更早、更准。
     */
    var planApproval by mutableStateOf<PlanApproval?>(null)

    /**
     * plan 模式编排器当前那份计划（每行一项，带 `[ ] / [~] / [x] / [-]` 标记）。
     *
     * 为什么单独存：plan 模式的计划写在 `PlanAndExecuteState` 里，子代理拿不到
     * `todo_write`；消息流里那张计划卡只是第一版快照（只读），实时进度由
     * [AgentStreamEvent.PlanUpdated] 写进这份，输入框上方的进度卡读它，
     * 且在计划卡还没贴出来时就已经有值。
     * 空串 = 本会话还没收到过编排器计划，此时退回消息条目的 `todo_write` 口径（Craft 模式）。
     */
    var planItems by mutableStateOf("")

    /**
     * 请求失败、正在等待重试时的提示（null = 正常）。
     *
     * 只活到这次等待结束：文案是「N 秒后重试」，等完了就不再成立（见状态行的倒计时）。
     * 重试仍然失败时不靠它报错——那是错误气泡的事。
     */
    var retryNotice by mutableStateOf<LlmRetryNotice?>(null)

    /** 正在执行那一轮的取消句柄；null 表示当前还没有可取消的请求。 */
    var indicator: ProgressIndicator? = null

    /**
     * 掐断在飞请求的句柄（agent.cancel）：会关掉正在读的响应流。
     *
     * 与 [indicator] 两套各管一头：indicator 只在「下一个事件到达时」被检查，
     * 而等首个 token、工具执行、退避重试期间一个事件都没有，只能靠它立刻断掉。
     */
    var cancelTurn: (() -> Unit)? = null

    /**
     * 当前这一轮的过程记录写入器（后台线程创建、EDT 上的停止按钮同步 flush）。
     *
     * 卡片上屏和落盘都在事件到达时发生，但「点停止」到 catch 补写之间仍有一个窗口；
     * 停止按钮直接调它把剩余记录同步写完，进程立刻退出也不会丢卡片。
     */
    @Volatile
    var turnRecorder: TurnRecorder? = null

    /** 已经点过停止、但这一轮还没收尾：状态行据此显示「正在取消」，给出即时反馈。 */
    var canceling by mutableStateOf(false)

    /**
     * 本轮是否由电脑休眠触发的取消。
     *
     * 只影响轮末气泡文案「电脑休眠，已取消本轮」，不落盘：重启后没有休眠上下文，
     * 队列暂停态本身已经持久化。
     */
    var canceledBySleep by mutableStateOf(false)

    /** 本轮是否由整轮无事件 watchdog 自动停止；只影响轮末气泡文案，不落盘。 */
    var timedOut by mutableStateOf(false)

    /**
     * 用户已经点了停止，但那一轮的任务还没拿到 indicator（启动初期或还在排队）。
     *
     * 不记下来的话，发送后立刻点停止会让取消落空，请求照跑不误。
     */
    var stopRequested: Boolean = false

    /**
     * 是否还有活：生成中或还有待跑的排队提问。发送按钮、关闭/删除拦截都看这个。
     *
     * 等用户回答而暂停的队列不算活：那时没有任何请求在跑，队列只是冻结着等回答。
     * 算进去会让界面挂着一个「停止」的语义却点不到，也会连带禁掉关闭标签。
     */
    val busy: Boolean
        get() = generating || (queue.isNotEmpty() && !pausedForAnswer && !queuePausedByStop)

    /**
     * 跑完了一轮、但用户还没切过来看：标签标题前亮一颗星芒。
     *
     * 只记内存：这是「刚才那一下」的提示，重启后既没有「刚才」也没有「未读」，
     * 落盘反而会让所有历史会话一开就亮。
     * 切到该标签页即清除（见 [ChatModel.switchSession]），正在看的那页跑完不亮。
     */
    var unseenCompletion by mutableStateOf(false)
}

/**
 * 一条待发送的提问。
 *
 * 点击发送那一刻就把「输入框里的现场」全部快照下来（模式、引用路径、编辑器选区、图片），
 * 而对话历史要等到真正轮到时才读（见 `startNextTurn`）：排在前面的那条回答会进入上下文，
 * 语义与逐条手动发送完全一致。
 */
internal class QueuedTurn(
    /**
     * 队列内稳定标识。
     *
     * 排队卡片按行给「插队 / 停止并插队 / 删除」：插队会重排、删除会让后面的行前移，
     * 若用下标当 key，Compose 会把重排后的行当成同一行复用，按钮的点击目标就错位了。
     */
    val id: Long,
    val text: String,
    val images: List<String>,
    /** 图片块的显示名，与 [images] 一一对应：气泡上只列名字，点开才看原图。 */
    val imageLabels: List<String>,
    val mode: String,
    /**
     * 这句是对提问卡片（ask_user）的回答。
     *
     * 它开启的是一次新请求，但**不是**新一轮对话：这一轮还是「用户发起 → 模型最终回复」
     * 那一次（见 [UiItem.User.startsRound]）。轮次序号接着上一段继续数，计划 / 变更等
     * 本轮状态都留着，只有把那张卡片标成「已回答」与气泡样式按回答处理这两件事是新的。
     */
    val answersAskUser: Boolean = false,
    /**
     * 回答的是哪一张提问卡（ask_user 的 callId）。
     *
     * 同一批里模型可能问了不止一句：答案必须落回用户点的那一张，而不是「最后一张未答卡」。
     * null = 普通提问，或旧界面状态（按当前待答卡片兜底）。
     */
    val answerCallId: String? = null,
    /** 引用名 → 真实路径（发送时快照）：输入框随后会被清空，解析只能靠这份副本。 */
    val mentionResolution: Map<String, String>,
    /** 输入框里还留着的文件块名字（气泡高亮用），与 [mentionResolution] 同一时刻快照。 */
    val mentionNames: List<String>,
    /** 编辑器现场（当前文件 / 选区 / 诊断），同样只在点击那一刻可靠。 */
    val editorSnapshot: TurnContextBuilder.EditorSnapshot?,
)

/**
 * 一轮提问的展示引用。
 *
 * 每个 ReAct 轮次（LlmCallStarted）都会重置 [thinking] / [text]，
 * 使新一轮的思考与文本追加到上一轮工具调用之后，严格保持
 * 「深度思考 → 工具调用 → 最终返回」的先后顺序。
 */
internal class RoundView(
    val user: UiItem.User,
    val startAt: Long,
) {
    /** 当前轮次的思考块；每轮独立，不跨轮合并。 */
    var thinking: UiItem.Thinking? = null

    /** 当前轮次的文本块：有工具调用时是过程说明，最后一轮是最终返回。 */
    var text: UiItem.Assistant? = null
}

/**
 * 一张危险命令确认卡的 UI 状态。
 *
 * 请求本身来自 core 的事件，决定点完就写回 [decision]；卡片不再可点，
 * 但原始命令与命中原因留在消息里，方便事后回看「当时到底要跑什么」。
 */
internal class CommandApprovalUi(
    val request: CommandApprovalRequest,
) {
    var decision by mutableStateOf<CommandDecision?>(null)
}

/** 消息流里的一个可视条目。工具/思考条目自带折叠状态。 */
internal sealed interface UiItem {
    /** 所属 ReAct 轮次（1-based）；0 表示与具体轮次无关（用户提问、最终返回）。 */
    val round: Int get() = 0

    /**
     * 发送时快照下来的引用文件名（与输入框文件块同源）。
     *
     * 发送后 mentionResolution 会被清空（下一轮输入框不能再残留高亮），
     * 气泡只能靠这份快照把 `@Foo.kt#L12-L30` 还原成文件块；历史会话没有快照，按形状识别。
     */
    class User(
        val text: String,
        val images: List<String> = emptyList(),
        /**
         * 图片块的显示名，与 [images] 按下标一一对应。
         *
         * 气泡不再逐张摊缩略图，只列一行文件名（见 `UserImageChips`）；缺名字的旧会话按序号兜底。
         */
        val imageLabels: List<String> = emptyList(),
        val mentions: List<String> = emptyList(),
        /**
         * 引用名 → 真实路径（发送时的快照，项目相对或绝对均可）。
         *
         * 气泡里的 `@Foo.kt` 只有文件名，工程里存在同名文件时会跳到错的地方；
         * 有这份快照就能直接按路径定位。历史会话恢复的提问没有该信息，回退按文件名查找。
         */
        val mentionPaths: Map<String, String> = emptyMap(),
        /**
         * 这句是对上一条 ask_user 的回答（点选项、卡片里自由回答、直接在底部输入框说都算）。
         *
         * 只决定显示：答案已经写在提问卡片的折叠行里（见 [AskUserCard]），
         * 所以这类消息不再画一面气泡，它带来的现场快照也改从卡片上展开（见 [UserContextButton]），
         * 避免同一句话在一屏里出现两遍。它也不开启新一轮——
         * 一轮 = 用户发一次请求 → 模型给出最终回复（见 [startsRound]），
         * 回答只是这一轮里的继续，归档仍要等真正的最终回复。
         */
        var answering: Boolean = false,
    ) : UiItem {
        /**
         * 回答的是哪一张提问卡（ask_user 的 callId）；普通提问为 null。
         *
         * 历史恢复时按它把答案配回用户当时点的那张卡，而不是「前一张未答卡」。
         * 旧会话没有这个字段，退回相邻关系。
         */
        var answersCallId: String? = null

        /** 本轮实际注入的 turn_context；历史会话恢复的消息没有该信息，因此可空。 */
        var context by mutableStateOf<String?>(null)

        /** 是否展开查看本轮上下文；仅影响渲染。 */
        var contextExpanded by mutableStateOf(false)

        /**
         * 本轮过程内容（思考 / 过程说明 / 工具调用）是否展开。
         *
         * 默认 false：一轮结束后过程内容整体收起，只留一行摘要。
         * 状态挂在提问上而不是折叠组件里——LazyColumn 会回收离屏条目，组件内状态会丢；
         * 历史会话恢复时新建 User，也天然回到收起状态。
         */
        var processExpanded by mutableStateOf(false)

        /** 从历史提问列表跳转过来时的短暂高亮，用于定位反馈。 */
        var highlighted by mutableStateOf(false)

        /**
         * 本轮任务进度卡片的展开态；null 表示跟随默认：折叠。
         *
         * 与 [processExpanded] 同理挂在提问上：LazyColumn 会回收离屏条目，
         * 组件内状态会丢，历史恢复时新建 User 也天然回到默认态。
         */
        var todosExpanded: Boolean? by mutableStateOf(null)

        /**
         * 本轮变更卡片的展开态；null 表示跟随默认：折叠。
         *
         * 与 [todosExpanded] 同理挂在提问上：切会话回来、消息流回收重建都不会把用户的折叠弄丢。
         */
        var changesExpanded: Boolean? by mutableStateOf(null)

        /**
         * 本轮归档的变更清单是否展开。
         *
         * 与 [processExpanded] 同理挂在提问上：LazyColumn 会回收离屏条目，
         * 组件内状态会丢，历史恢复时新建 User 也天然回到折叠态。
         */
        var roundChangesExpanded by mutableStateOf(false)

        /**
         * 本轮归档的子代理清单是否展开。
         *
         * 与 [roundChangesExpanded] 同一套：归档卡默认收成一行，
         * 展开后看当时派了哪几类、各自结果；状态挂在提问上以扛住离屏回收与切会话。
         */
        var roundSubAgentsExpanded by mutableStateOf(false)

        /**
         * 本轮归档的任务进度是否展开。
         *
         * 与 [roundChangesExpanded] 同一套：归档卡默认收成一行（完成 N/M），
         * 展开后逐条回看当时的进度。
         */
        var roundProgressExpanded by mutableStateOf(false)

        /**
         * 输入框上方「子代理」卡片的展开态；默认展开。
         *
         * 与 [todosExpanded] 同理挂在提问上：胶囊通常只有一两行，收起后反而要多点一次，
         * 但用户手动收起的选择要能扛住离屏回收与切会话。
         */
        var subAgentsExpanded by mutableStateOf(true)
    }

    class Assistant(text: String, override val round: Int = 0) : UiItem {
        // 流式更新必须走 Compose 状态，否则文本变了界面不刷新。
        var text by mutableStateOf(text)
        /** 输出 token；服务端没返回 usage 时按字符数估算。 */
        var tokens by mutableStateOf(0)
        var seconds by mutableStateOf(0.0)

        /** 本轮的输入 token；服务端没有 usage 时是估算值。 */
        var promptTokens by mutableStateOf(0)
        /** 服务端返回的完整用量快照；null 表示网关没有返回 usage。 */
        var usage by mutableStateOf<LlmUsage?>(null)

        /** true = 最终返回（正常 Markdown）；false = 工具调用前的过程说明（淡色小字）。 */
        var isFinal by mutableStateOf(true)

        /**
         * 落盘记录里的 finalReply 镜像：这条回答是不是模型真的给出的结论。
         *
         * 与 [isFinal] 不同：被取消 / 失败时补的收尾提示按展示口径也算 isFinal（要留在消息流里），
         * 但它不是模型回复（false），这一轮不该算「完整对话」、重启后也该回到 Stopped。
         * null = 旧数据或还没落盘对照，按 [isFinal] 推断。
         */
        var finalReply: Boolean? by mutableStateOf(null)

        /**
         * 框架补的说明（目前只有「本轮工具已关闭」），不是模型回答、也不是这一轮的结论。
         *
         * 它需要显示，但不能抢走整轮的操作行（复制 / 收藏 / 用量 / 耗时），
         * 也不参与「整轮正文」的拼接。
         */
        var isNotice: Boolean = false
    }

    class Thinking(text: String, override val round: Int = 0) : UiItem {
        var text by mutableStateOf(text)
        var expanded by mutableStateOf(false)
    }

    class Tool(
        val name: String,
        val arguments: String,
        override val round: Int = 0,
        /**
         * 工具调用的 id：子代理会话直接复用它当会话 id，界面卡片与落盘文件靠它对上。
         * 历史记录里也是同一条 id（见 `StoredMessage.toolCallId`）。
         */
        val callId: String = "",
    ) : UiItem {
        var result by mutableStateOf<String?>(null)
        var ok by mutableStateOf<Boolean?>(null)
        /** false = 闸门拦下、工具从未执行：卡片与子代理胶囊要显示「未执行」而不是「失败」。 */
        var executed by mutableStateOf(true)
        var expanded by mutableStateOf(false)

        /**
         * 用户对这个提问的回答（选项文本，或自由输入的原文）。
         *
         * 实时点击选项时写入；重新打开会话时从历史里回填（见 `restoreAskUserAnswers`）——
         * 存储里没有「点了哪个选项」这个字段，但 ask_user 结束本轮，
         * 用户的下一条消息就是答案。非空表示已回复：选项高亮、其余置灰。
         */
        var answer by mutableStateOf<String?>(null)

        /**
         * 回答这张卡片的那条用户消息；null = 还没回答。
         *
         * 实时回答与历史恢复都会挂上（见 `settlePendingAskUser` / `restoreAskUserAnswers`）。
         * 挂在这里是为了把那一轮的现场快照搬进卡片：答案不画气泡（见 [UiItem.User.answering]），
         * 快照在消息流里就没有别处可展开，只能跟着卡片走。
         */
        var answerUser by mutableStateOf<UiItem.User?>(null)

        /**
         * 提问卡片是否展开；null = 跟随默认（还没回答时摊开，回答后收成一行摘要）。
         *
         * 与 [expanded] 分开：工具卡的展开是「看入参和输出」，提问卡的展开是「回看问题与选项」，
         * 共用一个字段会让用户在别处的折叠选择串到这张卡上。
         */
        var askUserExpanded: Boolean? by mutableStateOf(null)

        /**
         * 计划卡（`todo_write`）的展开态；null 表示跟随默认：展开。
         *
         * 计划写出来就摊开给用户读（见 [MessagePlanCard]），它是「当时据以确认的那份清单」，
         * 只读、不随进度变化；用户答完 ask_user（确认、或就此停下）之后由
         * `collapseRoundPlans` 收起，实时进度由输入框上方的 [TodoProgressCard] 承担。
         * 与 [expanded] 分开：工具卡的展开是「看入参和输出」，计划卡的展开是「读这份计划」。
         */
        var planExpanded: Boolean? by mutableStateOf(null)

        /**
         * 这份计划是否曾作为「待用户确认」提交过。
         *
         * 审批闸门在 `PlanStateChanged(PENDING)` 里报出这一刻，界面据此把这张卡标成新一轮
         * 计划周期的起点：即使上一份计划还有未勾完的条目，这份新计划也要在提问卡前面露出面
         * （见 [planCardIndexes]）。没标过的 `todo_write` 一律按旧计划的进度更新处理。
         */
        var planAwaitingApproval by mutableStateOf(false)

        /**
         * 这张计划卡是不是「执行中途重写的版本」。
         *
         * 由闸门在 [com.example.core.agent.AgentStreamEvent.PlanStateChanged] 里给出
         * （正文与用户确认过的那份不同），界面不自己推断：卡头的「已重写」与确认卡的问法
         * 必须来自同一条判据，否则会出现「卡上写着已重写、确认卡却问按这个计划执行吗」。
         */
        var planRewritten by mutableStateOf(false)

        /**
         * 这条 `run_command` 执行前要不要用户确认；非 null 时渲染专用的危险命令卡。
         *
         * 不复用 ask_user 的那套字段：ask_user 的回答会让 agent 继续/结束这一轮对话，
         * 而危险命令的决定只放行当前这一条命令，命令跑完后模型继续同一次执行。
         */
        var commandApproval by mutableStateOf<CommandApprovalUi?>(null)

        val detail: String get() = ToolPresentation.detail(name, arguments)

        /** 写文件类工具的变更摘要（apply_patch 可能涉及多个文件）；执行完成后填充。 */
        var changes by mutableStateOf<List<FileChangeUi>>(emptyList())

        /**
         * 子代理改动清单的展开态；默认展开。
         *
         * 挂在工具卡上而不是组件内：LazyColumn 会回收离屏条目，
         * 组件内状态会丢，用户刚点开的清单重建后又收起了。
         */
        var changesExpanded by mutableStateOf(true)

        /** 执行前记录的「绝对路径 → 旧内容」，只在后台线程读写。 */
        var pendingFiles: Map<String, String?> = emptyMap()
    }
}

/** 写文件类工具的变更类型，用于卡片上的状态文字与配色。 */
internal enum class FileChangeKind(val label: String) {
    CREATE("新增"),
    MODIFY("修改"),
    DELETE("删除"),
}

/** 写文件类工具的变更摘要：路径、类型、增删行数、逐行 diff，以及用于 IDE Diff 视图的前后全文。 */
internal data class FileChangeUi(
    val path: String,
    val kind: FileChangeKind,
    val added: Int,
    val removed: Int,
    val diff: String,
    val oldText: String?,
    val newText: String?,
    /** 产生该变更的工具名，用于汇总卡片上的图标。 */
    val toolName: String = "",
    /** 绝对路径：撤销时要落盘还原，不能依赖展示用的相对路径。 */
    val absolutePath: String = "",
) {
    val fileName: String get() = path.substringAfterLast('/').ifBlank { path }
    val kindLabel: String get() = "（${kind.label}）"

    /**
     * 是否有可用于左右对照的全文。
     *
     * 内存里的实时变更至少有一侧（删除只有旧内容）；从磁盘恢复的历史记录只存了 diff 文本，
     * 此时为 false，查看变更要退化为内嵌预览。
     */
    val hasFullText: Boolean get() = oldText != null || newText != null
}

/** 变更摘要 → 落盘结构：只带展示所需字段，前后全文不落盘（会话文件才不会成倍长大）。 */
internal fun FileChangeUi.toStoredChange(): StoredFileChange = StoredFileChange(
    path = path,
    kind = kind.name,
    added = added,
    removed = removed,
    diff = diff,
    toolName = toolName,
    absolutePath = absolutePath,
)

/**
 * 落盘结构 → 变更摘要；早期写下的记录没有该字段（空列表），这里不会走到。
 * 前后全文一律为空，[FileChangeUi.hasFullText] 因此为 false，查看变更走内嵌预览。
 */
internal fun StoredFileChange.toUi(): FileChangeUi? {
    if (path.isBlank()) return null
    // 历史会话里可能存着旧版本写下的探针记录：恢复时一并丢掉，不再出现在变更列表。
    if (isThrowawayProbe(absolutePath.ifBlank { path })) return null
    return FileChangeUi(
        path = path,
        // 枚举名对不上时当作「修改」，至少不丢路径与统计。
        kind = FileChangeKind.entries.firstOrNull { it.name == kind } ?: FileChangeKind.MODIFY,
        added = added,
        removed = removed,
        diff = diff,
        oldText = null,
        newText = null,
        toolName = toolName,
        absolutePath = absolutePath.ifBlank { path },
    )
}

/**
 * 落盘用量 → 展示用明细；网关没返回过 usage 时保持 null。
 *
 * 不能把全零的明细直接抛上去：明细卡片用 null 判定「无服务端数据」，
 * 才能把缓存那几行显示成「—」而不是「0」，并且总计算得回「估算值」。
 */
internal fun StoredUsage.toLlmUsageOrNull(): LlmUsage? = if (!measured) null else LlmUsage(
    promptTokens = promptTokens,
    completionTokens = completionTokens,
    cachedTokens = cachedTokens,
    cacheMissTokens = cacheMissTokens,
    cacheWriteTokens = cacheWriteTokens,
    reasoningTokens = reasoningTokens,
)

/** 对话进行中的阶段；只用于底部状态提示的文案与显隐。 */
internal enum class AgentPhase(val label: String) {
    /** 请求已发出、还没收到第一个 token：这才是真正的「等待」。 */
    WaitingModel("等待模型响应..."),

    /**
     * 模型正在吐 token（含思考内容）。
     *
     * 少了这一档，整段生成都停留在 [WaitingModel]：屏幕上明明在哗哗出字，状态行还写着
     * 「等待模型响应」，用户只会以为这一轮卡死了。
     */
    Streaming("模型输出中..."),

    RunningTool("工具执行中..."),

    /** 危险命令已挂起、正在等卡片上的「允许 / 跳过 / 取消」。 */
    AwaitingCommandApproval("等待命令确认..."),

    /**
     * 派发子代理期间单独一档。
     *
     * 一个 explorer 要跑十几轮模型调用、几十次工具，整段时间都说「工具执行中」会让人
     * 以为卡住了，也不知道到底在等谁；这期间说清是子代理在跑，主对话并没有停。
     */
    RunningSubAgent("子代理执行中..."),
}
