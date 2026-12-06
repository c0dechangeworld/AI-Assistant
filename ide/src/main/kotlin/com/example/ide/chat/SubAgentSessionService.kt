package com.example.ide.chat

import com.example.core.agent.AgentStreamEvent
import com.example.core.agent.subagent.SubAgentSession
import com.example.core.context.TokenCounter
import com.example.core.llm.LlmUsage
import com.example.core.message.Message
import com.example.core.message.Role
import com.example.core.session.SessionUsage
import com.example.core.session.StoredFileChange
import com.example.core.session.StoredMessage
import com.example.core.session.StoredUsage
import com.example.core.session.toStored
import com.example.core.tool.ToolFileChange
import com.example.ide.settings.LlmSettings
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 子代理会话的宿主服务：接住派发过程中的事件，落盘，并转发给打开着的窗口。
 *
 * 两条职责分开看：
 * - **接事件**：派发工具在子代理线程上回调（见 `SubAgentDispatcher`），这里统一记账；
 * - **落盘**：与主会话同一套记录口径（thinking/process_text/tool + assistant 历史），
 *   重启后窗口能完整恢复，也能据此重算上下文用量。
 *
 * 窗口是只读的：用户不与子代理对话，任务与前提全由编排器在派发时一次性下发。
 */
@Service(Service.Level.PROJECT)
class SubAgentSessionService(private val project: Project) : Disposable {

    /** 子代理窗口的刷新口；回调已经切到 EDT。 */
    interface Listener {
        fun onEvent(event: AgentStreamEvent)

        /** 一轮执行结束（含异常）；[error] 非空时窗口应显示一条错误提示。 */
        fun onFinished(error: String? = null)
    }

    private val store = SubAgentTranscriptStore(SubAgentTranscriptStore.baseDir(projectKey()))

    /** 活着的会话：派发结束后仍留着，用来算上下文估算、留住本轮上下文。 */
    private val live = ConcurrentHashMap<String, SubAgentSession>()

    private val listeners = ConcurrentHashMap<String, MutableList<Listener>>()

    /** 正在执行的会话 id；窗口据此显示「执行中」。 */
    private val running = ConcurrentHashMap.newKeySet<String>()

    /**
     * 父会话 → 最近一次子代理活动时刻（纳秒）。
     *
     * 子代理的事件走自己的会话，不进主对话的事件流：主流程的整轮看门狗
     * 在派发期间收不到任何事件，只能靠这份心跳区分「子代理在动」与「真的卡死」。
     * 按父会话记一份即可——同一条对话里派发是串行的，后一次派发覆盖前一次的时间戳。
     */
    private val dispatchActivity = ConcurrentHashMap<String, Long>()

    /** 父会话 → 正在跑的子代理数：看门狗据此决定要不要放宽兜底阈值。 */
    private val dispatchDepth = ConcurrentHashMap<String, Int>()

    /** 子代理会话 id → 它的父会话 id：收尾时按它把 [dispatchDepth] 减回去。 */
    private val dispatchParents = ConcurrentHashMap<String, String>()

    /**
     * 已经用气泡报过失败的子代理会话。
     *
     * 会话级失败在 [onDispatchClosed] 里报，主对话随后还会收到一条同一次失败的
     * [AgentStreamEvent.ToolExecuted] 回执：这里记下 id，回执那条不再弹第二次
     *（见 [notifyToolFailure]）。
     */
    private val failureNotified = ConcurrentHashMap.newKeySet<String>()

    /** 一轮执行的临时记账：输入了多少条、当前轮次、还没落盘的思考与过程文本。 */
    private val runs = ConcurrentHashMap<String, RunState>()

    /**
     * 整轮（一次请求到最终回复）的用量累加。
     *
     * 与主对话同一口径：回复底部 chip 报的是整轮消耗，而不是某一次模型调用——
     * 一轮里可能调了七八次模型，只报最后一次会显著少算。
     */
    private val turnUsage = ConcurrentHashMap<String, TurnUsage>()

    /**
     * 最近一次落盘的答案用量：窗口在 Complete 回调里直接取它上 chip。
     *
     * 不回读 jsonl：那份刚写下去、数据一样，而窗口回调在 EDT，能少一次文件读就少一次。
     */
    private val lastAnswerUsage = ConcurrentHashMap<String, StoredUsage>()

    /**
     * 最近一次落盘的用量快照（内存副本）。
     *
     * 窗口在事件回调里刷新进度环时读它：那份快照刚写过、数据一样，
     * 而回调在 EDT，能少一次文件读就少一次（见 [usage]）。
     */
    private val lastUsage = ConcurrentHashMap<String, SessionUsage>()

