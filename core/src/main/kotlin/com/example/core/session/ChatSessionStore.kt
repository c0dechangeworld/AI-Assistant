package com.example.core.session

/**
 * 会话摘要：每个会话一份、可覆写，与 history 分开存放。
 *
 * 拼接提示词时它排在静态规约之后、未摘要历史之前；
 * [anchor] 用来定位「未被摘要的历史」从哪条开始（见 com.example.core.context.HistorySummarizer.cutIndex）。
 */
data class SessionSummary(
    /** 摘要正文；空串表示还没有摘要过。 */
    val summary: String = "",
    /** 未摘要历史的起点指纹；空串表示历史一条都没摘要。 */
    val anchor: String = "",
    val updatedAt: Long = 0L,
)

/**
 * 会话最近一次的上下文用量快照。
 *
 * 只存数字、不存历史：分母 [budgetTokens] 与 [encoding] 在恢复时要按**当前**设置重算——
 * 换了模型或改了上下文窗口，旧的分母就是错的；而 [estimatedTokens] / [measuredTokens]
 * 是按当时那份历史算出来的，历史没变，重启后仍然成立。
 */
data class SessionUsage(
    /** 当前完整上下文（system + 历史 + tools 声明）的本地估算。 */
    val estimatedTokens: Int = 0,
    /** 服务端最后一次 LLM 调用的 prompt_tokens。 */
    val measuredTokens: Int = 0,
    /** 那次调用的 completion_tokens：输出会原样进入历史，属于本轮结束后的上下文。 */
    val measuredCompletionTokens: Int = 0,
    /** 那次请求发出前的估算，用于计算「实测 / 估算」偏差。 */
    val measuredAgainstEstimate: Int = 0,
    /** 当时可用预算，仅在设置读不到时兜底，正常恢复按当前设置重算。 */
    val budgetTokens: Int = 0,
    val encoding: String = "",
    val updatedAt: Long = 0L,
) {
    /** 全零快照等同于「没有量过」：清理历史时写入它，读取时当作 null。 */
    val isEmpty: Boolean get() = estimatedTokens <= 0 && measuredTokens <= 0
}

/**
 * 会话最近一轮的文件变更处理结论（只服务输入框上方那张变更卡片）。
 *
 * 只存「某轮某个文件是保留还是撤销」：待确认列表本身不落盘（撤销要靠改动前的全文，
 * 重启后本来就做不了），但结论落了盘，重开会话时卡片上的「已保留 / 已撤销」不会丢。
 * [round] 用来防止旧结论套到新改动上：轮次对不上时整份当作过期。
 */
data class SessionChangeState(
    /** 结论属于第几轮（1-based 提问序号）；与当前轮对不上就视为过期，不参与渲染。 */
    val round: Int = 0,
    /** 本轮已处理文件：绝对路径 → 是否保留（false = 已撤销）。 */
    val settled: Map<String, Boolean> = emptyMap(),
    val updatedAt: Long = 0L,
) {
    /** 没有任何结论：与「从未处理过」同义。 */
    val isEmpty: Boolean get() = settled.isEmpty()
}

/**
 * 编排器（主 agent）最近一次的计划状态，只服务「确认前不许改工作区」那道闸门。
 *
 * 计划卡片本身能从历史里的 `todo_write` 工具调用重建，这里存的是闸门要的事实：
 * 当前计划是哪一份、用户确认到哪一步、探索完有没有重新规划。它们一旦只留在内存，
 * 改设置或重启后 agent 重建，闸门就彻底失效——轻则刚确认的计划又被要求确认一次，
 * 重则待确认的计划被当成没有计划，模型直接开干。
 *
 * step 进度由 [items] 自带的 `[ ] / [~] / [x]` 承载，不另存一份：两份数据一旦
 * 对不上，恢复后的闸门就会判错。
 */
