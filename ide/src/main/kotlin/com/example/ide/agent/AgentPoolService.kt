package com.example.ide.agent

import com.example.core.agent.Agent
import com.example.core.agent.AgentPool
import com.example.core.agent.PlanApproval
import com.example.core.agent.PlanSnapshot
import com.example.core.agent.ReActAgent
import com.example.core.agent.orchestrator.PlanAndExecuteAgent
import com.example.core.agent.orchestrator.PlanAndExecuteState
import com.example.core.agent.orchestrator.SubAgentSessionHooks
import com.example.core.agent.subagent.SubAgentContext
import com.example.core.agent.subagent.SubAgentDispatcher
import com.example.core.agent.subagent.SubAgentType
import com.example.core.context.ContextPolicy
import com.example.core.llm.LlmClient
import com.example.core.llm.LlmClients
import com.example.core.llm.LlmConfig
import com.example.core.llm.LlmProtocol
import com.example.core.session.ChatSessionStore
import com.example.core.session.SessionPlan
import com.example.core.tool.ToolRegistry
import com.example.ide.chat.SubAgentSessionService
import com.example.ide.chat.SubAgentTranscriptOpener
import com.example.ide.context.SystemPromptBuilder
import com.example.ide.session.ChatSessionStoreService
import com.example.ide.settings.LlmSettings
import com.example.ide.tools.CommandGuards
import com.example.ide.tools.IdeToolContext
import com.example.ide.tools.watchFileChanges
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project

@Service(Service.Level.PROJECT)
class AgentPoolService(private val project: Project) : Disposable {

    /**
     * 一个缓存项：主 agent 与它配套的子代理派发器。
     *
     * 两者必须同生共死：派发器持有同一个 client / budget 与那份 registry 的惰性引用，
     * 子代理会话窗口续聊时也要靠它重建同一个子代理。分开缓存会出现「agent 已换、会话还指着旧工具表」。
     */
    private class Bundle(val agent: Agent, val subAgents: SubAgentDispatcher)

    private val pool = AgentPool<Bundle>(maxSize = 12)

    /**
     * 取一个当前配置对应的 agent。
     *
     * @param owner 调用方标识（聊天会话 id）。它进缓存 key：agent 里有多处实例级状态
     *   （已执行写入的缓存、计划的审批状态与条目数阈值），跨会话共享时后者会把
     *   「计划未确认不准写」闸门直接绕过去；同时每个会话一份实例后，并发多轮
     *   也不会同时改同一份 LRU 缓存。同一会话的多轮复用同一实例——审批状态
     *   靠这一点跨请求生效；跨进程（改设置、重启 IDE）则靠 [owner] 对应的
     *   会话文件：计划状态每次变化都落盘（见 [ChatSessionStore.writePlan]），
     *   重建 agent 时再按它恢复。
     */
    fun agent(
        settings: LlmSettings.State,
        readOnly: Boolean = false,
        owner: String? = null,
        plan: Boolean = false,
    ): Agent = bundle(settings, readOnly, owner, plan).agent

    /**
     * 取与 [agent] 配套的子代理派发器。
     *
     * 子代理会话窗口（编辑器页）续聊时用：同一个 owner 拿到的是同一个派发器，
     * 工具表与命令守卫都与本次派发时完全一致。
     */
    fun subAgents(settings: LlmSettings.State, readOnly: Boolean = false, owner: String? = null): SubAgentDispatcher =
        bundle(settings, readOnly, owner, plan = false).subAgents

