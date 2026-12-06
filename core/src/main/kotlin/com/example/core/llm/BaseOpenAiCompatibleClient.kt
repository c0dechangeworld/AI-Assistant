package com.example.core.llm

import com.example.core.message.ToolCall
import com.example.core.message.HumanMessage
import com.example.core.message.Message
import com.example.core.tool.ToolSpec

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

abstract class BaseOpenAiCompatibleClient(
    protected val config: LlmConfig,
) : LlmClient {

    /**
     * 实际请求地址。
     *
     * 设置页填的是「根地址」，但不少网关文档直接给完整端点
     * （如 `https://api.deepseek.com/chat/completions`）。已经写到 `/chat/completions`
     * 的原样使用，否则会拼成 `.../chat/completions/chat/completions`，服务端只回 404。
     */
    protected open val chatEndpoint: String
        get() {
            val base = config.baseUrl.trim().trimEnd('/')
            return if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
        }

    /**
     * 重试进度通知器：界面状态行用。
     *
     * 一份 client 同一时刻只服务一轮请求，单槽就够；改由 [setRetryListener] 管理。
     */
    @Volatile
    private var retryListener: ((LlmRetryNotice?) -> Unit)? = null

    override fun setRetryListener(listener: ((LlmRetryNotice?) -> Unit)?) {
        retryListener = listener
    }

    /** 新一轮开始与停止点击可能同时发生，清标记和置标记放在同一把锁里。 */
    private val cancelLock = Any()

    /** 用户是否已请求停止本轮（见 [cancelStream]）。 */
    @Volatile
    private var canceled: Boolean = false

    /** 正在读的响应体：取消时关掉它，阻塞在 socket 读上的请求线程才能立刻返回。 */
    @Volatile
    private var activeBody: InputStream? = null

    /**
     * 还在等响应头的请求：这段窗口没有响应体可关，只能取消 future 本身。
     * 请求完成即移除，停止时不会拿到已经结束的句柄。
     */
    private val activeRequests = ConcurrentHashMap.newKeySet<CompletableFuture<*>>()

    override fun beginTurn() = synchronized(cancelLock) {
        canceled = false
    }

    override fun cancelStream() {
        synchronized(cancelLock) { canceled = true }
        // 先取消在途请求：等响应头时 activeBody 还是 null，只关流没有用。
        activeRequests.toList().forEach { future -> runCatching { future.cancel(true) } }
        // 再关已经拿到响应体、正在读 token 的流。
        runCatching { activeBody?.close() }
    }

    /**
     * 网关是否接受 `reasoning` 字段：null = 还没试过，true = 接受过，false = 拒过。
     *
     * 只在这份 client 上记忆：换了模型或网关就会被上层换成新实例，
     * 重新从「没试过」开始，不会把一次失败永久钉死。
     */
    @Volatile
    private var reasoningAccepted: Boolean? = null

    /**
     * 网关是否接受 `reasoning_effort: none`：false = 被拒过，关闭档退回「不发送」。
     *
     * 与 [reasoningAccepted] 分开记：这是两个不同的字段（`reasoning` 对象 vs 顶层字符串），
     * 一个被拒不代表另一个也被拒。
     */
    @Volatile
    private var reasoningOffSupported: Boolean = true

    override fun chat(
        messages: List<Message>,
        tools: List<ToolSpec>,
        onToken: (String) -> Unit,
    ): LlmResponse {
        var result: LlmResponse? = null
        for (event in streamEvents(messages, tools)) {
            when (event) {
                is LlmStreamEvent.ThinkingToken -> Unit
                is LlmStreamEvent.Token -> onToken(event.text)
                is LlmStreamEvent.Complete -> result = event.response
            }
        }
        return result ?: LlmResponse()
    }

    override fun chatStream(
        messages: List<Message>,
        tools: List<ToolSpec>,
    ): Flow<LlmStreamEvent> = flow {
        // 取消状态由 beginTurn() 在挂停止句柄前重置；这里绝不能清，
        // 否则「发送后立刻点停止」会被 flow 启动时的一句 reset 吃掉。
        for (event in streamEvents(messages, tools)) {
            emit(event)
        }
    }.flowOn(Dispatchers.IO)

    private fun streamEvents(
        messages: List<Message>,
        tools: List<ToolSpec>,
    ): Sequence<LlmStreamEvent> = sequence {
        // 停止可能发生在「点发送」与「真正开始请求」之间：这里直接退出，不再发请求。
        if (canceled) throw CancellationException(CANCELED_MESSAGE)
        val body = buildRequestBody(messages, tools)

        val sent = send(body)
        val response = sent.response
        if (response.statusCode() !in 200..299) {
            // 错误正文只能读一次：字段退化时已经读过的那份必须带回来（见 [send]），
            // 否则这里只能读到空串，用户看到的就是一条没有任何原因的 `LLM API 400: `。
            val error = sent.errorText
                ?: runCatching { response.body().bufferedReader().readText() }.getOrDefault("")
            throw RuntimeException("LLM API ${response.statusCode()}: ${error.take(500)}")
        }
        // 停止可能恰好卡在「拿到响应、还没开始读」这一瞬：这里没有可关的流，直接放弃。
        if (canceled) {
            runCatching { response.body().close() }
            throw CancellationException(CANCELED_MESSAGE)
        }

        val content = StringBuilder()
        val toolCalls = LinkedHashMap<Int, PartialToolCall>()
        var finishReason: String? = null
        var usage: LlmUsage? = null

        readStream(response.body()) { lines ->
            lines.forEach { line ->
                if (!line.startsWith("data:")) return@forEach
                val data = line.removePrefix("data:").trim()
                if (data.isEmpty() || data == "[DONE]") return@forEach
                val chunk = JsonParser.parseString(data).asJsonObject
                // usage 只在流末尾的一个独立 chunk 里返回，此时 choices 通常为空，
                // 必须在 choices 判空之前解析，否则永远拿不到用量。
                chunk.objectField("usage")?.let { json ->
                    val promptDetails = json.objectField("prompt_tokens_details")
                    val completionDetails = json.objectField("completion_tokens_details")
                    usage = LlmUsage(
                        promptTokens = json.intField("prompt_tokens") ?: 0,
                        completionTokens = json.intField("completion_tokens") ?: 0,
                        cachedTokens = promptDetails?.intField("cached_tokens")
                            ?: json.intField("prompt_cache_hit_tokens")
                            ?: json.intField("cache_read_input_tokens")
                            ?: 0,
                        cacheMissTokens = json.intField("prompt_cache_miss_tokens")
                            ?: promptDetails?.intField("cache_miss_tokens")
                            ?: -1,
                        cacheWriteTokens = promptDetails?.intField("cache_write_tokens")
                            ?: json.intField("cache_creation_input_tokens")
                            ?: 0,
                        reasoningTokens = completionDetails?.intField("reasoning_tokens")
                            ?: completionDetails?.intField("reasoning")
                            ?: 0,
                    )
                }
                val choices = chunk.arrayField("choices") ?: return@forEach
                if (choices.size() == 0) return@forEach
                val choice = choices[0].asJsonObject
                choice.stringField("finish_reason")?.let { finishReason = it }
                val delta = choice.objectField("delta") ?: return@forEach

                val thinking = reasoningText(chunk, choice, delta)

                if (!thinking.isNullOrEmpty()) {
                    yield(LlmStreamEvent.ThinkingToken(thinking))
                }

                delta.stringField("content")?.let { token ->
                    content.append(token)
                    yield(LlmStreamEvent.Token(token))
                }

                val toolCallDeltas = delta.arrayField("tool_calls") ?: return@forEach
                toolCallDeltas.forEach { element ->
                    val obj = element.asJsonObject
                    val index = obj.get("index")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                    val partial = toolCalls.getOrPut(index) { PartialToolCall() }
                    obj.stringField("id")?.let { partial.id = it }
                    val function = obj.objectField("function") ?: return@forEach
                    function.stringField("name")?.let { partial.name.append(it) }
                    function.stringField("arguments")?.let { partial.arguments.append(it) }
                }
            }
        }

        yield(
            LlmStreamEvent.Complete(
                LlmResponse(
                    content = content.toString(),
                    toolCalls = toolCalls.values.map { ToolCall(it.id, it.name.toString(), it.arguments.toString()) },
                    finishReason = finishReason,
                    usage = usage,
                ),
            ),
        )
    }

    /**
     * 读完整个流；用户点停止时响应体会被另一个线程关掉。
     *
     * 读到 IOException 也可能是取消而不是网络故障，按 [canceled] 区分：
     * 不区分的话，停止会在界面上显示成「调用失败: closed」。
     * 服务端连上后沉默则由 [StreamIdleTimeout] 关流，转成明确的超时提示。
     */
    private inline fun readStream(stream: InputStream, block: (Sequence<String>) -> Unit) {
        activeBody = stream
        val timedOut = AtomicBoolean(false)
        val lastProgress = AtomicLong(System.nanoTime())
        val watchdog = StreamIdleTimeout.watch(stream, config.streamIdleTimeoutSeconds, lastProgress) {
            if (activeBody === stream && timedOut.compareAndSet(false, true)) {
                runCatching { stream.close() }
            }
        }
        try {
            stream.bufferedReader(Charsets.UTF_8).use { reader ->
                block(generateSequence { reader.readLine()?.also { lastProgress.set(System.nanoTime()) } })
            }
        } catch (e: IOException) {
            when {
                canceled -> throw CancellationException(CANCELED_MESSAGE)
                timedOut.get() -> throw LlmStreamTimeoutException(config.streamIdleTimeoutSeconds)
                else -> throw e
            }
        } finally {
            watchdog.cancel(false)
            // 只有自己关掉的才是自己登记的；并发流时不能把后来那条的句柄抹掉。
            if (activeBody === stream) activeBody = null
        }
    }

    protected open fun buildRequestBody(messages: List<Message>, tools: List<ToolSpec>): JsonObject =
        JsonObject().apply {
            addProperty("model", config.model)
            addProperty("temperature", config.temperature)
            addProperty("stream", true)
            // 让服务端在流末尾补一个 usage chunk，用于展示输入/输出/缓存命中；
            // 严格网关不支持时 [send] 会自动去掉该字段重试。
            add("stream_options", JsonObject().apply { addProperty("include_usage", true) })
            add("messages", JsonArray().apply { messages.forEach { add(messageToJson(it)) } })
            if (tools.isNotEmpty()) {
                add("tools", JsonArray().apply { tools.forEach { add(toolToJson(it)) } })
            }
            // 旁路请求封口。主请求两项都为空，请求体与改造前逐字节相同：
            // 少写一个字段也可能让服务端的前缀缓存失效，所以只能按需追加。
            config.maxTokens?.let { addProperty("max_tokens", it) }
            if (config.stop.isNotEmpty()) {
                add("stop", JsonArray().apply { config.stop.forEach { add(it) } })
            }
            // 推理强度：混合思考模型只在带上这个字段时才流式返回 reasoning_content，
            // 不带就只能拿到正文（界面上的「深度思考」也就永远不出现）。
            val effort = resolveReasoningEffort()
            if (effort != null) {
                add("reasoning", JsonObject().apply { addProperty("effort", effort) })
            } else if (shouldDisableReasoning()) {
                // 「关闭」必须显式声明，不能靠「不发字段」：不传等于让服务端按自己的默认来，
                // 推理模型照样思考。实测官方 DeepSeek：不带任何思考字段时仍返回 reasoning_content；
                // 带 reasoning_effort=none 时思考为 0。网关不认这个字段时由 [send] 退化。
                addProperty("reasoning_effort", "none")
            }
        }

    /**
     * 把设置里的推理强度翻译成请求体里的取值；null 表示这一轮不带该字段。
     *
     * 默认档位是 `high`。一旦 [send] 因 400/422 去掉过这个字段（网关不认识它），
     * 后续请求就不再重发，否则每一轮都要多付一次被拒的往返。
     */
    private fun resolveReasoningEffort(): String? {
        val configured = config.reasoningEffort?.takeIf { it.isNotBlank() }?.trim()?.lowercase() ?: return null
        if (configured == "off") return null
        return if (reasoningAccepted == false) null else configured
    }

    /** 设置里的「关闭」是否应当显式发 `reasoning_effort: none`（网关拒过就不再发）。 */
    private fun shouldDisableReasoning(): Boolean =
        reasoningOffSupported && config.reasoningEffort?.trim()?.lowercase() == "off"

    /**
     * 发送请求，遇到「不认识的可选字段」时逐个退化重试。
     *
     * 返回的是「最后一次响应 + 它的错误正文（2xx 时为 null）」：响应流只能读一次，
     * 字段退化时为了找 offending parameter 已经把它读掉了，若不留一份，调用方报错时就只剩空串
     * （见 [streamEvents] 的 4xx 分支）。
     */
    private fun send(body: JsonObject): SentResponse {
        var response = post(body)
        while (true) {
            if (response.statusCode() in 200..299) {
                if (body.has("reasoning") && reasoningAccepted == null) reasoningAccepted = true
                return SentResponse(response, null)
            }
            // 先读错误正文，再判断要不要退化：读完这一份流也就关掉了（readErrorText 用 use）。
            val errorText = readErrorText(response)
            // 408/429/5xx 已经在 [LlmHttp] 里重试过；走到这里还失败，说明不是字段问题，原样返回。
            if (response.statusCode() !in REJECTED_FIELD_STATUS) return SentResponse(response, errorText)
            // 严格网关会拒绝不认识的字段（400/422）。每轮只删一个字段并重试：网关支持时请求体保持完整，
            // 不支持时也不至于整轮失败。先看错误正文点了谁的名——多数网关会写明 offending parameter，
            // 认不出来再按 [OPTIONAL_FIELDS] 的顺序退化（盲删会白白搞丢一轮的 usage 或思考内容）。
            val named = namedOptionalField(errorText, body)
            val optional = named ?: OPTIONAL_FIELDS.firstOrNull { body.has(it) }
                ?: return SentResponse(response, errorText)
            body.remove(optional)
            response = post(body)
            // 只有网关点了名、或摘掉它之后请求真的通了，才能断定「不支持该字段」；
            // 盲摘后仍然失败说明问题在别的字段，不能把推理永久关掉。
            if (optional == "reasoning" && (named != null || response.statusCode() in 200..299)) {
                reasoningAccepted = false
            }
            if (optional == "reasoning_effort" && (named != null || response.statusCode() in 200..299)) {
                reasoningOffSupported = false
            }
        }
    }

    /**
     * 读错误正文的开头并关闭流；读不出来返回 null。
     *
     * 只读固定长度的头部：500 页的 HTML 错误页没必要整份读进内存，报给用户也只需要开头。
     */
    private fun readErrorText(response: HttpResponse<InputStream>): String? = runCatching {
        response.body().bufferedReader(Charsets.UTF_8).use { reader ->
            val buffer = CharArray(ERROR_HEAD_CHARS)
            val count = reader.read(buffer)
            if (count <= 0) "" else String(buffer, 0, count)
        }
    }.getOrElse {
        runCatching { response.body().close() }
        null
    }

    /** 从错误正文里找出被点名的可选字段；读不到或没点名时返回 null（交给固定顺序处理）。 */
    private fun namedOptionalField(errorText: String?, body: JsonObject): String? {
        if (errorText.isNullOrEmpty()) return null
        val lower = errorText.lowercase()
        return OPTIONAL_FIELDS.firstOrNull { body.has(it) && lower.contains(it.lowercase()) }
    }

    /** 一次发送的结果：最后一次响应，以及它的错误正文（已经读出来，调用方不必也不能再读流）。 */
    private class SentResponse(val response: HttpResponse<InputStream>, val errorText: String?)

    private fun post(body: JsonObject): HttpResponse<InputStream> {
        val request = HttpRequest.newBuilder(URI.create(chatEndpoint))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer ${config.apiKey}")
            .timeout(Duration.ofSeconds(config.timeoutSeconds))
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build()
        // 取一次快照：回调可能在这期间被清掉（本轮结束），不该对着 null 调用。
        val listener = retryListener
        return LlmHttp.send(
            request,
            onRetry = { notice -> listener?.invoke(notice) },
            onRetryFinished = { listener?.invoke(null) },
            isCanceled = { canceled },
            onRequest = { future ->
                activeRequests += future
                future.whenComplete { _, _ -> activeRequests.remove(future) }
            },
        )
    }

    protected open fun messageToJson(message: Message): JsonObject = JsonObject().apply {
        addProperty("role", message.role.name.lowercase())
        // 带图片的用户消息必须用 parts 数组（text + image_url），纯字符串 content 会被网关忽略图片。
        val images = (message as? HumanMessage)?.images.orEmpty()
        if (images.isEmpty()) {
            message.content?.let { addProperty("content", it) }
        } else {
            add("content", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("type", "text")
                    addProperty("text", message.content.orEmpty())
                })
                images.forEach { url ->
                    add(JsonObject().apply {
                        addProperty("type", "image_url")
                        add("image_url", JsonObject().apply { addProperty("url", url) })
                    })
                }
            })
        }
        message.toolCallId?.let { addProperty("tool_call_id", it) }
        if (message.toolCalls.isNotEmpty()) {
            add("tool_calls", JsonArray().apply {
                message.toolCalls.forEach { call ->
                    add(JsonObject().apply {
                        addProperty("id", call.id)
                        addProperty("type", "function")
                        add("function", JsonObject().apply {
                            addProperty("name", call.name)
                            addProperty("arguments", call.arguments)
                        })
                    })
                }
            })
        }
    }

    protected open fun toolToJson(spec: ToolSpec): JsonObject = JsonObject().apply {
        addProperty("type", "function")
        add("function", JsonObject().apply {
            addProperty("name", spec.name)
            addProperty("description", spec.description)
            add("parameters", JsonObject().apply {
                addProperty("type", "object")
                add("properties", JsonObject().apply {
                    spec.parameters.forEach { (name, param) ->
                        add(name, JsonObject().apply {
                            addProperty("type", param.type.schemaName)
                            addProperty("description", param.description)
                        })
                    }
                })
                if (spec.required.isNotEmpty()) {
                    add("required", JsonArray().apply { spec.required.forEach { add(it) } })
                }
            })
        })
    }

    private fun reasoningText(chunk: JsonObject, choice: JsonObject, delta: JsonObject): String? {
        val keys = listOf("reasoning_content", "reasoning", "thinking", "thought")
        fun from(obj: JsonObject?): String? {
            obj ?: return null
            for (key in keys) {
                val value = obj.get(key) ?: continue
                when {
                    value.isJsonPrimitive -> {
                        val text = value.asString
                        if (text.isNotBlank()) return text
                    }
                    value.isJsonObject -> {
                        val nested = value.asJsonObject
                        nested.stringField("content")?.let { if (it.isNotBlank()) return it }
                        nested.stringField("text")?.let { if (it.isNotBlank()) return it }
                        nested.stringField("thinking")?.let { if (it.isNotBlank()) return it }
                    }
                }
            }
            return null
        }
        return from(delta) ?: from(choice.objectField("message") ?: choice) ?: from(chunk)
    }

    private fun JsonObject.stringField(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.intField(name: String): Int? =
        get(name)?.takeIf { it.isJsonPrimitive }?.asInt

    private fun JsonObject.arrayField(name: String): JsonArray? =
        get(name)?.takeIf { it.isJsonArray }?.asJsonArray

    private fun JsonObject.objectField(name: String): JsonObject? =
        get(name)?.takeIf { it.isJsonObject }?.asJsonObject

    private class PartialToolCall {
        var id: String = ""
        val name = StringBuilder()
        val arguments = StringBuilder()
    }

    private companion object {
        /** 可退化的可选字段：网关报错时按此顺序逐个舍弃后重试（先保显式关思考，再保思考内容，最后保用量）。 */
        val OPTIONAL_FIELDS = listOf("reasoning_effort", "reasoning", "stream_options")

        /** 视为「不认识这个字段」的状态码：400 是标准用法，422 见于把校验失败当语义错误的网关。 */
        val REJECTED_FIELD_STATUS = setOf(400, 422)

        /** 读错误正文只看开头，够找到字段名就行，避免把一整页 HTML 读进内存。 */
        const val ERROR_HEAD_CHARS = 2048
    }
}
