package com.example.core.context

import com.example.core.llm.LlmClient
import com.example.core.message.Message
import com.example.core.message.Role
import java.util.logging.Level
import java.util.logging.Logger

private val LOG = Logger.getLogger("Praxis.Core")

/**
 * 滑动窗口摘要器：把较早的轮次压成一段摘要，只保留最近 [KEEP_TURNS] 轮原文。
 *
 * 调用约定（由 [com.example.core.agent.ReActAgent] 负责）：
 * - 每次 LLM 调用结束后，用服务端实测用量判断是否超过窗口的 [TRIGGER_RATIO]；
 * - 超过才调用本对象一次；不足可摘要的轮次时直接返回 null，不发请求；
 * - 摘要正文与「未摘要历史的起点」（[Result.anchor]）由调用方写进会话摘要文件，
 *   每会话一份、可覆写；拼接提示词时再按「静态规约 + 摘要 + 未摘要历史」还原。
 *
 * 摘要请求的形态是「现有历史前缀原样 + 末尾一条摘要指令」，指令必须放在最后：
 * LLM 的前缀缓存按「请求前缀逐字节相同」命中，把指令放最前会让整段前缀变化，
 * 等于白付一次全量输入；放最后时，前面的 system 与被摘要轮次仍与上一次请求逐字节相同，
 * 缓存可以命中到最后一条被摘要的消息之前。
 *
 * 摘要完成后历史被重写（system + 一条摘要 + 最近两轮），前缀必然重建一次——
 * 这是压缩本身的代价，无法避免；之后的新历史再次稳定，缓存重新逐轮命中。
 */
object HistorySummarizer {

    /** 摘要后保留的最近轮数：本轮 + 上一轮，模型才接得上当前任务。 */
    const val KEEP_TURNS = 2

    /** 触发阈值：实测上下文占窗口的比例。 */
    const val TRIGGER_RATIO = 0.9

    /** 摘要消息的固定前缀：便于识别，也避免与模型自己的普通回答混淆。 */
    const val SUMMARY_PREFIX = "【更早对话的摘要】"

    /** 摘要正文的包裹标签：成块的 XML 比纯文本更容易让模型区分「背景」与「当前指令」。 */
    const val SUMMARY_OPEN = "<conversation_summary>"
    const val SUMMARY_CLOSE = "</conversation_summary>"

    /** 锚点两段的连接符：指纹本身是「角色:哈希」，不会含该字符。 */
    private const val ANCHOR_SEPARATOR = '|'

    /** 「历史已被整段摘要」的锚点：拼接时整段历史都不再发送。 */
    const val ANCHOR_ALL = "*"

    /**
     * 一次摘要的产物。
     *
     * [summary] 与 [anchor] 要落进会话摘要文件（覆写），[messages] 是摘要后的新历史：
     * 头部静态规约 + 一条摘要 System 消息 + 保留的最近轮次。
     */
    data class Result(
        /** 摘要正文，不含 [SUMMARY_PREFIX]。 */
        val summary: String,
        val messages: List<Message>,
        /** 未摘要历史的起点指纹，见 [cutIndex]；[ANCHOR_ALL] 表示整段历史都已被摘要。 */
        val anchor: String,
    )

    /**
     * 摘要指令，只会作为请求的最后一条消息追加。
     *
     * 不复述被摘要的内容（那要多一轮输入），只给压缩口径；
     * 明确要求「标注未证实」，避免模型为了写满摘要而编造细节。
     */
    private val INSTRUCTION: String = """
        以上是较早的对话。请把它压缩成一段可以继续工作的摘要，供后续轮次代替原文使用。
        要求：
        1. 只输出摘要正文，不要寒暄、不要复述这条指令；
        2. 必须保留：用户的目标与约束、已确认的事实与结论、改过的文件与关键符号/行号、失败的尝试及原因、尚未完成的事项；
        3. 应当丢弃：寒暄、重复的工具输出、已被推翻的中间推理、与结论无关的日志；
        4. 按主题分条，总长不超过 800 字；
        5. 不确定的信息标注「未证实」，不要编造。
    """.trimIndent()

