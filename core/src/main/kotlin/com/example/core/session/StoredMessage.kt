package com.example.core.session

import com.example.core.message.AiMessage
import com.example.core.message.HumanMessage
import com.example.core.message.Message
import com.example.core.message.Role
import com.example.core.message.SystemMessage
import com.example.core.message.ToolCall
import com.example.core.message.ToolMessage
import java.util.UUID

data class StoredMessage(
    var seq: Int = 0,
    var id: String = "",
    var role: Role = Role.USER,
    var content: String? = null,
    var toolCalls: List<StoredToolCall> = emptyList(),
    var toolCallId: String? = null,
    /**
     * 本条提问附带的图片文件名（存于 `images/<sessionId>/` 下），空表示纯文本消息。
     *
     * 只存文件名、不存 data URL：一张截图的 base64 就有上百 KB，写进 jsonl 会让会话文件
     * 成倍变大，而启动时要把全部会话文件整体解析一遍。字节由会话存储单独管理，
     * 读取时再用 [ChatSessionStore.loadImages] 换回 data URL。
     */
    var images: List<String> = emptyList(),
    /**
     * 图片块的显示名（发送时输入框里的 `@名字`），与 [images] 按下标一一对应。
     *
     * 只服务界面：气泡不再摊缩略图，只列一行文件名，点开在编辑器里看原图。
     * 缺这一列的是旧会话，界面退回按序号命名；读不出来的那张图连名字一起跳过，不能错位。
     */
    var imageLabels: List<String> = emptyList(),
    var createdAt: Long = 0L,
    var kind: String = KIND_MESSAGE,
    var ok: Boolean? = null,
    /** false = 闸门拦下、工具没跑；旧会话没有这一列，按「跑过」处理。 */
    var executed: Boolean = true,
    var toolName: String? = null,
    var toolArgs: String? = null,
    var round: Int = 0,
    var changes: List<StoredFileChange> = emptyList(),
    /**
     * 本条回答的用量附注（token / 耗时）；只挂在最终回答那一条上，其余消息为 null。
     *
     * 独立成字段而不是塞进 [content]：拼提示词时逐字取 content，混进来会污染前缀缓存。
     */
    var usage: StoredUsage? = null,
    /**
     * 这条助手记录是不是模型给出的最终回复。
     *
     * 只挂在每轮最后那条回答上：true = 用户收到的是模型的结论；false = 被取消 / 调用失败后
     * 补的收尾提示（那不是模型回复，这一轮不算「完整对话」）。null 表示旧数据没有这一列，
     * 计数时退回内容判断（见 [ConversationCounter]）。
     * 与 [round] 分开：[round] 只说明「属于第几次模型调用」，过程说明也带它。
     */
    var finalReply: Boolean? = null,
    /**
     * 这条用户消息回答的是哪一张 ask_user 卡片（callId）。
     *
     * 同一批里模型可能问了不止一句：界面按相邻关系恢复会把答案配到最后一张卡上，
     * 与用户实际点的那张不一致。落盘时记下 callId，恢复时按 id 精确配对。
     * null = 普通提问，或旧数据（退回「前一张未答卡」）。
     */
    var answersCallId: String? = null,
    /**
     * 框架补的说明（如「本轮工具已关闭」）：要显示、要落盘，但不是模型回复，
     * 不参与对话计数，也不抢整轮的操作行归属。
     */
    var frameworkNotice: Boolean? = null,
) {
    companion object {
        const val KIND_MESSAGE = "message"
        const val KIND_THINKING = "thinking"
        const val KIND_TOOL = "tool"
        const val KIND_PROCESS_TEXT = "process_text"

        fun thinking(
            content: String,
            round: Int = 0,
            createdAt: Long = System.currentTimeMillis(),
        ): StoredMessage = StoredMessage(
            id = UUID.randomUUID().toString(),
            role = Role.ASSISTANT,
            content = content,
            createdAt = createdAt,
            kind = KIND_THINKING,
            round = round,
        )

        fun processText(
            content: String,
            round: Int = 0,
            createdAt: Long = System.currentTimeMillis(),
        ): StoredMessage = StoredMessage(
            id = UUID.randomUUID().toString(),
            role = Role.ASSISTANT,
            content = content,
            createdAt = createdAt,
            kind = KIND_PROCESS_TEXT,
            round = round,
        )

        fun tool(
            name: String,
            arguments: String,
            result: String,
            ok: Boolean,
            callId: String = "",
            round: Int = 0,
            createdAt: Long = System.currentTimeMillis(),
            changes: List<StoredFileChange> = emptyList(),
            executed: Boolean = true,
        ): StoredMessage = StoredMessage(
            id = UUID.randomUUID().toString(),
            role = Role.TOOL,
            content = result,
            toolCallId = callId,
            createdAt = createdAt,
            kind = KIND_TOOL,
            ok = ok,
            executed = executed,
            toolName = name,
            toolArgs = arguments,
            round = round,
            changes = changes,
        )
    }
}

