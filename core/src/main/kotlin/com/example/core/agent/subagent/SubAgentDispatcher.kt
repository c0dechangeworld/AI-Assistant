package com.example.core.agent.subagent

import com.example.core.agent.AgentStreamEvent
import com.example.core.context.ContextPolicy
import com.example.core.llm.LlmClient
import com.example.core.message.Message
import com.example.core.tool.Tool
import java.util.UUID

/**
 * 子代理派发入口：按 [SubAgentRequest.type] 选择策略，用独立上下文执行。
 *
 * 策略用映射表而不是 `when`：新增类型只需在这里加一行登记，漏登记时还能给出「没有这个策略」的明确报错；
 * 而 `when` 一旦漏分支，编译器只会要求在末尾补一个 else，很容易被草草写成「不支持」。
 *
 * [allowWrites] 由调用方按当前模式传入：Chat（只读）模式下只允许派生只读子代理。
 * 光靠父 agent 的只读白名单不够——派发本身不改文件，真正动手的是子代理内的写工具。
 *
 * [decorateTools] 同样是给宿主的钩子：子代理的写操作发生在独立上下文里，
 * 只有把它下发的写工具套上「前后快照」，改动才能随结果回到主对话的变更卡片。
 */
class SubAgentDispatcher(
    private val client: LlmClient,
    private val budget: ContextPolicy.Budget,
    /** 父 agent 的工具表（惰性取用：注册表在 agent 构造时还没填完）。 */
    private val availableTools: () -> List<Tool>,
    private val rootPath: String? = null,
    private val allowWrites: Boolean = true,
    /** 工具装饰器；宿主不关心就不传，子代理的行为与原来完全一致。 */
    private val decorateTools: (Tool) -> Tool = { it },
    /**
     * 命令级只读守卫：只读子代理的 `run_command` 逐条过它，返回拒绝原因或 null。
     *
     * 由宿主注入（IDE 侧是 `CommandGuards.readOnlyViolation`）：命令能不能执行取决于
     * 具体平台的命令集，core 不硬编码一份白名单；不传时只读子代理的 `run_command` 会在执行时被拒。
     */
    private val readOnlyCommandGuard: ((String) -> String?)? = null,
    /**
     * 只读命令的 shell 包装：让 `find ... | wc -l` 这类只读管道能真正执行。
     *
     * 由宿主注入（IDE 侧是 `CommandGuards.readOnlyShellWrap`）；不传时行为与原来一致，
     * 未包装的管道仍会被 `run_command` 的 shell 语法检查拒掉。
     */
    private val readOnlyShellWrap: ((String) -> String?)? = null,
    /**
     * 子代理每一轮事件（含首轮）的转发口。
     *
     * 宿主（IDE）用它把子代理的过程写进会话文件、刷到独立窗口；不传就是原来的「用完即弃」。
     * 回调在子代理的执行线程上，实现必须自己切到 UI 线程。
     */
    private val onSessionEvent: (SubAgentSession, AgentStreamEvent) -> Unit = { _, _ -> },
    /**
     * 会话一次执行结束时回调（成功/失败都会调）。
     *
     * 派发那一路的异常被 [dispatch] 吞成了失败结果，事件流里不会有收尾信号；
     * 宿主靠这个把窗口上的「执行中」改回来。
     */
    private val onSessionClosed: (SubAgentSession) -> Unit = {},
    /**
     * 宿主的共享规则（语气、安全边界、引用格式、项目规范）。
     *
     * 子代理拿不到主对话的 system，用户/项目级的约定由这里补进角色段之后（见
     * [SubAgentContext.systemPromptFor]）。不给就只跑角色提示词，行为与原来一致。
     */
    private val sharedRules: () -> String = { "" },
) {

    private val strategies: Map<SubAgentType, SubAgentStrategy> = mapOf(
        SubAgentType.EXPLORER to ExplorerSubAgent(),
        SubAgentType.EXECUTOR to ExecutorSubAgent(),
    )

    fun dispatch(request: SubAgentRequest, sessionId: String = UUID.randomUUID().toString()): SubAgentResult {
        if (request.task.isBlank()) {
            return SubAgentResult.failed(request.type, "task 不能为空：写清这一步要查清/改完什么")
        }
        if (!allowWrites && !request.type.readOnly) {
            return SubAgentResult.failed(
                request.type,
                "当前是 Chat（只读）模式：只能派生 explorer。需要改代码请切到 Craft 模式再派 executor。",
            )
        }
        val strategy = strategies[request.type]
            ?: return SubAgentResult.failed(request.type, "没有登记子代理策略：${request.type.id}")
        val session = try {
            start(request, sessionId)
        } catch (e: Exception) {
            return SubAgentResult.failed(request.type, "子代理执行失败：${e.message ?: e.javaClass.simpleName}")
        }
        var result: SubAgentResult? = null
        return try {
            session.stream { event -> onSessionEvent(session, event) }
            // 失败时只有 Error 事件、没有 Complete：直接交给策略只会得到「没有结论」的通用说法，
            // 真实原因（HTTP 状态码、超时秒数）必须原样带回主线，编排器才知道该重试还是换策略。
            // 已经落地的改动照旧随失败一起交回：子代理可能改了两个文件才在第三步崩掉。
            val failure = session.trace.failure
            if (failure != null) {
                SubAgentResult(
                    type = request.type,
                    ok = false,
                    steps = session.trace.steps,
                    changedFiles = session.trace.changedFiles.values.toList(),
                    changes = session.trace.fileChanges.values.toList(),
                    verifications = session.trace.verifications.toList(),
                    failure = "子代理执行失败：$failure",
                ).also { result = it }
            } else {
                strategy.report(session.trace).also { result = it }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            // 取消不是失败：原样抛给上层，由它按「已取消」收尾（见 ReActAgent 的 catch）。
            throw cancel
        } catch (e: Exception) {
            // 子代理内部的失败不能把编排器那一轮一起崩掉：把原因带回主线，它还能换策略继续。
            SubAgentResult.failed(request.type, "子代理执行失败：${e.message ?: e.javaClass.simpleName}")
                .also { result = it }
        } finally {
            // 先把原因挂回会话，再通知宿主收尾：窗口的错误行与失败通知都靠这个字段，
            // 否则它们只能拿到 null，用户看到的是「跑完了」而不是「为什么没跑成」。
            result?.failure?.let { session.markFailed(it) }
            onSessionClosed(session)
        }
    }

    /**
     * 建一个子代理会话（不执行）。
     *
     * [history] 为空 = 新派发；非空 = 重启后按落盘历史恢复，继续聊时用同一套工具与提示词。
     */
    fun start(
        request: SubAgentRequest,
        sessionId: String,
        history: List<Message> = emptyList(),
    ): SubAgentSession {
        val strategy = strategies[request.type]
            ?: throw IllegalArgumentException("没有登记子代理策略：${request.type.id}")
        val context = context()
        val systemPrompt = context.systemPromptFor(strategy.systemPrompt(context))
        return context.startSession(request.type, request, sessionId, systemPrompt, history)
    }

    /** 恢复用的工厂：宿主只持有 request 与落盘历史，不需要知道策略细节。 */
    fun resume(request: SubAgentRequest, sessionId: String, history: List<Message>): SubAgentSession =
        start(request, sessionId, history)

    private fun context(): SubAgentContext = SubAgentContext(
        client = client,
        budget = budget,
        available = availableTools(),
        rootPath = rootPath,
        decorate = decorateTools,
        readOnlyCommandGuard = readOnlyCommandGuard,
        readOnlyShellWrap = readOnlyShellWrap,
        sharedRules = sharedRules,
    )
}
