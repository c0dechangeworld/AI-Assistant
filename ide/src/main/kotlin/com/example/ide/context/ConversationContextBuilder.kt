package com.example.ide.context

import com.example.core.context.HistorySummarizer
import com.example.core.context.InputGuard
import com.example.core.message.Message
import com.example.core.message.Role
import com.example.core.session.SessionSummary
import com.example.ide.settings.LlmSettings
import com.intellij.openapi.project.Project

/**
 * 组装一次请求的完整上下文，输出可直接喂给 [com.example.core.agent.Agent] 的消息序列。
 *
 * 结构固定，顺序不可调换：
 * 1. `SystemMessage`：静态系统提示词（[SystemPromptBuilder]，七段 XML 标签，本次会话内恒定），
 *    其后追加 `<project_rules>`
 * 2. `SystemMessage`：会话摘要，正文包在 `<conversation_summary>` 里（没有摘要时省略）
 * 3. 未摘要历史：摘要替代掉的前缀已跳过，其余沿用原始角色
 * 4. `HumanMessage`：本轮用户消息，**`<turn_context>` 在上，用户原文包在 `<user_input>` 里、排在其下**
 *
 * 两块 System 都固定在最前面：摘要变化时前缀从摘要那一处断开（压缩的固有代价），
 * 不变化时 system → 摘要 → 历史 逐段命中。
 *
 * 为什么把快照并入用户消息而不是单独一条 System：
 * LLM 的前缀缓存按「请求前缀逐字节相同」命中，历史必须只追加、不重写。
 * 快照如果作为夹在历史与提问之间的独立消息，下一轮一旦被剥离，前缀就会在那一条处断开，
 * 缓存只能命中到上一条 AI 回复之前。并入用户消息后，每一轮写入的内容永远原样保留，
 * 前缀可以一路增长、逐轮命中。
 *
 * 体积控制交给调用方：这里只按摘要锚点跳过已摘要的历史，其余原样拼入，前缀才能逐轮命中。
 */
object ConversationContextBuilder {

    /**
     * @param messages 完整消息序列：静态 system + 摘要 + 未摘要历史 + 本轮 user（含快照）。
     * @param systemMessage 静态系统提示词；七段全空时为 null。
     * @param userMessage 本轮用户消息（`<turn_context>` + 其下方的 `<user_input>`），写入历史的就是它。
     * @param turnContext 本轮快照原文，便于界面展示或调试。
     */
    data class Assembled(
        val messages: List<Message>,
        val systemMessage: Message?,
        val userMessage: Message,
        val turnContext: String,
    )

    fun assemble(
        project: Project?,
        userInput: String,
        history: List<Message>,
        /** 该会话的摘要文件内容；为空表示还没有摘要，整段历史原样拼入。 */
        summary: SessionSummary? = null,
        mode: String,
        mentionedFiles: List<String> = emptyList(),
        settings: LlmSettings.State = LlmSettings.getInstance().settings,
        /** 在 EDT 上采集好的编辑器快照；为空时在调用线程重新采集。 */
        editorSnapshot: TurnContextBuilder.EditorSnapshot? = null,
        /**
         * 本轮附加的一次性提示（见 [com.example.core.context.InputGuard]）；
         * 为空表示输入已足够明确，不加任何约束。
         */
        inputNote: String? = null,
        /** 本轮附带的图片 data URL（粘贴/选择的截图），按多模态格式随用户消息发送。 */
        images: List<String> = emptyList(),
    ): Assembled {
        val options = TurnContextBuilder.Options(
            mode = normalizeMode(mode),
            mentionedFiles = mentionedFiles,
        )
        // 项目规则（AGENTS.md / CLAUDE.md / .cursorrules）拼在静态提示词之后：
        // 内容稳定时 system 前缀逐轮一致，不影响缓存；改了规则才会断开一次。
        val systemMessage = SystemPromptBuilder.buildMessage(settings, project)?.let { base ->
            val rules = ProjectRules.load(project)
            if (rules.isNullOrBlank()) {
                base
            } else {
                Message.system((base.content ?: "") + "\n\n<project_rules>\n" + rules + "\n</project_rules>")
            }
        }
        val turnContext = TurnContextBuilder.render(
            project = project,
            options = options,
            editor = editorSnapshot ?: TurnContextBuilder.captureEditor(project, options),
            git = TurnContextBuilder.captureGit(project?.basePath),
        )
        val userMessage = Message.user(withTurnContext(turnContext, withInputNote(userInput, inputNote)), images)
        // 摘要排在静态规约之后、历史之前：它替代的正是历史的前一段，
        // 顺序即「静态规约 + 摘要 + 未摘要历史 + turn_context + user_input」。
        // 摘要用 System 消息：它是对更早历史的背景说明，不是模型的回答。
        val summaryMessage = summary?.summary
            ?.takeIf { it.isNotBlank() }
            ?.let(HistorySummarizer::summaryMessage)
        // 历史里不该有 SystemMessage（静态提示词每轮重建、摘要只存文件），出现时丢弃以免重复。
        // 注意：历史中的用户消息自带其轮次的快照，必须原样保留（前缀缓存依赖逐字节一致）。
        val conversationHistory = history.filter { it.role != Role.SYSTEM }
        // 摘要覆盖过的那一段直接从请求里去掉；锚点失效时整体保留（见 [HistorySummarizer.cutIndex]）。
        val keptHistory = conversationHistory.drop(
            HistorySummarizer.cutIndex(conversationHistory, summary?.anchor),
        )

        return Assembled(
            messages = listOfNotNull(systemMessage, summaryMessage) + keptHistory + userMessage,
            systemMessage = systemMessage,
            userMessage = userMessage,
            turnContext = turnContext,
        )
    }

