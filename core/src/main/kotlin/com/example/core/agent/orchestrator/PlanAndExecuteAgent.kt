package com.example.core.agent.orchestrator

import com.example.core.agent.Agent
import com.example.core.agent.AgentResult
import com.example.core.agent.AgentStreamEvent
import com.example.core.agent.DispatchPolicy
import com.example.core.agent.PlanApproval
import com.example.core.agent.PlanSnapshot
import com.example.core.agent.subagent.SubAgentContext
import com.example.core.agent.subagent.SubAgentSession
import com.example.core.agent.subagent.SubAgentType
import com.example.core.message.Message
import com.example.core.message.Role
import com.example.core.tool.ToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * 节点内子代理会话的生命周期出口。
 *
 * 三个节点各自起会话（id 前缀 `plan-` / `exec-` / `replan-`），与 `dispatch_subagent`
 * 那条路一样需要落盘、刷子代理窗口。默认空实现：测试与旁路调用不受影响。
 *
 * 回调都在子代理的执行线程上（[onEvent] 每个事件一次），实现必须自己切到 UI 线程。
 */
data class SubAgentSessionHooks(
    /** 会话建立（节点开始执行）时调用一次。 */
    val onStarted: (SubAgentSession) -> Unit = {},
    /** 会话的每一条事件（思考 / 正文 / 工具 / 收尾）都从这里过一遍。 */
    val onEvent: (SubAgentSession, AgentStreamEvent) -> Unit = { _, _ -> },
    /** 会话结束（成功、失败、取消）时调用一次。 */
    val onClosed: (SubAgentSession) -> Unit = {},
)

/**
 * Plan 模式的 [Agent]：把 [PlanAndExecuteOrchestrator] 包成与主对话同一套接口。
 *
 * 为什么要这一层：UI 只认 [Agent]（`runStream` 出 [AgentStreamEvent]），而编排器是
 * 「跑一张图、返回一个结果」的一次性调用。两者之间需要有人把节点内部的事件转出去、
 * 把图的结果收成 [AgentResult]，否则 UI 就得为 Plan 模式写第二套渲染。
 *
 * 事件透传而不是重新发明：Plan 模式下用户看到的仍是「思考 / 正文 / 工具卡片」，
 * 与 Craft 模式完全一致。唯一的例外是计划：它由 [PlanAndExecuteState] 维护，
 * 子代理拿不到 `todo_write`，消息流里没有那张工具卡，所以计划正文与审批状态
 * 单独用 [AgentStreamEvent.PlanUpdated] / [AgentStreamEvent.PlanStateChanged] 报给界面。
 *
 * @param context 子代理资源，三个节点共用。
 * @param state 本次运行的状态；由调用方按会话创建，便于恢复进度。
 * @param onPlanChanged 计划状态变化后的回调，由调用方负责落盘；与 `ReActAgent` 同一口径。
 * @param sessionHooks 节点会话的落盘/窗口出口；不传时节点会话只活在主对话的转发流里。
 */