    private fun bundle(settings: LlmSettings.State, readOnly: Boolean, owner: String?, plan: Boolean): Bundle {
        val profile = settings.getActiveModel()
        val key = listOfNotNull(
            owner,
            profile.displayName, profile.name, profile.baseUrl, profile.apiKey, profile.reasoningEffort,
            LlmProtocol.fromId(profile.protocol).id,
            settings.temperature.toString(), settings.contextLengthOf(profile).toString(),
            settings.charsPerToken.toString(),
            settings.effectiveSearchApiKey(), readOnly.toString(),
            // 模式进 key：同一个会话在 Craft 与 Plan 之间切换时要拿到不同的 agent，
            // 否则切回来还是上一模式那个实例，状态与工具表都不对。
            plan.toString(),
        ).joinToString("|")

        return pool.getOrCreate(key) {
            val client: LlmClient = LlmClients.create(
                LlmConfig(
                    profile.baseUrl, profile.apiKey, profile.name, settings.temperature,
                    // 「关闭」不传字段，其余原样交给客户端；网关不认该字段时由客户端自己退化。
                    reasoningEffort = profile.reasoningEffort.trim().lowercase()
                        .takeIf { it.isNotEmpty() && it != "off" },
                    protocol = LlmProtocol.fromId(profile.protocol),
                )
            )
            val registry = ToolRegistry()
            val budget = ContextPolicy.Budget(
                maxTokens = settings.contextLengthOf(profile),
                charsPerToken = settings.charsPerToken,
                // 预算按 tiktoken 计数：编码要跟当前模型对齐，否则中文会话会估小一半。
                model = profile.name,
            )
            // 子代理与本 agent 共用模型客户端与上下文预算：派发只是在同一客户端上再开一个 ReActAgent，
            // 差别只有过滤后的工具表与步数上限。工具表惰性取用——此刻 registry 还没自动注册完。
            val sessions = SubAgentSessionService.getInstance(project)
            val subAgents = SubAgentDispatcher(
                client = client,
                budget = budget,
                availableTools = { registry.all() },
                rootPath = project.basePath,
                // Chat 模式只允许派生只读子代理：父 agent 的白名单拦得住 dispatch 本身，拦不住子代理里的写工具。
                allowWrites = !readOnly,
                // 子代理的写工具套一层前后快照：它改完就散场，主对话只能靠这份快照画 diff、做撤销。
                decorateTools = { tool -> watchFileChanges(project, tool) },
                // explorer 也拿 run_command（大范围扫描离不了 find / grep），
                // 命令能不能执行由 IDE 的同一套规则判定，与主对话共用一份白名单。
                readOnlyCommandGuard = CommandGuards::readOnlyViolation,
                // 只读管道（`find ... | wc -l`）要能跑：否则 explorer 连各目录有多少文件都量不出来，
                // 规划只能按目录名猜（见 CommandGuards.readOnlyShellWrap）。
                readOnlyShellWrap = CommandGuards::readOnlyShellWrap,
                // 子代理的每一轮事件都要落盘并刷到它自己的窗口：派发结束后上下文不再丢弃，
                // 而是留在会话里供继续追问（见 SubAgentSessionService）。
                onSessionEvent = { session, event ->
                    sessions.onDispatchEvent(owner, readOnly, session, event)
                },
                onSessionClosed = { session -> sessions.onDispatchClosed(session) },
                // 子代理看不到主对话的 system：把「与角色无关」的共享规矩（语气、安全边界、
                // 引用格式、项目文档与 AGENTS.md）带进去。派发/计划/ todo 那几段不给——
                // 子代理没有那些工具，给它只会得到一串做不到的指令（见 SystemPromptBuilder.buildSharedRules）。
                sharedRules = { SystemPromptBuilder.buildSharedRules(project) },
            )
            registry.autoRegister(IdeToolContext(project, settings.effectiveSearchApiKey(), subAgents))
            // 只读模式不暴露记忆写入：否则模型看得到工具、每次必在 runTool 拦下来，
            // 既白占一条工具声明的 token，又容易诱发「换个参数再试」。
            if (readOnly) registry.unregister(MEMORY_WRITE_TOOL)
            // 计划状态随会话落盘：改设置（invalidate）或重启 IDE 后 agent 会重建，
            // 没有这一步，“待确认”就只活在内存里，重建后的第一件事就是直改文件。
            val sessionId = owner?.takeIf { it.isNotBlank() }
            val store = ChatSessionStoreService.getInstance(project)
            if (plan) {
                // Plan 模式：整张图跑在编排器里，主 agent 只负责把事件转出去。
                // 子代理资源与上面那份完全同源（同一个 client / budget / registry / 守卫），
                // 差别只在 `allowWrites` 恒为 true：Plan 的执行节点必须能改文件，
                // 而「改之前先让用户确认计划」由编排器的 plan → execute 顺序保证。
                val planContext = SubAgentContext(
                    client = client,
                    budget = budget,
                    available = registry.all(),
                    rootPath = project.basePath,
                    decorate = { tool -> watchFileChanges(project, tool) },
                    readOnlyCommandGuard = CommandGuards::readOnlyViolation,
                    readOnlyShellWrap = CommandGuards::readOnlyShellWrap,
                    sharedRules = { SystemPromptBuilder.buildSharedRules(project) },
                )
                // 计划状态同样随会话落盘：改设置或重启 IDE 后 agent 会重建，
                // 不恢复的话「计划待确认」只活在内存里，重建后用户得重新走一遍规划。
                val planState = PlanAndExecuteState(initial = sessionId?.let { loadPlan(store, it) })
                return@getOrCreate Bundle(
                    PlanAndExecuteAgent(
                        context = planContext,
                        state = planState,
                        onPlanChanged = { snapshot ->
                            if (sessionId != null) store.writePlan(sessionId, snapshot.toSessionPlan())
                        },
                        // 节点会话与 dispatch_subagent 走同一套出口：落盘、刷子代理窗口、
                        // 失败原因回传。不接的话，Plan 模式下子代理只在主对话里留下一段
                        // 转发文本，重启后连「它读过什么」都找不回来。
                        sessionHooks = SubAgentSessionHooks(
                            onStarted = { session ->
                                sessions.attachSession(owner, session)
                                // 只有执行会话开窗：规划/重规划的过程已经在主对话流里，计划本身有卡片可看；
                                // 执行会话要改文件，用户需要能实时看到它在动什么。跑完由服务收走。
                                // focus = false：Plan 每一步都自动开一页，抢焦点会把用户从主对话拽走。
                                if (session.type == SubAgentType.EXECUTOR) {
                                    val type = session.type.id
                                    ApplicationManager.getApplication().invokeLater {
                                        SubAgentTranscriptOpener.open(
                                            project, session.id, type, auto = true, focus = false,
                                        )
                                    }
                                }
                            },
                            onEvent = { session, event ->
                                // Plan 的执行节点可以改文件，「只读」标记恒为 false（同 attachSession）。
                                sessions.onDispatchEvent(owner, parentReadOnly = false, session, event)
                            },
                            onClosed = { session -> sessions.onDispatchClosed(session) },
                        ),
                    ),
                    subAgents,
                )
            }
            val agent = ReActAgent(
                client, registry,
                budget,
                // 硬上限已关闭（null = 不限）：只保留软上限的「请收敛」提示，不再强制收尾。
                // 模型陷入循环时由用户取消、停滞检测与上下文预算兜底。
                maxSteps = null,
                softSteps = SOFT_AGENT_STEPS,
                // Chat 模式在工具层面只读，不依赖提示词约束。
                readOnlyTools = readOnly,
                // 同一批里多条命令能否并发，取决于它们是不是只读：判据与子代理的守卫是同一份规则，
                // 免得「主对话认为可并发、子代理却拒执行」两套口径。
                readOnlyCommandGuard = CommandGuards::readOnlyViolation,
                // 危险命令不是在工具层直接拒，而是在执行前交给界面问用户一次。
                // 判据与只读守卫同源，只是回答的问题不同（见 CommandGuards.dangerousReason）。
                dangerousCommandGuard = CommandGuards::dangerousReason,
                initialPlan = sessionId?.let { loadPlan(store, it) },
                onPlanChanged = { snapshot ->
                    // 回调在 agent 线程上、频率等于“计划变化次数”（每步一次），
                    // 直接写：一次几十字节的覆写，排到后台反而可能乱序。
                    if (sessionId != null) store.writePlan(sessionId, snapshot.toSessionPlan())
                },
            )
            Bundle(agent, subAgents)
        }
    }

