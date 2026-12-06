package com.example.core.agent.subagent

import com.example.core.context.ContextPolicy
import com.example.core.llm.LlmClient
import com.example.core.llm.LlmResponse
import com.example.core.llm.LlmStreamEvent
import com.example.core.message.Message
import com.example.core.message.ToolCall
import com.example.core.tool.Tool
import com.example.core.tool.ToolFailure
import com.example.core.tool.ToolFileChange
import com.example.core.tool.ToolRegistry
import com.example.core.tool.ToolSpec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 子代理派的边界：工具裁剪（explorer 不许有写工具）、事实反解（改动文件/验证结果）、只读模式闸门。
 *
 * 这类失效都很安静：越权不会报错，只会让重构任务在某一步悄悄改错文件、
 * 或把「验证未通过」当成通过，所以全部用断言钉住。
 */
class SubAgentDispatcherTest {

    private class ScriptedClient(
        private val rounds: List<LlmResponse>,
        /** 非空时让请求直接失败：模拟网关报错（子代理路径必须把原因带回主线）。 */
        private val failWith: String? = null,
    ) : LlmClient {
        val requestedTools = mutableListOf<List<ToolSpec>>()
        val requests = mutableListOf<List<Message>>()
        private var call = 0

        override fun chat(messages: List<Message>, tools: List<ToolSpec>, onToken: (String) -> Unit): LlmResponse =
            error("子代理应走 chatStream")

        override fun chatStream(messages: List<Message>, tools: List<ToolSpec>): Flow<LlmStreamEvent> = flow {
            requestedTools += tools
            requests += messages
            failWith?.let { throw IllegalStateException(it) }
            emit(LlmStreamEvent.Complete(rounds[call++]))
        }
    }

    /** 只提供一个「读文件」答案时，子代理必须一次给出结论。 */
    private fun explorerRounds(answer: String) = listOf(
        LlmResponse("", listOf(ToolCall("1", "read_file", """{"path":"core/A.kt"}"""))),
        LlmResponse(answer),
    )

    @Test
    fun `explorer never receives write tools even if the parent has them`() {
        val client = ScriptedClient(explorerRounds("## 摘要\n只有只读工具"))
        val dispatcher = SubAgentDispatcher(client, BUDGET, availableTools = { tools() })

        val result = dispatcher.dispatch(SubAgentRequest(SubAgentType.EXPLORER, "看看 A.kt 的关键路径"))

        assertTrue(result.ok)
        assertEquals("## 摘要\n只有只读工具", result.answer)
        assertEquals(2, result.steps)
        assertTrue(result.changedFiles.isEmpty())
        val names = client.requestedTools.first().map { it.name }
        assertTrue("read_file" in names)
        assertFalse("apply_edit" in names)
        assertFalse("run_command" in names)
        // 派发工具本身也不能下发给子代理：否则一次派发就能递归出无限工作。
        assertFalse(DISPATCH_SUBAGENT_TOOL in names)
    }

    @Test
    fun `model failure inside the subagent comes back with its reason`() {
        // 失败时不会有 Complete：原因必须从 Error 事件带回来，否则编排器只看到
        // 「没有结论、0 步」，真实状态码/超时秒数全丢，只能盲目重派一次。
        val client = ScriptedClient(emptyList(), failWith = "LLM API 400: 模型名不对")
        val dispatcher = SubAgentDispatcher(client, BUDGET, availableTools = { tools() })

        val result = dispatcher.dispatch(SubAgentRequest(SubAgentType.EXPLORER, "看看 A.kt"))

        assertFalse(result.ok)
        assertTrue(result.failure.orEmpty().contains("LLM API 400"))
        assertTrue(result.failure.orEmpty().contains("模型名不对"))
    }