    private class RunState {
        /** 本轮请求发出前的历史条数：结束时要靠它算出新增的 assistant 消息。 */
        var inputCount = -1
        var round = 0
        val thinking = StringBuilder()
        val content = StringBuilder()
    }

    private class TurnUsage {
        /** 本轮第一次调用的时间点：耗时 chip 从这里算起（与主对话的 startAt 同义）。 */
        var startedAtNanos = System.nanoTime()
        var prompt = 0
        var completion = 0
        var cached = 0
        var cacheMiss = 0
        var cacheWrite = 0
        var reasoning = 0

        /** 服务端是否真的给过 usage：没给时 chip 只能标「估算值」。 */
        var seen = false

        /**
         * 本轮请求发出前的上下文估算。
         *
         * 进度环的估算侧与「实测 / 估算」偏差都靠它：它和实测值针对同一批内容，
         * 差值才是真实的估算误差（口径见 [com.example.core.context.ContextUsage]）。
         */
        var estimate = 0
    }

    fun meta(id: String): SubAgentTranscriptMeta? = store.meta(id)

    fun records(id: String): List<StoredMessage> = store.records(id)

    /**
     * 落盘的用量快照：窗口打开时先按它恢复，没有才按历史估算。
     *
     * 写过的值放一份在内存里：本轮的事件回调在 EDT 上，回读磁盘只会让进度环慢半拍。
     */
    fun usage(id: String): SessionUsage? = lastUsage[id]
        ?: runCatching { store.usage(id) }.getOrNull()?.also { lastUsage[id] = it }

    /**
     * 最近结束那一轮的答案用量：窗口在 Complete 回调里给回复底部上 chip。
     *
     * 与 [usage]（上下文用量环）分开：那个是「现在还剩多少预算」，这个是「这次回答花了多少」。
     */
    fun answerUsage(id: String): StoredUsage? = lastAnswerUsage[id]

    fun isRunning(id: String): Boolean = running.contains(id)

    /**
     * 当前上下文的本地估算：窗口打开时给用量环一个起点，不用等下一次请求。
     *
     * 与主对话同一口径（history + tools 的 tiktoken 估算）：活会话直接读内存里的历史，
     * 重启之后按落盘记录重建一遍。没有活会话时拿不到工具声明那份固定开销，
     * 那种情况下的估算会略小——它只是没实测值时的参考值，不值得为此重建一个 agent。
     * 读盘与分词都可能耗时，调用方不要放在 EDT 上。
     */
    fun estimateTokens(id: String): Int {
        val session = live[id]
        val history = session?.history() ?: rebuildHistory(store.records(id))
        if (history.isEmpty()) return 0
        val modelName = LlmSettings.getInstance().settings.getActiveModel().name
        return TokenCounter.estimate(history, modelName) + (session?.toolSchemaTokens() ?: 0)
    }

    fun attach(id: String, listener: Listener) {
        listeners.computeIfAbsent(id) { mutableListOf() }.let { list ->
            synchronized(list) { if (listener !in list) list += listener }
        }
    }

    fun detach(id: String, listener: Listener) {
        listeners[id]?.let { list -> synchronized(list) { list -= listener } }
    }

    /** 派发工具的事件口：第一轮（以及之后每一次由编排器触发的执行）都从这里进来。 */
    fun onDispatchEvent(
        parentSessionId: String?,
        parentReadOnly: Boolean,
        session: SubAgentSession,
        event: AgentStreamEvent,
    ) {
        val parent = parentSessionId.orEmpty()
        ensureSession(session, parent, parentReadOnly)
        // 每个事件都是「这条对话还在动」的证据：看门狗拿它续命，不会被正常的
        // 十几轮探索误判成卡死（见主对话的整轮 watchdog）。
        attachActivity(parent, session)
        handleEvent(session, event)
    }

    /** 把会话挂到父对话的派发账上：心跳、深度计数（收尾时由 [onDispatchClosed] 减回去）。 */
    private fun attachActivity(parent: String, session: SubAgentSession) {
        dispatchActivity[parent] = System.nanoTime()
        if (dispatchParents.putIfAbsent(session.id, parent) == null) {
            dispatchDepth.merge(parent, 1, Int::plus)
        }
    }