    /**
     * 组装用户消息正文：**`<turn_context>` 在上，用户输入在下**。
     *
     * ```text
     * <turn_context>
     * …
     * </turn_context>
     *
     * <user_input>
     * 用户原始提问
     * </user_input>
     * ```
     *
     * 快照为空时只输出 `<user_input>` 块，保证消息结构稳定。
     */
    fun withTurnContext(turnContext: String, userInput: String): String {
        val inputBlock = "<user_input>\n$userInput\n</user_input>"
        return if (turnContext.isBlank()) inputBlock else "$turnContext\n\n$inputBlock"
    }

    /**
     * 把兜底提示挂到用户输入尾部（仍在 `<user_input>` 块内）。
     * 提示是对本轮提问的补充约束，跟在原文之后最自然，也便于 [stripInputNote] 定位。
     */
    fun withInputNote(userInput: String, inputNote: String?): String =
        if (inputNote.isNullOrBlank()) userInput else "$userInput\n\n$inputNote"

    /** 界面上只展示原始提问：取回 `<user_input>` 块内容，并去掉尾部的兜底提示。 */
    fun stripTurnContext(content: String): String {
        val open = "<user_input>"
        val close = "</user_input>"
        val start = content.indexOf(open)
        val end = content.indexOf(close)
        if (start >= 0 && end > start) {
            return stripInputNote(content.substring(start + open.length, end).trim())
        }
        // 兼容没有 `<user_input>` 包裹的旧消息：快照在前、原文在后。
        val legacyClose = "</turn_context>"
        val legacyEnd = content.indexOf(legacyClose)
        val body = if (legacyEnd >= 0) content.substring(legacyEnd + legacyClose.length).trimStart() else content
        return stripInputNote(body)
    }

    /** 去掉提问尾部的兜底提示块；不存在时原样返回。 */
    fun stripInputNote(text: String): String {
        val open = text.indexOf(InputGuard.NOTE_OPEN)
        return if (open < 0) text else text.substring(0, open).trimEnd()
    }

    /**
     * 从历史用户消息里取回当轮的 `<turn_context>` 原文，供界面「本轮上下文」展开查看。
     *
     * 只取 `<user_input>` 块之外的标签：新格式快照在原文之前，旧格式在原文之后，两者都兼容；
     * 用户原文里出现的同名标签一律不算。
     */
    fun extractTurnContext(content: String): String {
        val inputOpen = content.indexOf("<user_input>")
        val inputClose = content.indexOf("</user_input>")
        val open = content.indexOf("<turn_context>")
        val insideInput = inputOpen >= 0 && open > inputOpen && (inputClose < 0 || open < inputClose)
        if (open >= 0 && !insideInput) return blockAt(content, open)
        // 旧格式：快照排在用户原文之后。
        if (inputClose < 0) return ""
        val legacy = content.indexOf("<turn_context>", inputClose)
        return if (legacy < 0) "" else blockAt(content, legacy)
    }

    private fun blockAt(content: String, open: Int): String {
        val close = content.indexOf("</turn_context>", open)
        return if (close > open) content.substring(open, close + "</turn_context>".length) else ""
    }

    /** 界面的 Craft / Chat / Plan 映射为静态提示词 mode_policy 里的 craft / ask / plan。 */
    fun normalizeMode(mode: String): String = when {
        mode.equals("Chat", ignoreCase = true) -> "ask"
        mode.equals("Plan", ignoreCase = true) -> "plan"
        else -> "craft"
    }
}


