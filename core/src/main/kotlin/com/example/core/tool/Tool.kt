package com.example.core.tool

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

data class Tool(
    val spec: ToolSpec,
    val handler: (Map<String, Any?>) -> ToolOutput,
) {
    /**
     * 执行一次工具调用。
     *
     * [callId] 只在本次调用期间通过 [ToolCallScope] 可见：需要「我是哪一次调用」的工具
     * （如 `dispatch_subagent` 拿它当子代理会话 id）从这里取，不必改 handler 签名。
     */
    fun execute(argumentsJson: String, callId: String = ""): ToolResult = try {
        val args = gson.fromJson<Map<String, Any?>>(argumentsJson, MAP_TYPE) ?: emptyMap()
        val output = ToolCallScope.withCallId(callId) { handler(args) }
        ToolResult(
            ok = true,
            content = output.text,
            images = output.images,
            stop = output.stop,
            conclusive = output.conclusive,
            noNewInfo = output.noNewInfo,
            changes = output.changes,
        )
    } catch (cancel: kotlinx.coroutines.CancellationException) {
        // 取消不是工具失败：吞掉它会变成一条正常的工具回执，循环接着再发一轮请求，
        // 用户点了停止却还要多等一次模型调用。原样抛给 agent，由它按「已取消」收尾。
        throw cancel
    } catch (failure: ToolFailure) {
        // 工具主动上报的失败（如命令退出码非 0）：内容原样回给模型，不加框架前缀。
        // 失败也要带上已经落地的改动：多文件补丁改到一半失败时，宿主仍需把它们列进变更列表。
        ToolResult(false, failure.message.orEmpty(), changes = failure.changes)
    } catch (e: Exception) {
        ToolResult(false, "Tool '${spec.name}' failed: ${e.message}")
    } catch (linkage: LinkageError) {
        // 类加载级失败（NoClassDefFoundError、ZipException 包在里面的那种）：
        // 插件 jar 在运行中被就地替换（热更新 / 构建任务覆盖）才会出现，一次请求里的其他步骤其实没问题。
        // 它是 Error 而不是 Exception，不在这里接住就会穿透到协程，把整轮对话崩成一段堆栈，
        // 模型连「换个工具继续」的机会都没有。
        ToolResult(
            false,
            "Tool '${spec.name}' 无法执行：类加载失败（${linkage.javaClass.simpleName}: ${linkage.message}）。" +
                "这是插件 jar 在运行中被替换后才会出现的环境问题，不是参数写错；" +
                "不要重试本工具，也不要换个参数重试：请先重启 IDE，再继续当前任务。",
        )
    }

    companion object {
        private val gson = Gson()
        private val MAP_TYPE = object : TypeToken<Map<String, Any?>>() {}.type

        /**
         * 注册一个工具。
         *
         * handler 返回 `String` 或 [ToolOutput] 均可：绝大多数工具只需要一段文本，
         * 带图（read_image）、要结束本轮（ask_user）、或零命中要声明「没有信息」（search_code）
         * 的工具才需要构造后者。
         */
        inline fun <reified C : Any> of(
            noinline handler: (Map<String, Any?>) -> Any,
        ): Tool {
            val meta = C::class.java.getAnnotation(ToolMeta::class.java)
                ?: error("${C::class.java.simpleName} 缺少 @ToolMeta 注解")
            val spec = ToolSpec(
                name = meta.name,
                description = meta.description,
                parameters = meta.params.associate { param ->
                    param.name to ToolSpec.ParameterSpec(param.type, param.description)
                },
                required = meta.params.filter { it.required }.map { it.name },
                icon = meta.icon,
            )
            return Tool(spec) { args ->
                when (val output = handler(args)) {
                    is ToolOutput -> output
                    else -> ToolOutput(output.toString())
                }
            }
        }
    }
}

/**
 * 工具主动上报的失败。
 *
 * 与普通异常的区别：消息会原样作为 tool 输出回到模型，不带 `Tool 'x' failed:` 前缀，
 * 让「命令退出码非 0」这类业务失败保持可读，同时把 `ok=false` 传给 agent 的终止判断。
 *
 * [changes] 是失败前已经落地的文件变更：子代理的一步可能改了两个文件才被第三个文件卡住，
 * 这些改动真实存在，界面必须看得到、也允许撤销。
 */
class ToolFailure(
    message: String,
    val changes: List<ToolFileChange> = emptyList(),
) : RuntimeException(message)