    fun invalidate() = pool.clear()

    override fun dispose() {
        pool.clear()
    }

    companion object {
        /** 与 `MemoryWriteTool` 的 `@ToolMeta(name)` 保持一致。 */
        private const val MEMORY_WRITE_TOOL = "memory_write"

        /**
         * 软上限：到这一步先注入「请收敛」提示，模型通常会在下一轮直接给结论。
         *
         * 取 8 而不是 15：实测两个「SecurityConfig 有什么 bug」的会话里，第 1 轮就已经
         * 拿到闭环结论（IDE classpath 为空），剩下 8–12 轮全是自查自加范围，而旧的 15
         * 让收敛提示从未有机会注入。提示只是追加到当次请求的软提醒，真正需要长的
         * 修改类任务仍可以继续走下去。
         */
        private const val SOFT_AGENT_STEPS = 8

        fun getInstance(project: Project): AgentPoolService =
            project.getService(AgentPoolService::class.java)
    }
}

/**
 * 磁盘上的计划状态 → agent 可恢复的快照；没有计划时返回 null（等同于全新 agent）。
 *
 * 审批状态经过一层映射而不是直接存取：磁盘上只写 `none / pending / approved`
 * 这种稳定标识，认不出的值一律当「没有计划」（见 [PlanApproval.fromId]）。
 */
private fun loadPlan(store: ChatSessionStore, sessionId: String): PlanSnapshot? =
    store.readPlan(sessionId)?.let { saved ->
        PlanSnapshot(
            items = saved.items,
            approval = PlanApproval.fromId(saved.approval),
            exploredSincePlan = saved.exploredSincePlan,
        )
    }

/** 快照 → 落盘形态：审批状态只存 [PlanApproval.id]，两侧靠同一套取值对齐。 */
private fun PlanSnapshot.toSessionPlan(): SessionPlan =
    SessionPlan(items = items, approval = approval.id, exploredSincePlan = exploredSincePlan)
