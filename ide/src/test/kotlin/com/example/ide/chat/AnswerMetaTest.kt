package com.example.ide.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 整轮唯一的操作行（复制 / 收藏 / 用量 / 耗时）。
 *
 * 一次对话可能包含两段执行（提问卡前后），两段各有一条最终回答；
 * 操作行只能留一处，且复制/收藏取整轮正文（各段最终回答拼接）。
 */
class AnswerMetaTest {

    private fun user(text: String = "q") = UiItem.User(text)

    private fun answer(text: String) = UiItem.Assistant(text)

    private fun askUser(answer: String? = null) =
        UiItem.Tool("ask_user", """{"question":"继续吗","options":"A|B"}""", 1, "ask-1")
            .also { it.answer = answer }

    private fun List<RenderUnit>.singleOf(item: UiItem): RenderUnit.Single =
        filterIsInstance<RenderUnit.Single>().first { it.item === item }

    @Test
    fun `completed turn keeps one meta row that copies the whole turn`() {
        val report = answer("报告：查到两个原因")
        val card = askUser("A")
        val final = answer("结论：按 A 修")

        val units = buildRenderUnits(listOf(user(), report, card, final), streaming = false)

        // 提问前那段不再画自己的操作行。
        assertFalse(units.singleOf(report).showMeta)
        // 卡片也不再接管操作行（整轮已经有更晚的最终回答）。
        assertTrue(units.singleOf(card).suppressPreviousAnswerMeta)
        // 操作行只留在最终回答上，复制/收藏取两段拼接。
        val owner = units.singleOf(final)
        assertTrue(owner.showMeta)
        assertEquals("报告：查到两个原因\n\n结论：按 A 修", owner.metaText)
    }

    @Test
    fun `awaiting turn keeps the row under the unanswered card`() {
        val report = answer("报告：查到两个原因")
        val card = askUser(null)

        val units = buildRenderUnits(listOf(user(), report, card), streaming = false)

        // 还没答：卡片继续接管，操作行不丢；复制/收藏是当前整轮正文。
        val cardUnit = units.singleOf(card)
        assertFalse(cardUnit.suppressPreviousAnswerMeta)
        assertEquals("报告：查到两个原因", cardUnit.metaText)
    }

    @Test
    fun `meta is merged across the flush at the answer message`() {
        // buildRenderUnits 会在「回答 ask_user」处切段：前半段（报告 + 卡片）与
        // 后半段（最终回答）各自 flush，操作行必须按整轮再合并一次。
        val report = answer("报告：查到两个原因")
        val card = askUser("A")
        val answered = UiItem.User("A", answering = true)
        val final = answer("结论：按 A 修")

        val units = buildRenderUnits(
            listOf(user(), report, card, answered, final),
            streaming = false,
        )

        assertFalse(units.singleOf(report).showMeta)
        assertTrue(units.singleOf(card).suppressPreviousAnswerMeta)
        val owner = units.singleOf(final)
        assertTrue(owner.showMeta)
        assertEquals("报告：查到两个原因\n\n结论：按 A 修", owner.metaText)
    }

    @Test
    fun `process cards stay per segment instead of merging`() {
        // 同一轮被「回答 ask_user」切成两段：两段各有一段过程与最终回答。
        val items = listOf(
            user(),
            UiItem.Thinking("先看一下", 1),
            UiItem.Tool("read_file", """{"path":"a.kt"}""", 1, "call-1"),
            UiItem.Assistant("报告：查到两个原因", 1),
            UiItem.Tool("ask_user", """{"question":"继续吗","options":"A|B"}""", 2, "ask-1"),
            UiItem.User("A", answering = true),
            UiItem.Thinking("按 A 改", 3),
            UiItem.Tool("read_file", """{"path":"b.kt"}""", 3, "call-2"),
            UiItem.Assistant("结论：按 A 修", 4),
        )

        val units = buildRenderUnits(items, streaming = false)
        val process = units.filterIsInstance<RenderUnit.Process>()

        // 总览卡不跨段合并：提问前一段、回答后一段，各一张。
        assertEquals(2, process.size)
        assertEquals(2, process[0].items.size)
        // 第一段：轮次 1 的思考/工具 + 报告那次调用，再加提问卡那次（轮次 2）。
        assertEquals("深度思考 + 2 次模型调用 + 2 次工具调用", process[0].summary)
        assertEquals(2, process[1].items.size)
        // 第二段：轮次 3 的过程 + 轮次 4 的最终回答。
        assertEquals("深度思考 + 2 次模型调用 + 1 次工具调用", process[1].summary)
    }