    /**
     * 不经过派发工具的子代理会话接入点（Plan 模式的节点会话）。
     *
     * 与 [onDispatchEvent] 的区别只有「先没有事件可转发」：节点在 `session.stream(sink)`
     * 里自己跑，事件随后经 `PlanAndExecuteAgent` 的 sessionHooks 喂进来。这里先把 header
     * 与任务说明落盘，窗口在节点开始时打开才有内容可读，而不是先看到一页空态。
     */
    fun attachSession(parentSessionId: String?, session: SubAgentSession) {
        val parent = parentSessionId.orEmpty()
        // Plan 的执行节点必须能改文件（闸门在 plan → execute 的顺序上），只读标记恒为 false。
        ensureSession(session, parent, parentReadOnly = false)
        attachActivity(parent, session)
    }

    /**
     * 子代理最近一次活动时刻（纳秒）；0 = 这条对话从没派发过。
     *
     * 主对话的整轮看门狗用它计算「真的空了多久」：派发期间主流程没有事件，
     * 只有这里的时间戳在往前走（见 `ChatTurns` 的 watchdog）。
     */
    fun lastDispatchActivityNanos(parentSessionId: String): Long = dispatchActivity[parentSessionId] ?: 0L

    /** 这条对话当前是否有子代理在跑：看门狗据此把兜底阈值放宽到派发量级。 */
    fun isDispatching(parentSessionId: String): Boolean = (dispatchDepth[parentSessionId] ?: 0) > 0

    /** 派发结束（成功/失败/异常都会来一次）：窗口上的「执行中」要收回来。 */
    fun onDispatchClosed(session: SubAgentSession) {
        if (runs.remove(session.id) != null) {
            // 没走到 Complete 就结束了：把半截的思考落盘，避免恢复后少一段。
            flushThinking(session.id)
        }
        running.remove(session.id)
        turnUsage.remove(session.id)
        // 这条对话没有在跑的子代理了：看门狗回到普通阈值。
        dispatchParents.remove(session.id)?.let { parent ->
            dispatchDepth.computeIfPresent(parent) { _, count -> (count - 1).takeIf { it > 0 } }
        }
        // 失败原因由 SubAgentDispatcher 挂回会话（见 SubAgentSession.failure）：
        // 之前这里恒传 null，窗口的错误行与「执行失败」状态是死代码。
        notifyFinished(session.id, session.failure)
        session.failure?.let { reason ->
            // 窗口跑完就会被收走，气泡是用户唯一还能看到「为什么停了」的地方。
            // 只取首行并截断：失败原因里可能带着整段报错，气泡放不下。
            failureNotified += session.id
            notifyUser(project, "子代理执行失败：${brief(reason)}", NotificationType.WARNING)
        }
        // 跑完就收走编辑区那一页：窗口是「看它现在在干什么」的，结论已经回到主对话的胶囊上，
        // 再占着一个标签页只会越积越多。会话本身不删，点胶囊随时能重新打开。
        // 只收「替用户自动打开」的那一页：用户自己点开过的不会在这里被抽走——他多半正读着结论
        // （见 SubAgentTranscriptOpener.userOpened）。
        ApplicationManager.getApplication().invokeLater {
            SubAgentTranscriptOpener.close(project, session.id)
        }
    }

    /**
     * 主对话的失败工具回执 → 气泡。
     *
     * 会话级失败已经在 [onDispatchClosed] 里报过，[callId] 命中已报名单时跳过（并把它消费掉，
     * 同一个会话只提醒一次）；剩下的是「会话根本没建起来」的那几种——`type` / `task` 参数写错、
     * Chat 模式派 executor、扫描闸门拒绝执行——它们此前只有一张容易被忽略的失败卡片。
     */
    fun notifyToolFailure(callId: String, content: String) {
        if (callId.isNotBlank() && failureNotified.remove(callId)) return
        val reason = brief(content)
        if (reason.isBlank()) return
        notifyUser(project, "子代理执行失败：$reason", NotificationType.WARNING)
    }

    /** 气泡文案：只取首行并截断，整段报错放不进通知，细节留给工具卡片与子代理窗口。 */
    private fun brief(reason: String): String =
        reason.lineSequence().firstOrNull().orEmpty().take(BRIEF_ERROR_CHARS)