class PlanAndExecuteAgent(
    private val context: SubAgentContext,
    private val state: PlanAndExecuteState = PlanAndExecuteState(),
    private val maxSteps: Int = DEFAULT_MAX_STEPS,
    private val onPlanChanged: (PlanSnapshot) -> Unit = {},
    private val sessionHooks: SubAgentSessionHooks = SubAgentSessionHooks(),
) : Agent {

    /** 用户点停止时置位；sink 与节点循环都会检查它，命中即中断。 */
    @Volatile
    private var canceled: Boolean = false

    /** beginTurn / cancel / runStream 初始化跨线程同时发生，用同一把锁排开。 */
    private val turnLock = Any()

    /** 宿主已经为下一轮调用过 beginTurn：此时 runStream 初始化不能再清标记。 */
    private var turnBegun = false

    /** 当前这一轮 worker 的 Job；只有它被取消，正在跑的节点才会真的停下。 */
    @Volatile
    private var worker: Job? = null

    /**
     * 当前正在跑的子代理会话；取消时转给它。
     *
     * 节点里一次 `session.stream()` 可能卡在等首个 token 上几十秒，
     * 外层协程的取消打断不了那个 `runBlocking`，只能让会话自己去关流。
     */
    @Volatile
    private var activeSession: SubAgentSession? = null

    override fun beginTurn() = synchronized(turnLock) {
        turnBegun = true
        canceled = false
        activeSession = null
        worker = null
    }

    override fun cancel() {
        val session = synchronized(turnLock) {
            canceled = true
            activeSession
        }
        // 两条路都要走：Job.cancel 让协程在下一个挂起点退出，
        // 会话取消把阻塞在 socket 读上的那一轮叫醒。
        session?.cancel()
        worker?.cancel()
    }

    private fun resetCancellation() = synchronized(turnLock) {
        if (turnBegun) {
            turnBegun = false
            return
        }
        canceled = false
    }

    /**
     * Plan 模式的工具声明由各节点自己的子代理下发，主 flow 不重复声明。
     *
     * 但返回空表会让界面低估上下文用量：执行节点的工具表是整份发出去的，
     * 少算这几千 token 会让进度环显示得比实际宽松。这里按执行子代理的类型报一份。
     */
    override fun toolSpecs(): List<ToolSpec> = context.toolsFor(SubAgentType.EXECUTOR).map { it.spec }

    override fun setDispatchPolicy(policy: DispatchPolicy) {
        // 派发由编排器按节点决定（plan / execute / replan 各用各的子代理类型），
        // 外部策略在这里没有意义。
    }

    override fun run(userInput: String, initialContext: List<Message>, onToken: (String) -> Unit): AgentResult =
        run(initialContext + Message.user(userInput), onToken)

    override fun run(messages: List<Message>, onToken: (String) -> Unit): AgentResult {
        var result: AgentResult? = null
        runBlocking {
            runStream(messages).collect { event ->
                when (event) {
                    is AgentStreamEvent.Token -> onToken(event.text)
                    is AgentStreamEvent.Complete -> result = event.result
                    else -> Unit
                }
            }
        }
        return result ?: AgentResult(messages.toList(), "", 0)
    }

    override fun runStream(userInput: String, initialContext: List<Message>): Flow<AgentStreamEvent> =
        runStream(initialContext + Message.user(userInput))

    /**
     * 跑完整张图，把过程事件与最终结果转成 [AgentStreamEvent]。
     *
     * 最后一条 user 消息就是用户这一轮的请求：它被当作 `userGoal` 写进状态，
     * 规划节点据此拆步骤。历史消息不传给子代理——子代理是独立上下文，
     * 传进去只会让每个节点都为同一段历史付一遍 token。
     *
     * 图在独立协程里跑、事件经 [Channel] 边跑边发：一次 Plan 任务可能跨几十个工具调用，
     * 攒到最后才吐意味着用户几分钟里看不到任何进展。
     */
    override fun runStream(messages: List<Message>): Flow<AgentStreamEvent> = flow {
        resetCancellation()
        val goal = messages.lastOrNull { it.role == Role.USER }?.content.orEmpty()
        // 上一轮以「计划待确认」收尾时，用户这条消息就是对计划的回应：先解锁。
        // 这一轮**不能** start()：那会把刚确认的计划清空，用户确认的清单就丢了。
        // 仍从 plan 节点开跑：规划节点拿着现有计划与用户反馈决定原样执行还是改写
        // （改写后的正文与已确认的不一致，会重新回到待确认，见 PlanAndExecuteState.applyPlan）。
        val approving = state.approvePending()
        if (approving) {
            state.acceptFeedback(goal)
            emit(AgentStreamEvent.PlanStateChanged(PlanApproval.APPROVED))
            // 新的一轮开始时界面会清空上一轮的计划展示；这里立刻把它补回来。
            emit(AgentStreamEvent.PlanUpdated(state.planItems))
        } else {
            state.start(goal)
        }

        val events = Channel<AgentStreamEvent>(Channel.UNLIMITED)
        coroutineScope {
            val job = launch(Dispatchers.IO) {
                try {
                    val orchestrator = PlanAndExecuteOrchestrator(
                        state = state,
                        context = context,
                        sink = { event ->
                            // 取消后不再转发：下游已不需要进展，继续塞只会积压。
                            if (!canceled) events.trySend(event)
                            // 同时喂给宿主的子代理账本：Plan 模式的节点会话也要落盘、刷窗口，
                            // 否则「子代理做了什么」在重启后只剩主对话里那几段转发文本。
                            activeSession?.let { session -> sessionHooks.onEvent(session, event) }
                        },
                        onSession = { session ->
                            // 节点串行：上一条会话在下一个建立时就结束了，先让它收尾
                            //（窗口的「执行中」要停、失败原因要送到宿主）。
                            val previous = activeSession
                            if (previous != null && previous !== session) sessionHooks.onClosed(previous)
                            activeSession = session
                            sessionHooks.onStarted(session)
                        },
                    )
                    val result = orchestrator.run(maxSteps)
                    // 计划状态落盘：重建 agent（改设置、重启 IDE）后要能恢复「待确认」与进度。
                    runCatching { onPlanChanged(state.snapshot()) }
                    events.send(
                        AgentStreamEvent.Complete(
                            AgentResult(
                                messages = messages.toList(),
                                answer = result.answer,
                                steps = result.trace.size,
                                stopReason = if (result.truncated) TRUNCATED_REASON else null,
                            ),
                        ),
                    )
                } catch (cancel: CancellationException) {
                    // 取消也要收尾：否则 UI 会一直停在「生成中」，用户只能再点一次停止。
                    // 这里用 trySend 而不是 send：通道可能已随协程取消而关闭。
                    events.trySend(
                        AgentStreamEvent.Complete(
                            AgentResult(
                                messages = messages.toList(),
                                answer = "",
                                steps = 0,
                                stopReason = CANCELED_REASON,
                            ),
                        ),
                    )
                    throw cancel
                } catch (failure: Exception) {
                    // 节点异常同样要收尾，理由同上。
                    // 顺手把原因挂回正在跑的会话：窗口与失败气泡靠它显示「为什么停了」，
                    // 否则子代理页签只会停在完成态，看不出是崩了。
                    activeSession?.markFailed("Plan 执行失败：${failure.message ?: failure.javaClass.simpleName}")
                    events.trySend(
                        AgentStreamEvent.Complete(
                            AgentResult(
                                messages = messages.toList(),
                                answer = "Plan 执行失败：${failure.message}",
                                steps = 0,
                                stopReason = FAILED_REASON,
                            ),
                        ),
                    )
                } finally {
                    // 最后一条会话没有「下一个」来替它收尾：在这里补上，
                    // 否则子代理窗口会一直停在「执行中」。
                    activeSession?.let { session ->
                        activeSession = null
                        sessionHooks.onClosed(session)
                    }
                    events.close()
                }
            }
            worker = job
            try {
                for (event in events) emit(event)
            } finally {
                worker = null
                job.cancel()
            }
        }
    }.flowOn(Dispatchers.IO)

    private companion object {
        const val DEFAULT_MAX_STEPS = 50
        const val TRUNCATED_REASON = "达到图步数上限"
        const val CANCELED_REASON = "本轮已取消"
        const val FAILED_REASON = "Plan 执行失败"
    }
}