    @Test
    fun `executor reports changed files and failed verification`() {
        val client = ScriptedClient(
            listOf(
                LlmResponse("", listOf(ToolCall("1", "apply_edit", """{"path":"core/A.kt","old_text":"a","new_text":"b"}"""))),
                LlmResponse("", listOf(ToolCall("2", "run_tests", """{"target":"com.example.core.ATest"}"""))),
                LlmResponse("## 改动摘要\n改了 A"),
            ),
        )
        val dispatcher = SubAgentDispatcher(client, BUDGET, availableTools = { tools(testOutput = TESTS_FAILED) })

        val result = dispatcher.dispatch(SubAgentRequest(SubAgentType.EXECUTOR, "把 A 改名", step = "1/3"))

        // run_tests 有失败用例时工具本身仍返回成功，判定必须来自正文里的汇总行。
        assertFalse(result.ok)
        assertTrue(result.failure.orEmpty().contains("验证未通过"))
        assertEquals(listOf("core/A.kt:3"), result.changedFiles)
        val verification = result.verifications.single()
        assertEquals("com.example.core.ATest", verification.target)
        assertFalse(verification.ok)
        val rendered = result.render()
        assertTrue(rendered.startsWith("[子代理 executor] 未完成"))
        assertTrue(rendered.contains("core/A.kt:3"))
    }

    @Test
    fun `executor passes when the step is verified`() {
        val client = ScriptedClient(
            listOf(
                LlmResponse("", listOf(ToolCall("1", "apply_edit", """{"path":"core/A.kt","old_text":"a","new_text":"b"}"""))),
                LlmResponse("", listOf(ToolCall("2", "run_tests", """{"target":"com.example.core.ATest"}"""))),
                LlmResponse("## 改动摘要\n改了 A"),
            ),
        )
        val dispatcher = SubAgentDispatcher(client, BUDGET, availableTools = { tools(testOutput = TESTS_PASSED) })

        val result = dispatcher.dispatch(SubAgentRequest(SubAgentType.EXECUTOR, "把 A 改名"))

        assertTrue(result.ok)
        assertTrue(result.verifications.single().ok)
        assertFalse(result.render().contains("改动未经验证"))
    }

    /**
     * 子代理硬上限已关闭（[SubAgentType.maxSteps] 为 null）：报告永远不该出现「被截断」的说法。
     *
     * 这段提示的用途是提醒编排器范围超标、下一路要拆小；上限不存在时它只会误导，
     * 让编排器以为探索没扫完而重复派发。
     */
    @Test
    fun `a report never claims truncation when the step cap is off`() {
        assertNull(SubAgentType.EXPLORER.maxSteps)
        assertNull(SubAgentType.EXECUTOR.maxSteps)

        val report = SubAgentResult(SubAgentType.EXPLORER, ok = true, answer = "## 摘要", steps = 12)

        assertFalse(report.render().contains("已达到步数上限"))
    }

    /**
     * files 的说明要和「3~5 个具体入口文件」的派发口径一致。
     *
     * 写成「相关文件或目录」等于默许模型把一个模块丢进去：实测三路 explorer 的 files
     * 都是整个 src/main/java，三路全部 12/12 步被截断——范围的量级在派发那一刻就定了。
     */
    @Test
    fun `files parameter asks for a few concrete entry files`() {
        val tool = DispatchSubAgentTool.tool(SubAgentDispatcher(ScriptedClient(emptyList()), BUDGET, { tools() }))

        val files = tool.spec.parameters.getValue("files")

        assertTrue(files.description.contains("3~5"))
        // 退化路径必须留着：确实定位不到入口时只能给目录，不能逼它编一个文件名。
        assertTrue(files.description.contains("目录"))
    }

    @Test
    fun `failed writes are not counted as changed files`() {
        // 补丁没落地（工具返回 ok=false）时，参数里的路径不能记成「已改动」。
        val registry = ToolRegistry()
        registry.register(ToolSpec("apply_edit", "改文件")) { throw ToolFailure("未找到 old_text") }
        val client = ScriptedClient(
            listOf(
                LlmResponse("", listOf(ToolCall("1", "apply_edit", """{"path":"core/A.kt","old_text":"a","new_text":"b"}"""))),
                LlmResponse("## 改动摘要\n没改成"),
            ),
        )
        val dispatcher = SubAgentDispatcher(client, BUDGET, availableTools = { registry.all() })

        val result = dispatcher.dispatch(SubAgentRequest(SubAgentType.EXECUTOR, "把 A 改名"))

        assertTrue(result.changedFiles.isEmpty())
        assertTrue(result.render().contains("没有检测到文件改动"))
    }