    /**
     * 由一个事件推进记账。
     *
     * 与主对话的 `runTurn` 同一口径：思考与过程文本按「一次模型调用」成段落，
     * 工具结果单条落盘，Assistant 的完整消息在收尾时按增量补写。
     */
    private fun handleEvent(session: SubAgentSession, event: AgentStreamEvent) {
        val id = session.id
        when (event) {
            is AgentStreamEvent.LlmCallStarted -> {
                running.add(id)
                // 轮次从 1 重新数（见 ReActAgent.runStream）：第 1 轮就是新的一次请求，
                // 用量在这里归零；上一轮的旧答案用量也一并清掉，免得本轮没回答时被误用。
                if (event.round <= 1) {
                    // 请求发出前先按整份历史（含工具声明）估一遍：服务端的 usage 要等响应才有，
                    // 而进度环在等待期间就该显示「这一轮要发出去多少」——与主对话同一个口径。
                    val turn = TurnUsage()
                    turn.estimate = estimateRequestTokens(session, modelName())
                    turnUsage[id] = turn
                    lastAnswerUsage.remove(id)
                    // 新一轮从纯估算开始：环上写着「实测」的数字必须属于当前这一轮，
                    // 留着上一轮的实测值会让「已用」一开轮就看着像已经涨过了。
                    if (turn.estimate > 0) writeUsage(id, turn.estimate, 0, 0, 0)
                }
                runs[id] = RunState().also {
                    it.round = event.round
                    it.inputCount = session.history().size
                }
            }
            is AgentStreamEvent.ThinkingToken -> runs[id]?.thinking?.append(event.text)
            is AgentStreamEvent.Token -> runs[id]?.content?.append(event.text)
            is AgentStreamEvent.LlmCallFinished -> {
                val run = runs[id] ?: return
                flushThinking(id)
                // 有工具调用时这段文本只是过程说明；没有则是最终回答，
                // 由收尾时的 assistant 记录统一落盘（避免同一段文字存两份）。
                if (event.hasToolCalls && run.content.isNotBlank()) {
                    store.append(id, listOf(StoredMessage.processText(run.content.toString(), run.round)))
                }
                run.content.setLength(0)
                // 每次调用都把实测用量写进快照：窗口没开、或派发在后台跑完，
                // 下次打开看到的也是真数字，而不是重算的估算。
                persistMeasuredUsage(id, event.usage)
                // 再按整轮累加：回复底部的 chip 报的是这一次请求的总消耗。
                event.usage?.takeIf { it.promptTokens > 0 }?.let { used ->
                    turnUsage[id]?.apply {
                        seen = true
                        prompt += used.promptTokens
                        completion += used.completionTokens
                        cached += used.cachedTokens
                        cacheMiss += used.resolvedCacheMissTokens
                        cacheWrite += used.cacheWriteTokens
                        reasoning += used.reasoningTokens
                    }
                }
            }
            is AgentStreamEvent.ToolExecuted -> {
                store.append(
                    id,
                    listOf(
                        StoredMessage.tool(
                            name = event.name,
                            arguments = event.arguments,
                            result = event.content,
                            ok = event.ok,
                            callId = event.callId,
                            round = runs[id]?.round ?: 0,
                            changes = storedChanges(event.name, event.changes),
                        ),
                    ),
                )
            }
            is AgentStreamEvent.Complete -> {
                val run = runs[id]
                flushThinking(id)
                val turn = turnUsage.remove(id)
                val inputCount = run?.inputCount ?: -1
                if (inputCount in 0..event.result.messages.size) {
                    val round = run?.round ?: 0
                    // 只补 assistant：user 已经单独写过，tool 已由 kind=tool 记录承载
                    //（恢复时按 toolCallId 从那份记录展开，见 rebuildHistory）。
                    val records = event.result.messages
                        .drop(inputCount)
                        .filter { it.role == Role.ASSISTANT }
                        .map { message ->
                            message.toStored(round = if (message.toolCalls.isEmpty()) round else 0)
                        }
                    // 用量只挂在「最后一次调用产出的正文」上：它才是用户看到的回答，
                    // 挂在中间那段过程说明上会让 chip 跟着一行过程字跑。
                    val answerIndex = records.indexOfLast {
                        it.toolCalls.isEmpty() && !it.content.isNullOrBlank()
                    }
                    if (turn != null && answerIndex >= 0) {
                        val stored = answerUsageOf(turn, records[answerIndex].content.orEmpty(), session)
                        records[answerIndex].usage = stored
                        lastAnswerUsage[id] = stored
                    }
                    store.append(id, records)
                }
                runs.remove(id)
                // 用落定后的历史刷新估算：它才反映「下一轮还剩多少空间」，
                // 也才对得上重开窗口后按落盘历史重建的那份（与主对话同一个口径）。
                persistSettledEstimate(id, session, event.result.messages)
            }
            else -> Unit
        }
        notifyEvent(id, event)
    }

