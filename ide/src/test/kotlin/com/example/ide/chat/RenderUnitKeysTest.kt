package com.example.ide.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 消息列（LazyColumn）的单元 key 唯一性。
 *
 * LazyColumn 对同一个 key 出现两次是硬失败：抛 IllegalArgumentException 后整列都量不出来，
 * 面板直接空白（没有报错弹窗，只能去 idea.log 里找）。这类碰撞编译期发现不了，
 * 所以把「一轮 = 提问气泡 + 过程折叠组 + 最终回复」这条最常见的形状钉住。
 */
class RenderUnitKeysTest {

    /** 一轮完整的过程：提问、思考、工具调用、最终回复。 */
    private fun completedRound() = listOf(
        UiItem.User("看看这个类为什么报错"),
        UiItem.Thinking("先确认调用方", round = 1),
        UiItem.Tool("read_file", """{"path":"A.kt"}""", round = 1, callId = "call_1"),
        UiItem.Assistant("原因是……"),
    )

    @Test
    fun `units never share a key within one round`() {
        val units = buildRenderUnits(completedRound(), streaming = false)

        // 提问气泡与它的过程组必然同时可见：两者曾经都以这条提问自身当 key。
        assertTrue(units.any { it is RenderUnit.Single && it.item is UiItem.User })
        assertTrue(units.any { it is RenderUnit.Process })

        val keys = units.map { it.key }
        assertEquals(
            keys.size,
            keys.distinct().size,
            "同一列里出现重复 key，LazyColumn 会整列渲染失败：$keys",
        )
    }

    @Test
    fun `keys are stable across rebuilds`() {
        val items = completedRound()

        val first = buildRenderUnits(items, streaming = false).map { it.key }
        val second = buildRenderUnits(items, streaming = false).map { it.key }

        // key 必须只由条目对象决定：每次重组都换 key 等于每次都整列重建，Markdown 也会重解析。
        assertEquals(first, second)
    }

    @Test
    fun `streaming round stays flat`() {
        // 生成过程中不折叠：过程条目各自成单元，实时可见。
        val units = buildRenderUnits(completedRound(), streaming = true)

        assertTrue(units.none { it is RenderUnit.Process })
        assertEquals(units.size, units.map { it.key }.distinct().size)
    }

    @Test
    fun `one round with three ask_user answers never collides`() {
        // 一轮里模型可以停多次（确认计划 → 确认下一步 → 再确认收尾），这些回答都不开启新一轮：
        // 归属还是同一条提问，过程组按整轮合并成一张总览，unit key 仍必须唯一。
        val items = listOf(
            UiItem.User("做一下这个功能"),
            UiItem.Tool("ask_user", """{"question":"按这个计划执行吗？"}""", 1, "call_1")
                .apply { ok = true; answer = "开始执行" },
            UiItem.User("开始执行", answering = true),
            UiItem.Thinking("先读代码", round = 2),
            UiItem.Tool("read_file", """{"path":"A.kt"}""", 2, "call_2").apply { ok = true },
            UiItem.Tool("ask_user", """{"question":"要继续吗？"}""", 2, "call_3")
                .apply { ok = true; answer = "继续" },
            UiItem.User("继续", answering = true),
            UiItem.Thinking("再改一处", round = 3),
            UiItem.Tool("read_file", """{"path":"B.kt"}""", 3, "call_4").apply { ok = true },
            UiItem.Tool("ask_user", """{"question":"收尾吗？"}""", 3, "call_5")
                .apply { ok = true; answer = "收尾" },
            UiItem.User("收尾", answering = true),
            UiItem.Thinking("收尾", round = 4),
            UiItem.Assistant("做完了", 4),
        )

        val units = buildRenderUnits(items, streaming = false)

        // 每次停顿把一轮切成一段，过程组各归各段，不跨段合并。
        val process = units.filterIsInstance<RenderUnit.Process>()
        assertEquals(listOf(2, 2, 1), process.map { it.items.size })
        assertEquals("深度思考 + 1 次模型调用 + 2 次工具调用", process[0].summary)
        assertEquals("深度思考 + 1 次模型调用", process[2].summary)
        val keys = units.map { it.key }
        assertEquals(keys.size, keys.distinct().size, "同一轮里多次回答，unit key 不能撞：$keys")
    }

    @Test
    fun `a round that stops to ask keeps one process group per segment`() {
        // 同一轮被回答切段：每段各一张总览，段落之间由提问卡与间距分开。
        val items = listOf(
            UiItem.User("跑一下"),
            UiItem.Thinking("思考一", round = 1),
            UiItem.Tool("ask_user", """{"question":"继续？"}""", 1, "ask_1").apply { ok = true },
            UiItem.User("继续", answering = true),
            UiItem.Thinking("思考二", round = 2),
            UiItem.Assistant("好了", 2),
        )

        val units = buildRenderUnits(items, streaming = false)
        val process = units.filterIsInstance<RenderUnit.Process>()

        assertEquals(2, process.size)
        assertEquals(listOf("思考一"), process[0].items.map { (it as UiItem.Thinking).text })
        assertEquals(listOf("思考二"), process[1].items.map { (it as UiItem.Thinking).text })
        // 各段只数自己的调用：第一段是思考 + 提问卡，第二段是思考 + 最终回答。
        assertEquals("深度思考 + 1 次模型调用 + 1 次工具调用", process[0].summary)
        assertEquals("深度思考 + 1 次模型调用", process[1].summary)
        assertTrue(units.any { it is RenderUnit.TurnGap }, "回答不画气泡，用一段间距分隔")
    }

    @Test
    fun `archived round units never collide`() {
        // 子代理 / 变更 / 进度三张归档卡同属一个提问、同一条锚点：key 必须各自区分。
        val dispatch = UiItem.Tool(SUBAGENT_TOOL, """{"type":"explorer"}""", round = 1, callId = "call_1")
            .apply { ok = true }
        val file = UiItem.Tool("apply_patch", """{"path":"A.kt"}""", round = 1, callId = "call_2").apply {
            ok = true
            changes = listOf(
                FileChangeUi("A.kt", FileChangeKind.MODIFY, 1, 1, "@@", "a", "b"),
            )
        }
        val plan = UiItem.Tool(TODO_WRITE_TOOL, """{"items":"[x] 读代码"}""", round = 1, callId = "call_3")
            .apply { ok = true }
        val items = listOf(
            UiItem.User("做一下"),
            dispatch,
            file,
            plan,
            UiItem.User("继续"),
        )

        val units = buildRenderUnits(items, streaming = false)

        assertTrue(units.any { it is RenderUnit.RoundSubAgents })
        assertTrue(units.any { it is RenderUnit.RoundChanges })
        assertTrue(units.any { it is RenderUnit.RoundProgress })
        val keys = units.map { it.key }
        assertEquals(keys.size, keys.distinct().size, "归档单元撞 key 会让整列渲染失败：$keys")
    }
}
