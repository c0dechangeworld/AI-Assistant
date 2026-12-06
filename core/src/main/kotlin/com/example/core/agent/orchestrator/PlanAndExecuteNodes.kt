package com.example.core.agent.orchestrator

import com.example.core.agent.AgentStreamEvent
import com.example.core.agent.PlanApproval
import com.example.core.agent.subagent.ExecutorSubAgent
import com.example.core.agent.subagent.SubAgentContext
import com.example.core.agent.subagent.SubAgentRequest
import com.example.core.agent.subagent.SubAgentSession
import com.example.core.agent.subagent.SubAgentType
import com.example.core.message.Message
import java.util.UUID

/**
 * 规划类节点到软上限时的收敛提示。
 *
 * 通用文案（`ReActAgent.CONVERGE_HINT`）要求「按交付格式输出报告」——那是 explorer 的约定，
 * 而规划节点交的是计划条目。实测模型会在两者之间直接纠结（thinking 里逐条比对格式），
 * 一旦服从报告格式，`PlanText.parse` 就解析不到条目，整份计划被丢掉。
 *
 * 两个节点各用一条，不能共用：规划节点交的是「这次要做的步骤」，replan 交的是
 * **完整计划**（已完成条目必须原样保留）。一句「只写没标记的条目」会让 replan 把
 * `（已完成）` 冲掉，`updatePlan` 之后已完成步骤就被重做一遍。
 *
 * 工具名单与 `ReActAgent.EXPAND_TOOLS` 对齐：漏掉 git / 引用 / 调用层级，模型会去调它们，
 * 白拿一次「已关闭」的回执；关闸从触发那一轮起一直生效（每轮按步数重算），
 * 所以写「从这一轮起」而不是「这一轮」，否则它下一轮还会再试。
 */
private const val PLAN_CONVERGE_HINT =
    "扩范围的工具已关闭（search / 目录 / glob / 符号 / 引用 / 调用层级 / git / shell 从这一轮起都不再执行）：" +
        "不要再试着扩大范围，剩下的步数只能用来精读已经定位到的文件。" +
        "你是规划节点：确认够了就按输出格式只写计划条目行（有序列表、标题加粗，如 `1. **标题**：描述`；" +
        "沿用现有计划里已完成的条目在行尾保留 `（已完成）`），" +
        "缺哪些前提写进步骤描述；不要写「摘要 / 关键路径 / 风险」这类报告小节。"

/** 重新规划节点的收敛提示：交的是完整计划，标记原样保留（见 [PLAN_CONVERGE_HINT] 的说明）。 */
private const val REPLAN_CONVERGE_HINT =
    "扩范围的工具已关闭（search / 目录 / glob / 符号 / 引用 / 调用层级 / git / shell 从这一轮起都不再执行）：" +
        "不要再试着扩大范围，剩下的步数只能用来精读已经定位到的文件。" +
        "你是重新规划节点：确认够了就按输出格式输出**完整计划**（有序列表、标题加粗）——已完成的条目在行尾保留 `（已完成）` 且描述逐字不改，" +
        "没做成的条目要么改写成可直接执行的描述，要么在行尾写 `（已取消：原因）`；" +
        "不要写「摘要 / 关键路径 / 风险」这类报告小节。"

/**
 * 规划节点：读现状，把目标拆成可独立执行的步骤。
 *
 * 用 [SubAgentType.EXPLORER] 的工具表（只读）而不是新建一套：规划要读代码才写得准，
 * 但绝不能顺手改文件。提示词换成规划专用，工具裁剪仍走子代理那一套。
 *
 * 计划由节点自己解析后写进 [PlanAndExecuteState]：子代理拿不到 `todo_write`，
 * 计划是编排器的进度锚点，不能让子代理与它各写一份。
 */
