package com.example.core.agent.subagent

import com.example.core.agent.AgentResult
import com.example.core.agent.AgentStreamEvent
import com.example.core.agent.ReActAgent
import com.example.core.message.Message
import com.example.core.tool.ToolFileChange
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking

/**
 * 一个持续存在的子代理会话。
 *
 * 与一次性派发的区别：派发结束后上下文不再丢弃，而是留在这份 [messages] 里，
 * 因此底层可以继续 [send]、恢复时也能接回原历史。但界面里的「子代理会话」窗口是只读的：
 * 任务与前提全由编排器在派发时一次性下发，窗口只用来回看它做了什么。
 *
 * 会话自己不负责落盘与线程切换：宿主在 [stream] 的 [sink] 里拿到与主对话同一套
 * [AgentStreamEvent]，照自己的口径写记录、刷界面。
 *
 * [history] 是送给模型的完整消息序列（含 system），首轮由 [SubAgentContext] 拼好；
 * 恢复时由宿主从落盘记录重建后传进来。
 */
class SubAgentSession internal constructor(
    /** 会话标识：直接复用派发那一次工具调用的 callId，界面卡片与窗口靠它对应。 */
    val id: String,
    val type: SubAgentType,
    val request: SubAgentRequest,
    private val agent: ReActAgent,
    history: List<Message>,
) {

    private var messages: MutableList<Message> = history.toMutableList()

    /** 本次会话的机器可读记账：改动文件、验证结果、最后一段结论。 */
    val trace = SubAgentTrace(type)

    /**
     * 本轮执行的失败原因；成功为 null。
     *
     * 派发那一路的异常被 [SubAgentDispatcher] 吞成了 `SubAgentResult.failed`，事件流里
     * 不会有收尾信号：宿主只能靠这个字段回答「为什么停了」。子代理窗口的错误行与
     * 失败通知都从这里取值——之前宿主拿到的永远是 null，那段提示等于死代码。
     */
    @Volatile
    var failure: String? = null
        private set

    /** 记下本轮失败原因。只有派发方（[SubAgentDispatcher]）该调用：窗口与通知靠它收尾。 */
    internal fun markFailed(reason: String) {
        failure = reason
    }

    /** 当前送给模型的完整历史（含 system）；恢复与继续都基于它。 */
    fun history(): List<Message> = messages.toList()

    /**
     * 该子代理工具声明的固定开销（每次请求都要重发）。
     *
     * 界面估算上下文时必须计入，与主对话同一个口径：只算 messages 会稳定少几千 token。
     */
    fun toolSchemaTokens(): Int = agent.toolSchemaTokens()

    val answer: String get() = trace.answer
    val steps: Int get() = trace.steps
    val changedFiles: List<String> get() = trace.changedFiles.values.toList()
    val changes: List<ToolFileChange> get() = trace.fileChanges.values.toList()
    val verifications: List<SubAgentResult.Verification> get() = trace.verifications.toList()

    /**
     * 跑一轮：把当前历史原样交给 agent，事件同步回调。
     *
     * 用 `runBlocking` 与原来的 `SubAgentContext.run` 一致：调用方是工具的同步 handler
     * 或宿主的后台任务，agent 的 flow 另起调度器，不会互相等死。
     */
    fun stream(sink: (AgentStreamEvent) -> Unit = {}): SubAgentTrace {
        var latest: AgentResult? = null
        // 每轮开始清掉上一轮的失败原因：会话可以被继续使用，上一轮失败不代表这一轮也失败。
        trace.clearFailure()
        runBlocking {
            agent.runStream(messages.toList()).collect { event ->
                trace.record(event)
                if (event is AgentStreamEvent.Complete) latest = event.result
                sink(event)
            }
        }
        // agent 返回的 messages 就是下一轮的完整前缀（含本轮的工具消息），
        // 用它整段替换：自己拼容易漏掉模型补出的 assistant 消息。
        latest?.let { messages = it.messages.toMutableList() }
        return trace
    }

    /** 继续聊一轮：先追加用户消息，再按完整历史执行。 */
    fun send(text: String, sink: (AgentStreamEvent) -> Unit = {}): SubAgentTrace {
        if (text.isNotBlank()) messages += Message.user(text)
        return stream(sink)
    }

    /**
     * 让正在跑的这一轮尽快停下。
     *
     * 必须转给底层的 [ReActAgent]：它持有模型客户端，只有关掉响应流才能把阻塞在
     * socket 读上的请求叫醒。光置一个标记是不够的——[stream] 用 `runBlocking` 包着，
     * 外层协程的取消打断不了这个阻塞调用。
     */
    fun cancel() = agent.cancel()
}