    @Test
    fun `file changes travel back to the host through the dispatch tool`() {
        val decorated = mutableListOf<String>()
        val snapshot = ToolFileChange("/p/core/A.kt", "a\n", "b\n")
        val client = ScriptedClient(executorRounds("## 改动摘要\n改了 A"))

        val result = snapshotDispatcher(client, snapshot, decorated::add)
            .dispatch(SubAgentRequest(SubAgentType.EXECUTOR, "把 A 改名"))

        assertTrue(result.ok)
        assertEquals(listOf(snapshot), result.changes)
        // 装饰只能施加在下发的工具上：写工具必须在内，被裁掉的不必白读一遍文件。
        assertTrue("apply_edit" in decorated)
        assertFalse(DISPATCH_SUBAGENT_TOOL in decorated)
        // 全文不进给编排器看的那段报告：否则下次请求要为它再付一遍 token。
        assertFalse(result.render().contains("b\n"))

        // 端到端：工具结果里带着 changes，界面才能把它画进 diff 卡片。
        val executed = DispatchSubAgentTool.tool(
            snapshotDispatcher(ScriptedClient(executorRounds("## 改动摘要\n改了 A")), snapshot),
        ).execute("""{"type":"executor","task":"把 A 改名"}""")
        assertTrue(executed.ok)
        assertEquals(listOf(snapshot), executed.changes)
    }

    /**
     * explorer 放开 shell 后，每条命令都要过宿主的只读守卫。
     *
     * 只按工具名放行是不够的：`find . -delete` 与 `grep -rn` 用的是同一个 `run_command`，
     * 漏掉这一层，只读子代理就能删文件。
     */
    @Test
    fun `explorer commands go through the read only guard`() {
        val context = SubAgentContext(
            client = ScriptedClient(emptyList()),
            budget = BUDGET,
            available = tools(),
            readOnlyCommandGuard = { command ->
                if (command.contains("-delete")) "只读子代理不能删除文件" else null
            },
        )
        val tool = context.toolsFor(SubAgentType.EXPLORER).single { it.spec.name == RUN_COMMAND_TOOL }

        val refused = tool.execute("""{"command":"find . -delete"}""")
        assertFalse(refused.ok)
        assertTrue(refused.content.contains("只读子代理不能删除文件"))

        assertTrue(tool.execute("""{"command":"grep -rn bug src"}""").ok)
    }

    /** 同一个 `run_command` 实例也发给 executor：守卫只能作用在只读类型上。 */
    @Test
    fun `executor commands are not constrained by the read only guard`() {
        val context = SubAgentContext(
            client = ScriptedClient(emptyList()),
            budget = BUDGET,
            available = tools(),
            readOnlyCommandGuard = { "一律拒绝" },
        )
        val tool = context.toolsFor(SubAgentType.EXECUTOR).single { it.spec.name == RUN_COMMAND_TOOL }

        assertTrue(tool.execute("""{"command":"mvn clean package"}""").ok)
    }

    @Test
    fun `repeated edits to one file keep the earliest before and the latest after`() {
        val client = ScriptedClient(
            listOf(
                LlmResponse("", listOf(ToolCall("1", "apply_edit", """{"path":"core/A.kt","old_text":"a","new_text":"b"}"""))),
                LlmResponse("", listOf(ToolCall("2", "apply_edit", """{"path":"core/A.kt","old_text":"b","new_text":"c"}"""))),
                LlmResponse("## 改动摘要\n改了两次 A"),
            ),
        )
        var round = 0
        val dispatcher = SubAgentDispatcher(
            client, BUDGET,
            availableTools = { tools() },
            decorateTools = { tool ->
                if (tool.spec.name != "apply_edit") {
                    tool
                } else {
                    Tool(tool.spec) { args ->
                        round++
                        tool.handler(args).copy(
                            changes = listOf(ToolFileChange("/p/core/A.kt", "v$round\n", "v${round + 1}\n")),
                        )
                    }
                }
            },
        )

        val result = dispatcher.dispatch(SubAgentRequest(SubAgentType.EXECUTOR, "把 A 改两次"))

        // 压成一条：before 回到最初（撤销要整段还原），after 取最新（diff 要显示最终态）。
        assertEquals(listOf(ToolFileChange("/p/core/A.kt", "v1\n", "v3\n")), result.changes)
    }