data class SessionPlan(
    /** `todo_write` 的原始 items（每行一项，含状态标记）；空串 = 没有计划。 */
    val items: String = "",
    /** 审批状态，取值与 `com.example.core.agent.PlanApproval.id` 一致：none / pending / approved。 */
    val approval: String = APPROVAL_NONE,
    /** explorer 已返回、结论还没写成计划。 */
    val exploredSincePlan: Boolean = false,
    val updatedAt: Long = 0L,
) {
    /** 三样都空：与「从未写过计划」同义（清空历史时写入它）。 */
    val isEmpty: Boolean
        get() = items.isBlank() && approval == APPROVAL_NONE && !exploredSincePlan

    companion object {
        /** 「没有计划」的固定取值；会话层不引 agent 包，只认这个字面量。 */
        const val APPROVAL_NONE: String = "none"
    }
}

/**
 * 排队提问的落盘投影。
 *
 * 图片只存文件名（字节另存在 images/ 下，与消息里的图片同一套）；编辑器现场是
 * 发送那一刻的强时效快照，重启后已经过时，不落盘。
 */
data class QueuedTurnDraft(
    val id: Long = 0,
    val text: String = "",
    val imageNames: List<String> = emptyList(),
    val imageLabels: List<String> = emptyList(),
    val mode: String = "",
    val answersAskUser: Boolean = false,
    /** 回答的是哪一张提问卡（callId）；重启后按 id 找回同一张卡。 */
    val answerCallId: String? = null,
    val mentionResolution: Map<String, String> = emptyMap(),
    val mentionNames: List<String> = emptyList(),
)

/** 一条危险命令审批的落盘投影：重启后把卡片恢复成「已决、只读」，不再可点。 */
data class StoredApproval(
    val id: String = "",
    val callId: String = "",
    val command: String = "",
    val cwd: String = "",
    val reason: String = "",
    val decision: String = "",
)

/**
 * 会话的界面快照：排队提问、审批结论与折叠状态。
 *
 * 与消息历史分开存：这些是「界面状态」而不是「对话内容」，不参与请求前缀；
 * 停止按钮保留队列、项目关闭兜底落盘都走这一份，重启后原样贴回。
 */
data class SessionUiState(
    val queue: List<QueuedTurnDraft> = emptyList(),
    /** 队列被停止而暂停；恢复后不自动跑，等用户手动放行。 */
    val queuePaused: Boolean = false,
    /**
     * 停在提问卡（ask_user）上等用户回答。
     *
     * 与 [queuePaused] 分开存：两者的解除条件与提示文案都不同。合并成一个布尔只能记住
     * 「停过」，重启后那张卡片的保护（排在卡前的消息不能当答案发出去）就得靠条目猜。
     * 老文件没有这一列，读出来是 false，与升级前行为一致。
     */
    val pausedForAnswer: Boolean = false,
    val approvals: List<StoredApproval> = emptyList(),
    /**
     * 被跳过的提问卡 callId。
     *
     * 同一批里模型问了不止一句、用户只答了其中一张时，其余卡在界面上锁成「已跳过」。
     * 这是一条界面结论，不产生新的对话消息；但重启后必须原样恢复，不能靠「同批未答」再猜一次。
     */
    val skippedAsks: List<String> = emptyList(),
    /** 折叠状态：key 由界面按「记录种类 + 稳定标识」生成，value = 是否展开。 */
    val expanded: Map<String, Boolean> = emptyMap(),
    val updatedAt: Long = 0L,
) {
    val isEmpty: Boolean
        get() = queue.isEmpty() && !queuePaused && !pausedForAnswer && approvals.isEmpty() &&
            skippedAsks.isEmpty() && expanded.isEmpty()
}

/** 会话存储：消息历史、摘要、用量与界面侧结论各一份，生命周期跟会话走。 */
interface ChatSessionStore : AutoCloseable {
    fun listSessions(): List<SessionMeta>
    fun getActiveSessionId(): String?
    fun setActiveSessionId(sessionId: String?)