    private fun flushThinking(id: String) {
        val run = runs[id] ?: return
        if (run.thinking.isBlank()) return
        store.append(id, listOf(StoredMessage.thinking(run.thinking.toString(), run.round)))
        run.thinking.setLength(0)
    }

    /**
     * 把这次调用的实测用量写进快照。
     *
     * 在事件线程上直接写：文件只有一张快照大小，一次调用一次，不碰 EDT。
     * 估算侧取本轮请求发出前的那个值（见 [TurnUsage.estimate]）：它和实测值针对同一批内容，
     * 两者的比值才是真实的估算误差，而不是被本轮新增消息放大后的假偏差。
     */
    private fun persistMeasuredUsage(id: String, usage: LlmUsage?) {
        val used = usage?.takeIf { it.promptTokens > 0 } ?: return
        val turn = turnUsage[id]
        val previous = usage(id)
        val estimate = turn?.estimate?.takeIf { it > 0 } ?: previous?.estimatedTokens ?: 0
        writeUsage(
            id,
            estimatedTokens = estimate,
            measuredTokens = used.promptTokens,
            measuredCompletionTokens = used.completionTokens,
            // 偏差基准与估算取同一个值：只在第一次记，之后每轮都覆盖就没有可比性了。
            measuredAgainstEstimate = previous?.measuredAgainstEstimate?.takeIf { it > 0 } ?: estimate,
        )
    }

    /**
     * 一轮结束后的估算刷新。
     *
     * [settled] 是 agent 交回的落定历史（含 system 与全部工具消息），也就是下一轮请求的前缀：
     * 它比「发送前」的估算更接近「现在还剩多少空间」。实测两项原样保留——
     * 它们是最近一次调用的真数字，不该被估算覆盖。
     */
    private fun persistSettledEstimate(
        id: String,
        session: SubAgentSession,
        settled: List<Message>,
    ) {
        if (settled.isEmpty()) return
        val estimate = runCatching {
            TokenCounter.estimate(settled, modelName()) + session.toolSchemaTokens()
        }.getOrDefault(0)
        if (estimate <= 0) return
        val previous = usage(id)
        writeUsage(
            id,
            estimatedTokens = estimate,
            measuredTokens = previous?.measuredTokens ?: 0,
            measuredCompletionTokens = previous?.measuredCompletionTokens ?: 0,
            measuredAgainstEstimate = previous?.measuredAgainstEstimate ?: 0,
        )
    }

    /**
     * 一份用量快照的唯一写入口。
     *
     * 预算与编码标签现取：换了模型或改了上下文窗口，旧分母就是错的，环会画偏。
     * 写盘之后同步一份进内存（见 [usage]），写完立刻来的界面回调不必再回读文件。
     */
    private fun writeUsage(
        id: String,
        estimatedTokens: Int,
        measuredTokens: Int,
        measuredCompletionTokens: Int,
        measuredAgainstEstimate: Int,
    ) {
        val settings = LlmSettings.getInstance().settings
        val snapshot = SessionUsage(
            estimatedTokens = estimatedTokens,
            measuredTokens = measuredTokens,
            measuredCompletionTokens = measuredCompletionTokens,
            measuredAgainstEstimate = measuredAgainstEstimate,
            budgetTokens = settings.activeContextLength().coerceAtLeast(1),
            encoding = TokenCounter.encodingLabelFor(settings.getActiveModel().name),
        )
        runCatching { store.writeUsage(id, snapshot) }
        lastUsage[id] = snapshot
    }

    private fun modelName(): String = LlmSettings.getInstance().settings.getActiveModel().name

    /**
     * 本轮答案的用量快照。
     *
     * 服务端给过 usage 就报整轮累加（与主对话同一个口径）；一次都没给才退化成本地估算，
     * 明细卡片会标「估算值」——两种来源混在同一张卡里，不标就分不清真数字与猜测。
     */
    private fun answerUsageOf(turn: TurnUsage, answer: String, session: SubAgentSession): StoredUsage {
        val name = modelName()
        return StoredUsage(
            promptTokens = if (turn.seen) turn.prompt else estimateRequestTokens(session, name),
            completionTokens = if (turn.seen) turn.completion else TokenCounter.count(answer, name),
            cachedTokens = turn.cached,
            cacheMissTokens = turn.cacheMiss,
            cacheWriteTokens = turn.cacheWrite,
            reasoningTokens = turn.reasoning,
            seconds = (System.nanoTime() - turn.startedAtNanos) / 1e9,
            measured = turn.seen,
        )
    }

