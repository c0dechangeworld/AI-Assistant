package com.example.core.tool

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [Tool.execute] 的异常兜底。
 *
 * 这两条都对应真实故障：`ToolFailure` 是业务失败（退出码非 0）要原样回给模型，
 * `LinkageError` 是插件 jar 被就地替换后读不出类字节，必须以工具失败的形式收住。
 */
class ToolTest {

    private val spec = ToolSpec("demo", "Demo tool", emptyMap())

    @Test
    fun `passes tool failure message through unchanged`() {
        val tool = Tool(spec) { throw ToolFailure("命令退出码 1：编译失败") }

        val result = tool.execute("{}")

        assertFalse(result.ok)
        // 不加 `Tool 'x' failed:` 前缀，模型看到的才是原始诊断。
        assertEquals("命令退出码 1：编译失败", result.content)
    }

    @Test
    fun `rethrows cancellation instead of turning it into a tool failure`() {
        // 取消被吞成一条普通的工具回执后，循环会拿着它再发一轮请求：
        // 用户点了停止，却还要多等一次模型调用。
        val tool = Tool(spec) { throw java.util.concurrent.CancellationException("本轮已取消") }

        assertThrows(java.util.concurrent.CancellationException::class.java) { tool.execute("{}") }
    }

    @Test
    fun `turns linkage error into a retryable tool failure`() {
        val tool = Tool(spec) { throw NoClassDefFoundError("com/example/ide/tools/BuildCommands") }

        val result = tool.execute("{}")

        // 关键：Error 不能穿透出去，否则整轮对话会崩成一段堆栈。
        assertFalse(result.ok)
        assertTrue(result.content.contains("类加载失败"))
        assertTrue(result.content.contains("重启 IDE"))
    }

    /**
     * `noNewInfo` 必须从工具的 [ToolOutput] 一路传到 [ToolResult]。
     *
     * 链路断了的话，零命中的搜索 / 零匹配的 glob / 空目录列举会被 agent 当成「一步进展」，
     * 停滞计数永远归零——这正是「搜不到 → 换个词再搜」白跑好几轮的原因。
     */
    @Test
    fun `carries the no new info flag to the tool result`() {
        val tool = Tool(spec) { ToolOutput("(没有匹配结果)", noNewInfo = true) }

        val result = tool.execute("{}")

        assertTrue(result.ok)
        assertTrue(result.noNewInfo)
        // 与结论短路是两个位：零命中只说明「这一步没收获」，不封死后续取证。
        assertFalse(result.conclusive)
    }
}