class PlanNode(
    private val context: SubAgentContext,
    /**
     * 节点内 ReAct 事件的出口，由编排器接到自己的 flow 上。
     *
     * 不透传的话，UI 在 Plan 模式下一整轮都是静默的：模型读了哪些文件、
     * 计划是怎么拆出来的，用户只看到最后一个答案。默认空实现便于测试与旁路调用。
     */
    private val sink: (AgentStreamEvent) -> Unit = {},
    /** 会话建立后的回调：编排器据此在取消时找到「正在跑的那一个」并关流。 */
    private val onSession: (SubAgentSession) -> Unit = {},
) : Node<PlanAndExecuteState>() {

    override val name: String = "plan"

    /**
     * 本节点的探索会话有没有 `read_file` 能力。
     *
     * 测试与裁剪过的子代理可能拿到空工具表：那时不能追「你还没读过代码」——
     * 它做不到，只会白跑一轮并把答案变成一句道歉。
     */
    private val hasReadTool: Boolean =
        context.toolsFor(SubAgentType.EXPLORER).any { it.spec.name == READ_FILE_TOOL }

    override suspend fun run(state: PlanAndExecuteState): NodeResult {
        val session = context.startSession(
            type = SubAgentType.EXPLORER,
            request = SubAgentRequest(type = SubAgentType.EXPLORER, task = taskOf(state)),
            sessionId = "plan-${UUID.randomUUID()}",
            // 节点绕过了子代理策略，根目录与共享规则（项目规范、引用格式）得在这里自己补，
            // 否则规划出来的路径没有基准，用户/项目级约定在这条会话里整体失效。
            systemPrompt = context.systemPromptFor(SYSTEM_PROMPT.replace(ROOT_PLACEHOLDER, context.rootNote)),
            // 规划要读到入口文件才写得准：EXPLORER 默认 8 步实测只够列目录（目录 → git status
            // → diff 一份），于是计划只能按目录名猜。这里单独放宽到 14 步，
            // 普通 explorer 派发仍按 8 步收敛。
            softSteps = PLAN_SOFT_STEPS,
            convergeHint = PLAN_CONVERGE_HINT,
        )
        onSession(session)
        session.stream(sink)
        // 兜底：提示词要求「先精读」，但那只是概率约束。一次 read_file 都没有时再追一轮——
        // 只按目录和 git 状态写出来的计划，就是本次实测里「只有改动面像真的」的那种清单。
        // 没有 read_file 工具（测试或裁剪过的环境）时不追，避免逼模型做它做不到的事。
        if (hasReadTool && session.trace.callDigest.none { it.startsWith(READ_FILE_TOOL) }) {
            session.send(EVIDENCE_NUDGE, sink)
        }
        val items = PlanText.parse(session.answer)
        state.recordPlanNarrative(session.answer)
        // 解析不出条目时保持原计划：把计划清空等于告诉闸门「任务已结束」。
        if (items.isNotBlank()) {
            // 正文变了才重新请确认（见 applyPlan）：用户说「开始」后本轮已批准，
            // 原样重写的计划不该再拦一次；用户提出修改时正文必变，闸门重新合上。
            state.applyPlan(items)
            // 计划是编排器状态，消息流里没有 todo_write 卡，界面只能靠这两条事件
            // 更新输入框上方的计划卡（正文 + 审批状态）。必须在写完之后立刻发，
            // 否则暂停节点结束时界面还停在上一条计划或空卡。
            sink(AgentStreamEvent.PlanUpdated(items))
            sink(
                AgentStreamEvent.PlanStateChanged(
                    state.approval,
                    // 正文改写过 = 这是新一版计划，界面据此标「已重写」。
                    rewritten = state.approval == PlanApproval.PENDING && state.lastPlanRewritten,
                ),
            )
        }
        state.advance()
        return NodeResult.Continue(session.answer)
    }

    private fun taskOf(state: PlanAndExecuteState): String = buildString {
        append("## 目标\n").append(state.userGoal.trim()).append('\n')
        // 已有计划时把原文与用户回应一起给它：用户说「开始」应原样返回，
        // 说「改成 X」才能在原计划上改，而不是从零再规划一份对不上的清单。
        // 展示用 [PlanText.render] 而不是 planItems 原文：方括号标记不回到模型眼前，
        // 它照抄回来就不会把内部标记混进计划正文。
        if (state.hasPlan) {
            append("\n## 现有计划（上一轮已交用户确认）\n").append(PlanText.render(state.steps)).append('\n')
            if (state.userFeedback.isNotBlank()) {
                append("\n## 用户对这份计划的回应\n").append(state.userFeedback).append('\n')
            }
        }
        val known = state.stepSummaries.entries.joinToString("\n") { "第 ${it.key + 1} 步：${it.value}" }
        if (known.isNotBlank()) append("\n## 已知进展\n").append(known).append('\n')
    }.trimEnd()

    private companion object {
        const val ROOT_PLACEHOLDER = "{{root}}"

        /** 判定「读过源码」用的工具名：与 EXPLORER 工具表、`SubAgentTrace` 的取证记录同源。 */
        const val READ_FILE_TOOL = "read_file"

        /**
         * 一次 read_file 都没有时的追问。
         *
         * 只追一次：再追就变成了强制读，而它读不到时（路径不对、文件过大）只会反复失败。
         */
        val EVIDENCE_NUDGE = """
            这一轮还没有用 read_file 读过任何源码，计划只能建立在目录名与 git 状态上。
            先用 read_file 精读：启动类、每个要审查层的一个代表文件（controller / service /
            repository 或 mapper）、以及 git 变更文件中的 2 个；读完再按输出格式输出计划。
        """.trimIndent()

        /**
         * 规划会话的软上限。
         *
         * 默认 8 步（[SubAgentType.EXPLORER]）实测只够：find 目录 → git status → list_directory ×2
         * → diff 一份配置，之后就被收窄、直接写计划。计划因此完全建立在目录名上。
         * 14 步给「目录 + git + 精读若干入口」留出空间；到点仍会收窄，不会无限扫。
         */
        const val PLAN_SOFT_STEPS = 14

        val SYSTEM_PROMPT = """
            你是规划节点，负责把用户目标拆解为**可独立执行、可验证**的步骤清单。

## 工作环境与权限
- 项目根目录：`{{root}}`
- 严格只读：仅允许调用检索与只读工具（如目录浏览、文件读取、只读 git 状态查看），**严禁修改任何文件、严禁执行构建/测试或写命令**。

## 规划纪律
1. **先精读再规划**：
   - 目录树和 `git status` / `git diff` 仅用于定位入口，不算“已读过代码”。
   - 输出计划前，必须先使用 `read_file` 精读关键上下文：项目入口/启动配置、与目标相关的核心分层或核心模块代表文件（按项目实际架构选取，如 controller/service/repository、核心插件类、前端页面/状态模块等）、以及近期 git 变更文件中的代表文件（若项目无分层结构或无 git 变更，按实际结构选取最相关的核心文件，无需强行凑数）。
2. **控制单步粒度与可验证标准**：
   - 每条步骤必须足够聚焦，确保**单个执行子代理在十余步内能够独立闭环完成**。
   - **代码修改/实现类步骤**：必须明确写清目标文件（或模块范围）以及如何验证（如编译、单测、特定命令或行为检查）。
   - **静态审查/排查/调研类步骤**：写清核查的模块/文件范围与要产出的结论（关键调用链、问题点或确认结论），**不逐条列举核查点**——那是执行步骤读完代码后自己展开的。
3. **全局审查与覆盖边界**：
   - 当目标是全项目审查、安全/Bug 扫描或全局梳理时，必须按模块或目录划出完整覆盖范围，**不能把当前 git 变更文件当作全部范围**。
   - 若因上下文或成本限制存在无法覆盖的区域，必须在清单**最后一条**单独列出边界说明，格式为：`1. **未覆盖范围**：<区域/模块>（原因：<具体原因>）`，避免把局部结论当成全项目结论。
4. **已有计划的增量调整（重要）**：
   - 当对话中已存在计划时，严格按用户反馈调整：
     - 用户确认同意：条目、顺序、描述都不动，按输出格式重新编号输出整份计划（含行尾标记，逐字照抄）。
     - 用户要求修改：仅修改对应条目，其余未涉及的条目（尤其是行尾带 `（已完成）` 的条目）**必须逐字原样保留，严禁修改措辞、标点或合并拆分**（下游按条目文本严格对齐进度）。

## 输出格式（严格遵守）
- **第一行必须直接以 `1. ` 开头**，严禁输出任何标题、开场白、解释说明或代码块包裹。
- 整份计划是一个**有序列表**：每条一行，序号从 1 起连续递增，行格式固定为
  `序号. **加粗标题**：具体描述`。
- **不要写 `[ ]` / `[x]` / `[-]` 这类方括号标记**：待执行的条目直接写描述，不加任何前缀。
- **标题必须用 `**` 包起来加粗**，只写「这一步做什么」，控制在 16 字以内；标题后用中文冒号 `：`
  接要改/要看的东西与验证方式。
- **一条计划就是一句话，整条不超过 60 字**（标题 + 描述合计）：只写「哪个文件/模块 + 怎么验证」。
  不要罗列需要核查的点、不要贴行号清单、不要写方法说明与背景分析——
  那些是执行步骤读代码时自己决定的，写进计划只会让用户读不完。超过 60 字的条目会被截断。
- 只有两种行尾标记：沿用现有计划时，已完成的条目在描述末尾保留 `（已完成）`；
  取消的条目在末尾写 `（已取消：原因）`。
- 只输出条目行，不要表头、小结、分隔线。示例：
  1. **核查启动与配置类**：`ThgplatformAdminApplication.java`、`bootstrap.yml`（nacos 端口 / namespace），核完跑 `:admin:compileKotlin`。
  2. **定位 NPE 根因**：`SshContextListener.kt:22` 未判空，上一轮已确认（已完成）。
- 反例（太长，会被截断，不要这样写）：`1. **审查订阅订单主流程**：完整读 admin/service/impl/SysCompanyBusinessSubscribeServiceImpl.java（1932 行，按 page/save/audit/terminate 分段读），核查金额合计与退款计算精度、@Transactional 自调用失效、状态机缺幂等与乐观锁、单号生成并发重复……`
- 条数控制：常规任务控制在 **8 条以内**（若大型审查/多模块任务确需拆分，优先保证单步可在十余步内完成）；若经精读后确认无需任何改动，输出 1 条确认核查即可。
        """.trimIndent()
    }
}

