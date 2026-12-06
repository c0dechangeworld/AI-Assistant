package com.example.ide.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * 跟随贴底的触发键 [tailGrowthOf]。
 *
 * 深度思考阶段列表条目数不变，只有思考文本在增长；若这把键只统计正文，
 * 跟随 effect 就不会重启，界面上表现为「思考区输出时页面不动」。
 */
class TailGrowthTest {

    @Test
    fun `thinking in the tail drives auto follow`() {
        val thinking = UiItem.Thinking("先确认", round = 1)
        thinking.expanded = true

        assertEquals("先确认".length, tailGrowthOf(listOf(UiItem.User("问题"), thinking)))

        // 同一个条目继续长文本：键必须跟着变，effect 才会重启并重新贴底。
        thinking.text = "先确认调用方"
        assertEquals("先确认调用方".length, tailGrowthOf(listOf(UiItem.User("问题"), thinking)))
    }

    @Test
    fun `collapsed thinking does not grow`() {
        // 折叠态只画一行标题，高度不随文本变化：每帧贴底只会白滚一遍。
        val thinking = UiItem.Thinking("很长的一段过程说明", round = 1)
        assertEquals(0, tailGrowthOf(listOf(thinking)))
    }

    @Test
    fun `assistant tail and empty list`() {
        assertEquals(0, tailGrowthOf(emptyList()))
        val answer = UiItem.Assistant("结论")
        assertEquals("结论".length, tailGrowthOf(listOf(answer)))
    }
}