    /**
     * 标签栏上处于打开状态的会话 id（顺序即标签顺序）；null 表示从未记录过。
     *
     * 关闭标签只是「收起」，会话还在历史里，重启后要恢复哪些标签就靠这份清单。
     * null 与空列表的区别必须保留：老数据没有这份清单，只能按「全部打开」处理；
     * 空列表表示用户确实一个都不留（实际上至少会留一个空会话，不会真的读到空）。
     */
    fun readOpenSessionIds(): List<String>?

    /** 覆写打开清单：每次增删标签整份覆盖，内容只有几十个 id。 */
    fun writeOpenSessionIds(ids: List<String>)

    fun loadMessages(sessionId: String): List<StoredMessage>
    fun createSession(title: String): SessionMeta

    /**
     * 重命名会话：索引与会话文件头一起更新，
     * 保证索引丢失后按文件重建时标题不会退回旧值。
     */
    fun renameSession(sessionId: String, title: String)

    fun appendMessages(sessionId: String, messages: List<StoredMessage>)
    fun replaceMessages(sessionId: String, messages: List<StoredMessage>)
    fun clearMessages(sessionId: String)
    fun deleteSession(sessionId: String)

    /**
     * 把本轮图片写进会话的图片目录，返回落盘文件名（与 [dataUrls] 一一对应）。
     *
     * 图片不写进 jsonl：一张截图的 base64 就有上百 KB，会话文件会被撑大几倍，
     * 而启动时要把全部会话文件整体解析。文件名取内容指纹，同一张图不会存两份。
     * 写不进去时对应位置为空串，读回时跳过。
     */
    fun saveImages(sessionId: String, dataUrls: List<String>): List<String>

    /**
     * 按 [names] 读回 data URL；文件缺失或认不出的后缀直接跳过。
     *
     * 返回列表可能比入参短：宁可在气泡上少一张图，也不能因为一张坏图把整段历史读不出来。
     */
    fun loadImages(sessionId: String, names: List<String>): List<String>

    /** 读取会话摘要；文件缺失或从未摘要时返回 null。 */
    fun readSummary(sessionId: String): SessionSummary?

    /** 覆写会话摘要：摘要只有一份，后一次压缩会吸进前一份。 */
    fun writeSummary(sessionId: String, summary: SessionSummary)

    /** 读取会话最近一次的上下文用量；从未发过请求（或历史已清空）时返回 null。 */
    fun readUsage(sessionId: String): SessionUsage?

    /** 覆写上下文用量：每个会话只留最近一次，重启后进度环靠它恢复。 */
    fun writeUsage(sessionId: String, usage: SessionUsage)

    /** 读取会话最近一轮的变更处理结论；从未处理过（或轮次已过期）时返回 null。 */
    fun readChangeState(sessionId: String): SessionChangeState?

    /** 覆写变更处理结论：每个会话只留最近一轮，重启后卡片的行状态靠它恢复。 */
    fun writeChangeState(sessionId: String, state: SessionChangeState)

    /** 读取编排器的计划状态；从未写过计划（或历史已清空）时返回 null。 */
    fun readPlan(sessionId: String): SessionPlan?

    /** 覆写计划状态：每个会话只留最近一份，重启后闸门与 step 进度靠它恢复。 */
    fun writePlan(sessionId: String, plan: SessionPlan)

    /** 读取界面快照；从未保存过（或已被清空）时返回 null。 */
    fun readUiState(sessionId: String): SessionUiState?

    /** 覆写界面快照：排队提问、审批结论与折叠状态整份写，不再拆成多份侧文件。 */
    fun writeUiState(sessionId: String, state: SessionUiState)

    override fun close() = Unit

    companion object {
        /**
         * 新会话的默认标题。
         *
         * 只在「新建标签页」这一处定义，界面（标签页标题）、持久化（会话头/索引）与
         * 初始化兜底都引用它，避免各处文案不一致。
         */
        const val DEFAULT_TITLE: String = "Empty Chat"
    }
}