/**
 * 执行节点：只做游标指向的那一条。
 *
 * 提示词**不**复用 [ExecutorSubAgent]：那个角色的交付物是「改动摘要 / 修改文件 / 验证」，
 * 供人看；而编排器下一步要判断的是「这一步让项目变成了什么样」——目录结构、涉及模块的职责、
 * 具体改动内容都得在报告里，rePlan 才能据此改写计划。所以这里只借用它的工具表与
 * [ExecutorSubAgent.report] 的事实判定（改动文件、验证是否通过由工具流水反解，不信模型自述）。
 */
class ExecuteNode(
    private val context: SubAgentContext,
    /** 节点内 ReAct 事件的出口（见 [PlanNode]）。 */
    private val sink: (AgentStreamEvent) -> Unit = {},
    /** 会话建立后的回调（见 [PlanNode]）。 */
    private val onSession: (SubAgentSession) -> Unit = {},
) : Node<PlanAndExecuteState>() {

    override val name: String = "execute"

    override suspend fun run(state: PlanAndExecuteState): NodeResult {
        // 兜底闸门：条件边已保证「待确认」时不进 execute，但恢复自快照或图被改动
        // 仍可能走到这里——计划没得到用户点头之前，任何写操作都不执行。
        if (state.awaitingApproval) {
            return NodeResult.Finish(state.planNarrative.ifBlank { "计划已生成，请确认后开始执行。" })
        }
        // 游标可能停在已勾完的条目上（rePlan 重写了计划、或恢复自快照）：先归位。
        if (state.step?.isOpen != true) state.advance()
        val step = state.step ?: return NodeResult.Continue()

        state.markStep(step.index, StepStatus.RUNNING)
        state.recordAttempt(step.index)
        // 计划卡的进度来自这条事件：编排器改了标记，界面才知道这一步已经开始。
        sink(AgentStreamEvent.PlanUpdated(state.planItems))

        // 1. 系统提示词 = 角色提示词 + 各步结论 + 完整计划 + 当前游标。
        //    计划与进度放进 system 而不是 user：它们每一步都要重发，放在前缀里能命中缓存；
        //    而 user 消息只放「这一步做什么」，两者职责不混。
        val session = context.startSession(
            type = SubAgentType.EXECUTOR,
            request = SubAgentRequest(
                type = SubAgentType.EXECUTOR,
                task = step.text,
                step = "${step.index + 1}/${state.steps.size} ${step.text}",
            ),
            sessionId = "exec-${UUID.randomUUID()}",
            systemPrompt = systemPromptOf(state, step),
        )
        onSession(session)

        // 2. ReAct 循环（工具调用、步数上限、取消都在 ReActAgent 里）。
        // 3. 工具表由 SubAgentType.EXECUTOR 决定：读写工具都有，只读工具被裁掉。
        session.stream(sink)

        // 4. 最终输出写进 step_summaries。
        // 成败取框架反解的事实：模型说「已修复」不算数，得看文件真的变了、验证真的跑过了。
        val verdict = ExecutorSubAgent().report(session.trace)
        val report = reportOf(outputOf(session), verdict)
        state.recordStepSummary(step.index, report)

        // 5. 完整 ReAct 对话写进 step_messages：system + 每轮 assistant（含工具调用）+ tool 结果，
        //    就是 agent 返回的整段前缀。不额外补一条「结论」消息——那段正文已经作为最后一轮
        //    assistant 消息在里面了，再补一条等于同一份内容记两遍。
        //    用追加而不是覆盖：同一步重试时，第一次为什么失败也要留着。
        state.recordStepMessages(step.index, session.history())

        if (verdict.ok) {
            state.markStep(step.index, StepStatus.DONE)
            // 用 advanceFromCurrent 而不是 advance：前面若还留着失败条目（[~]），
            // advance 会把游标拉回去，把刚做完的这一步又回退掉。
            state.advanceFromCurrent()
        } else {
            // 节点会话不经过 SubAgentDispatcher，失败原因得在这里挂回会话：
            // 子代理窗口与失败气泡都靠它说清「这一跑到了哪里停」，否则窗口只会显示完成态。
            session.markFailed(verdict.failure ?: "本步未通过验证")
        }
        // 成功与失败都要发：失败时条目停在 `[~]`，进度卡也要如实显示「试过但没成」。
        sink(AgentStreamEvent.PlanUpdated(state.planItems))
        // 失败时保持 RUNNING：条目仍是 open，rePlan 会看到它并决定拆小、换方案还是取消。
        // 这里不擅自标成 PENDING——那会把「试过并失败」抹成「还没试过」，
        // rePlan 只能原样再派一次，直到撞上步数上限。
        return NodeResult.Continue(report)
    }

    /**
     * 执行 agent 的系统提示词。
     *
     * 四段拼在一起：角色与纪律（[EXECUTOR_ROLE_PROMPT]）与共享规则、完整计划与当前游标、
     * 已完成的各步结论、交付格式（[EXECUTOR_DELIVERY_PROMPT]）。为什么把状态放进 system
     * 而不是 user：每一步都要重发一遍，放在前缀里能命中缓存；user 消息则只承载「这一步做什么」，
     * 模型不必在两种信息之间分辨哪句是任务、哪句是背景。
     *
     * 交付格式必须排在最后：它带着「不要再调用任何工具」这句收尾，放在状态块之前时
     * 模型读到的是「各步结论」，停手交报告的要求被挤到中间。
     */
    private fun systemPromptOf(state: PlanAndExecuteState, step: PlanStep): String = buildString {
        append(context.systemPromptFor(EXECUTOR_ROLE_PROMPT.replace(ROOT_PLACEHOLDER, context.rootNote)))
        append("\n\n<plan_state>\n")
        append("## 当前步骤\n")
        append("第 ").append(step.index + 1).append(" / ").append(state.steps.size).append(" 步：")
        append(step.text).append('\n')

        append("\n## 完整计划\n")
        state.steps.forEach { item ->
            // 与 plan / replan 同一套编号渲染：三处看到的计划长得一样，模型不会在两套格式间猜。
            append(PlanText.lineOf(item))
            if (item.index == step.index) append("   ← 当前")
            append('\n')
        }

        append("\n## 各步结论\n")
        // 只列已完成的步骤：当前步刚被标成 [~]，它的旧结论（重试时）不该出现在这里，
        // 否则模型会以为这一步已经做完了。
        val done = state.stepSummaries.filterKeys { it != step.index }
        if (done.isEmpty()) {
            append("（尚无已完成的步骤）\n")
        } else {
            done.forEach { (index, summary) ->
                append("### 第 ").append(index + 1).append(" 步\n")
                append(summary.trim()).append('\n')
            }
        }
        append("</plan_state>")
        append("\n\n").append(EXECUTOR_DELIVERY_PROMPT)
    }

    /**
     * 模型这一步的正文。
     *
     * 不能只取 [SubAgentSession.answer]：那是**收尾那一轮**的正文，实测步数耗尽时
     * 最后一轮常常只剩思考，正文为空——十几步读到的目录结构与改动全部蒸发，
     * rePlan 只能原样再派一次。这里退回最后一段自述，再退回取证痕迹，
     * 保证写进 [PlanAndExecuteState.stepSummaries] 的永远不是一句空话。
     */
    private fun outputOf(session: SubAgentSession): String {
        val trace = session.trace
        return when {
            trace.answer.isNotBlank() -> trace.answer
            trace.lastText.isNotBlank() -> trace.lastText
            else -> trace.partialReport()
        }
    }

    /**
     * 落进 [PlanAndExecuteState.stepSummaries] 的正文。
     *
     * 主体是模型自己写的报告（目录结构、模块职责、具体改动都在里面），
     * 只在失败时补一行机器判定的原因：模型常把「验证没跑」写成「已完成」，
     * 而 rePlan 必须看到这条硬事实才会去拆小这一步。
     */
    private fun reportOf(answer: String, verdict: com.example.core.agent.subagent.SubAgentResult): String =
        buildString {
            append(answer.trim().ifBlank { "（本步没有产出正文）" })
            verdict.failure?.let { append("\n\n## 框架判定\n- ").append(it) }
            if (verdict.verifications.isNotEmpty()) {
                append("\n\n## 框架记录的验证\n")
                verdict.verifications.forEach {
                    append("- ").append(it.target).append(" → ").append(if (it.ok) "通过" else "未通过")
                    if (it.detail.isNotBlank()) append("（").append(it.detail).append("）")
                    append('\n')
                }
            }
            if (verdict.changedFiles.isNotEmpty()) {
                append("\n## 框架记录的改动文件\n")
                verdict.changedFiles.forEach { append("- ").append(it).append('\n') }
            }
        }.trimEnd()

    private companion object {
        const val ROOT_PLACEHOLDER = "{{root}}"

        /**
         * 角色与纪律。计划、进度、各步结论、交付格式由 [systemPromptOf] 拼在后面，
         * 这里只管「你是谁、怎么干活」——它每一步都相同，是最稳定的前缀。
         */
        val EXECUTOR_ROLE_PROMPT = """
            你是一个单步执行 agent。编排器已经确认了整体计划，只把其中一步交给你：做完这一步就停。

            ## 纪律
            - {{root}}
            - 范围就是任务里那一步：不要顺手重构别的文件，也不要补做后面步骤的事。
            - 改之前必须先读：用 read_file 带 range 确认当前内容，不要凭签名、记忆或行号猜。
              改动用 apply_edit（要求唯一匹配）或 edit_lines（按行号），新建用 write_file，搬动用 move_path。
              同一文件有多处独立改动时，优先用 apply_patch 一次提交多个 hunk，或在同一批里发多个 apply_edit，不要一轮只改一处。
            - 改完必须验证：优先 run_tests 并指定具体测试类或方法；没有对应测试就用 run_command
              跑该模块的编译（如 `./gradlew :core:compileKotlin`）。验证失败最多自查修复两轮，
              仍失败就停下并写清报错。
            - 不与用户交互：需要用户决定的事写进「遗留问题」，由编排器转达。
        """.trimIndent()

        /**
         * 交付格式与收尾。单独成段是因为它必须排在 `<plan_state>` 之后：
         * 「最后一条消息只放这份报告，不要再调用任何工具」是这个会话唯一的停手信号。
         *
         * 小节用 `###` 而不是 `##`：这份报告会被原样嵌进下一步的 `<plan_state>`，
         * 用 `##` 会与「完整计划 / 各步结论」同级，结构在下一步的提示词里就错位了。
         *
         * 验证与改动文件清单由 [reportOf] 按工具流水另附，这里只要求写「实际跑过什么」，
         * 不让模型再复述一份——两套结论并列时，rePlan 无法判断哪份是真的。
         */
        val EXECUTOR_DELIVERY_PROMPT = """
            ## 交付格式（必须按这个结构，小节不要省略；小节标题用 `###`）
            ### 项目目录结构
            与这一步相关的目录与文件（树状或缩进列表），只列真正看过或改动过的部分；
            本步只改单个文件时写「单文件改动，无结构调整」即可。

            ### 核心模块职责
            - `模块或包` —— 它负责什么、与这一步的关系（没有涉及就写「无」）

            ### 具体改动
            - `路径:行号` —— 改了什么、为什么这么改（没有改动就写「本步无需改动」并说明原因）

            ### 验证
            - 实际跑过的命令或测试 → 通过/失败；失败附上关键报错
            - 一次都没跑就写「未验证」并说明原因，不要凭印象写「应该能通过」

            ### 遗留问题
            - 影响后续步骤的问题（没有就写「无」）

            最后一条消息只放这份报告，不要再调用任何工具。若剩下的步数已经不多，
            优先交出已完成的改动与真实结论，把没做完、没验证的部分写明。
        """.trimIndent()
    }
}