    @Test
    fun `a segment that only produced a title has no card of its own`() {
        // 第二段只产出正文、没有任何过程条目：它不生成总览卡，也不并进第一段的数字。
        val items = listOf(
            user(),
            UiItem.Thinking("先看一下", 1),
            UiItem.Tool("ask_user", """{"question":"继续吗","options":"A|B"}""", 1, "ask-1")
                .apply { answer = "A" },
            UiItem.User("A", answering = true),
            UiItem.Assistant("结论：按 A 修", 2),
        )

        val process = buildRenderUnits(items, streaming = false)
            .filterIsInstance<RenderUnit.Process>()
            .single()

        // 只有第一段有过程内容：思考与提问卡同属轮次 1，就是一次模型调用。
        assertEquals(1, process.items.size)
        assertEquals("深度思考 + 1 次模型调用 + 1 次工具调用", process.summary)
    }

    @Test
    fun `running turn shows no meta row until the loop ends`() {
        // 计划没走完时模型先交了一段正文，循环还要继续：这段正文不是这一轮的结论。
        val report = answer("已经改完三处")
        val tool = UiItem.Tool("read_file", """{"path":"a.kt"}""", 2, "call-2")
        val items = listOf(user(), report, tool)

        val running = buildRenderUnits(items, streaming = true)
        assertFalse(running.singleOf(report).showMeta, "循环还在跑：复制/收藏不能提前露面")

        // 收尾后（这里补上真正的最终回答）操作行只挂在它下面。
        val final = answer("结论：三处都改好了")
        val done = buildRenderUnits(items + final, streaming = false)
        assertFalse(done.singleOf(report).showMeta)
        assertTrue(done.singleOf(final).showMeta)
    }

    @Test
    fun `answered card does not take over the row while the turn keeps running`() {
        // 回答提问卡之后这一轮还没完：卡片已收起，它不能继续挂着上一段正文的操作行。
        val report = answer("报告：查到两个原因")
        val card = askUser("A")
        val answered = UiItem.User("A", answering = true)
        val thinking = UiItem.Thinking("按 A 改", 3)

        val units = buildRenderUnits(listOf(user(), report, card, answered, thinking), streaming = true)

        assertFalse(units.singleOf(report).showMeta)
        assertTrue(units.singleOf(card).suppressPreviousAnswerMeta)
        assertTrue(units.none { it is RenderUnit.AnswerMeta })
    }

    @Test
    fun `earlier finished turns keep their row while the next turn runs`() {
        val firstAnswer = answer("第一轮结论")
        val secondReport = answer("第二轮的中间正文")
        val items = listOf(
            user("一"),
            firstAnswer,
            user("二"),
            secondReport,
            UiItem.Tool("read_file", """{"path":"a.kt"}""", 2, "call-2"),
        )

        val units = buildRenderUnits(items, streaming = true)

        assertTrue(units.singleOf(firstAnswer).showMeta, "上一轮已经收尾，那一排要留着")
        assertFalse(units.singleOf(secondReport).showMeta)
    }

    @Test
    fun `timeout notice stays visible even when the turn already streamed process text`() {
        // 工具调用前先流出一段过程正文，紧接着整轮超时被掐断：收尾提示必须自己成一条最终回答。
        // 之前界面只在「当前气泡还是空的」时才建提示，这种组合会让提示整条消失——用户看到的就是
        // 过程组停在半路、没有任何说明，也没有重试入口。
        val process = UiItem.Assistant("先摸清后端调用链", 3).also { it.isFinal = false }
        val notice = UiItem.Assistant("本轮超时，已自动停止").also { it.finalReply = false }

        val units = buildRenderUnits(listOf(user(), process, notice), streaming = false)

        // 过程正文照旧收进过程组，不占操作行。
        assertTrue(units.filterIsInstance<RenderUnit.Process>().single().items.contains(process))
        // 提示留在消息流里并接管操作行：复制与「重试」都挂在它下面。
        val owner = units.singleOf(notice)
        assertTrue(owner.showMeta)
        assertEquals("本轮超时，已自动停止", owner.metaText)
    }

    @Test
    fun `framework notice does not own the meta row`() {
        val final = answer("结论：已经修好")
        val notice = answer("本轮工具已关闭：达到步数上限").also { it.isNotice = true }

        val units = buildRenderUnits(listOf(user(), final, notice), streaming = false)

        val owner = units.singleOf(final)
        assertTrue(owner.showMeta)
        // 提示不是模型正文：不参与整轮复制，也不画操作行。
        assertEquals("结论：已经修好", owner.metaText)
        assertFalse(units.singleOf(notice).showMeta)
    }
}