    /**
     * 本轮请求的输入估算：历史（含 system）+ 工具声明，与主对话同一个口径。
     *
     * 两处用它：请求发出前给进度环一个起点（[TurnUsage.estimate]），
     * 以及网关一次都没给 usage 时给回复底部的 chip 兜底。
     *
     * 收尾事件是在 [SubAgentSession.stream] 把本轮答案写回历史之前送到这里的，
     * 所以此刻的历史正是「发出去的那一份」，不用再减掉回答；反过来，
     * 末尾那条是用户提问，减掉它会把输入量算少。
     */
    private fun estimateRequestTokens(session: SubAgentSession, modelName: String): Int = runCatching {
        TokenCounter.estimate(session.history(), modelName) + session.toolSchemaTokens()
    }.getOrDefault(0)

    private fun ensureSession(session: SubAgentSession, parentId: String, parentReadOnly: Boolean) {
        live[session.id] = session
        if (store.meta(session.id) != null) return
        val request = session.request
        val now = System.currentTimeMillis()
        store.ensure(
            SubAgentTranscriptMeta(
                id = session.id,
                parentSessionId = parentId,
                parentReadOnly = parentReadOnly,
                type = request.type.id,
                task = request.task,
                context = request.context,
                files = request.files,
                verify = request.verify,
                step = request.step,
                createdAt = now,
                updatedAt = now,
            ),
        )
        // 首条 user 记录 = 编排器交给它的任务说明：窗口打开就能看到「为什么派它来」。
        store.append(session.id, listOf(userRecord(request.prompt())))
    }

    private fun userRecord(text: String): StoredMessage = StoredMessage(
        id = UUID.randomUUID().toString(),
        role = Role.USER,
        content = text,
        createdAt = System.currentTimeMillis(),
        kind = StoredMessage.KIND_MESSAGE,
    )

    /** 事件里的前后全文 → 落盘摘要（与主会话同口径：只存展示所需的 diff 与统计）。 */
    private fun storedChanges(toolName: String, changes: List<ToolFileChange>): List<StoredFileChange> =
        changes.mapNotNull { change ->
            val before = change.before
            val after = change.after
            val relative = displayRelativePath(project, change.path)
            when {
                before != null && after == null -> {
                    val diff = LineDiff.compute(before, "")
                    StoredFileChange(
                        path = relative,
                        kind = "DELETE",
                        added = 0,
                        removed = diff.removed,
                        diff = diff.diff,
                        toolName = toolName,
                        absolutePath = change.path,
                    )
                }
                after != null -> {
                    val diff = LineDiff.compute(before.orEmpty(), after)
                    val unchanged = before != null && diff.added == 0 && diff.removed == 0
                    if (unchanged) {
                        null
                    } else {
                        StoredFileChange(
                            path = relative,
                            kind = if (before == null) "CREATE" else "MODIFY",
                            added = diff.added,
                            removed = diff.removed,
                            diff = diff.diff,
                            toolName = toolName,
                            absolutePath = change.path,
                        )
                    }
                }
                else -> null
            }
        }

    private fun notifyEvent(id: String, event: AgentStreamEvent) {
        val copy = listeners[id]?.toList().orEmpty()
        if (copy.isEmpty()) return
        ApplicationManager.getApplication().invokeLater {
            copy.forEach { it.onEvent(event) }
        }
    }

    private fun notifyFinished(id: String, error: String?) {
        val copy = listeners[id]?.toList().orEmpty()
        if (copy.isEmpty()) return
        ApplicationManager.getApplication().invokeLater {
            copy.forEach { it.onFinished(error) }
        }
    }

    private fun projectKey(): String =
        project.basePath?.let { "path:$it" } ?: "name:${project.name}"

    override fun dispose() {
        live.clear()
        listeners.clear()
        running.clear()
        runs.clear()
        turnUsage.clear()
        lastAnswerUsage.clear()
        lastUsage.clear()
        dispatchActivity.clear()
        dispatchDepth.clear()
        dispatchParents.clear()
        failureNotified.clear()
    }

    companion object {
        /** 失败气泡里原因的截断长度：整段报错放不进通知，细节留给窗口与日志。 */
        private const val BRIEF_ERROR_CHARS = 200

        fun getInstance(project: Project): SubAgentSessionService =
            project.getService(SubAgentSessionService::class.java)
    }

}