/**
 * 重新规划节点：每执行完一步就过一遍计划。
 *
 * 为什么每步都要过：执行结果会推翻前提（接口签名不对、验证失败、范围比预想大），
 * 而计划是用户确认过的承诺——改写它必须是一个显式动作，不能靠执行节点顺手加条目。
 *
 * 失败条目在这里处置：拆小、换方案，或在行尾写 `（已取消：原因）`。原样留在计划里等于允许
 * execute → replan → execute 无限重试，只能靠步数上限兜底。
 */
class RePlanNode(
    private val context: SubAgentContext,
    /** 节点内 ReAct 事件的出口（见 [PlanNode]）。 */
    private val sink: (AgentStreamEvent) -> Unit = {},
    /** 会话建立后的回调（见 [PlanNode]）。 */
    private val onSession: (SubAgentSession) -> Unit = {},
) : Node<PlanAndExecuteState>() {

    override val name: String = "replan"

    override suspend fun run(state: PlanAndExecuteState): NodeResult {
        val session = context.startSession(
            type = SubAgentType.EXPLORER,
            request = SubAgentRequest(type = SubAgentType.EXPLORER, task = taskOf(state)),
            sessionId = "replan-${UUID.randomUUID()}",
            // 与 [PlanNode] 同一口径：节点绕过子代理策略，根目录与共享规则要自己补。
            systemPrompt = context.systemPromptFor(SYSTEM_PROMPT.replace(ROOT_PLACEHOLDER, context.rootNote)),
            // 不能复用 [PLAN_CONVERGE_HINT]：那条写的是「只写没标记的条目」，
            // 会把行尾的 `（已完成）` 冲掉，updatePlan 之后已完成的步骤重做一遍。
            convergeHint = REPLAN_CONVERGE_HINT,
        )
        onSession(session)
        session.stream(sink)
        val items = PlanText.parse(session.answer)
        if (items.isNotBlank()) state.updatePlan(items)
        state.advance()
        // 计划没变不代表 replan 失败——它可能判断「不需要调整」，这是健康情况。
        // 真正要拦的是「同一步反复失败」：失败到第三次再派一次只会原样再失败，
        // 标成已取消交给收尾，比耗到图的步数上限有用。
        val stuck = state.step?.takeIf { it.isOpen && state.attempts(it.index) >= MAX_ATTEMPTS }
        if (stuck != null) {
            state.markStep(stuck.index, StepStatus.SKIPPED)
            state.advanceFromCurrent()
        }
        // 改写计划与放弃条目都会改变清单，一次事件把最终态交给界面。
        if (state.hasPlan) sink(AgentStreamEvent.PlanUpdated(state.planItems))
        return NodeResult.Continue(session.answer)
    }

    private fun taskOf(state: PlanAndExecuteState): String = buildString {
        append("## 目标\n").append(state.userGoal.trim()).append('\n')
        append("\n## 当前计划\n").append(PlanText.render(state.steps)).append('\n')
        val done = state.stepSummaries.entries.joinToString("\n") { "第 ${it.key + 1} 步：${it.value}" }
        if (done.isNotBlank()) append("\n## 各步结论\n").append(done).append('\n')
    }.trimEnd()

    private companion object {
        /** 同一步失败到这个次数就放弃：再派一次只会原样再失败。 */
        const val MAX_ATTEMPTS = 3

        const val ROOT_PLACEHOLDER = "{{root}}"

        val SYSTEM_PROMPT = """
            你是重新规划节点。根据各步结论判断计划是否需要调整，然后输出完整计划。

            ## 规则
            - 输出的是完整计划，不是差异：它会整份替换现有计划，漏掉的条目等于被删掉。
            - 已完成的条目必须保留行尾的 `（已完成）`，而且描述逐字不改：去掉标记会让它被重做一遍；
              改措辞会让该步的执行结论对不上（计划进度按条目正文对齐，改了就丢）。
            - 没有行尾标记的条目是「待执行，或上次尝试过但没成功」：上次没做成的不要原样留着再派一次，
              要么改写描述（拆小或换方案），要么在行尾写 `（已取消：原因）`。
            - 取消某条时把原因写进行尾的 `（已取消：原因）`，不要另起一段解释——除了条目行，其余内容都会被丢弃。
            - 执行中发现范围扩大：追加新条目；范围缩小：把多余条目改写成 `（已取消：原因）`。
            - 条目保持精炼：新写或改写的条目一条一句话（整条不超过 60 字），不罗列核查点与行号清单；
              已完成的条目逐字照抄，不要借机改写长度。
            - 计划不需要调整时，按输出格式重新编号输出当前计划（条目、顺序、描述、行尾标记都不动）。
            - 只读：不修改任何文件，也不跑构建与测试。
            - 条目数不要超过原计划（全项目审查类计划最多 12 条，其他最多 8 条）：
              要加新条目时先删掉已经没必要的条目，不要让计划越滚越长。

            ## 输出格式（只输出这些行，不要标题、不要解释）
            - 有序列表：序号从 1 起连续递增，标题必须用 `**` 加粗，行格式 `序号. **加粗标题**：描述`。
            - **不要写 `[ ]` / `[x]` / `[-]` 这类方括号标记**：待执行或改写好的条目直接写描述，不加任何前缀。
              1. **已完成的步骤**：描述逐字照抄（已完成）
              2. **待执行或刚改写好的步骤**：描述
              3. **取消的步骤**：描述（已取消：环境不具备）
        """.trimIndent()
    }
}