/**
 * 一条回答的用量快照：回复底部 token / 耗时 chip 的全部数据来源。
 *
 * 字段口径与 [com.example.core.llm.LlmUsage] 一致：缓存明细拿不到时用 -1 表示未知，
 * 而不是 0——两者在明细卡片上显示成「—」与「0」。
 * 用 [measured] 而不是「所有字段是否为零」来区分来源：网关返回了 usage 但没给缓存明细时，
 * 字段全零与本地估算看起来一样，只有这个标记能分清。
 */
data class StoredUsage(
    var promptTokens: Int = 0,
    var completionTokens: Int = 0,
    var cachedTokens: Int = 0,
    var cacheMissTokens: Int = -1,
    var cacheWriteTokens: Int = 0,
    var reasoningTokens: Int = 0,
    /** 本轮往返耗时（秒）；0 表示没算（旧数据或异常收尾）。 */
    var seconds: Double = 0.0,
    /** true = 网关返回过 usage；false = 本地 tiktoken 估算，明细卡片要标注估算值。 */
    var measured: Boolean = false,
)

/**
 * 一条落盘的写文件变更摘要。
 *
 * 只存展示与回看所需的最小集合：路径、状态、增删统计与行级 diff。
 * 不落前后全文：一个文件每轮就要多存两份正文，会话文件会成倍变大；
 * 代价是恢复后的「查看变更」无法重开左右对照，只显示这份 diff 文本。
 * [kind] 存枚举名（CREATE / MODIFY / DELETE），由 UI 层映射回展示枚举。
 */
data class StoredFileChange(
    var path: String = "",
    var kind: String = "",
    var added: Int = 0,
    var removed: Int = 0,
    var diff: String = "",
    var toolName: String = "",
    var absolutePath: String = "",
)

/**
 * 是否为一条可去重的工具执行记录。
 *
 * 只有带 callId 的 tool 记录能按调用去重；没有 callId 的老数据无处比对，
 * 保持原样写入，避免把同一工具的不同轮次误当成重复。
 */
fun StoredMessage.isToolRecord(): Boolean = kind == StoredMessage.KIND_TOOL && !toolCallId.isNullOrBlank()

/**
 * 去重键：UI 投影（kind=tool）与历史投影（role=TOOL 的普通消息）各算一份。
 *
 * 一次工具调用会落两条记录：kind=tool 供界面恢复卡片（工具名/参数/变更），
 * role=TOOL 的普通消息供历史恢复（下一轮请求要用）。两条投影必须都留，
 * 同一 callId 在它们之间并存是设计，不能互相当成重复。
 * 但同一条投影内部重复落盘（中断后重跑、事件重放）会让历史里出现两个
 * 相同 tool_call_id 的 tool 消息，请求直接被服务端判 400：所以按投影分别去重。
 */
fun StoredMessage.dedupeKey(): String? = when {
    isToolRecord() -> "ui:$toolCallId"
    role == Role.TOOL && !toolCallId.isNullOrBlank() -> "msg:$toolCallId"
    else -> null
}


/**
 * 消息 → 落盘记录。
 *
 * @param imageNames 用户消息附带的图片文件名（由 [ChatSessionStore.saveImages] 先写字节再换来），
 *   图片本体不进 jsonl，见 [StoredMessage.images]。
 * @param imageLabels 这些图片在界面上的显示名，与 [imageNames] 一一对应，见 [StoredMessage.imageLabels]。
 * @param round 这条消息来自第几次模型调用（1 开始）；0 表示未知。
 *   只有最终回答需要它：恢复后「第 N 轮」标题与折叠摘要里的模型调用次数都靠它，
 *   其余历史消息的轮次已由 thinking / tool / process_text 三条投影各自记录，重复记会造成同一个轮次算两次。
 */
fun Message.toStored(
    createdAt: Long = System.currentTimeMillis(),
    imageNames: List<String> = emptyList(),
    round: Int = 0,
    imageLabels: List<String> = emptyList(),
): StoredMessage = StoredMessage(
    id = UUID.randomUUID().toString(),
    role = role,
    content = content,
    toolCalls = toolCalls.map { StoredToolCall(it.id, it.name, it.arguments) },
    toolCallId = toolCallId,
    images = imageNames,
    imageLabels = imageLabels,
    createdAt = createdAt,
    kind = StoredMessage.KIND_MESSAGE,
    round = round,
)