    /**
     * 执行一次摘要。
     *
     * @return 摘要正文 + 摘要后的新历史 + 未摘要历史的起点；
     *         没有可折叠的完整轮次、摘要结果为空或请求失败时返回 null，调用方应保留原历史。
     */
    fun summarize(messages: List<Message>, client: LlmClient): Result? {
        // 头部连续的静态 System 不属于对话内容：不进摘要，也不删。
        // 摘要消息同样是 System，但它描述的那段历史已经不在对话里，必须重新参与摘要。
        val headCount = messages.takeWhile { it.role == Role.SYSTEM && !isSummary(it) }.size
        val head = messages.take(headCount)
        val rest = messages.drop(headCount)
        val previousSummary = rest.firstOrNull()?.takeIf { isSummary(it) }
        val turns = splitTurns(if (previousSummary != null) rest.drop(1) else rest)
        // 至少要有一个已完成的轮次可折叠：只剩当前轮时折掉就等于丢掉用户这次的提问。
        // 轮次不够时保留窗口自动降到 1 轮：两轮就溢出（长时间工具循环常见）时也能压缩。
        if (turns.size < 2) return null
        val keep = minOf(KEEP_TURNS, turns.size - 1)
        val older = turns.dropLast(keep).flatten()
        val kept = turns.takeLast(keep).flatten()
        // 只折叠含真实提问的轮次：否则会在「只剩上一份摘要」时空转，把摘要反复重写。
        if (older.none { it.role == Role.USER }) return null

        // 指令放最后：前面的 head + 上一份摘要 + older 与上一次请求逐字节相同，缓存可以继续命中。
        // 摘要请求不带 tools：带工具时模型可能把「写摘要」变成一次工具调用。
        val request = buildList {
            addAll(head)
            previousSummary?.let { add(it) }
            addAll(older)
            add(Message.user(INSTRUCTION))
        }
        // 摘要失败不应打断主流程，但必须留痕：过去这里静默吞异常，排查时完全看不到线索。
        // 取消要原样抛出：把它当成「摘要失败」继续跑，用户点了停止却会拿到一个正常收尾的回答。
        val response = try {
            client.chat(request)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (e: Exception) {
            LOG.log(Level.WARNING, "history summary failed", e)
            return null
        }
        val body = response.content?.trim().orEmpty()
        if (body.isEmpty()) return null

        return Result(
            summary = body,
            // 上一份摘要被新摘要吸收，不保留两条：消息里只能有一处「更早对话」。
            messages = head + summaryMessage(body) + kept,
            anchor = anchorOf(kept, older),
        )
    }

    /**
     * 摘要消息：System 角色 + [SUMMARY_OPEN] 包裹的正文。
     *
     * 用 System 而不是 Assistant：它是对「已不在对话里的更早历史」的背景说明，
     * 不是模型说过的话；同时两块 System 都落在头部，历史不会以 assistant 开头。
     */
    fun summaryMessage(body: String): Message = Message.system(
        "$SUMMARY_PREFIX\n$SUMMARY_OPEN\n${body.trim()}\n$SUMMARY_CLOSE",
    )

    /** 是否为摘要消息：静态规约与历史都不存它，只有拼接时显式插入的这一条。 */
    fun isSummary(message: Message): Boolean =
        message.role == Role.SYSTEM && message.content.orEmpty().startsWith(SUMMARY_PREFIX)

    /**
     * 未摘要历史的起点锚点：`保留窗口第一条 | 被折叠的最后一条`。
     *
     * 只存起点时，重复提问（「继续」这类同文提问）会定位到更早的同名消息；
     * 加上「折叠段末条」作第二锚点就能唯一定位。历史里找不到这对消息时
     * [cutIndex] 退回单锚点匹配，宁可多带也不丢。
     */
    private fun anchorOf(kept: List<Message>, folded: List<Message>): String {
        val first = kept.firstOrNull() ?: return ANCHOR_ALL
        if (isSummary(first)) return ANCHOR_ALL
        val start = fingerprint(first)
        val last = folded.lastOrNull() ?: return start
        return "$start$ANCHOR_SEPARATOR${fingerprint(last)}"
    }

    /** 消息指纹：角色 + 正文哈希。 */
    private fun fingerprint(message: Message): String =
        "${message.role.name}:${message.content.orEmpty().hashCode()}"

    /**
     * 按 [anchor] 切出未摘要的历史：返回第一条未摘要消息的下标。
     *
     * 先按「起点 + 紧跟其前的折叠段末条」双锚点精确定位，定不到再退单锚点；
     * 都失效时返回 0：宁可多带一点已摘要的内容，也不能把真正还没摘要的消息丢掉。
     */
    fun cutIndex(history: List<Message>, anchor: String?): Int {
        if (anchor.isNullOrBlank()) return 0
        if (anchor == ANCHOR_ALL) return history.size
        val separator = anchor.indexOf(ANCHOR_SEPARATOR)
        val start = if (separator >= 0) anchor.substring(0, separator) else anchor
        val end = if (separator >= 0) anchor.substring(separator + 1) else null
        if (end != null) {
            val exact = history.indices.firstOrNull { i ->
                i > 0 && fingerprint(history[i]) == start && fingerprint(history[i - 1]) == end
            }
            if (exact != null) return exact
        }
        val index = history.indexOfFirst { fingerprint(it) == start }
        return if (index >= 0) index else 0
    }

    /** 按 user 消息切轮：每条 user 开启新一轮，其余消息归入当前轮。 */
    private fun splitTurns(messages: List<Message>): List<List<Message>> {
        val turns = mutableListOf<MutableList<Message>>()
        messages.forEach { message ->
            if (message.role == Role.USER || turns.isEmpty()) {
                turns += mutableListOf(message)
            } else {
                turns.last() += message
            }
        }
        return turns
    }
}