    @Test
    fun `read-only mode refuses to dispatch a writing sub-agent`() {
        val client = ScriptedClient(explorerRounds("不该被调用"))
        val dispatcher = SubAgentDispatcher(client, BUDGET, { tools() }, allowWrites = false)

        val result = dispatcher.dispatch(SubAgentRequest(SubAgentType.EXECUTOR, "把 A 改名"))

        assertFalse(result.ok)
        assertTrue(result.failure.orEmpty().contains("Chat"))
        assertTrue(client.requestedTools.isEmpty())
    }

    @Test
    fun `tool wrapper rejects unknown types and surfaces failures as ok false`() {
        val client = ScriptedClient(explorerRounds("## 摘要\n完成"))
        val dispatcher = SubAgentDispatcher(client, BUDGET, { tools() }, allowWrites = false)
        val tool = DispatchSubAgentTool.tool(dispatcher)

        // 未知类型：ToolFailure 原样带回可选值，模型据此改参数，而不是重试同一条。
        val unknown = tool.execute("""{"type":"writer","task":"写点东西"}""")
        assertFalse(unknown.ok)
        assertTrue(unknown.content.contains("explorer|executor"))

        // 只读模式派 executor：失败同样以 ok=false 回给编排器。
        val refused = tool.execute("""{"type":"executor","task":"改 A"}""")
        assertFalse(refused.ok)
        assertTrue(refused.content.startsWith("[子代理 executor] 未完成"))

        // 正常派发：工具返回子代理报告原文。
        val ok = tool.execute("""{"type":"explorer","task":"看看 A.kt"}""")
        assertTrue(ok.ok)
        assertTrue(ok.content.contains("## 摘要"))
    }

    /**
     * 实测形态：模型漏传 `type`（同一轮里它自以为传了），整次派发直接失败，
     * 白烧一轮后它才原样重试。缺省必须按只读 explorer 走，并在报告里留痕——
     * 否则编排器会以为派的是 executor，把「没有改动」读成「改动失败」。
     */
    @Test
    fun `missing type dispatches a read only explorer instead of failing`() {
        val client = ScriptedClient(explorerRounds("## 摘要\n没传 type 也跑完了"))
        val tool = DispatchSubAgentTool.tool(SubAgentDispatcher(client, BUDGET, { tools() }))

        val result = tool.execute("""{"task":"看看 A.kt 的关键路径","files":"core/A.kt"}""")

        assertTrue(result.ok)
        assertTrue(result.content.contains("没传 type 也跑完了"))
        assertTrue(result.content.contains("未指定 type"))
        // 兜底只能是只读探索：没传 type 时绝不能下发写工具。
        val names = client.requestedTools.first().map { it.name }
        assertTrue("read_file" in names)
        assertFalse("apply_edit" in names)
    }

    /**
     * 共享规则接在角色段之后，而不是插进交付格式里。
     *
     * 子代理看不到主对话的 system：语气、安全边界、引用格式、项目文档全靠这一段补。
     * 位置错了模型会把「最后一条消息只放报告」当成共享段的前置条件。
     */
    @Test
    fun `shared rules follow the role prompt under their own tag`() {
        val client = ScriptedClient(explorerRounds("## 摘要\n完成"))
        val dispatcher = SubAgentDispatcher(
            client, BUDGET,
            availableTools = { tools() },
            sharedRules = { "引用统一写 `路径:行号`" },
        )

        dispatcher.dispatch(SubAgentRequest(SubAgentType.EXPLORER, "看看 A.kt"))

        val system = client.requests.first().first().content.orEmpty()
        assertTrue(system.startsWith("你是一个只读探索子代理"))
        assertTrue(system.trimEnd().endsWith("</shared_rules>"))
        assertTrue(system.contains("引用统一写 `路径:行号`"))
        // 共享段开头先提醒「子代理没有人可问」：否则共享段里的「先问用户」会把它卡住。
        assertTrue(system.contains("由编排器转达"))
        assertTrue(system.indexOf("<shared_rules>") > system.indexOf("## 交付格式"))
    }

