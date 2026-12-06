package com.example.core.agent.subagent

import com.example.core.agent.AgentStreamEvent
import com.example.core.tool.ToolFileChange
import com.google.gson.JsonParser

/**
 * 子代理执行过程的机器可读记账。
 *
 * 为什么自己记账：子代理的完整上下文（读过的源码、跑过的日志）在派发结束时就丢掉，
 * 只留下一段自述。而「改了哪些文件、验证过没有」是编排器决定下一步的唯一依据，
 * 不能只信模型的措辞——这里从工具调用的参数与回执里反解出来。
 *
 * 依赖现有工具的固定文案：`apply_edit` / `edit_lines` 成功后会给出 `位置：路径:行号`，
 * `run_tests` 的汇总行形如「结果：N 个测试，通过 P，失败 F」。
 * 改那些工具的返回文案时要同步这里，否则改动/验证会悄悄记成空。
 */
class SubAgentTrace internal constructor(val type: SubAgentType) {

    var answer: String = ""
        private set
    var steps: Int = 0
        private set

    /**
     * 最后一轮模型产出的正文（可能为空：轮次被思考占满）。
     *
     * [answer] 只收「收尾那一轮」的正文，而实测步数耗尽时那一轮往往只剩思考：
     * 于是十一轮读到的路径全被丢掉，编排器只能从零再派一次。这份是兜底报告的原料。
     */
    var lastText: String = ""
        private set

    /**
     * 这一轮为什么失败（模型报错、流超时、工具抛异常）；成功时为 null。
     *
     * 失败时事件流只会来一条 `Error`，不会有 `Complete`：不在这里记下来，
     * 交给策略的只剩「没有结论」这种通用说法，真实原因（HTTP 状态码、超时秒数）就丢了。
     */
    var failure: String? = null
        private set

    /**
     * 重置失败原因：每轮开始时清掉上一次的结论。
     *
     * 会话可以被继续使用（恢复、再派发），上一轮失败过不代表这一轮也失败；
     * 不清会让一次成功的执行被报成「子代理执行失败」。
     */
    internal fun clearFailure() {
        failure = null
    }

    /**
     * 成功执行过的「读了什么」摘要（工具名 + 关键参数），按先后顺序。
     *
     * 只给没有结论的兜底报告用：告诉编排器这 N 步到底扫过哪些文件/符号，
     * 下一路就能从缺口接着走，而不是把已经付过的取证成本再付一遍。
     */
    val callDigest = ArrayList<String>()

    /** 当前这一轮的流式正文，轮末归档进 [lastText]。 */
    private val roundText = StringBuilder()

    /** 路径 → 带行号的引用；只写路径的工具（write_file）先记路径，拿到行号再原地升级。 */
    val changedFiles = LinkedHashMap<String, String>()

    /**
     * 路径 → 执行前后全文（绝对路径）。
     *
     * [changedFiles] 只够给编排器写报告；主对话要画 diff、要撤销，必须拿到改动前后的内容。
     * 子代理散场后宿主没地方再取「改之前」，所以这份快照只能在工具执行处截（见 `watchFileChanges`）。
     */
    val fileChanges = LinkedHashMap<String, ToolFileChange>()

    /** 同一目标重跑时只保留最后一次：验证结果看的是「最后过没过」。 */
    val verifications = ArrayList<SubAgentResult.Verification>()

    /**
     * 已发起、还没回执的写操作（callId → 参数里的路径）。
     *
     * 不能一见调用参数就记账：写失败（补丁不匹配、路径不存在）时文件根本没变，
     * 记进去会让编排器以为已经改完。
     */
    private val pendingWrites = HashMap<String, List<String>>()

    internal fun record(event: AgentStreamEvent) {
        when (event) {
            is AgentStreamEvent.ToolCallStarted -> markTarget(event.callId, event.name, event.arguments)
            is AgentStreamEvent.ToolExecuted -> recordResult(event)
            is AgentStreamEvent.Token -> roundText.append(event.text)
            is AgentStreamEvent.LlmCallFinished -> {
                lastText = roundText.toString()
                roundText.setLength(0)
            }
            is AgentStreamEvent.Complete -> {
                answer = event.result.answer
                steps = event.result.steps
            }
            // 失败不是「无事发生」：记下原因，派发方据此上报，而不是让编排器以为什么都没跑。
            is AgentStreamEvent.Error -> failure = event.message
            else -> Unit
        }
    }

