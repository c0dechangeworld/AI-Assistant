package com.example.core.agent

import com.example.core.context.ContextPolicy
import com.example.core.context.HistorySummarizer
import com.example.core.context.TokenCounter
import com.example.core.llm.LlmClient
import com.example.core.llm.LlmResponse
import com.example.core.llm.LlmStreamEvent
import com.example.core.llm.LlmUsage
import com.example.core.agent.orchestrator.PlanText
import com.example.core.agent.subagent.DISPATCH_SUBAGENT_TOOL
import com.example.core.agent.subagent.RUN_COMMAND_TOOL
import com.example.core.agent.subagent.SubAgentType
import com.example.core.message.AiMessage
import com.example.core.message.HumanMessage
import com.example.core.message.Message
import com.example.core.message.Role
import com.example.core.message.ToolCall
import com.example.core.message.ToolMessage
import com.example.core.tool.Tool
import com.example.core.tool.ToolRegistry
import com.example.core.tool.ToolResult
import com.example.core.tool.ToolSpec
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.logging.Level
import java.util.logging.Logger

private val LOG = Logger.getLogger("Praxis.Core")

class ReActAgent(
    client: LlmClient,
    registry: ToolRegistry,
    contextBudget: ContextPolicy.Budget = ContextPolicy.Budget(maxTokens = 32_000),
    /** 硬上限：到这一步只允许再要一轮总结，之后无论模型是否还想调工具都结束。null = 不限。 */
    maxSteps: Int? = null,
    /** 软上限：到这一步先注入「请收敛」提示，不强制结束；应小于等于 [maxSteps]。 */
    softSteps: Int? = null,
    /**
     * 到软上限后关闭「扩范围」的调用：只留精读类工具，不再放行那几个。
     *
     * 工具**声明**始终是整份（前缀缓存要求逐字节稳定，见 [requestTools]），关闭发生在执行层
     * （见 [enforceNarrowedGate]）：调用照旧发出，但直接回执「本轮不执行」。
     *
     * 只给子代理用（explorer 12 步、软上限 8）：「请收敛」这句话对它是背景音，实测它会把
     * 剩下的步数继续花在 search / find 上，到硬上限被截断，十几步读到的入口只剩一段残报告。
     * 关闭扩范围是它读得懂的信号：想再扩范围只会拿到回执，只能把已读到的东西写成结论。
     */
    private val convergeAfterSoftSteps: Boolean = false,
    /**
     * 软上限后给模型的收敛提示（null = 通用的 explorer 文案，见 `CONVERGE_HINT`）。
     *
     * 规划/重规划节点也借 explorer 的工具表，但它们交的是计划清单，不是探索报告：
     * 通用文案里的「按交付格式输出报告」会让它放弃 `[ ]` 格式（实测在两者之间纠结）。
     */
    private val convergeHint: String? = null,
    /** true = Chat 模式：只读工具可用，写入/执行类工具直接拒绝，而不是靠提示词自觉。 */
    private val readOnlyTools: Boolean = false,
    /**
     * true = 只读 shell：`run_command` 也放行，命令本身由调用方逐条校验。
     *
     * 只给只读子代理用（它需要 find / grep 才能扫完一个模块）。光靠 [readOnlyTools]
     * 会把整个 shell 一起禁掉，大范围只读分析就只能退回主对话自己做，子代理形同虚设；
     * 而把 `run_command` 直接加进 [READ_ONLY_TOOLS] 又等于给所有只读 agent 开了写能力。
     * 真正的命令级判定在派发方：工具被包装成「先校验再执行」（见 `SubAgentContext`）。
     */
    private val readOnlyShell: Boolean = false,

    /**
     * 「这条 `run_command` 是不是只读」的判据，由宿主注入（core 不知道具体平台的命令集）。
     *
     * 只用于判断**同一批里能不能并发**：`run_command` 不在 [READ_ONLY_TOOLS] 里——它完全可能
     * 是构建、写文件——所以整批包含命令时，以前一律串行。
     * 实测一次「打包插件」任务里，每一轮都是 2~3 条互不相关的命令（列目录、看 zip、查产物），
     * 串行等于把等待时间叠加：单条 5 秒，一轮就多等十几秒。
     *
     * 保守起来按「全部只读才并发」：判据缺失、或任一条被判成非只读，就照旧串行——
     * 两个写命令并发互相覆盖，比多等几秒贵得多。
     */
    private val readOnlyCommandGuard: ((String) -> String?)? = null,
    /**
     * 「这条 `run_command` 要不要先问用户」的判据，由宿主注入（core 不知道平台的命令集）。
     *
     * 返回 null = 普通命令，照常执行；返回文本 = 命中原因，先发 [AgentStreamEvent.CommandApprovalRequested]
     * 画卡片，再挂起等 [CommandApprovalHandler]。没有宿主回调时危险命令一律取消——
     * 宁可少跑一条，也不能在没人点头的情况下动手。
     *
     * 与 [readOnlyCommandGuard] 的分工：那个只决定同一批能不能并发；这里决定能不能启动。
     * 两者都要看命令本身，不能只看工具名。
     */
    private val dangerousCommandGuard: ((String) -> String?)? = null,
    /**
     * 上次会话结束时的编排状态，由会话层落盘、重建 agent 时传回。
     *
     * 少了它，「计划待确认」只活到 `AgentPoolService.invalidate()` 为止：
     * 改一次设置或重启一次 IDE，闸门就当从来没有过计划，模型可以直接开干。
     */
    initialPlan: PlanSnapshot? = null,
    /**
     * 编排状态变化后的回调，由调用方负责落盘。
     *
     * 在 agent 自己的线程上同步调用：实现必须足够快（一次几十字节的覆写），
     * 并且不能抛异常——落盘失败不该让整轮对话挂掉。
     */
    private val onPlanChanged: (PlanSnapshot) -> Unit = {},
) : BaseAgent(client, registry.all(), contextBudget, maxSteps ?: Int.MAX_VALUE) {

    private val stepLimit: Int? = maxSteps
    private val hintStep: Int? = softSteps?.let { soft -> minOf(soft, stepLimit ?: Int.MAX_VALUE) }

    /**
     * 手里有没有「派子代理」这个手段。
     *
     * 扫描闸门的下一步就是派 explorer，而子代理自己的工具表里没有 `dispatch_subagent`：
     * 对它拦下来只会给出一个它做不到的指令，把 explorer 卡在第四次扫描上——
     * 而扫描正是它的工作。没有这个工具就当闸门不存在。
     */
    private val hasDelegateTool: Boolean = tools.any { it.spec.name == DISPATCH_SUBAGENT_TOOL }

    /**
     * 本轮是否允许派子代理。
     *
     * 与「工具表里有没有」分开：工具是常驻的，但简单任务这一轮根本不该派
     *（见 [DispatchPolicy]、[TaskShapePolicy]），而扫描闸门必须跟着一起失效——
     * 禁了派发还拦第 4 次扫描，等于给模型一个它做不到的指令。
     */
    @Volatile
    private var dispatchPolicy: DispatchPolicy = DispatchPolicy.ALLOWED

    private val canDelegate: Boolean get() = hasDelegateTool && dispatchPolicy == DispatchPolicy.ALLOWED

    /**
     * 设置本轮的派发策略；每次请求前由宿主设置，与 [setRetryListener] 同一口径。
     *
     * 不能放进构造器：agent 按「模型配置 + 只读」缓存（见 AgentPoolService），
     * 同一个实例会连着服务多条任务，构造期固定的策略到了下一轮就是上一轮任务的结论。
     */
    override fun setDispatchPolicy(policy: DispatchPolicy) {
        dispatchPolicy = policy
    }

    /**
     * 本轮的危险命令审批通道，与 [dispatchPolicy] 一样每请求重装。
     *
     * 不能放进构造器：用户点的是某一轮消息流里的那张卡，而 agent 实例跨轮复用；
     * 上一轮遗留的 continuation 会让新的一轮被旧卡片决定。
     */
    @Volatile
    private var commandApprovalHandler: CommandApprovalHandler? = null

    override fun setCommandApprovalHandler(handler: CommandApprovalHandler?) {
        commandApprovalHandler = handler
    }

    /**
     * 已执行过的写/执行类调用（key = 工具名 + 参数）。
     *
     * AgentPoolService 按配置缓存 agent 实例，所以这张表能跨请求生效：
     * 用户重试、界面重发、或模型在新请求里原样重复同一步时直接复用结果，
     * 不会把已经应用的补丁再打一次（那会直接报「找不到原文」）。
     *
     * 只记录成功的写操作：失败必须允许真正重试；只读工具不入表——
     * 文件内容会变，缓存旧结果比重复读更危险。
     */
    private val executedWrites = object : LinkedHashMap<String, ToolResult>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ToolResult>?): Boolean =
            size > EXECUTED_WRITE_CACHE
    }

    /**
     * 已见过的最多计划条目数，用于判断本轮 `todo_write` 是否带来了「新计划」。
     *
     * 与 [executedWrites] 一样是实例级状态：agent 按项目复用，跨会话时只可能把某次新计划
     * 当成旧计划而少拦一次，不会反过来误拦正在推进的已确认计划。
     */
    private var plannedItemCount = 0

    /**
     * 当前计划的审批状态，跨请求保留（取值见 [PlanApproval]）。
     *
     * 为什么必须跨请求：确认发生在下一轮用户消息里（`ask_user` 结束本轮），
     * 而闸门要在用户回应之前拦住写操作——只看当前请求永远遇不到那个时点。
     * 同一条理由让它必须落盘：重建 agent 不等于用户回应过。
     */
    private var planApproval = PlanApproval.NONE

    /**
     * 当前计划的原文（含 `[ ] / [~] / [x] / [-]` 状态标记）。
     *
     * step 进度就是它，落盘时原样带走：恢复后既知道做到第几步，也让审批闸门认得出
     * 「这份计划用户已经看过」。派生值（条目数、去掉标记的正文）一律从它现算，不单独存。
     */
    private var planItems = ""

    /**
     * 用户确认过的那份计划正文（已去掉状态标记），用来识别「计划被换成了另一份」。
     *
     * 只在计划需要重新确认时更新：勾进度、措辞润色都不动它，[planRewritten] 才有稳定的比对基准。
     */
    private var lastPlanBody = ""

    /**
     * 当前这份「待确认」计划是不是重写版（正文与用户确认过的那份不同）。
     *
     * 只在闸门刚合上时置位：界面据此把计划卡标成「已重写」，兜底确认卡也改用
     * 「按这份新计划执行吗」。用户回应后清零，下一次重写重新计算。
     */
    private var planReapprovalRewritten = false

    /**
     * explorer 返回后还没有据此重新写计划。
     *
     * 探索的结论是「规划」的输入，不是「可以动手」的许可：探索完直接派 executor，
     * 等于拿用户没看过的现状去改文件。计划已确认时不置位——那时探索只是给
     * 已批准的计划补细节，不必再走一次确认。
     */
    private var exploredSincePlan = false

    init {
        // 必须放在上面几个字段的声明之后：初始化语句按书写顺序执行，
        // 写在字段前面会被它们自己的初值（NONE / 空串）覆盖掉。
        // 恢复出来的状态与「本进程一路跑下来」完全等价：闸门与推进只看这几处字段。
        initialPlan?.takeUnless { it.isEmpty }?.let { restore(it) }
    }

    override fun run(
        userInput: String,
        initialContext: List<Message>,
        onToken: (String) -> Unit,
    ): AgentResult = run(initialContext + Message.user(userInput), onToken)

    override fun run(
        messages: List<Message>,
        onToken: (String) -> Unit,
    ): AgentResult {
        var result: AgentResult? = null
        var failure: String? = null
        runBlocking {
            runStream(messages).collect { event ->
                when (event) {
                    is AgentStreamEvent.Token -> onToken(event.text)
                    is AgentStreamEvent.Complete -> result = event.result
                    is AgentStreamEvent.Error -> failure = event.message
                    else -> Unit
                }
            }
        }
        // 失败不能静默成「0 步、空回答」：阻塞式调用方（评测、脚本）会把空结果当成正常收尾，
        // 于是一次模型报错看起来像「模型什么都没说」。
        return result ?: throw IllegalStateException(failure ?: "模型没有返回结果（流没有收尾事件）")
    }

    override fun runStream(
        userInput: String,
        initialContext: List<Message>,
    ): Flow<AgentStreamEvent> = runStream(initialContext + Message.user(userInput))

    /** 直接消费完整消息序列，不再追加任何消息；最后一条由调用方保证是 user。 */
    override fun runStream(messages: List<Message>): Flow<AgentStreamEvent> = flow {
        try {
        // 上一轮点过停止不影响这一轮。
        resetCancellation()
        // 上一轮以「计划待确认」收尾时，用户这条消息就是对计划的回应：解锁写操作。
        // 框架读不出「同意/不同意」的语义，只保证「用户开口之前不许动工作区」；
        // 不同意时用户的话会作为新输入被模型读到，它据此改写计划，状态又回到待确认。
        if (planApproval == PlanApproval.PENDING) {
            planApproval = PlanApproval.APPROVED
            // 重写标记只描述「当前这份待确认的计划」：用户已经回应，下一次重写重新计算。
            planReapprovalRewritten = false
            // 解锁同样要落盘：否则下一轮重启又退回「待确认」，用户已经回应过的事实丢了。
            publishPlan()
            // 界面同样要知道：上一轮那张「计划待确认」的卡片从这一轮起就是「任务进度」。
            emit(AgentStreamEvent.PlanStateChanged(planApproval))
        }
        val conversation = messages.toMutableList()
        var steps = 0
        var answer = ""
        var finishReason: String? = null
        // 子代理报告里列出的文件名（小写）：用来发现「派完又自己重读同一批文件」。
        // 派发本身不是错误，但「派完再读一遍」说明这一派白付了一份上下文，值得直接纠正。
        val reportedFiles = HashSet<String>()
        // 本轮派发次数与派发后重读次数：随结果回给宿主做性价比埋点（见 [AgentResult]）。
        var dispatchCount = 0
        var dispatchRereads = 0
        // 上一步新增的重读次数：>0 时本轮下一次请求注入提醒，注入后归零。
        var dispatchReread = 0

        // 整个请求内「工具名 + 参数」完全相同的调用次数；用于识别原样重试。
        val identicalCalls = HashMap<String, Int>()
        // 归一化后的「工具名 + 输出」指纹 → 次数；用于识别换参数重试但结果毫无变化。
        val staleResults = HashMap<String, Int>()
        // 需要补一轮「只总结、不执行工具」：到达硬上限或判定死循环时置位。
        var forceSummary = false
        // 本轮被框架强制收尾的原因（null = 正常结束）。随 [AgentResult] 交给宿主，
        // 界面据此告诉用户「为什么这一轮工具被关掉了」——否则用户只看到一句模型自称的「工具已关闭」。
        var stopReason: String? = null
        // 上一轮发现「没有新信息」，下一轮请求里注入收敛提示。
        var stagnated = false
        // 连续「整轮无收获」的次数：本轮每条工具结果要么是空输出、要么与之前一字不差。
        var noInfoStreak = 0
        // 工具显式要求结束本轮（ask_user）：把它的内容作为本轮回答，不再请求模型。
        var stopWith: String? = null
        // 危险命令被用户点「取消」：同样以一条回执结束本轮，但它不是 ask_user，
        // 不能把 awaitingUserInput 置位——否则队列会被误暂停，输入框也会一直等一句回答。
        var commandCanceled = false
        // 本轮是否执行过 ask_user（成功与否都算）：执行过就说明选择已经交到用户手里，
        // 收尾时不再补确认卡片——否则界面上会并排出现两张同类提问。
        var askedUser = false
        // 计划没走完就交了正文：先注入一次提示让它继续（见 [UNFINISHED_PLAN_HINT]）。
        // 只给一次机会：第二次仍不走完就把剩下的选择交给用户，否则模型可以用「说一句结论」
        // 把框架拖进无限循环——这正是它绕过步数上限的后门。
        var resumeHint = false
        var resumeHinted = false
        // 二次收尾时计划仍未走完：这一轮的正文不当作最终回答，改由框架补一张「继续执行」卡片。
        var planAwaitingSteps = false
        // 本轮已附带的图片张数：图片每轮都随历史重发，不设上限时多次读图能把预算吃穿。
        var attachedImages = 0
        // 工具是否刚给出过结论（如 project_dependencies 零命中 = 项目模型没同步），记的是步号。
        // 有结论时，紧接的同类取证直接拦掉，不再白付一轮请求；但只拦几步（CONCLUSION_WINDOW）：
        // 永久封死等于把结论当成不可撤销的事实，用户中途重新导入了项目模型也再查不出新结果。
        // 只存步号不存原文：原文已经在那条 tool 消息里，回贴一遍等于同一份证据付两次。
        var conclusionStep = -1
        // 「同一目标」被取证的次数（见 targetKeyOf）：换个行范围/开关重查同一件事也算。
        val targetHits = HashMap<String, Int>()
        // 上一轮出现「同一目标反复查」：下一轮请求里注入换目标的提示。
        var repeatedTarget = false
        // 本轮主对话自己扫了几次（见 [SCAN_TOOLS]）：第 [SCAN_GATE_AFTER] 次之后不再放行。
        var scanCalls = 0
        // 分工已经建立：本轮派过子代理、写下了计划，或已经动过文件。
        // 之后读局部代码是执行与复查，不再算侦察。
        var released = false
        // 本轮真正执行过的工具调用标签（工具名 + 目标，去重、限长）：
        // 收尾轮拿不到正文时，靠这份清单拼一份最小结论，而不是把十几步的取证整段丢掉。
        val executedLabels = LinkedHashSet<String>()

        while (stepLimit == null || steps < stepLimit || forceSummary) {
            // 每一步都有可能是一段长等待（等首个 token、等工具、退避重试）：先看是否已取消。
            checkCanceled()
            steps++
            emit(AgentStreamEvent.LlmCallStarted(steps))

            // 收尾轮：只允许再要一次总结，不再执行任何工具。
            // 提示只作用于本次请求，不写入对话历史；它挂在这份请求的最后一条消息尾部（见 [requestWithHint]）。
            val finalRound = forceSummary || (stepLimit != null && steps >= stepLimit)
            // 子代理到软上限后关闭扩范围手段：不是「劝它收敛」，而是让这类调用拿不到结果（见 enforceNarrowedGate）。
            val narrowed = convergeAfterSoftSteps && hintStep != null && steps >= hintStep
            val hint = when {
                forceSummary -> FORCE_SUMMARY_HINT
                finalRound -> LAST_STEP_HINT
                // 计划还没走完就交了正文：这一步先把「不许收尾」说清楚，还没走完就继续（见收尾分支）。
                resumeHint -> UNFINISHED_PLAN_HINT
                // 子代理到软上限后：不再「劝」，直接拿掉扩范围的手段（见 [convergeAfterSoftSteps]）。
                narrowed -> convergeHint ?: CONVERGE_HINT
                hintStep != null && steps >= hintStep -> softStepHint(stepLimit?.minus(steps), canDelegate)
                repeatedTarget -> TARGET_REPEAT_HINT
                stagnated -> NO_PROGRESS_HINT
                // 子代理已经报过的文件又被亲自读了一遍：这一次派发的性价比很低，提醒它直接用结论。
                dispatchReread > 0 -> DISPATCH_REREAD_HINT
                else -> null
            }
            stagnated = false
            repeatedTarget = false
            dispatchReread = 0
            resumeHint = false
            // 历史不裁剪：全量随请求发送，前缀只增不减，缓存可以一路命中。
            // 唯一的瘦身手段是摘图片——整体超预算时才触发，且图片无法按文本裁剪。
            shedImagesUntilFit(conversation)
            val request = if (hint != null) requestWithHint(conversation, hint) else conversation

            var response: LlmResponse? = null
            // 收尾轮从协议层就拿掉工具表：提示词只能「劝」，而实测模型会一边说「信息够了」
            // 一边继续要 search_code / read_file，正文为空——这一轮的正文就是交出去的结论。
            // 其余各步一律发**整份**工具表：tools 排在 prompt 最前面，声明一变整段前缀缓存就作废
            //（Anthropic 下 system 与 tools 都在 messages 之前）。派发禁用与软上限收敛都走执行层。
            val requestTools = if (finalRound) emptyList<ToolSpec>() else tools.map { it.spec }
            chatStream(request, requestTools).collect { event ->
                // 同一轮里取消也要立刻生效：模型正在持续吐 token 时，收集端每一段都能止损。
                checkCanceled()
                when (event) {
                    is LlmStreamEvent.ThinkingToken -> emit(AgentStreamEvent.ThinkingToken(event.text))
                    is LlmStreamEvent.Token -> emit(AgentStreamEvent.Token(event.text))
                    is LlmStreamEvent.Complete -> response = event.response
                }
            }
            val current = response ?: run {
                // 流正常结束却没给 Complete：旧代码直接 break，界面只看到空回答，这里至少留痕。
                LOG.warning("LLM stream ended without Complete at round ${steps + 1}")
                break
            }
            val toolCalls = current.toolCalls
            // 收尾轮即使模型还在要工具也不会执行，因此对外表现为「没有工具调用」，
            // 界面据此把它当成最终回答，而不是又一段过程说明。
            val executedTools = toolCalls.isNotEmpty() && !finalRound
            emit(AgentStreamEvent.LlmCallFinished(steps, executedTools, current.usage))
            answer = current.content
            finishReason = current.finishReason
            // 实测上下文逼近窗口：把较早轮次压成摘要，只留最近两轮原文。
            // 必须在下一步请求之前完成，否则下一步照样超长。
            summarizeIfNearLimit(conversation, current.usage)?.let { summarized ->
                // 摘要与「未摘要历史的起点」交给调用方落盘：每会话一个摘要文件，覆写。
                emit(AgentStreamEvent.HistorySummarized(summarized.summary, summarized.anchor))
            }

            if (toolCalls.isEmpty() || finalRound) {
                // 计划没走完就交了正文：先补一次提示再继续，不把「说完了」当成任务结束。
                // 这与问句无关——它可以是「已经改完三处」这类看似完整的总结；
                // 判据只有一条：计划里还有没勾完的条目。
                // 收尾轮（到达步数上限或判定死循环）不拦：那一轮的正文就是唯一能交出去的东西，
                // 再拦一次只会把本轮拖成空转。
                // 只看已批准的计划：计划刚写出、正等用户点头时，「写好了，等你确认」是正确收尾，
                // 拦住它等于把一次正常的确认变成两轮请求。
                if (!finalRound && planApproval == PlanApproval.APPROVED && unfinishedPlan()) {
                    if (!resumeHinted) {
                        resumeHinted = true
                        resumeHint = true
                        // 这条正文仍要进历史：下一步请求的前缀要与界面看到的一致，
                        // 也留给模型自己参考「上一步写到哪儿了」。
                        if (!current.content.isNullOrBlank()) {
                            conversation.add(AiMessage(current.content))
                        }
                        continue
                    }
                    // 第二次仍不走完：不再硬拽，把剩下的选择交给用户（见收尾补卡段）。
                    planAwaitingSteps = true
                }
                // 最后一轮的回复同样要进对话：否则调用方拿到的 messages 里没有这条 AIMessage，
                // 下一轮请求的历史就会缺失上一轮的回答（多轮对话丢上下文）。
                if (!current.content.isNullOrBlank()) {
                    conversation.add(AiMessage(current.content))
                } else if (finalRound) {
                    // 收尾轮正文为空（网关只回了思考、或被 max_tokens 截断）：不能把空串当回答，
                    // 上层会据此判「没有给出结论」——子代理那 12 步的取证就全丢了。
                    answer = wrapUpAnswer(
                        steps = steps,
                        reason = if (forceSummary) STALLED_REASON else "达到步数上限（$steps 步）",
                        labels = executedLabels.toList(),
                    )
                }
                break
            }

            conversation.add(AiMessage(current.content, toolCalls))
            toolCalls.forEach { call ->
                emit(
                    AgentStreamEvent.ToolCallStarted(
                        name = call.name,
                        arguments = call.arguments,
                        callId = call.id,
                        icon = tools.firstOrNull { it.spec.name == call.name }?.spec?.icon.orEmpty(),
                    ),
                )
            }

            // 完全相同的调用重复出现时不再执行：第 REPEAT_SKIP_AT 次直接回「结果同上」，
            // 第 REPEAT_STOP_AT 次判定为无效循环，本轮结束后补一节总结。
            val results = arrayOfNulls<ToolResult>(toolCalls.size)
            val pending = ArrayList<Int>(toolCalls.size)
            // 判定停滞的原因（null = 没停滞）。存原因而不是布尔：界面要告诉用户「为什么被收尾」，
            // 只说「无效循环」对四种触发点没有区分度——用户没法据此判断该换思路还是该改配置。
            var stalled: String? = null
            toolCalls.forEachIndexed { index, call ->
                val key = call.name + '\u0000' + call.arguments
                val times = (identicalCalls[key] ?: 0) + 1
                identicalCalls[key] = times
                // 结论短路：这条线索已经查到底，换个参数再查只是同一份证据的第二份拷贝。
                // 超出窗口（CONCLUSION_WINDOW）后放行：模型已被告知一次，再坚持就走正常执行。
                val concluded = if (times >= REPEAT_SKIP_AT || conclusionStep < 0 ||
                    steps - conclusionStep > CONCLUSION_WINDOW
                ) {
                    null
                } else {
                    replyAfterConclusion(call)
                }
                when {
                    times >= REPEAT_STOP_AT -> {
                        stalled = STALL_IDENTICAL_CALL
                        results[index] = ToolResult(
                            false,
                            "${call.name} 已用相同参数执行 ${times - 1} 次且结果无变化，" +
                                "判定为无效循环并停止。请换一种方式或基于已有结果回答。",
                        )
                    }
                    // 跳过与结论短路的回执同样不是观察：它们每步一字不差，不声明就会被当成
                    // 「同一份输出重复出现」，把本来只是「模型在重试」的一轮直接判成死循环。
                    times >= REPEAT_SKIP_AT -> results[index] = ToolResult(
                        false,
                        "与之前完全相同的调用，结果见上一条 tool 消息，本次未执行。请勿原样重试。",
                        noNewInfo = true,
                    )
                    concluded != null -> results[index] = ToolResult(false, concluded, noNewInfo = true)
                    else -> pending += index
                }
            }

            // 派发闸门：同一批里只放行一个子代理（见 [enforceDispatchGate]）。
            enforceDispatchGate(toolCalls, pending, results)

            // 派发禁用：简单任务这一轮没有授予派发，工具虽已声明但调用一律不执行（见 [enforceWithheldDispatchGate]）。
            enforceWithheldDispatchGate(toolCalls, pending, results)

            // 收敛闸门：子代理到软上限后，扩范围类工具虽仍在声明里，但不再执行（见 [enforceNarrowedGate]）。
            enforceNarrowedGate(narrowed, toolCalls, pending, results)

            // 计划闸门：本轮 todo_write 写出了更大的计划时，丢掉同一批里的写类调用。
            enforcePlanGate(toolCalls, pending, results)

            // 审批闸门：计划还没被用户确认（或刚探索完、还没有计划）时，写操作一律不执行。
            enforceApprovalGate(toolCalls, pending, results)

            // 扫描闸门：宽范围排查该由 explorer 完成，主对话自己扫到第 4 次起不再执行（见 [enforceScanGate]）。
            scanCalls = enforceScanGate(
                toolCalls, pending, results,
                scans = scanCalls,
                released = released || planItems.isNotEmpty(),
            )

            // 危险命令闸门：对所有「本来会执行」的 run_command 逐条问宿主判据，
            // 命中就先把卡片送出去，再挂在这里等决定。放在所有闸门之后、执行之前，
            // 是为了保证「卡片出现时进程一定还没启动」，也避免为被别的闸门拦下的命令弹卡。
            resolveCommandApprovals(toolCalls, pending, results) { commandCanceled = true }

            // 这一批真正会被执行的调用：闸门拦下的不在里面。解禁信号只能由「真的执行了」触发。
            val executed = pending.toSet()

            // 同一目标的重复取证：`read_file` 分两次读同一个 .iml、`mvn -q` 换成 `mvn -o -q`
            // 重跑同一条命令——参数确实不同，逐字节判重兜不住，但拿到的仍是同一件事实。
            pending.toList().forEach { index ->
                val target = targetKeyOf(toolCalls[index]) ?: return@forEach
                val times = (targetHits[target] ?: 0) + 1
                targetHits[target] = times
                when {
                    times >= TARGET_REPEAT_STOP_AT -> stalled = STALL_SAME_TARGET
                    times >= TARGET_REPEAT_HINT_AT -> repeatedTarget = true
                }
            }

            if (pending.isNotEmpty()) {
                // 执行前先记下这一批真正要跑的工具：闸门拦下、重复跳过的不算。
                pending.forEach {
                    if (executedLabels.size < MAX_EXECUTED_LABELS) executedLabels += callLabel(toolCalls[it])
                }
                // 只读且互不干扰的工具之间没有先后依赖，一次调用多个时并发执行，缩短往返；
                // 写类工具仍按模型给出的顺序串行执行，避免后一个覆盖前一个的结果。
                // `run_command` 的只读身份由宿主判据逐条确认（见 [readOnlyCommandGuard]）：
                // 它不在 [READ_ONLY_TOOLS] 里，没有这层判断时同一批命令只能一条条等。
                val computed = if (pending.size > 1 && pending.all { isParallelSafe(toolCalls[it]) }) {
                    coroutineScope {
                        pending.map { i -> async { runTool(toolCalls[i]) } }.awaitAll()
                    }
                } else {
                    pending.map { i -> runTool(toolCalls[i]) }
                }
                pending.forEachIndexed { k, i -> results[i] = computed[k] }
                // 派发性价比：记下子代理报过的文件，以及主对话事后又亲自读了几次。
                // 后者 >0 就说明这一派白付了一份上下文（子代理读过的东西又进了主对话），
                // 下一次请求会注入提醒（见 [DISPATCH_REREAD_HINT]），结果里也带着这个数字供宿主埋点。
                pending.forEachIndexed { k, i ->
                    val call = toolCalls[i]
                    val result = computed[k]
                    when {
                        call.name == DISPATCH_SUBAGENT_TOOL -> {
                            dispatchCount++
                            reportedFiles += reportFileNames(result.content)
                        }
                        result.ok && call.name == FILE_READ_TOOL -> {
                            val path = argString(call.arguments, FILE_PATH_ARG)?.lowercase().orEmpty()
                            if (path.isNotEmpty() && path.substringAfterLast('/') in reportedFiles) {
                                dispatchRereads++
                                dispatchReread++
                            }
                        }
                    }
                }
            }

            // 计划、探索的状态在这里统一推进：结果回来了才知道它们是否真的落地。
            // 审批状态一变就报给界面：计划卡要立刻从「任务进度」切成「计划待确认」，
            // 由写计划的那一刻直接报出来，不等下面的确认卡片——卡片是本轮最后两条事件，
            // 而计划卡是它们的前提，界面不必再猜。
            val approvalBefore = planApproval
            advanceOrchestration(toolCalls, results)
            if (planApproval != approvalBefore) {
                emit(
                    AgentStreamEvent.PlanStateChanged(
                        planApproval,
                        // 只有「待确认」才谈得上重写：批准 / 收尾时这个标记没有意义。
                        rewritten = planApproval == PlanApproval.PENDING && planReapprovalRewritten,
                    ),
                )
            }
            // 这一批写出了「要用户点头」的新计划：结果上屏后就收尾，把确认权交回用户。
            // 提示词只是要求「先确认再动手」，模型却常常接着用只读工具再多调研几轮——
            // 写操作虽然已被审批闸门拦住，用户看到计划卡后界面仍停在「生成中」，
            // 既白付几次完整请求，也让人以为确认这一步被跳过了。
            val planNeedsConfirmation =
                approvalBefore != PlanApproval.PENDING && planApproval == PlanApproval.PENDING

            // 解禁信号：派发只要真的执行过就解禁，失败也算——explorer 步数耗尽时已经把读到的线索
            // 带回来了，主对话必须能接着自己读；只认成功会把整轮锁死（实测派发失败后连验证调用都被拦，
            // 而回执还写着「explorer 已派出即刻解除」，模型只能按错误的前提继续撞）。
            // 被闸门拦下（没执行）的调用不算：这条只在确实付了派发代价时生效。
            toolCalls.forEachIndexed { index, call ->
                if (index !in executed) return@forEachIndexed
                if (call.name == DISPATCH_SUBAGENT_TOOL) {
                    released = true
                    return@forEachIndexed
                }
                val result = results[index] ?: return@forEachIndexed
                if (!result.ok) return@forEachIndexed
                if (call.name == PLAN_TOOL || writesWorkspace(call)) released = true
            }

            // 探索结果后直接给出下一步：结论是规划的输入，不是开干许可（抢跑由审批闸门拦）。
            toolCalls.forEachIndexed { index, call ->
                val result = results[index] ?: return@forEachIndexed
                if (result.ok && isExplorerDispatch(call) && planApproval != PlanApproval.APPROVED) {
                    results[index] = result.copy(content = result.content + "\n\n" + EXPLORER_PLAN_NOTE)
                }
            }

            // 结论刚出（窗口内）时跑编译/测试：补一句「这不能反证」的提醒。
            // 实测模型为自证「代码没有 bug」把 57 个用例全跑一遍，换来的是一模一样的结论；
            // 不拦（改动后确实需要验证），但必须说清它与 IDE 索引不是同一套。
            if (conclusionStep >= 0 && steps - conclusionStep <= CONCLUSION_WINDOW) {
                toolCalls.forEachIndexed { index, call ->
                    val result = results[index] ?: return@forEachIndexed
                    if (result.ok && isBuildSelfCheck(call)) {
                        results[index] = result.copy(content = result.content + "\n\n" + SELF_CHECK_NOTE)
                    }
                }
            }

            // 记下「线索刚查到底」及其发生的步号：下一次结论会重置窗口，旧的自动过期。
            toolCalls.forEachIndexed { index, _ ->
                if (results[index]?.conclusive == true) conclusionStep = steps
            }

            // 结果指纹：参数微调后输出仍然一模一样（换端口重启、反复 404、同一份编译日志），
            // 说明这一步没带来任何新信息。只看结构（抹掉数字与空白），空白输出（如 sleep）不计入。
            var anyNewInfo = false
            // 本轮有没有「真正执行过」的调用。整轮全是闸门回执时它保持 false：
            // 那种轮次什么都没发生，既不算收获也不算无收获——把它算成无收获，等于
            // 「用户还没点确认」这件事本身被记成模型在绕圈，几轮就把工具关掉。
            // 判据用 executed 而不是结果内容：零命中的搜索确实执行过，它是一条真实观察，
            // 只是没有新信息，该照常计入 noInfoStreak（见 `counts zero-hit searches as no information`）。
            var anyObserved = false
            toolCalls.forEachIndexed { index, call ->
                val result = results[index] ?: return@forEachIndexed
                // 闸门回执不是观察：它压根没执行，这一轮什么都没发生。
                if (index !in executed) return@forEachIndexed
                anyObserved = true
                // 成功的写操作本身就是进展：文件/进程状态已经变了，但回执文案可能一模一样
                //（同一文件连改三处，行号被指纹抹掉后完全相同）。把写算进「无收获」
                // 会在正常修改的中段把会话掐掉，所以这些工具一律视为有新信息。
                if (result.ok && call.name in PROGRESS_TOOLS) {
                    anyNewInfo = true
                    return@forEachIndexed
                }
                // 工具自己声明过「零命中 / 零输出」：它确定但毫无新信息，既不算进展也不算指纹重复。
                // 实测这个口子曾经让「搜不到 → 换个词再搜 → 仍搜不到」的来回每次都算一步进展，
                // 停滞计数永远归零，于是白跑了六轮。
                if (result.noNewInfo) return@forEachIndexed
                val signature = call.name + '|' + normalizeFingerprint(result.content)
                // 输出太短（空白、`done`、一句「命令执行成功（exit=0，无输出）」）同样算无信息：
                // 这类结果无法证明有进展，却常常是整轮唯一的「收获」。
                if (signature.length < MIN_FINGERPRINT_CHARS) return@forEachIndexed
                val times = (staleResults[signature] ?: 0) + 1
                staleResults[signature] = times
                if (times == 1) anyNewInfo = true
                when {
                    times >= RESULT_REPEAT_STOP_AT -> stalled = STALL_SAME_RESULT
                    times >= RESULT_REPEAT_HINT_AT -> stagnated = true
                }
            }

            // 「整轮什么都没拿到」单独计一轮。
            // 上面两道闸门的前提是「同一份输出出现 N 次」，而实测更常见的浪费是另一种形态：
            // 三次 `mvn -q` 参数各不相同、输出都是同一句无输出，单条结果短、指纹也短，
            // 重复计数兜不住，于是每轮都白付一次完整请求。这里按轮判定，连撞两轮就提示、
            // 三轮直接收尾——它比「同一份长日志出现三次」更早该被叫停。
            // 整轮全是闸门回执（anyObserved 为 false）时保持原值：那一轮没有观察，谈不上「没收获」。
            if (anyNewInfo) {
                noInfoStreak = 0
            } else if (anyObserved) {
                noInfoStreak++
                when {
                    noInfoStreak >= NO_INFO_STOP_AT -> stalled = STALL_NO_INFO
                    noInfoStreak >= NO_INFO_HINT_AT -> stagnated = true
                }
            }

            toolCalls.forEachIndexed { index, call ->
                val toolResult = results[index] ?: ToolResult(false, "工具未执行")
                // 进历史前统一封顶：历史一旦写入就不再改（前缀缓存），所以限额只能在这里做，
                // 不能靠后面的整轮丢弃——那会把真正有用的上下文一起删掉。
                // 只裁一次：历史、界面、落盘用同一份字节，重启恢复后的前缀才与在线时逐字节一致。
                val content = capToolContent(call, toolResult.content)
                conversation.add(Message.tool(content, call.id))
                // tool 消息只能带文本：图片由 agent 补一条用户消息挂上去，模型下一轮才真能看到。
                if (toolResult.images.isNotEmpty()) {
                    if (attachedImages + toolResult.images.size > MAX_IMAGES_PER_TURN) {
                        conversation.add(
                            Message.user(
                                "（本轮附图已达 $MAX_IMAGES_PER_TURN 张上限，这张没有附上；请先基于已有图片回答）",
                                synthetic = true,
                            ),
                        )
                    } else {
                        conversation.add(
                            Message.user(
                                "（上面这张图由 ${call.name} 读取）",
                                toolResult.images,
                                synthetic = true,
                            ),
                        )
                        attachedImages += toolResult.images.size
                    }
                }
                if (call.name == ASK_USER_TOOL) askedUser = true
                if (toolResult.stop && stopWith == null) stopWith = toolResult.content
                emit(
                    AgentStreamEvent.ToolExecuted(
                        name = call.name,
                        content = content,
                        ok = toolResult.ok,
                        arguments = call.arguments,
                        callId = call.id,
                        // 闸门拦下的调用不在 executed 里：界面要显示「未执行」，不能当成失败。
                        executed = index in executed,
                        // 改动前后全文只往界面上走：子代理的写操作也靠这里汇回主对话的变更卡片。
                        changes = toolResult.changes,
                    ),
                )
                if (!toolResult.ok) {
                    answer = FAILURE_PREFIX + toolResult.content.take(ANSWER_FAILURE_CHARS)
                }
            }
            // ask_user 这类工具要求暂停：把问题本身当成本轮回答，结束这一段执行。
            // 回答会作为下一条用户消息开启下一段（同一 Turn），边界由宿主在段末统一落盘：
            // assistant 的 tool_call、工具结果（问题）与这段历史都写进会话文件，重启后可原样恢复。
            if (stopWith != null) {
                // 失败占位不带进提问：与 ask_user 同一批的调用可能被计划闸门或重复检测拦下，
                // 把「工具执行失败」接在问题前面，用户会以为整个任务炸了。
                answer = listOf(answer.takeIf { it.isNotBlank() && !it.startsWith(FAILURE_PREFIX) }, stopWith)
                    .filterNotNull()
                    .joinToString("\n\n")
                break
            }
            // 计划刚写出：收尾，等用户确认。收尾段的 autoAsked 会补上那张「开始执行 / 先调整计划」卡片。
            if (planNeedsConfirmation) break

            // 判定死循环后不立刻掐断：再给模型一轮，用已有结果写结论（对用户比「已取消」有用）。
            if (stalled != null) {
                forceSummary = true
                stopReason = stalled
            }
        }

        // 计划写出来了、用户还没点头：由框架补一张确认卡片。计划一落地这一轮就收尾
        // （见上面的 planNeedsConfirmation），所以这张卡就是确认入口；模型自己没来得及
        // 在这一批里 ask_user 也没关系——正文里的问题在界面上没有可点的选项，用户只能打字，
        // 而打字会被当成新一轮任务，同一轮的计划与变更当场被切成两半。
        // 事件形状与真正的 ask_user 完全一致，界面按同一条路径渲染、按同一条路径回答；
        // 唯一的区别是不写进 conversation：历史里凭空多一条 tool 消息而没有对应的 tool_calls，
        // 网关会直接判 400（工具结果只能来自模型自己那次调用）。
        val autoAsked = planApproval == PlanApproval.PENDING && stopWith == null && !askedUser
        if (autoAsked) {
            // 执行中途重写过来的计划：确认卡要直说是「新计划」，不能还问「按这个计划执行吗」——
            // 用户眼里那是又冒出来的一张卡，不知道跟自己刚才确认的那份是不是一回事。
            val rewritten = planReapprovalRewritten
            val arguments = approvalArguments(rewritten)
            emit(AgentStreamEvent.ToolCallStarted(ASK_USER_TOOL, arguments, APPROVAL_CALL_ID))
            emit(
                AgentStreamEvent.ToolExecuted(
                    name = ASK_USER_TOOL,
                    content = approvalPrompt(rewritten),
                    ok = true,
                    arguments = arguments,
                    callId = APPROVAL_CALL_ID,
                ),
            )
        }

        // 计划已确认、却仍有条目没勾完，模型第二次仍以一段正文收尾：不再替他决定收尾还是继续，
        // 把选择交回用户。这一张与上面的确认卡片同形（界面按 ask_user 渲染），
        // 但语义是「接着做 / 先停下」，所以文案与 callId 都换一份。
        // 话说回来：没这张卡时，用户看到的是一段「已完成 A、建议下一步 B」的正文，
        // 底下的进度卡停在 2/8——它既不是结论，也不是提问，只能再打一句话催，而打字会开新一轮任务。
        val resumeAsked = planAwaitingSteps && stopWith == null && !askedUser && !autoAsked
        if (resumeAsked) {
            val arguments = resumeArguments()
            emit(AgentStreamEvent.ToolCallStarted(ASK_USER_TOOL, arguments, RESUME_CALL_ID))
            emit(
                AgentStreamEvent.ToolExecuted(
                    name = ASK_USER_TOOL,
                    content = resumePrompt(),
                    ok = true,
                    arguments = arguments,
                    callId = RESUME_CALL_ID,
                ),
            )
        }

        emit(
            AgentStreamEvent.Complete(
                AgentResult(
                    conversation,
                    answer,
                    steps,
                    finishReason,
                    // ask_user 这类工具结束本轮时，问题就是本轮的全部输出，没有「最终回答」是正常的。
                    // 危险命令点「取消」也会 stop，但它不是提问：用户不需要再回一句话，
                    // 队列和输入框都该立刻恢复可用。
                    awaitingUserInput = (stopWith != null && !commandCanceled) || autoAsked || resumeAsked,
                    // 框架强制收尾时把原因报上去：界面据此说明「工具为什么被关」。
                    // 两种成因分开写：停滞是「模型在绕圈」，步数上限是「配置就这么长」，
                    // 用户该做的事完全不同（换思路 vs 调大上限）。
                    stopReason = stopReason ?: when {
                        forceSummary -> STALLED_REASON
                        stepLimit != null && steps >= stepLimit -> "达到步数上限（$steps 步）"
                        else -> null
                    },
                    dispatches = dispatchCount,
                    dispatchRereads = dispatchRereads,
                ),
            ),
        )
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            // 取消仍走宿主原来的「已取消」收尾，不报成失败。
            throw cancel
        } catch (t: Exception) {
            LOG.log(Level.WARNING, "ReAct 执行失败", t)
            // 异常可能在任何工具/上下文步骤中抛出，不能指望 Complete 还能到达。
            emit(AgentStreamEvent.Error(t.message ?: t.javaClass.simpleName))
        }
    }.flowOn(Dispatchers.IO)

    /**
     * 界面发请求前估算上下文用量：与实际发出的声明一致。
     *
     * 声明恒为整份 [tools]，不随派发策略或软上限收敛而变——见 [requestTools] 处关于前缀缓存的说明。
     */
    override fun toolSpecs(): List<ToolSpec> = tools.map { it.spec }

    /**
     * 子代理报告里提到的文件名（小写）。
     *
     * 报告格式固定成「反引号包住的 `路径:行号`」（见 `ExplorerSubAgent` 的交付格式），
     * 这里只认反引号里「像路径」的 token：带 `/` 或带扩展名、没有空格、不是 URL。
     * 只比文件名——报告写的是相对路径，主对话读的可能是绝对路径，按全路径比会全部漏判。
     */
    private fun reportFileNames(report: String): Set<String> =
        REPORT_TOKEN.findAll(report)
            .map { it.groupValues[1].substringBefore(':').trim() }
            .filter { token ->
                token.isNotEmpty() && ' ' !in token && !token.startsWith("http") &&
                    ('/' in token || '.' in token)
            }
            .map { it.substringAfterLast('/').lowercase() }
            .toSet()

    /**
     * 工具声明的固定开销（每次请求都重发，见 [Agent.toolSchemaTokens]）。
     *
     * 缓存在实例上：agent 被 AgentPoolService 复用，工具表在生命周期内不变，
     * 而估算要跑一遍三十多个工具的完整 schema，不能每步都算。
     * 按完整工具表估算（声明恒为整表，不做收窄）：这是上界，偏大的方向误把预算算小，只会更早摘要。
     */
    private val toolSchemaTokenCost: Int by lazy { toolSchemaTokens() }

    /**
     * 真正留给对话的预算：总预算扣掉工具声明。
     *
     * 服务端算的是 tools + messages 的总和。只按 messages 倒计时会让「看起来还在预算内」
     * 的请求其实已经超长，因此超预算判断必须把 tools 一起计入。
     */
    private val requestBudget: ContextPolicy.Budget by lazy {
        contextBudget.copy(maxTokens = contextBudget.maxTokens - toolSchemaTokenCost)
    }

    /**
     * 超预算时的最后手段：从最早的图片开始摘掉。
     *
     * 历史已不再按预算裁剪，所以请求超长时唯一能瘦身的就是图片；
     * 图片进历史后无法按文本裁剪，只能整张拿掉。
     *
     * 关键是把改写写回 [conversation]：一旦摘除就固化，后续步骤与落盘看到同一份内容，
     * 而不会每次请求都改写一次前缀。
     */
    private fun shedImagesUntilFit(conversation: MutableList<Message>) {
        val headCount = headSystemCount(conversation)
        while (overBudget(conversation)) {
            val index = (headCount until conversation.size).firstOrNull { i ->
                val message = conversation[i]
                message is HumanMessage && message.images.isNotEmpty()
            } ?: break
            val message = conversation[index] as HumanMessage
            conversation[index] = message.copy(images = emptyList())
        }
    }

    private fun overBudget(conversation: List<Message>): Boolean {
        val limit = requestBudget.tokenLimit
        if (limit <= 0) return false
        return TokenCounter.estimate(conversation, contextBudget.model) > limit
    }

    /**
     * 把一次性提示挂进这次请求：并入最后一条消息的正文尾部，而不是再追加一条 System。
     *
     * 提示（收敛/换目标/收尾）本来就只在本次请求生效、不进历史，挂在哪里对模型是等价的；
     * 之所以不追加 System，是因为它会在 Claude 一类协议里被搬到 prompt 最前面
     *（system 是请求体顶层字段），改一个字节就让整段前缀作废；并进正文只动尾巴，
     * 公共前缀仍止于上一步的末尾。
     *
     * 三条分支都要有：工具读图后 agent 会补一条带图的用户消息（synthetic），
     * 那一步的尾部就不是 tool 而是用户消息——漏掉它，看图之后的每一步又回到尾部 System。
     *
     * [conversation] 原样不动：提示既不会进历史，也不会被落盘或重放。
     */
    private fun requestWithHint(conversation: List<Message>, hint: String): List<Message> {
        val last = conversation.lastOrNull()
        val merged = when (last) {
            is ToolMessage -> last.copy(content = last.content + hintSuffix(hint))
            is AiMessage -> last.copy(content = last.content.orEmpty() + hintSuffix(hint))
            // copy 会带上 images：那正是「上面这张图…」要一起发出去的东西。
            is HumanMessage -> last.copy(content = last.content + hintSuffix(hint))
            // 尾部是 System（例如调用方自带收尾指令）：在它后面再插一条没有意义，也不能拼进它。
            else -> return conversation + Message.system(hint)
        }
        return conversation.dropLast(1) + merged
    }

    /** 提示并入正文时的包裹：与工具回执隔开，模型才分得清哪句是结果、哪句是约束。 */
    private fun hintSuffix(hint: String): String = "\n\n<system_hint>\n$hint\n</system_hint>"

    /**
     * 实测上下文超过窗口 [HistorySummarizer.TRIGGER_RATIO] 时压缩较早轮次。
     *
     * 触发点放在每次 LLM 调用结束后：服务端刚返回的 usage 是这一次请求的真实输入量，
     * 比发送前估算更准；而摘要必须赶在下一步请求之前完成，否则下一步照样超长。
     *
     * 网关不返回 usage 时退回本地估算；摘要失败（请求异常、返回空、轮次不足）
     * 一律保留原历史——压缩失败不能把对话搞坏。
     *
     * @return 发生摘要时的成果（已就地替换 [conversation]），未触发时为 null。
     */
    private fun summarizeIfNearLimit(conversation: MutableList<Message>, usage: LlmUsage?): HistorySummarizer.Result? {
        val window = contextBudget.maxTokens
        if (window <= 0) return null
        val measured = usage?.totalTokens ?: 0
        val used = if (measured > 0) {
            measured
        } else {
            TokenCounter.estimate(conversation, contextBudget.model) + toolSchemaTokenCost
        }
        if (used.toDouble() / window < HistorySummarizer.TRIGGER_RATIO) return null
        val summarized = HistorySummarizer.summarize(conversation, client) ?: return null
        // 就地替换：后续步骤、界面展示与落盘拿到的是同一份摘要后的历史。
        conversation.clear()
        conversation.addAll(summarized.messages)
        return summarized
    }

    /**
     * 头部连续的 System 消息数（静态提示词）。
     *
     * 摘图片时跳过它们：图片只会挂在用户消息上，系统提示词本身没有可摘内容。
     */
    private fun headSystemCount(conversation: List<Message>): Int =
        conversation.takeWhile { it.role == Role.SYSTEM }.size

    /**
     * 同批闸门：`todo_write` 写出新计划（条目变多或正文改写）时，同一批工具调用里的写操作一律不执行。
     *
     * 为什么需要：提示词只是倾向，模型经常把 `todo_write` 和第一个 `apply_edit` 塞进同一批，
     * 计划还没等用户点头，文件已经改完——用户看到的「先列计划」只剩一句过程说明。
     *
     * 为什么按「计划变了」而不是「出现 todo_write」：确认之后每一步都会在同一批里
     * 勾掉一步再继续改文件，那属于已确认计划内的动作，拦下来只会白多一轮；
     * 但换成另一份计划时必须重新确认（口径见 [needsReapproval]）。
     *
     * 这里只管「同一批」；跨批与跨轮的拦截在 [enforceApprovalGate]，
     * 阈值与状态推进在 [advanceOrchestration]。
     */
    private fun enforcePlanGate(
        toolCalls: List<ToolCall>,
        pending: MutableList<Int>,
        results: Array<ToolResult?>,
    ) {
        val planCalls = toolCalls.filter { it.name == PLAN_TOOL }
        if (planCalls.isEmpty()) return
        val summary = planCalls.map { planSummaryOf(it.arguments) }.maxByOrNull { it.count } ?: return
        // 与 [advanceOrchestration] 同一口径（见 [needsReapproval]）：条目变多或换成了另一片地都算「新计划」。
        // 已跑完的计划是在收尾，同批的清理动作不该被拦；单条非破坏性计划由 [selfApproving] 自己放行。
        val fresh = !summary.finished && needsReapproval(summary) && !selfApproving(summary)
        if (!fresh) return

        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val index = iterator.next()
            val name = toolCalls[index].name
            // 白名单里的工具（含 todo_write / ask_user）照常执行：前者是闸门本身，后者正是解锁动作。
            // 例外是派发写类子代理：派发本身不改工作区，但 executor 的第一步就是改文件，
            // 在这里放行等于让「先列计划、等用户确认」被一次 dispatch 绕过去。
            if (name in READ_ONLY_TOOLS && !delegatesWrites(toolCalls[index])) continue
            iterator.remove()
            results[index] = ToolResult(
                false,
                "计划刚更新，本轮不执行 $name：先用 ask_user 把这份计划交给用户确认，确认后再动手。",
                // 回执不是观察：同一份计划下每一步的回执一字不差，不声明就会被当成
                // 「同一份输出重复出现」，把「等用户确认」的几轮直接判成死循环、关掉工具。
                noNewInfo = true,
            )
        }
    }

    /**
     * 派发闸门：同一批里只放行一个子代理。
     *
     * 为什么必须拦而不是只提示：工具说明里早就写了「一次只派一个，拿到结果再决定下一步」，
     * 但实测一轮「查这个项目的 bug」里，模型在**同一条 assistant 消息**里并行派了三个 explorer
     * （biz 主代码 / ssh+api / 配置脚本），三个全部撞上 12 步上限。并行派出的几路看不到彼此的
     * 结论，却各自把「开机成本」（列目录、找入口、读入口文件）重新付了一遍；而派发又不在并发名单里，
     * 实际是串行执行——墙钟时间等于三份相加，与并行毫无关系。
     *
     * 只限「同一批」：下一批再派第二个是完全正常的编排动作，这里不设总量上限。
     */
    private fun enforceDispatchGate(
        toolCalls: List<ToolCall>,
        pending: MutableList<Int>,
        results: Array<ToolResult?>,
    ) {
        var kept = false
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val index = iterator.next()
            if (toolCalls[index].name != DISPATCH_SUBAGENT_TOOL) continue
            if (!kept) {
                kept = true
                continue
            }
            iterator.remove()
            // noNewInfo：回执不是观察，同类回执每步都一样，声明之后才不会被当成「同一份输出重复」。
            results[index] = ToolResult(false, DISPATCH_SERIAL_NOTE, noNewInfo = true)
        }
    }

    /**
     * 收敛闸门：子代理到软上限后不再执行「扩范围」类工具。
     *
     * 为什么不在协议层删声明：tools 排在 prompt 最前面，删一个工具就让整段前缀缓存作废，
     * 每收窄一次都要为全部历史重付一次 prefill；而硬删声明本身也拦不住「模型按历史原样重试」。
     * 拦在执行层效果相同——调用回来的是回执，它读得懂「这条不再执行」。
     *
     * 与 [enforceScanGate] 的分工：那道管主对话自己扫仓库的次数；这道只对
     * `convergeAfterSoftSteps` 的子代理生效，拿掉的是「找东西」而不是「看东西」（见 [EXPAND_TOOLS]）。
     */
    private fun enforceNarrowedGate(
        narrowed: Boolean,
        toolCalls: List<ToolCall>,
        pending: MutableList<Int>,
        results: Array<ToolResult?>,
    ) {
        if (!narrowed) return
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val index = iterator.next()
            if (toolCalls[index].name !in EXPAND_TOOLS) continue
            iterator.remove()
            // noNewInfo：回执不是观察，文案每步都一样，不声明会被当成「同一份输出重复」判成死循环。
            results[index] = ToolResult(false, convergeNote(toolCalls[index].name, convergeHint), noNewInfo = true)
        }
    }

    /**
     * 派发禁用闸门：本轮判成单点任务时，`dispatch_subagent` 虽仍声明，但调用一律不执行。
     *
     * 声明保留是为了前缀缓存稳定（见 [requestTools]）；真正的门禁在执行层，
     * 因此「按历史原样重试」的调用同样堵得住，与 [runTool] 里的兜底是同一口径。
     */
    private fun enforceWithheldDispatchGate(
        toolCalls: List<ToolCall>,
        pending: MutableList<Int>,
        results: Array<ToolResult?>,
    ) {
        if (dispatchPolicy != DispatchPolicy.FORBIDDEN) return
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val index = iterator.next()
            if (toolCalls[index].name != DISPATCH_SUBAGENT_TOOL) continue
            iterator.remove()
            results[index] = ToolResult(false, DISPATCH_WITHHELD_NOTE, noNewInfo = true)
        }
    }

    /**
     * 一次派发会不会真的改文件。
     *
     * 只看子代理类型是否只读（[SubAgentType.readOnly]），不放行则交给计划闸门按写类处理：
     * 新增写类子代理时不必再回来改这里的名单。
     */
    private fun delegatesWrites(call: ToolCall): Boolean {
        if (call.name != DISPATCH_SUBAGENT_TOOL) return false
        // 用 resolve（缺省 = explorer）：闸门认定的类型必须与工具真正执行的类型一致，
        // 否则漏传 type 的调用会被当成「只读」放行，却按 executor 去改文件。
        return SubAgentType.resolve(argString(call.arguments, "type"))?.readOnly == false
    }

    /**
     * 审批闸门：计划还没被用户确认时，写操作一律不执行。
     *
     * 与 [enforcePlanGate] 的分工：那道只管「同一批里刚出了新计划」，先拦住抢跑的写；
     * 这道管「跨批、跨轮的整个待确认期」——explorer 返回后模型可以直接派 executor，
     * 用户第一次看到计划时文件已经改完，只有把状态记住才拦得住。
     *
     * 为什么以「用户回应」解冻而不是解析「同意/不同意」：语义只有模型能判断，
     * 框架只保证「用户开口之前不许动工作区」；这样也不会死锁——用户说「直接改」，
     * 下一条消息就会解冻。
     */
    private fun enforceApprovalGate(
        toolCalls: List<ToolCall>,
        pending: MutableList<Int>,
        results: Array<ToolResult?>,
    ) {
        val reason = when (planApproval) {
            PlanApproval.PENDING -> APPROVAL_PENDING_NOTE
            PlanApproval.NONE -> if (exploredSincePlan) EXPLORED_NOTE else return
            PlanApproval.APPROVED -> return
        }
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val index = iterator.next()
            val call = toolCalls[index]
            if (!writesWorkspace(call)) continue
            iterator.remove()
            // noNewInfo：回执不是观察。用户点「开始执行」之前，每一步的拦截回执逐字相同，
            // 不声明就会被当成「同一份输出重复」，几轮之内把工具关掉——实测正是这个形态。
            results[index] = ToolResult(false, "本轮不执行 ${call.name}：$reason", noNewInfo = true)
        }
    }

    /**
     * 危险命令闸门：执行前逐条问宿主，命中就发卡片并挂起等用户决定。
     *
     * 与上面几道闸门最大的区别是它一定会产生一条结果回执：模型已经请求过这次调用，
     * 协议要求每个 tool_call 都有对应的 tool 消息，不能只把卡片画在界面上却让历史缺一条。
     * 所以「跳过 / 取消」都写进 [results]，由正常的结果循环落库并上屏。
     *
     * [onCanceled] 只负责把「用户点的是取消」这件事传出去：它与 ask_user 的 stop 不同，
     * 不该让宿主把这一轮当成「还在等一句回答」而暂停队列。
     */
    private suspend fun FlowCollector<AgentStreamEvent>.resolveCommandApprovals(
        toolCalls: List<ToolCall>,
        pending: MutableList<Int>,
        results: Array<ToolResult?>,
        onCanceled: () -> Unit,
    ) {
        val guard = dangerousCommandGuard ?: return
        var canceled = false
        for (index in pending.toList()) {
            if (canceled) break
            val call = toolCalls[index]
            if (call.name != RUN_COMMAND_TOOL) continue
            val command = argString(call.arguments, COMMAND_ARG)?.trim().orEmpty()
            if (command.isEmpty()) continue
            // 判据抛异常时按「危险」处理：放行一条本该人工确认的命令，代价远大于多问一次。
            // 取消必须原样抛出，不能被这里的兜底吞掉。
            val reason = try {
                guard(command)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (e: Exception) {
                "命令守卫判定失败（${e.message ?: e.javaClass.simpleName}）：按危险命令处理，请人工确认"
            }
            if (reason == null) continue
            checkCanceled()
            val request = CommandApprovalRequest(
                id = call.id.ifBlank { "cmd-$index-${System.nanoTime()}" },
                callId = call.id,
                command = command,
                cwd = argString(call.arguments, CWD_ARG),
                reason = reason,
            )
            // 事件必须先到达：宿主收到它才会把卡片挂到那条工具调用上并交回决定。
            emit(AgentStreamEvent.CommandApprovalRequested(request))
            val decision = commandApprovalHandler?.decide(request) ?: CommandDecision.CANCEL
            checkCanceled()
            when (decision) {
                CommandDecision.ALLOW -> Unit
                CommandDecision.SKIP -> {
                    pending.remove(index)
                    results[index] = ToolResult(
                        false,
                        "用户选择跳过：这条命令没有执行。请换一种做法，或直接说明这一步做不了。",
                        noNewInfo = true,
                    )
                }
                CommandDecision.CANCEL -> {
                    pending.remove(index)
                    results[index] = ToolResult(
                        false,
                        "用户点取消：这条命令没有执行，本轮已停止。",
                        stop = true,
                        noNewInfo = true,
                    )
                    canceled = true
                    onCanceled()
                }
            }
        }
    }

    /**
     * 扫描闸门：主对话自己扫仓库时，第 [SCAN_GATE_AFTER] 次之后一律不执行。
     *
     * 判据是「按范围取了多少次」而不是「读了多少文件」：[SCAN_TOOLS] 那四个工具与 shell 里的
     * `grep -rn` / `find .` / `git log` 回答的是同一个问题——「仓库里有什么」，一次就能带回
     * 几十条路径；`read_file` 与 `cat` 不算，定位之后的精读是正常动作，改一个小 bug 读四个文件
     * 不该被拦。
     *
     * 为什么必须拦而不是只提示：实测「查找这个项目的bug」那一轮 27 条工具结果、0 次 dispatch，
     * 模型在 thinking 里四次复述「every broad read-only sweep must start with one explorer call」
     * 之后仍然自己读了二十多步——提示词对它只是背景音，只有「不执行」才是它读得懂的信号。
     *
     * 只对「能派子代理」的 agent 生效：子代理的工具表里没有 `dispatch_subagent`，对它拦只会
     * 给出一个做不到的指令（见 [canDelegate]）。
     *
     * @param scans 本轮已经自行扫描的次数（被拦下的不计数，闸门之后保持关闭直到解禁）。
     * @param released 分工已经建立（派过子代理——成功或因步数耗尽未完成都算、写下了计划，
     *   或已经动过文件）：随后的扫描是执行，不是侦察。
     * @return 更新后的本轮扫描次数
     */
    private fun enforceScanGate(
        toolCalls: List<ToolCall>,
        pending: MutableList<Int>,
        results: Array<ToolResult?>,
        scans: Int,
        released: Boolean,
    ): Int {
        if (released || !canDelegate) return scans
        var count = scans
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val index = iterator.next()
            if (!isScanCall(toolCalls[index])) continue
            if (count < SCAN_GATE_AFTER) {
                count++
                continue
            }
            iterator.remove()
            // noNewInfo：这是回执不是观察。它既不算「本轮有收获」，也不该进输出指纹的重复计数
            // （回执文案每步都一样，不声明就会被当成「同一份输出出现三次」直接判死循环）。
            results[index] = ToolResult(false, SCAN_GATE_NOTE, noNewInfo = true)
        }
        return count
    }

    /**
     * 这条调用是不是一次「自己扫仓库」。
     *
     * 必须连 shell 一起算：`grep -rn` / `find .` / `git log --stat` 与 `search_code` 是同一个动作，
     * 只认工具名等于给闸门留了一道后门——实测模型会用 run_command 接着扫。
     */
    private fun isScanCall(call: ToolCall): Boolean =
        call.name in SCAN_TOOLS || isShellScan(call) || isGitInfoScan(call)

    /**
     * `git_info` 是不是一次「自己扫仓库」。
     *
     * 与 shell 里的 `git` 是同一个动作：只认 [SHELL_TOOL] 等于给闸门留了一道后门——
     * 模型只要改用这个专用工具，`git status` / `git log` 就能无限次执行（实测就是这样绕过去的）。
     * action=diff 且给了 path 时读的是指定文件，与 `read_file` 同类，不算。
     */
    private fun isGitInfoScan(call: ToolCall): Boolean {
        if (call.name != GIT_INFO_TOOL) return false
        val action = argString(call.arguments, "action")?.trim()?.lowercase().orEmpty()
        val path = argString(call.arguments, "path")?.trim().orEmpty()
        return when (action.ifBlank { "status" }) {
            "diff" -> path.isEmpty()
            "status", "log" -> true
// branch 只回一行当前分支，扫不到仓库内容。
            else -> false
        }
    }

    /**
     * 这条调用能不能和同一批的其它调用并发执行。
     *
     * 默认沿用 [PARALLEL_SAFE_TOOLS]（只读 + 彼此无副作用）。`run_command` 是唯一的例外：
     * 它既能跑 `ls` 也能跑 `gradle build`，所以身份不能由工具名决定，只能逐条问宿主判据
     * （[readOnlyCommandGuard]）。判据缺失或返回拒绝原因时一律当作非只读，退回串行。
     */
    private fun isParallelSafe(call: ToolCall): Boolean {
        if (call.name != RUN_COMMAND_TOOL) return call.name in PARALLEL_SAFE_TOOLS
        val guard = readOnlyCommandGuard ?: return false
        val command = argString(call.arguments, COMMAND_ARG)?.trim().orEmpty()
        if (command.isEmpty()) return false
        return runCatching { guard(command) }.getOrNull() == null
    }

    /**
     * `run_command` 里的命令是否也属于「按范围取内容」的只读侦察。
     *
     * 只认第一个词（`git` 再看子命令）：构建、测试、启服务一律不认——拦下 `./gradlew test`
     * 等于把验证环节一起掐掉，而验证不是侦察。认不准时不算，宁可漏计一次也不误伤正常命令。
     *
     * 带 shell 语法的命令也不算：`run_command` 直接以 argv 执行、不经过 shell，这类命令本就
     * 必然失败，再给它一句「被闸门拦下」只会把真因藏起来。
     */
    private fun isShellScan(call: ToolCall): Boolean {
        if (call.name != SHELL_TOOL) return false
        val command = argString(call.arguments, "command")?.trim().orEmpty()
        if (command.isEmpty() || SHELL_SYNTAX_MARKERS.any { it in command }) return false
        val tokens = command.split(WHITESPACE).filter { it.isNotEmpty() }
        val head = tokens.firstOrNull()?.substringAfterLast('/')?.substringAfterLast('\\')?.lowercase()
            ?: return false
        return when (head) {
            "git" -> {
                val subcommand = gitSubcommand(tokens)
                subcommand in GIT_SCAN_SUBCOMMANDS && !isPathScopedGit(tokens, subcommand)
            }
            else -> head in SHELL_SCAN_COMMANDS
        }
    }

    /**
     * `git diff -- 某个文件`：读的是指定文件，和 `read_file` 同类，不该计入扫描。
     *
     * 不带 `--` 时（`git diff HEAD~3`）仍然是整个仓库的差异，照常计数。
     * 改完文件后看自己的 diff 是验证动作，拦下只会让改动失去复查。
     */
    private fun isPathScopedGit(tokens: List<String>, subcommand: String): Boolean {
        if (subcommand !in GIT_PATH_SCOPED_SUBCOMMANDS) return false
        val separator = tokens.indexOf("--")
        return separator in 0 until tokens.lastIndex
    }

    /**
     * `git` 后面真正执行的那条子命令。
     *
     * 要先跳过带值的开关，否则 `git -C src log` 会被判成「子命令是 src」，白白漏计一次。
     */
    private fun gitSubcommand(tokens: List<String>): String {
        var index = 1
        while (index < tokens.size) {
            val token = tokens[index]
            if (!token.startsWith("-")) return token.lowercase()
            index += if (token in GIT_VALUE_FLAGS) 2 else 1
        }
        return ""
    }

    /**
     * 这一步会不会改工作区。
     *
     * 用 [PROGRESS_TOOLS] 而不是「不在 [READ_ONLY_TOOLS] 里」：`run_command` / `run_tests`
     * 在计划待确认阶段还要能跑（验证前提、看编译错误），它们不在白名单里，但并不改文件。
     * `memory_write` 不碰工作区，且与计划审批无关：拦下来只会让模型把该记的结论丢掉。
     */
    private fun writesWorkspace(call: ToolCall): Boolean =
        delegatesWrites(call) || (call.name in PROGRESS_TOOLS && call.name != MEMORY_TOOL)

    /**
     * 推进编排状态：新计划出来了没有、用户确认了没有、探索的结论用掉了没有。
     *
     * 只看成功的结果：`todo_write` 参数不合法时计划并没有落地，把它当成「已出新计划」
     * 会让闸门永久停在待确认。
     */
    private fun advanceOrchestration(
        toolCalls: List<ToolCall>,
        results: Array<ToolResult?>,
    ) {
        var plan: PlanSummary? = null
        var explored = false
        toolCalls.forEachIndexed { index, call ->
            val result = results[index] ?: return@forEachIndexed
            if (!result.ok) return@forEachIndexed
            when {
                call.name == PLAN_TOOL -> plan = planSummaryOf(call.arguments)
                isExplorerDispatch(call) -> explored = true
            }
        }
        // 先记探索、再看计划：同一批里既有探索又有计划时，那份计划是在探索结果之前写下的，
        // 不算「据此重新规划」；不过它紧接着会把状态置成待确认，仍然拦得住抢跑。
        if (explored && planApproval != PlanApproval.APPROVED) exploredSincePlan = true
        val summary = plan
        if (summary == null) {
            // 只探索、没写计划：这个标记单独就能让审批闸门拦下 executor，同样要落盘。
            if (explored) publishPlan()
            return
        }
        exploredSincePlan = false
        if (summary.finished) {
            // 计划全部勾完（或清空）＝这项任务收尾：下一个任务重新走「探索 → 计划 → 确认」。
            planApproval = PlanApproval.NONE
            plannedItemCount = 0
            lastPlanBody = ""
            planItems = ""
            planReapprovalRewritten = false
        } else if (needsReapproval(summary)) {
            // 条目变多，或换成了另一片地（见 [planRewritten]）：用户确认的是具体内容。
            // 只勾状态、只润色措辞不触发——那属于同一份已确认计划内的推进，否则每执行一步都要问一次。
            // 正文与上一份不同 = 这次是重写版：事件与确认卡都要说清楚。
            // 第一份计划没有「上一份」可言（lastPlanBody 为空），那是初次确认，不是重写。
            planReapprovalRewritten = lastPlanBody.isNotEmpty() && summary.body != lastPlanBody
            planApproval = if (selfApproving(summary)) PlanApproval.APPROVED else PlanApproval.PENDING
            plannedItemCount = summary.count
            lastPlanBody = summary.body
            planItems = summary.raw
        } else {
            planReapprovalRewritten = false
            plannedItemCount = summary.count
            planItems = summary.raw
        }
        // 勾进度也算状态变化：[planItems] 就是 step 进度，重启后要能接着往下走。
        publishPlan()
    }

    /**
     * 从快照恢复编排状态。
     *
     * [plannedItemCount] 取当前计划的条目数：它原本表示「见过的最多条目数」，
     * 而峰值没有落盘。偏小只会让下一份计划更容易被判成「新计划」，也就是多确认一次；
     * 反过来偏大则会放过真正的抢跑——恢复只能往「多问」的方向错。
     */
    private fun restore(snapshot: PlanSnapshot) {
        planItems = snapshot.items
        planApproval = snapshot.approval
        exploredSincePlan = snapshot.exploredSincePlan
        val summary = summaryOfItems(snapshot.items)
        plannedItemCount = summary.count
        lastPlanBody = summary.body
    }

    /**
     * 把当前状态交给调用方落盘。
     *
     * 吞掉异常：磁盘满、目录只读时也不能让一轮对话失败——宁可丢一次保存
     * （退化成「重启后多问一遍」），不能把用户的请求打成错误。
     */
    private fun publishPlan() {
        val snapshot = PlanSnapshot(planItems, planApproval, exploredSincePlan)
        runCatching { onPlanChanged(snapshot) }
    }

    /** 这次派发是不是只读探索（与工具同一口径：缺省 type 也算 explorer）。 */
    private fun isExplorerDispatch(call: ToolCall): Boolean =
        call.name == DISPATCH_SUBAGENT_TOOL &&
            SubAgentType.resolve(argString(call.arguments, "type")) == SubAgentType.EXPLORER

    /** 一份计划的摘要。 */
    private data class PlanSummary(
        val count: Int,
        val finished: Boolean,
        /** 去掉状态标记后的正文，用来判断「计划是不是被改写了」。 */
        val body: String,
        /** 原始 items：落盘与恢复都靠它，进度就在标记里。 */
        val raw: String,
    )

    /**
     * `todo_write` 参数 → 计划摘要。
     *
     * 参数解不出就按空计划处理：拿不到计划就不设闸，宁可放过也不误拦。
     */
    private fun planSummaryOf(argumentsJson: String): PlanSummary = runCatching {
        summaryOfItems(
            JsonParser.parseString(argumentsJson)
                .asJsonObject.get("items")
                ?.asString
                .orEmpty(),
        )
    }.getOrDefault(EMPTY_PLAN)

    /**
     * 计划原文 → 计划摘要。
     *
     * 条目数只看行数；[PlanSummary.finished] 只看行首状态标记（全部完成/取消或清空）。
     * 恢复时走这里：磁盘上只有原文，没有派生值。
     *
     * 解析交给 [PlanText]：这套标记的认法只在一个地方，界面、编排器、这里不会各认一套。
     */
    private fun summaryOfItems(items: String): PlanSummary = PlanSummary(
        count = PlanText.countOf(items),
        finished = PlanText.isFinished(items),
        body = PlanText.bodyOf(items),
        raw = items,
    )

    /**
     * 计划还没走完：还有条目停在 `[ ]` / `[~]`。
     *
     * 只看 [PlanSummary.finished] 不够——空计划也被判成「全部完成」（空集的 `all{}` 恒为真），
     * 而本轮根本没写过计划时那个判据毫无意义。所以先要求计划非空。
     *
     * 不含重写与确认状态：那份判断属于审批闸门，这里只回答「还有没有活没干完」。
     */
    private fun unfinishedPlan(): Boolean =
        planItems.isNotEmpty() && !summaryOfItems(planItems).finished

    /**
     * 这份计划要不要重新让用户确认。
     *
     * 两种变化算：条目变多（范围扩大），或者换成了另一片地（[planRewritten]）。
     */
    private fun needsReapproval(summary: PlanSummary): Boolean =
        summary.count > plannedItemCount || planRewritten(summary)

    /**
     * 这份计划能不能自己放行，不进待确认。
     *
     * 只豁免「一件事」：单条计划＝用户发起请求时已经表达了意图，再为「修一行 NPE」让他点一次确认，
     * 是把审批变成仪式——实测模型为了显示进度而写 `todo_write`，于是小改动也触发确认卡，
     * 它在思考里把这条链叫作 "a loop trap"。
     *
     * 破坏性动作不豁免（[DESTRUCTIVE_PLAN]）：删除、清空、重置正是用户最想看一眼的那类改动，
     * 而且模型可以把任何大改动塞进一条里，豁免它等于给一条后门。
     *
     * 已经有过计划时也不豁免：那是把已确认的一件事换成另一件（`UserService` → `OrderService`），
     * 即使都只有一条，改的也已经不是用户点头的那片地。
     */
    private fun selfApproving(summary: PlanSummary): Boolean =
        summary.count == 1 &&
            plannedItemCount == 0 &&
            !DESTRUCTIVE_PLAN.containsMatchIn(summary.body)

    /**
     * 计划是不是「换成了另一份」，而不只是措辞变了。
     *
     * 为什么不逐字比对正文：实测模型会把条目写得更具体（添一句「（编译通过）」）、
     * 或把合并过的条目再精简一遍，逐字比对每次都判「用户确认的内容变了」，
     * 于是每改一次措辞就重新要一轮确认。模型在后面的思考里明说「This is a loop trap」，
     * 随后干脆不再更新计划，界面上的进度卡停在 2/5 直到收尾。
     *
     * 真正要拦的是「换一片地动手」：新计划里出现了已确认计划从未提过的类名 / 文件 / 命令
     * （[planIdentifiers]），那才是拿用户没看过的范围去改文件。
     * 两份计划都没有任何标识（纯中文条目）时无从比较，退回逐字比对——错也只错在「多问一次」。
     */
    private fun planRewritten(summary: PlanSummary): Boolean {
        if (summary.body == lastPlanBody) return false
        val approved = planIdentifiers(lastPlanBody)
        val current = planIdentifiers(summary.body)
        if (approved.isEmpty() && current.isEmpty()) return true
        return current.any { it !in approved }
    }

    /**
     * 计划条目里的「代码标识」：类名、方法名、文件名与命令。
     *
     * 只认 ASCII 标识符：中文是散文，「写得更具体」与「换成另一件事」在字面上分不开，
     * 而真正决定「动了哪里」的永远是这些标识（`UserRealNameServiceImpl`、`mvn compile`）。
     * 长度不足 [PLAN_IDENTIFIER_MIN] 的词（`a`、`ok`）不收：它们只是条目里的编号与语气词。
     */
    private fun planIdentifiers(body: String): Set<String> =
        PLAN_IDENTIFIER.findAll(body)
            .map { it.value.lowercase() }
            .filter { it.length >= PLAN_IDENTIFIER_MIN }
            .toSet()

    private fun runTool(call: ToolCall): ToolResult {
        // 工具一跑可能就是几分钟（测试、构建、子代理派发）：动手前先看是否已取消，
        // 否则用户点完停止还要等这一整段跑完。
        checkCanceled()
        // 只读 shell 是一条单独的口子：工具名在，但每条命令都要过派发方的只读守卫，
        // 所以这里只决定「能不能进工具」，不负责判断命令本身。
        val readOnlyShellCall = readOnlyShell && call.name == RUN_COMMAND_TOOL
        // 简单任务这一轮没有授予派发：声明里已经拿掉了，这里再兜一次——
        // 历史里可能残留上一轮的派发调用（工具结果已落库），模型会拿去「再试一次」。
        if (call.name == DISPATCH_SUBAGENT_TOOL && dispatchPolicy == DispatchPolicy.FORBIDDEN) {
            return ToolResult(false, DISPATCH_WITHHELD_NOTE)
        }
        if (readOnlyTools && call.name !in READ_ONLY_TOOLS && !readOnlyShellCall) {
            return ToolResult(
                false,
                "当前是 Chat 模式（只读），不允许调用 ${call.name}。请切换到 Craft 模式再执行修改。",
            )
        }
        // 白名单里的工具每次都真正执行：文件内容会变、计划每轮都要落一次，缓存结果会变成幻觉。
        // 构建/测试类命令同理（见 [UNCACHEABLE_TOOLS]）：它们不改文件，但结果取决于「改完之后」的代码。
        if (call.name in READ_ONLY_TOOLS || call.name in UNCACHEABLE_TOOLS) return executeTool(call)

        val key = call.name + '\u0000' + call.arguments
        synchronized(executedWrites) {
            executedWrites[key]?.let { cached ->
                return ToolResult(
                    cached.ok,
                    // 结果本身同样封顶：缓存命中时再灌一次大文本，等于把同一段内容付两遍 token。
                    capToolContent(call, cached.content) +
                        "\n\n（此前已执行过，本次复用结果，未重复执行；如需重跑请调整参数。）",
                )
            }
        }
        val result = executeTool(call)
        // 只记住成功的写操作：失败重试必须真正落盘，否则模型会被永远卡在同一步。
        if (result.ok) synchronized(executedWrites) { executedWrites[key] = result }
        return result
    }

    /** 结果指纹：抹掉数字与空白，只保留结构；时间戳、端口、pid、计数因此不影响判重。 */
    private fun normalizeFingerprint(text: String): String =
        text.replace(DIGITS, "#").replace(WHITESPACE, " ").trim().take(FINGERPRINT_CHARS)

    /**
     * 结论已经出来时，这一步还该不该执行。
     *
     * 返回 null = 照常执行；返回文本 = 用它代替执行结果。
     *
     * 为什么需要：`project_dependencies` 零命中已经把「项目模型没同步」这个结论给死了，
     * 但模型会继续读 .iml、`ls ~/.m2`、换个过滤词再查一次——实测同一件事被验了七遍，
     * 占用了一半以上的工具输出。证据已足够时，再多取一份只是把同一段内容买两遍。
     *
     * 回执刻意不贴结论原文：它就在上面那条 tool 消息里，复述一遍是同一份证据付两次 token，
     * 还会给模型「再看一眼」的机会。这里只说「别重复了」和「接下来干什么」。
     */
    private fun replyAfterConclusion(call: ToolCall): String? {
        if (!isDependencyProbing(call)) return null
        return "这一步不必执行：$DEPENDENCY_TOOL 已经就这件事给出结论（见上文它的输出），" +
            "同类取证不会改变答案。请直接回答或动手改；需要用户在 IDE 里操作（如重新导入 Maven/Gradle）就说清；" +
            "不要再读 .iml、pom.xml、build.gradle，不要去 ~/.m2 找 jar，也不要换过滤词再查。" +
            "（确实要改构建脚本就直接用 apply_edit，不必先整份读它。）" +
            "例外：用户已重新导入项目模型时，重新调用一次 $DEPENDENCY_TOOL 才有意义。"
    }

    /**
     * 是否属于「查依赖到底在不在 classpath 里」的取证。
     *
     * 只收这一类动作，不整类拦掉 read_file / run_command：它们还能做别的事，
     * 一律拦会把正常排查一起掐死。
     */
    private fun isDependencyProbing(call: ToolCall): Boolean {
        if (call.name == DEPENDENCY_TOOL) return true
        val arguments = call.arguments.lowercase()
        return when (call.name) {
            "read_file", "search_code", "glob_files", "list_directory", "run_command" ->
                DEPENDENCY_PROBE_MARKERS.any { it in arguments } || isBulkBuildScriptRead(call, arguments)
            else -> false
        }
    }

    /**
     * 是否在「整份读构建脚本」。
     *
     * `project_dependencies` 在 classpath 为空时已经把构建脚本里匹配到的声明附在结果末尾，
     * 所以再整份读一遍 pom/build.gradle 是同一份证据的第二份拷贝（实测多付了 4.3k 字符）。
     * 但带 `range`/`pattern` 的读、或在构建脚本里按关键字搜，问的是另一段具体内容
     * （常见于准备改动它），这类放行——否则会把「改依赖」这类正常任务一起掐死。
     */
    private fun isBulkBuildScriptRead(call: ToolCall, arguments: String): Boolean =
        call.name == "read_file" &&
            BUILD_SCRIPT_MARKERS.any { it in arguments } &&
            argString(call.arguments, "range") == null &&
            argString(call.arguments, "pattern") == null

    /**
     * 是否属于「用编译/跑测试来证明代码没问题」的自证动作。
     *
     * 只用于在结论刚出时补提醒，不拦执行：改动后确实该跑一遍。
     */
    private fun isBuildSelfCheck(call: ToolCall): Boolean {
        if (call.name == "run_tests") return true
        if (call.name != "run_command") return false
        val command = call.arguments.lowercase()
        return BUILD_COMMAND_MARKERS.any { it in command }
    }

    /**
     * 「同一件事」的判定键：同工具 + 同目标，忽略范围、开关这些细节。
     *
     * 实测有两种重复绕过了逐字节判重：
     * - `read_file` 分两次读同一个文件（同一份 `.iml` 两次共 20k 字符），行范围不同；
     * - `run_command` 把 `mvn -o -q compile` 换成 `mvn -q compile` 重跑，参数不同、结论相同。
     *
     * `read_file` 的目标 = 路径 + 行段，**不把 pattern 算进去**：整份读与「关键字在不在」
     * 是同一行段的同一份证据，只是取的切面不同。实测把它们当成两个目标后，
     * 同一份 89 行的配置类被读了三次仍判为「没重复」，第三次还把零命中当成了新发现。
     * 行段必须算进去：大文件分段精读（1-400 / 401-800 …）是正常动作，只按路径判重时
     * 第 5 段就撞上停滞判定、整轮被强制收尾（实测一次 1969 行的文件读 5 段即如此）。
     * 同一行段重复读仍会命中；内容一字不差时还有输出指纹兜底。
     * `search_code`、`glob_files` 的查询词本身就是不同的问题，不计入同一目标。
     */
    private fun targetKeyOf(call: ToolCall): String? = when (call.name) {
        // 行段归一化：`120-180` 与 `120-180` 同键，`120-` 与 `120-180` 不同键——
        // 后者确实问的是不同范围，不算同一份证据。
        "read_file" -> {
            val path = argString(call.arguments, "path")?.trim()?.replace('\\', '/')?.takeIf { it.isNotEmpty() }
            val range = argString(call.arguments, "range")?.trim().orEmpty()
            path?.let { call.name + '\u0001' + it + '\u0001' + range }
        }
        "read_image", "read_diagnostics", "file_outline" -> {
            val path = argString(call.arguments, "path")?.trim()?.replace('\\', '/')?.takeIf { it.isNotEmpty() }
            path?.let { call.name + '\u0001' + it }
        }
        "run_tests" -> {
            // 全量与单类是两个目标；但同一个 target 连跑三遍必然是绕圈。
            val target = argString(call.arguments, "target")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            call.name + '\u0001' + (target ?: TARGET_ALL)
        }
        "run_command" -> commandTargetOf(call.arguments)?.let { call.name + '\u0001' + it }
        else -> null
    }

    /**
     * 命令的「目标签名」：去掉开关、抹掉数字后的 argv。
     *
     * `mvn -o -q compile` 与 `mvn -q compile` 因此归为同一条命令；
     * 全是开关（没有子命令）时返回 null，不参与判重。
     */
    private fun commandTargetOf(argumentsJson: String): String? {
        val command = argString(argumentsJson, "command")?.trim().orEmpty()
        if (command.isEmpty()) return null
        val targets = command.split(WHITESPACE).filter { it.isNotEmpty() && !it.startsWith("-") }
        if (targets.isEmpty()) return null
        return targets.joinToString(" ") { it.replace(DIGITS, "#") }
    }

    /** 从工具参数 JSON 里取一个字符串字段；取不到返回 null。 */
    private fun argString(argumentsJson: String, key: String): String? = runCatching {
        JsonParser.parseString(argumentsJson).asJsonObject.get(key)?.asString
    }.getOrNull()

    /**
     * 工具调用的一句话标签：工具名 + 它的目标（路径 / 查询词 / 命令）。
     *
     * 只用于收尾兜底结论：把「看过了什么」压成一行，不贴任何结果正文——
     * 这份文本会作为本轮回答留在历史里，多一个字都要在后面每一轮重付一次 token。
     */
    private fun callLabel(call: ToolCall): String {
        val target = LABEL_KEYS.firstNotNullOfOrNull { key ->
            argString(call.arguments, key)?.trim()?.takeIf { it.isNotEmpty() }
        } ?: return call.name
        return call.name + ' ' + target.lineSequence().first().trim().take(LABEL_CHARS)
    }

    /**
     * 收尾轮没有正文时的兜底结论。
     *
     * 为什么必须补：子代理的成败取决于 `answer` 是否为空（见 `ExplorerSubAgent.report`），
     * 而收尾轮一旦只回了思考，前面十几步读过的文件、跑过的命令就随上下文一起丢掉，
     * 编排器拿到的只有「没有给出结论」——连「看过哪里」都问不出来。
     * 这里只交回「执行过哪些工具、目标是什么」，不伪造结论，也不占多少 token。
     */
    private fun wrapUpAnswer(steps: Int, reason: String, labels: List<String>): String = buildString {
        append("（框架补写：第 ").append(steps).append(" 步判定结束（").append(reason)
        append("），模型在收尾轮没有给出正文。）")
        if (labels.isEmpty()) {
            append("\n本轮没有完成任何工具调用，没有可交回的线索。")
            return@buildString
        }
        append("\n已执行的工具调用（").append(labels.size).append(" 次，按首次出现顺序）：")
        labels.forEach { append("\n- ").append(it) }
        append("\n以上是本次取证到的范围。结论尚未整理：请基于这些线索收尾，或把范围拆小后重新发起。")
    }

    /**
     * 单条工具结果进上下文前的最后一道闸门。
     *
     * 各工具已按用途自行裁剪，这里只兜「意外超大」的结果：超出上限时保留头尾，
     * 中间内容写到临时文件，并在结果里给出路径——模型需要时再 read_file 精确取回，
     * 而不是让一段日志把上下文吃掉、逼着后面按整轮丢弃真实历史。
     */
    private fun capToolContent(call: ToolCall, content: String): String {
        val limit = toolResultLimit(call.name)
        if (content.length <= limit) return content
        val head = limit * 3 / 4
        val tail = limit - head
        val omitted = content.length - head - tail
        val spilled = spillOutput(call, content)
        return buildString(limit + 200) {
            append(content, 0, head)
            append("\n...[中间省略 $omitted 字符，")
            append(if (spilled != null) "完整输出已写入 $spilled，可用 read_file 查看" else "已截断")
            append("]...\n")
            append(content, content.length - tail, content.length)
        }
    }

    /** 把完整输出写到临时文件，返回路径；写入失败时返回 null（退化为纯截断）。 */
    private fun spillOutput(call: ToolCall, content: String): String? = runCatching {
        val dir = Path.of(System.getProperty("java.io.tmpdir"), "praxis-tool-output")
        Files.createDirectories(dir)
        // 文件名取内容指纹：同样的输出落到同一个文件，不会因重试堆出一堆临时文件。
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(content.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(12)
        val file = dir.resolve("${call.name}-$digest.log")
        if (!Files.exists(file)) Files.writeString(file, content)
        file.toString()
    }.getOrNull()

    companion object {
        /** 跨请求复用写操作结果的容量：一条补丁结果通常很大，不保留太多。 */
        private const val EXECUTED_WRITE_CACHE = 512

        /** 步数耗尽前的收尾提示，只追加到当次请求，不进入对话历史。 */
        private const val LAST_STEP_HINT =
            "本轮工具已关闭：这一轮的任何工具调用都不会执行。请直接输出最终回答；" +
                "还有没查完的部分就写「已确认 / 未确认 / 建议下一步怎么做」，不要再尝试检索或读文件。"

        /**
         * 到达软上限后的收敛提示：先回顾已有输出，再决定是否真的还需要工具。
         *
         * 剩余步数是一个可数信号：只说「很多步」时模型会按原节奏继续读（实测第 8 步收到提示后
         * 仍一路读到第 12 步），写清「还剩 N 步、用完只能写结论」它才开始收敛。
         * [remaining] 为 null（未设硬上限）时退回不带数字的说法。
         *
         * 必须单独给 `ask_user` 留一句口子：实测模型把「不要再调用工具」读成连提问都算，
         * 于是把「A 还是 B」写进正文末尾——界面上没有可点的选项，用户只能打字，
         * 而打字在界面上会被当成新一轮任务。ask_user 本来就结束本轮，不会多花一次请求。
         */
        private fun softStepHint(remaining: Int?, canDispatch: Boolean): String = buildString {
            append("已经执行了很多步工具调用")
            if (remaining != null) {
                append("，还剩 ").append(remaining).append(" 步可以调用工具（用完后只能写结论）")
            }
            append("。请先回顾已有输出：如果问题已经定位，请直接给出结论；")
            append("只有确实缺少关键信息时才继续调用工具，并避免重复之前执行过的命令。")
            append("需要用户拍板的事（范围、方案选择、确认计划）例外：仍要用 ask_user 提出并结束本轮，")
            append("不要写成正文末尾的一句话——正文里的问题没有可点的选项，用户只能打字，会被当成新一轮任务。")
            // 只有本轮真的授予了派发才提这件事：简单任务里工具表没有 dispatch_subagent，
            // 再劝它「先派一次」只会让它去调一个不存在的工具，白白丢掉一步。
            if (canDispatch) {
                append("若这一轮是从零开始的宽范围排查（找 bug、审计、摸陌生模块）且一次 explorer 都没派过，")
                append("收尾前先派一次：把已经看过的区域写进 task，让它在独立上下文里接着扫，")
                append("主对话的上下文留给结论。")
            }
        }

        /**
         * 「自己扫仓库」的判据：直接按范围取内容的工具。
         *
         * 不收 `read_file`：定位之后的精读是正常动作。shell 里的同类动作单独判（见 [isShellScan]），
         * 否则改个前缀就能绕过去。
         */
        private val SCAN_TOOLS = setOf("search_code", "list_directory", "glob_files", "find_symbol")

/** shell 工具名，与 `RunCommandTool` 的 `@ToolMeta(name)` 保持一致。 */
        private const val SHELL_TOOL = "run_command"

        /** `run_command` 的命令参数名：与工具声明一致（见 `SubAgentContext.COMMAND_ARG`）。 */
        private const val COMMAND_ARG = "command"
        /** `run_command` 的工作目录参数名：审批卡片要把「在哪儿执行」一起给用户看。 */
        private const val CWD_ARG = "cwd"
        /** git 工具名，与 `GitInfoTool` 的 `@ToolMeta(name)` 保持一致。 */
        private const val GIT_INFO_TOOL = "git_info"

        /**
         * shell 里「按范围取内容」的命令：与 [SCAN_TOOLS] 同义，只是换成命令行说法。
         *
         * 不收 `cat` / `head` / `tail` / `wc` / `sort`：它们读的是**指定文件**，与 `read_file` 同类，
         * 定位之后的精读不该被拦。
         */
        private val SHELL_SCAN_COMMANDS = setOf(
            "ls", "tree", "find", "fd", "locate", "grep", "egrep", "fgrep", "rg", "ag", "ack",
        )

        /** `git` 里只读的查看类子命令：看历史、看差异、找字符串，都是在摸仓库。 */
        private val GIT_SCAN_SUBCOMMANDS = setOf(
            "status", "log", "show", "diff", "grep", "ls-files", "ls-tree",
            "blame", "rev-parse", "branch", "remote", "tag", "shortlog", "describe",
        )

        /** `git` 里带值的开关：跳过它和后面那个词，才不会把 `git -C src log` 的 `src` 当成子命令。 */
        private val GIT_VALUE_FLAGS = setOf("-C", "-c", "--git-dir", "--work-tree")

        /** 能「只看指定文件」的 git 子命令：带 `-- <路径>` 时不算扫描（见 [isPathScopedGit]）。 */
        private val GIT_PATH_SCOPED_SUBCOMMANDS = setOf("diff", "show", "blame", "grep")

        /** 出现即判定「不是在摸仓库」的 shell 语法：`run_command` 不经过 shell，这类命令本就跑不起来。 */
        private val SHELL_SYNTAX_MARKERS = listOf("|", "&&", ";", ">", "<", "`", "$(", "\n")

        /** 本轮允许自行扫描的次数：第 4 次起不执行，要先派 explorer。 */
        private const val SCAN_GATE_AFTER = 3

        /** 扫描闸门的回执：说清为什么拦，以及下一步只有哪两条路。 */
        private const val SCAN_GATE_NOTE =
            "本轮不执行：主对话自行扫描已达 $SCAN_GATE_AFTER 次（含只读 shell 里的 grep / find / git 查看、" +
                "以及 git_info 的 status/log），宽范围排查要先派 explorer。" +
                "读进主对话的源码会一直留在上下文里——扫到二十个文件时，上下文里只剩源码、没有判断。" +
                "下一步只有两条：① dispatch_subagent（type=explorer，task=要查清什么，files=3~5 个具体入口文件），" +
                "一个入口都还没定位到、files 才退化成目录（并在 task 里说明原因）；" +
                "范围不确定就把范围写进 task，让报告指出还该看哪里；② 直接基于已有结果收尾。" +
                "计划一旦写下（todo_write）或 explorer 派出过（即使它没给出结论），这道闸门即刻解除，" +
                "之后照常读局部代码；`git diff -- 某个文件` 与 read_file 同类，一直不算扫描。"

        /**
         * 同批多路派发的回执：说清「为什么只跑了一路」与下一路该怎么接。
         *
         * 不写「派发是串行的」这种框架视角的理由：模型要的是「我接下来该干什么」。
         * 下一路的价值恰恰在于带上这一路的结论去缩小范围，所以回执直接把这件事说出来。
         */
        private const val DISPATCH_SERIAL_NOTE =
            "本轮已经派出一个子代理，这一路没有执行：同一步里只派一个，拿到它的结论再派下一个。" +
                "并行派出的几路彼此看不到对方的结论，只会把同一份「开机成本」（列目录、找入口、读入口文件）" +
                "重复付几遍，而墙钟时间照样相加。" +
                "下一步：读上一路报回来的结论，把它写进 context，再按它指出的缺口给出 3~5 个具体入口文件。"

        /**
         * 简单任务里模型仍要派发的回执。
         *
* 工具声明里仍保留它（前缀缓存要求整表稳定），真正的门禁在执行层（见 [enforceWithheldDispatchGate]）；
         * 这条回执专门堵「按历史原样重试」的口子：历史里留着上一轮的派发调用，模型会把它当成可选动作再试一次。
         */
        private const val DISPATCH_WITHHELD_NOTE =
            "本轮没有授予派发：这一问是单点范围（用户已把范围指到具体文件、类或行），" +
                "直接在主对话里读完并回答即可；确实需要跨模块取证时，先说明为什么必须扩大范围。"

        /**
         * 子代理到软上限后的收敛提示：与「执行层关闭扩范围工具」配套使用（见 [convergeAfterSoftSteps]）。
         *
         * 只劝不收工具时实测无效：它会把剩下的步数继续花在 search / find 上，到硬上限被截断，
         * 报告只剩半截。这一句告诉它「扩范围的手段已经没了」，免得把最后几步花在被拒的调用上。
         *
         * 工具声明仍留在请求里（前缀缓存要求整表逐字节稳定），真正不执行由 [enforceNarrowedGate] 保证。
         */
        private const val CONVERGE_HINT =
            "扩范围的工具已关闭（search / 目录 / glob / 符号 / shell 这一轮都不执行）：" +
                "不要再试着扩大范围，剩下的步数只能用来精读已经定位到的文件。" +
                "请在本轮按交付格式输出报告：已确认的写进正文，读不到的写「未能确认」。"

        /**
         * 收敛闸门执行后的回执：说明这条调用被拒的原因，以及剩下的步数该花在哪。
         *
         * 后半句直接用收敛提示本身：规划节点与 explorer 对「该交什么」的要求不同，
         * 回执里再写死「输出报告」会在同一轮给出两套相反的指令。
         */
        private fun convergeNote(name: String, hint: String?): String =
            "本轮不执行 $name：已达到软上限，扩范围的工具已关闭。\n" + (hint ?: CONVERGE_HINT)

        /** 派发之后主对话又亲自重读了子代理报过的文件：这一次派发的性价比很低。 */
        private const val DISPATCH_REREAD_HINT =
            "子代理已经读过并报告了这些文件，你又亲自读了一遍：同一份源码在上下文里存了两份。" +
                "接下来直接用它报告里的结论（路径与行号都在里面）；只有要修改文件时才需要读原文。"

        /** 只读文件工具名，与 `ReadFileTool` 的 `@ToolMeta(name)` 保持一致。 */
        private const val FILE_READ_TOOL = "read_file"

        /** `read_file` 的路径参数名。 */
        private const val FILE_PATH_ARG = "path"

        /** 子代理报告里的引用：交付格式固定成「反引号包住的 `路径:行号`」（见 `ExplorerSubAgent`）。 */
        private val REPORT_TOKEN = Regex("`([^`\\n]{3,200})`")

        /**
         * 子代理到软上限后不再放行的「扩范围」工具：收窄只针对这一类，精读照常。
         *
         * 收窄的是「找东西」而不是「看东西」：read_file / library_api / 诊断类工具必须留着，
         * 否则它连已经定位到的文件都读不完，只能交一份更空的报告。
         */
        private val EXPAND_TOOLS = setOf(
            "search_code", "list_directory", "glob_files", "find_symbol",
            "find_references", "call_hierarchy", "git_info", SHELL_TOOL,
        )

/** 死循环或硬上限后的收尾提示：这一轮只允许写结论。 */
        private const val FORCE_SUMMARY_HINT =
            "本轮必须结束：工具已关闭，任何调用都不会执行。请基于已有结果直接给出最终回答，" +
                "说明：已经确认的事实、仍未解决的问题、建议用户下一步怎么做。"

        /**
         * 计划还有条目没勾完，模型却交了正文：这一步先把它拽回来。
         *
         * 必须点明「不能收尾」与两个出口：只说「还有没做完的」时，模型常在下一步把同一段总结
         * 换个说法再说一遍（实测同一份「已确认 / 建议下一步」连写两轮），于是框架白付一次请求。
         * 也要堵住「在正文末尾问一句」那条路——那正是用户遇到「2/8 就结束」的那种收尾形态。
         */
        private const val UNFINISHED_PLAN_HINT =
            "这条计划里还有未勾完的条目，本轮不能当作任务结束：要么继续执行并把推进写回 `todo_write`，" +
                "要么用 `ask_user` 把剩下的选择交给用户。不要在正文末尾反问——正文里的问题没有可点的选项，" +
                "用户只能打字，会被当成新一轮任务。"
        /** 收尾兜底结论里的结束原因：与步数上限区分开，模型才知道这是被判定绕圈。 */
        private const val STALLED_REASON = "判定为无效循环，停止继续调用工具"

        /**
         * 四种停滞触发点各自的原因文案。
         *
         * 分开写而不是统一成「无效循环」：四种成因的处置完全不同——同参数重试要换方式，
         * 同目标重查要换范围，同输出重复是环境没变，整轮无收获多半是命令本身没信息。
         * 这段文案会原样显示给用户，含糊的一句话等于让用户自己猜。
         */
        private const val STALL_IDENTICAL_CALL = "同一条工具调用被原样重复了多次，结果始终没有变化"
        private const val STALL_SAME_TARGET = "同一个目标被反复取证（同一文件、同一命令换了参数重查）"
        private const val STALL_SAME_RESULT = "连续多步拿到的工具输出完全相同，说明环境没有变化"
        private const val STALL_NO_INFO = "连续多轮工具调用都没有带来任何新信息"

        /** 收尾兜底结论里保留的调用条数：再多就只是一份清单，不叫结论文。 */
        private const val MAX_EXECUTED_LABELS = 40

        /** 收尾兜底结论里单条标签的长度上限：命令可能很长，目标只留开头。 */
        private const val LABEL_CHARS = 120

        /**
         * 拼收尾标签时按顺序尝试的目标参数。
         *
         * 覆盖读文件、搜索、命令、符号、网络与记忆类工具的主要目标字段；
         * 全部取不到时只写工具名（如 `todo_write`），照样能说明「这一步干了什么类别的事」。
         */
        private val LABEL_KEYS = listOf(
            "path", "command", "query", "pattern", "target", "symbol", "url", "filter",
        )

        /** 同一份输出或整轮无收获时的提示：当前的尝试没有带来新信息。 */
        private const val NO_PROGRESS_HINT =
            "最近几步的工具调用没有带来任何新信息：输出要么为空，要么与之前完全相同。" +
                "请立即更换思路（换工具、缩小范围、先检查前提），或直接基于已有信息回答。" +
                "exit=0 已经说明命令成功，不要为了「看看输出」再用相近参数重跑。"

        /** 同一目标被反复取证时的提示：换范围、换开关重查拿不到新信息。 */
        private const val TARGET_REPEAT_HINT =
            "同一个目标已经查了多次（同一文件的不同行范围、同一条命令的不同开关）。" +
                "这样重复拿不到新信息：要么内容已经掌握，直接回答；要么该换目标了（换个文件、换个库），" +
                "或换用 search_code、file_outline、project_dependencies 这类一步到位的工具。"

        /** 第 N 次完全相同的调用开始跳过执行，直接回「结果同上」。 */
        private const val REPEAT_SKIP_AT = 3

        /** 第 N 次完全相同的调用判定为死循环，本轮结束后补一轮总结。 */
        private const val REPEAT_STOP_AT = 5

        /**
         * 工具给出结论后，结论短路只在这个步数窗口内生效。
         *
         * 取 3 而不是无限：窗口给「用户中途重新导入项目模型、需要再查一次」留出口——
         * 永久封死会让这个请求彻底查不到新结果；而取 1 实测偏短：结论往往与一批
         * 「再确认一下」的读取排在同一批，只拦紧接的一步时，后面照样把 pom / 测试 /
         * 配置文件读满（实测一个「有什么 bug」花了 17 次工具调用）。
         */
        private const val CONCLUSION_WINDOW = 3

        /** 结论刚出时跑编译/测试的提醒：构建工具通过与否与 IDE 索引无关。 */
        private const val SELF_CHECK_NOTE =
            "（提醒：这条结果不改变上文 project_dependencies 的结论——编译/测试走的是构建工具自己的依赖解析，" +
                "与 IDE 索引是否同步无关。改过代码需要验证就继续；只为自证「代码没 bug」则不必再跑其它全量命令。）"

        /** 识别构建/测试命令的关键词，用于给自证结果补提醒。 */
        private val BUILD_COMMAND_MARKERS = listOf(
            "mvn", "mvnw", "gradle", "javac", "go test", "npm test", "pnpm test", "yarn test",
            "pytest", "dotnet test",
        )

        /** 同一份结果指纹出现 N 次：先提示「没有新信息」。 */
        private const val RESULT_REPEAT_HINT_AT = 3

        /** 同一份结果指纹出现 N 次：判定死循环，强制收尾。 */
        private const val RESULT_REPEAT_STOP_AT = 5

        /** 连续 N 轮「没有任何一条结果带来新信息」：提示更换思路。 */
        private const val NO_INFO_HINT_AT = 2

        /** 连续 N 轮整轮无收获：判定死循环，强制收尾。 */
        private const val NO_INFO_STOP_AT = 3

        /** 同一目标第 N 次取证：提示换目标，别再换个行范围重查一遍。 */
        private const val TARGET_REPEAT_HINT_AT = 3

        /** 同一目标第 N 次取证：判定停滞，本轮结束后补一轮总结。 */
        private const val TARGET_REPEAT_STOP_AT = 5

        /** `run_tests` 不带 target 时的目标名：全量测试与单类测试是两个不同的目标。 */
        private const val TARGET_ALL = "all"

        /** 依赖清单工具名，与 `ProjectDependenciesTool` 的 `@ToolMeta(name)` 保持一致。 */
        private const val DEPENDENCY_TOOL = "project_dependencies"

        /**
         * 「查依赖在不在 classpath 里」的取证痕迹：命中任意一条即算同类取证。
         *
         * 这些正是实测里被反复执行的命令与文件（读 .iml、`ls ~/.m2`、`mvn dependency:tree`）。
         */
        private val DEPENDENCY_PROBE_MARKERS = listOf(
            "~/.m2", "/.m2", ".iml", "dependency:tree", "dependency:list", "jar tf", "unzip -l",
        )

        /**
         * 构建脚本文件名：只看「整份读」这类取证（见 [isBulkBuildScriptRead]）。
         *
         * 实测漏了这一类，`project_dependencies` 报零依赖后紧接的一步就是整份读 pom，
         * 而它要的那几条声明其实已经在工具输出里。
         */
        private val BUILD_SCRIPT_MARKERS = listOf(
            "pom.xml", "build.gradle", "settings.gradle", "gradle.properties",
        )

        /**
         * 单轮最多附带的图片张数。
         *
         * 图片不像文本，无法在进历史后裁剪（改了就是断路缓存），所以只能限制新增：
         * 每张约 800 token，且每一轮都随历史重发。与聊天框的未发送附件上限保持一致。
         */
        private const val MAX_IMAGES_PER_TURN = 4

        /** 指纹比对的最短长度：过短的输出（空白、`done`）不足以证明「没有新信息」。 */
        private const val MIN_FINGERPRINT_CHARS = 12

        /** 参与指纹比对的归一化字符数：只比开头，避免大日志逐字节比较。 */
        private const val FINGERPRINT_CHARS = 240

        /** 工具失败时塞进 answer 的最大长度，避免整段日志变成最终回答。 */
        private const val ANSWER_FAILURE_CHARS = 300

        /**
         * 单条结果进上下文的上限。
         *
         * 读文件/源码类保留细节；命令与测试类日志密度低；其余（列举、搜索、写入）更小。
         */
        private fun toolResultLimit(name: String): Int = when (name) {
            "read_file", "library_api", "fetch_url", "project_dependencies" -> 12_000
            "run_command", "run_tests" -> 8_000
            else -> 8_000
        }

        private val DIGITS = Regex("\\d+")
        private val WHITESPACE = Regex("\\s+")

        /** 计划工具名，与 `TodoWriteTool` 的 `@ToolMeta(name)` 保持一致。 */
        private const val PLAN_TOOL = "todo_write"

        /** 空计划：解析失败或 items 为空时的统一哨兵。 */
        private val EMPTY_PLAN = PlanSummary(0, false, "", "")

        /**
         * 计划里的 ASCII 标识符：类名、方法名、文件名、命令与英文关键字。
         *
         * 只用来回答「计划有没有换一片地」：中文措辞怎么变都撞不上它，
         * 而换了文件 / 类 / 命令则一定撞得上。
         */
        private val PLAN_IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_.-]{2,}")

        /** 标识符的最短长度：`a`、`ok` 这类编号与语气词不算「换了一片地」。 */
        private const val PLAN_IDENTIFIER_MIN = 3

        /**
         * 计划条目里的破坏性动作：单条计划免确认时，见到这些词照旧要用户点头（见 [selfApproving]）。
         *
         * 只收「会丢掉东西」的动词（删除类、重置类）。`改`、`覆盖` 这类太常见，收进来等于取消豁免。
         * 英文分支用词边界：`rm` 作为子串会在 `form`、`perform` 里误命中。
         */
        private val DESTRUCTIVE_PLAN = Regex(
            "删除|删掉|删去|清除|清空|重置|移除|销毁|回滚|" +
                "\\b(?:delete|remove|drop|reset|revert|truncate|wipe|purge|uninstall|rmdir|rm|kill)\\b",
            RegexOption.IGNORE_CASE,
        )

        /** 长期记忆工具名，与 `MemoryWriteTool` 的 `@ToolMeta(name)` 保持一致。 */
        private const val MEMORY_TOOL = "memory_write"

        /** 计划刚写出、用户还没回应时，写操作的统一回执。 */
        private const val APPROVAL_PENDING_NOTE =
            "计划刚写出，用户还没有确认。先用 ask_user 把这份计划交给用户确认" +
                "（问题如「按这个计划执行吗？」，选项「开始执行|先调整计划」），用户回应后才能动手。"

        /** 提问工具名，与 `AskUserTool` 的 `@ToolMeta(name)` 保持一致。 */
        private const val ASK_USER_TOOL = "ask_user"

        /**
         * 兜底确认卡片的内容：与 [APPROVAL_PENDING_NOTE] 里要求模型说的那一套逐字一致。
         *
         * 文案固定在这里而不是让模型再生成一次：模型的确认句句式每次不同，
         * 而这两个选项是闸门的语义（点头 = 解锁写操作），不能随措辞漂移。
         */
        private const val APPROVAL_QUESTION = "按这个计划执行吗？"

        /**
         * 重写版的确认问法。
         *
         * 用词与 [AgentStreamEvent.PlanStateChanged.rewritten] 对齐：界面把那张计划卡标成
         * 「已重写」时，确认卡也要说「新计划」，两处指向同一件事。
         */
        private const val APPROVAL_QUESTION_REWRITTEN = "计划已重写，按这份新计划执行吗？"

        private const val APPROVAL_OPTIONS = "开始执行|先调整计划"

        /**
         * 兜底确认卡片的调用 id。
         *
         * 固定值而不是随机：它从不进历史，也不需要与模型的 tool_call 配对；
         * 会话里每轮重新出现同一个 id，界面按「本次请求内的 callId」配对即可。
         */
        private const val APPROVAL_CALL_ID = "plan-approval"

        /**
         * 兜底确认卡片的参数：与 `AskUserTool` 收到的 JSON 同形（question + options）。
         *
         * 不带 `recommended`：推荐徽标只表示「模型认为哪一项更优」，而这张卡是框架在模型
         * 没开口时补的，替它表态只会给用户一个没有依据的偏向；选项本身已经说明了两个方向。
         */
        private fun approvalArguments(rewritten: Boolean = false): String =
            """{"question":"${if (rewritten) APPROVAL_QUESTION_REWRITTEN else APPROVAL_QUESTION}",""" +
                """"options":"$APPROVAL_OPTIONS"}"""

/**
         * 兜底确认卡片的工具结果正文。
         *
         * 卡片本身只用参数渲染，这段是「复制卡片」与历史回看时能看懂的那个版本，
         * 因此与 ask_user 的真实输出排成同一个形状（一句问题 + 编号选项 + 回复方式）。
         */
        private fun approvalPrompt(rewritten: Boolean = false): String =
            numberedPrompt(
                if (rewritten) APPROVAL_QUESTION_REWRITTEN else APPROVAL_QUESTION,
                APPROVAL_OPTIONS,
            )

        /**
         * 「计划还没走完」卡片的调用 id：与确认卡片分开，界面上是两张语义不同的卡。
         *
         * 同 [APPROVAL_CALL_ID] 一样固定：它不进历史，也不需要与模型的 tool_call 配对。
         * 界面靠这个 id 认出「继续执行」的回答——它不是新任务，而是同一份计划的续做
         * （见 `ChatTurns.runTurn` / `InputGuard.noteForPlanResume`）。
         */
        const val RESUME_CALL_ID = "plan-resume"

        /** 「计划还没走完」卡片的问题与选项。 */
        private const val RESUME_QUESTION = "这份计划的步骤还没走完，继续吗？"
        /** 续做选项：界面据此区分「继续执行」与「先停一下」，别在两处各写一份中文。 */
        const val RESUME_OPTION = "继续执行"
        private const val RESUME_OPTIONS = "$RESUME_OPTION|先停一下"

        /**
         * 「计划还没走完」卡片的参数：与 `AskUserTool` 收到的 JSON 同形（不带推荐项）。
         *
         * 与 [approvalArguments] 同一口径：「继续执行 / 先停一下」是用户的决定，不是框架的偏好。
         */
        private fun resumeArguments(): String =
            """{"question":"$RESUME_QUESTION","options":"$RESUME_OPTIONS"}"""

        /** 「计划还没走完」卡片的工具结果正文：与 [approvalPrompt] 同一形状。 */
        private fun resumePrompt(): String =
            numberedPrompt(RESUME_QUESTION, RESUME_OPTIONS)

        /** 把「一句问题 + 用 `|` 分隔的选项」排成与 `ask_user` 输出一致的三段。 */
        private fun numberedPrompt(question: String, options: String): String {
            val listed = options.split('|')
                .mapIndexed { index, option -> "${index + 1}) $option" }
                .joinToString("\n")
            return "$question\n\n$listed\n回复序号即可，也可以直接说你的想法。"
        }

        /** explorer 刚返回、还没有据此写计划时，写操作的统一回执。 */
        private const val EXPLORED_NOTE =
            "explorer 已经把现状查清，但还没有据此写计划。先用 todo_write 按探索结论写出分步计划，" +
                "再用 ask_user 让用户确认，确认后才能动手。"

        /** 探索结果后面的提醒：把「下一步是规划而不是开干」放在模型刚读完结论的位置。 */
        private const val EXPLORER_PLAN_NOTE =
            "（下一步：按这份结论用 todo_write 写出分步计划，再用 ask_user 让用户确认；确认之前不要改文件。）"

        /** 工具失败占位前缀：只用于识别并剔除，不进最终文案。 */
        private const val FAILURE_PREFIX = "工具执行失败: "

        /**
         * 结果取决于「跑的时候代码长什么样」的工具：一律不进 [executedWrites]。
         *
         * 判据不是「改不改文件」而是「结果稳不稳」：`mvn compile` 不改文件，
         * 但改完代码再跑，结果本来就该不同。实测模型第二次跑同一条命令，拿到的是逐字节相同的旧日志
         *（连「[已省略 54 行…]」都一样），据此宣布验证通过；直到第三次换了参数才真跑。
         */
        private val UNCACHEABLE_TOOLS = setOf(SHELL_TOOL, "run_tests")

        /**
         * 只读工具白名单：Chat（只读）模式下只有它们能执行，且结果不进 [executedWrites] 缓存。
         *
         * 判据是「不改动工作区」，而不是「完全不产生状态」：`todo_write` 只写计划、
         * `ask_user` 只问一句就结束本轮，两者都不碰文件，所以 Chat 模式下也应该可用
         * ——否则「先列计划、等用户确认」这条流程在只读模式里第一步就断了。
         * `dispatch_subagent` 同理：派发本身不动文件，能不能改由子代理类型与 dispatch 侧
         * 的 allowWrites 决定（Chat 模式只能派只读子代理）。
         */
        private val READ_ONLY_TOOLS = setOf(
            "read_file", "list_directory", "glob_files", "search_code",
            "find_symbol", "file_outline", "find_references", "read_diagnostics",
            "web_search", "fetch_url", "git_info", "library_api", "read_log",
            "read_image", "call_hierarchy", "list_tests", "list_run_configurations",
            "project_dependencies", "archive_inspect", "todo_write", "ask_user", DISPATCH_SUBAGENT_TOOL,
        )

        /**
         * 只要成功就一定改变了状态、因而永远算「有收获」的工具。
         *
         * 不回退成「不在 [READ_ONLY_TOOLS] 里就是写」：未知/自定义工具会被当成写而
         * 永远免检，空输出就再也届不到上限。也不收录 `run_command` / `run_tests`：
         * 它们完全可能「成功但零信息」（如 `mvn -q`），那正是要计数的形态。
         * 新增写类工具时记得加到这里。
         */
        private val PROGRESS_TOOLS = setOf(
            "apply_edit", "edit_lines", "write_file", "apply_patch",
            "delete_path", "move_path", "rename_symbol", "memory_write",
            "start_process", "send_input", "stop_process", "run_configuration",
        )

/**
         * 同一轮里可以并发执行、结果互不干扰的工具。
         * 同一轮里可以并发执行、结果互不干扰的工具。
         *
         * 与 [READ_ONLY_TOOLS] 分开：只读只是「不改文件」，不代表并发安全。
         * `todo_write` 整份覆盖计划，同一轮并发两次谁最后落地不确定；
         * `ask_user` 本就要结束本轮，并发没有意义。两者一律串行。
         * `dispatch_subagent` 也要串行：一个子代理自己要跑十几轮请求，
         * 并发派三个只会让总耗时、token 和改文件的碰撞概率一起翻倍。
         */
        private val PARALLEL_SAFE_TOOLS = READ_ONLY_TOOLS - setOf("todo_write", "ask_user", DISPATCH_SUBAGENT_TOOL)
    }
}