    /** 没有共享规则时不输出空标签：空标签会让模型以为「这里面本来有内容」。 */
    @Test
    fun `no shared rules leaves the role prompt untouched`() {
        val client = ScriptedClient(explorerRounds("## 摘要\n完成"))
        val dispatcher = SubAgentDispatcher(client, BUDGET, availableTools = { tools() })

        dispatcher.dispatch(SubAgentRequest(SubAgentType.EXPLORER, "看看 A.kt"))

        val system = client.requests.first().first().content.orEmpty()
        assertFalse(system.contains("shared_rules"))
        // 收尾句要明确「步数不多就先交结论」：只写「不要再调用工具」时，模型会在最后几步
        // 仍然决定「再做几次针对性读取」，最后交回空正文。
        assertTrue(system.contains("不要为了补齐小节再开一轮检索"))
        assertTrue(system.trimEnd().endsWith("收尾轮的任何工具调用都不会执行。"))
    }

    @Test
    fun `blank task is rejected before touching the model`() {
        val client = ScriptedClient(explorerRounds("不该被调用"))
        val dispatcher = SubAgentDispatcher(client, BUDGET, availableTools = { tools() })

        assertThrows(ToolFailure::class.java) {
            DispatchSubAgentTool(dispatcher).handle(mapOf("type" to "explorer", "task" to "  "))
        }
        assertTrue(client.requestedTools.isEmpty())
    }

    /** 只提供一个「改文件」答案时，executor 一次改完就给结论。 */
    private fun executorRounds(answer: String) = listOf(
        LlmResponse("", listOf(ToolCall("1", "apply_edit", """{"path":"core/A.kt","old_text":"a","new_text":"b"}"""))),
        LlmResponse(answer),
    )

    /**
     * 带快照装饰的派发器，模拟宿主的 `watchFileChanges`：
     * 写工具执行时把前后全文挂到结果上，而不是让调用方事后再去读一遍文件。
     */
    private fun snapshotDispatcher(
        client: LlmClient,
        snapshot: ToolFileChange,
        onDecorate: (String) -> Unit = {},
    ): SubAgentDispatcher = SubAgentDispatcher(
        client, BUDGET,
        availableTools = { tools() },
        decorateTools = { tool ->
            onDecorate(tool.spec.name)
            if (tool.spec.name == "apply_edit") {
                Tool(tool.spec) { args -> tool.handler(args).copy(changes = listOf(snapshot)) }
            } else {
                tool
            }
        },
    )

    /** 父 agent 的工具表：读、写、验证各一个，用来验证裁剪与事实反解。 */
    private fun tools(testOutput: String = TESTS_PASSED): List<Tool> {
        val registry = ToolRegistry()
        registry.register(ToolSpec("read_file", "读文件")) { "Lines 1-1 of 1\nL1: x" }
        registry.register(ToolSpec("apply_edit", "改文件")) { "已更新 core/A.kt（第 3 行）\n位置：core/A.kt:3" }
        registry.register(ToolSpec("run_tests", "跑测试")) { testOutput }
        registry.register(ToolSpec("run_command", "跑命令")) { "exitCode=1" }
        return registry.all()
    }

    private companion object {
        val BUDGET = ContextPolicy.Budget(maxTokens = 32_000)

        const val TESTS_PASSED = "结果：3 个测试，通过 3，失败 0，错误 0，跳过 0"
        const val TESTS_FAILED = "结果：3 个测试，通过 2，失败 1，错误 0，跳过 0\n失败 ATest.shouldWork：expected true"
    }
}