    /**
     * 没有收尾时的半成品报告：把「读到哪里」交回去，而不是只回一句「没有结论」。
     *
     * 取舍：这些行不是结论，所以逐条都标明是取证痕迹；但丢掉它们的代价更大——
     * 实测一个 explorer 花 12 步、92 秒、两万 token 才扫到的入口，全部随空答案蒸发，
     * 主对话被迫从零再来一遍。
     */
    internal fun partialReport(): String {
        if (lastText.isBlank() && callDigest.isEmpty()) return ""
        return buildString {
            appendLine("## 摘要")
            appendLine("（没有走到收尾，下面是这 $steps 步里已经执行过的动作，均未确认为结论）")
            if (lastText.isNotBlank()) {
                appendLine()
                appendLine("## 最后一段自述")
                appendLine(lastText.trim().take(PARTIAL_TEXT_CHARS))
            }
            if (callDigest.isNotEmpty()) {
                appendLine()
                appendLine("## 已读 / 已搜的范围")
                callDigest.takeLast(PARTIAL_DIGEST_LINES).forEach { appendLine("- $it") }
            }
            appendLine()
            appendLine("## 风险与待确认")
            appendLine("- 报告不完整：上面只是取证痕迹，不是结论；缩小到 3~5 个入口文件后再派一次")
        }.trimEnd()
    }

    /** 写类工具调用开始：先按参数记下目标路径，等回执成功才真正入账。 */
    private fun markTarget(callId: String, name: String, arguments: String) {
        if (name !in WRITE_TOOLS) return
        val args = runCatching { JsonParser.parseString(arguments).asJsonObject }.getOrNull() ?: return
        val paths = listOf("path", "to")
            .mapNotNull { key -> args.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim() }
            .filter { it.isNotEmpty() }
        if (paths.isNotEmpty()) pendingWrites[callId] = paths
    }

    private fun recordResult(event: AgentStreamEvent.ToolExecuted) {
        if (event.name in WRITE_TOOLS) {
            val paths = pendingWrites.remove(event.callId).orEmpty()
            if (event.ok) {
                paths.forEach { if (it !in changedFiles) changedFiles[it] = it }
                upgradePositions(event.content)
            }
        }
        recordDigest(event)
        // 与 changedFiles 独立：那份靠参数与回执文案反解，这份是写工具自带的前后快照。
        recordFileChanges(event.changes)
        verificationOf(event)?.let { fresh ->
            verifications.removeAll { it.target == fresh.target }
            verifications += fresh
        }
    }

    /**
     * 同一个文件改多次时压成一条：before 取最早（撤销要回到最初），after 取最新（diff 要显示最终态）。
     *
     * 不合并会让界面按每次写工具各算一遍 diff，行数越改越多，撤销还会跳过中间那次改动。
     */
    private fun recordFileChanges(incoming: List<ToolFileChange>) {
        incoming.forEach { fresh ->
            val previous = fileChanges[fresh.path]
            fileChanges[fresh.path] = if (previous == null) fresh else fresh.copy(before = previous.before)
        }
    }

