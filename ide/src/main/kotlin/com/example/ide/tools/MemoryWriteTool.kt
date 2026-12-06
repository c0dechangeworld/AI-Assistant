package com.example.ide.tools

import com.example.core.tool.ToolIcons
import com.example.core.tool.ToolMeta
import com.example.core.tool.ToolParam
import com.example.ide.settings.MemoryItem
import com.example.ide.settings.MemorySettings
import com.intellij.openapi.project.Project

/**
 * 写入长期记忆。
 *
 * 前两条写入路径都是「被动」的：设置页要人去点，摘要后提炼要等上下文压满。
 * 用户当场说「记住这个约定」时两者都接不住——等到摘要触发，这条约定已经被折叠话术冲淡了，
 * 所以这里给模型一条即时通道，写入的仍是同一个 [MemorySettings]，注入方式不变。
 *
 * 三个刻意的取舍：
 * - **默认只写当前项目**：模型并不知道这条结论是否跨项目成立，`scope=global` 需要它显式说明，
 *   否则一条「本项目用 Gradle」的记忆会跟着用户跑到所有项目里；
 * - **判重交给 [MemorySettings.upsert]**：同标题就地合并，模型不需要先查再写，
 *   也避免它为了「是否有重复」而多花一轮读记忆；
 * - **关闭时正常返回而不是报错**：用 `false` 会让模型重试或解释失败，用一段说明文字它才会停下。
 */
@ToolMeta(
    name = "memory_write",
    description = "把一条跨会话有效的结论写进长期记忆，供设置页查看与维护（同标题自动合并）。" +
        "适用于：项目约定、架构决策及其原因、踩过的坑、稳定的用户偏好、环境事实（命令、路径规则）。" +
        "不适用于：一次性的任务进度、临时文件、未经验证的猜测、密钥等敏感信息、用户要求忘却的内容。" +
        "同一主题复用同一个 title，只写结论不写过程；已经记录过的不要再写一遍。",
    icon = ToolIcons.MEMORY,
    params = [
        ToolParam(
            name = "title",
            description = "主题名，不超过 24 字，同一主题必须复用同一个标题（用它判重与合并）",
            required = true,
        ),
        ToolParam(
            name = "content",
            description = "结论本身，一到两句话；写「是什么 / 为什么」，不写「用户要求我…」",
            required = true,
        ),
        ToolParam(name = "keywords", description = "检索用关键词，空格分隔，最多 6 个"),
        ToolParam(
            name = "scope",
            description = "`project`（默认，只在本项目生效）或 `global`（对用户所有项目生效）；" +
                "只有明确跨项目成立的结论才用 global",
        ),
    ],
)
class MemoryWriteTool(private val project: Project) {

    fun handle(args: Map<String, Any?>): String {
        val title = (args["title"] as? String).orEmpty().trim()
        val content = (args["content"] as? String).orEmpty().trim()
        if (title.isEmpty()) throw IllegalArgumentException("缺少 title 参数")
        if (content.isEmpty()) throw IllegalArgumentException("缺少 content 参数")

        val store = MemorySettings.getInstance()
        // 总开关关闭时记忆既不注入也不提炼，写入只会变成一条用户看不见的记录。
        if (!store.enabled()) {
            return "长期记忆已在设置中关闭，本次未写入；请不要重试，也不要假设它已被记住。"
        }

        val scope = (args["scope"] as? String).orEmpty().trim().lowercase()
        val global = scope == "global"
        val basePath = if (global) "" else project.basePath.orEmpty()
        if (!global && basePath.isEmpty()) {
            // 不能顺口说「改用 global」：那等于教模型绕过这条守卫，把项目结论发给所有项目。
            return "当前项目没有本地根路径，记不住归属，本次未写入。请告诉用户到「设置 → Praxis → 记忆」手动新增。"
        }

        val safeTitle = title.take(MAX_TITLE_CHARS).trim()
        // 纯标点的标题归一化后是空串，会和所有同类条目合并成一条。
        if (MemorySettings.normalizeTitle(safeTitle).isEmpty()) {
            return "标题里没有可用于判重的文字，请换成具体的主题名（如「数据库迁移规范」）。"
        }

        val key = MemorySettings.normalizeTitle(safeTitle)
        val otherScope = store.items().firstOrNull {
            it.projectBasePath != basePath && MemorySettings.normalizeTitle(it.title) == key
        }

        // 用 upsert 回传的 id 判断是否命中了已有条目：先查后写在并发下会谎报（期间提炼可能插进来）。
        val draftId = MemorySettings.newId()
        val saved = store.upsert(
            MemoryItem(
                id = draftId,
                title = safeTitle,
                content = content.take(MAX_CONTENT_CHARS),
                keywords = parseKeywords(args["keywords"]),
                projectBasePath = basePath,
                updatedAt = System.currentTimeMillis(),
            ),
        )
        val merged = saved.id != draftId

        return buildString {
            append(if (merged) "已合并到同标题记忆：" else "已记住：").append(saved.title)
            append("（").append(if (global) "全局" else "当前项目").append("）")
            appendLine("。")
            // 合并只保留最新 2 条子句，旧结论会被丢掉：回显最终正文，
            // 模型才能发现自己的新结论挤掉了旧结论，改用一个更细的标题重写。
            if (merged) appendLine("合并后正文：${saved.content}")
            append("记忆已保存，可在「设置 → 记忆」里查看与维护，不必重复写入。")
            if (otherScope != null) {
                val where = if (otherScope.projectBasePath.isBlank()) "全局" else "另一个项目"
                append("\n注意：$where 处已有一条同名记忆，两条都会生效；若内容重复请在「设置 → 记忆」里合并。")
            }
        }
    }

    /** 关键词只取字符串参数：缺省时 `raw.toString()` 会得到 "null" 并当成一个关键词写进去。 */
    private fun parseKeywords(raw: Any?): List<String> =
        (raw as? String).orEmpty()
            .split(KEYWORD_SEPARATOR)
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.length <= MAX_KEYWORD_CHARS }
            .distinct()
            .take(MAX_KEYWORDS)

    private companion object {
        const val MAX_TITLE_CHARS = 24
        const val MAX_CONTENT_CHARS = 300
        const val MAX_KEYWORDS = 6
        const val MAX_KEYWORD_CHARS = 16

        val KEYWORD_SEPARATOR = Regex("[\\s,，、;；]+")
    }
}

