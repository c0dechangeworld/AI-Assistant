package com.example.core.session

import com.example.core.message.Role

/**
 * 「完整的一次对话」计数。
 *
 * 口径（历史会话列表行上的「N 次对话」）：
 * - 一次对话从用户发起开始，到收到模型的最终回复结束，记 1 次；
 * - 模型用 ask_user 停下来提问时这次对话还没结束：用户接下来说的那句是那张卡片的答案，
 *   不算新对话的开始（与界面的 `UiItem.User.startsRound` 同一条口径）；
 * - 只算完整的：还在等回答、被取消、或历史里只有提问的，都不计入。
 *
 * 只认落盘记录：存储层在 reconcile / 追加消息时逐条喂给 [accept]，
 * 结果写进 [SessionMeta.conversationCount]；重启前后看到的是同一个数字，不依赖界面状态。
 */
class ConversationCounter {

    /** 已经收尾的完整对话数。 */
    var completed: Int = 0
        private set

    /** 上一张 ask_user 卡片还没被回答：下一条用户消息是它的答案，不开新对话。 */
    private var awaitingAnswer: Boolean = false

    /** 当前这次对话已经开始、还没收到最终回复。 */
    private var open: Boolean = false

    /** 收下一条落盘记录；同一份历史必须按存储顺序依次喂入。 */
    fun accept(message: StoredMessage) {
        // 框架说明（工具被关闭一类的注解）不是模型回复，也不代表对话状态变化。
        if (message.frameworkNotice == true) return
        // ask_user 一执行本轮就收尾，模型在等用户拍板：答案属于同一次对话。
        // 被闸门拦下（executed=false）或执行失败（ok=false）的调用没有把选择交到用户手里，
        // 这一轮还在继续，不能把下一条用户消息当成答案。
        if (message.kind == StoredMessage.KIND_TOOL) {
            if (message.toolName == ASK_USER_TOOL && message.ok != false && message.executed) {
                awaitingAnswer = true
            }
            return
        }
        if (message.role == Role.USER) {
            if (awaitingAnswer) awaitingAnswer = false else open = true
            return
        }
        if (!message.isFinalReply() || !open) return
        completed++
        open = false
    }

    /**
     * 这条记录是不是模型的最终回复。
     *
     * [StoredMessage.finalReply] 由落盘方明确标注；旧数据没有这一列，退回内容判断：
     * 只有正文、没有工具调用的助手消息就是这一轮的收尾（思考与过程说明各有自己的 [StoredMessage.kind]）。
     */
    private fun StoredMessage.isFinalReply(): Boolean {
        if (kind != StoredMessage.KIND_MESSAGE || role != Role.ASSISTANT) return false
        finalReply?.let { return it }
        return toolCalls.isEmpty() && !content.isNullOrBlank()
    }

    companion object {
        /** 提问工具名，与 `ReActAgent.ASK_USER_TOOL` / `AskUserTool` 的元数据一致。会话层不引 agent 包。 */
        const val ASK_USER_TOOL: String = "ask_user"

        /** 一遍扫描整份历史的计数（索引重建与测试用）。 */
        fun count(messages: List<StoredMessage>): Int {
            val counter = ConversationCounter()
            messages.forEach(counter::accept)
            return counter.completed
        }
    }
}