    /**
     * 记下这次调用读了什么（只收成功、只收只读取证类工具）。
     *
     * 不记全文、不记回执：兜底报告只需要「扫过哪里」，把回执也带上就又变成一份要计费的上下文。
     */
    private fun recordDigest(event: AgentStreamEvent.ToolExecuted) {
        if (!event.ok || event.name !in DIGEST_TOOLS) return
        val args = runCatching { JsonParser.parseString(event.arguments).asJsonObject }.getOrNull()
        val target = DIGEST_ARG_KEYS
            .mapNotNull { key -> args?.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: return
        val line = "${event.name}: ${target.replace(WHITESPACE, " ").take(DIGEST_CHARS)}"
        if (callDigest.lastOrNull() == line) return
        if (callDigest.size >= DIGEST_CAPACITY) callDigest.removeAt(0)
        callDigest += line
    }

    /** 回执里的 `位置：路径:行号` 用来把「只有路径」的条目升级成可跳转的引用。 */
    private fun upgradePositions(content: String) {
        POSITION.findAll(content).forEach { match ->
            val path = match.groupValues[1]
            val line = match.groupValues[2]
            val keys = changedFiles.keys.filter { it == path || it.endsWith("/$path") }
            if (keys.isEmpty()) changedFiles[path] = "$path:$line"
            keys.forEach { changedFiles[it] = "$path:$line" }
        }
    }

    /**
     * 这次调用是不是一次「验证」。
     *
     * 只收两类：`run_tests`，以及命令里带构建/测试工具名的 `run_command`。
     * 其余命令（ls、cat、curl）执行成功也不足以证明改动是对的，记进来反而会误导编排器。
     */
    private fun verificationOf(event: AgentStreamEvent.ToolExecuted): SubAgentResult.Verification? {
        val args = runCatching { JsonParser.parseString(event.arguments).asJsonObject }.getOrNull()
        fun arg(key: String): String =
            args?.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()

        return when (event.name) {
            "run_tests" -> {
                val target = arg("target").ifBlank { "全量测试" }
                // run_tests 无论成败都以成功返回（结果正文里带汇总），所以这里还要读正文。
                SubAgentResult.Verification(target, event.ok && testsPassed(event.content), excerpt(event.content, event.ok))
            }
            "run_command" -> {
                val command = arg("command").lineSequence().firstOrNull()?.trim().orEmpty()
                if (BUILD_MARKERS.none { it in command.lowercase() }) {
                    null
                } else {
                    SubAgentResult.Verification(
                        command.ifBlank { "命令" },
                        event.ok,
                        excerpt(event.content, event.ok),
                    )
                }
            }
            else -> null
        }
    }

    /** 测试是否通过：run_tests 即使有失败用例也返回 ok=true，失败信息只写在正文里。 */
    private fun testsPassed(content: String): Boolean =
        !TEST_FAILURE.containsMatchIn(content) &&
            "没有解析到测试报告" !in content &&
            "未收集到任何用例" !in content

    /**
     * 验证结果的关键几行。
     *
     * 通过时取开头（通常是汇总行），失败时优先挑报错行——失败日志的有用信息在结尾，
     * 而整段贴回来会和子代理自己的回答重复计费。
     */
    private fun excerpt(content: String, ok: Boolean): String {
        val lines = content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return if (ok) "无输出" else ""
        val picked = if (ok) {
            lines.take(2)
        } else {
            lines.filter { line -> ERROR_MARKERS.any { it in line.lowercase() } }.ifEmpty { lines.takeLast(4) }
        }
        return picked.joinToString(" / ").take(DETAIL_CHARS)
    }

    private companion object {
        /** 会改动工作区的工具：只有它们才可能让 changedFiles 变长。 */
        val WRITE_TOOLS = setOf(
            "apply_edit", "edit_lines", "write_file", "apply_patch",
            "delete_path", "move_path", "rename_symbol",
        )

        /** 构建/测试命令的特征词：命中才算一次验证。 */
        val BUILD_MARKERS = listOf(
            "gradlew", "gradle", "mvn", "mvnw", "javac", "go build", "go test",
            "npm test", "pnpm test", "yarn test", "pytest", "tsc", "cargo test", "dotnet test",
        )

        /** 失败日志里值得带回来的行。 */
        val ERROR_MARKERS = listOf("error", "failed", "failure", "exception", "失败", "错误", "cannot")

        /** 汇总行里的失败计数，如「失败 2」「错误 1」。 */
        val TEST_FAILURE = Regex("""(失败|错误)\s*[1-9]\d*""")

        /** 回执里的机器可读位置（见 `ApplyEditTool.position`）。 */
        val POSITION = Regex("""位置：(\S+):(\d+)""")

        /** 兜底报告里值得回放的只读取证工具：写工具由 changedFiles 单独记账。 */
        val DIGEST_TOOLS = setOf(
            "read_file", "file_outline", "search_code", "glob_files", "list_directory",
            "find_symbol", "find_references", "call_hierarchy", "read_diagnostics",
            "project_dependencies", "library_api", "git_info", "archive_inspect",
        )

        /** 取证工具里表示「看了哪儿」的参数，按优先级取第一个非空的。 */
        val DIGEST_ARG_KEYS = listOf(
            "path", "query", "pattern", "symbol", "class", "filter", "action", "command",
        )

        val WHITESPACE = Regex("""\s+""")

        /** 兜底报告最多回放多少条、每行多长、文本截多少：它只是线索，不该自己撑爆上下文。 */
        private const val DIGEST_CAPACITY = 60
        private const val DIGEST_CHARS = 120
        private const val PARTIAL_DIGEST_LINES = 20
        private const val PARTIAL_TEXT_CHARS = 1_200

        private const val DETAIL_CHARS = 240
    }
}
