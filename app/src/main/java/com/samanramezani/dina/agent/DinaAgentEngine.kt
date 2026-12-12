package com.samanramezani.dina.agent

import com.woogit.aicore.runtime.android.NativeLlamaCpp
import com.woogit.aicore.runtime.android.NativeGenerationStats
import com.woogit.aicore.runtime.android.NativeChatMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal fun isExactContinuationPrefix(prefix: String, fullPrompt: String): Boolean =
    prefix.isNotEmpty() && fullPrompt.startsWith(prefix)

class DinaAgentEngine(
    private val logs: AgentLogStore,
    private val toolExecutorFactory: (() -> AgentToolExecutor)? = null
) {
    private fun newToolExecutor(): AgentToolExecutor = toolExecutorFactory?.invoke() ?: SimulatedAccountingTools()
    @Volatile private var loaded = false
    @Volatile private var loadedPath: String? = null

    fun isLoaded() = loaded
    fun loadedModelPath() = loadedPath

    /** Count the immutable first system message so native llama.cpp can snapshot its real KV state. */
    private fun systemPrefixTokenCount(prompt: String): Int {
        val marker = "<|im_end|>"
        val end = prompt.indexOf(marker)
        if (end < 0) return 0
        val systemPrefix = prompt.substring(0, end + marker.length)
        return runCatching { NativeLlamaCpp.countTokens(systemPrefix) }.getOrDefault(0)
            .coerceIn(0, (runCatching { NativeLlamaCpp.countTokens(prompt) }.getOrDefault(0) - 1).coerceAtLeast(0))
    }

    private fun cachedContinuationPrefixTokenCount(prefix: String, fullPrompt: String): Int {
        if (!isExactContinuationPrefix(prefix, fullPrompt)) return 0
        val prefixTokens = runCatching { NativeLlamaCpp.countTokens(prefix) }.getOrDefault(0)
        val fullTokens = runCatching { NativeLlamaCpp.countTokens(fullPrompt) }.getOrDefault(0)
        return prefixTokens.takeIf { it > 0 && it < fullTokens } ?: 0
    }

    private fun logActualKvCache(stage: String, stats: NativeGenerationStats) {
        val newTokens = (stats.promptTokens - stats.reusedTokens).coerceAtLeast(0)
        val hitPercent = if (stats.promptTokens > 0) stats.reusedTokens * 100.0 / stats.promptTokens else 0.0
        logs.info(
            "KV Cache واقعی [$stage]؛ " +
                "total=${if (stats.cacheHit) "HIT" else "MISS"} " +
                "reused=${stats.reusedTokens}/${stats.promptTokens} (${String.format(java.util.Locale.US, "%.1f", hitPercent)}%) " +
                "| system=${stats.systemPrefixHitTokens}/${stats.systemPrefixRequestedTokens} " +
                "| continuation=${stats.continuationHitTokens}/${stats.continuationRequestedTokens} " +
                "| newPrefill=$newTokens"
        )
    }

    suspend fun loadModel(file: File, contextLength: Int = 8192) = withContext(Dispatchers.IO) {
        logs.info("بررسی فایل مدل: ${file.name} | حجم=${file.length()} بایت")
        require(file.isFile && file.canRead()) { "فایل GGUF قابل خواندن نیست." }
        logs.info("شروع بارگذاری مدل با CPU-only و GPU Layers=0")
        val started = System.currentTimeMillis()
        try {
            val result = NativeLlamaCpp.load(file.absolutePath, contextLength, 0, null)
            check(result == 0) { "بارگذاری مدل ناموفق بود؛ کد Native: $result" }
            loadedPath = file.absolutePath
            loaded = true
            logs.info("بارگذاری مدل موفق بود؛ زمان=${System.currentTimeMillis() - started}ms | context=$contextLength")
        } catch (t: Throwable) {
            loaded = false
            logs.error("خطا در بارگذاری مدل", t)
            throw t
        }
    }

    suspend fun unloadModel() = withContext(Dispatchers.IO) {
        logs.warn("درخواست آزادسازی مدل")
        NativeLlamaCpp.unload()
        loaded = false
        loadedPath = null
        logs.info("مدل آزاد شد")
    }

    private suspend fun executeLegacyRequest(request: String): String {
        check(loaded) { "ابتدا مدل GGUF را بارگذاری کن." }
        require(request.isNotBlank())
        logs.info("شروع پردازش درخواست؛ طول متن=${request.length} نویسه")
        val started = System.currentTimeMillis()
        val prompt = buildPrompt(request)
        val promptTokens = runCatching { NativeLlamaCpp.countTokens(prompt) }.getOrDefault(-1)
        logs.info("توکن‌سازی prompt؛ توکن ورودی=${if (promptTokens >= 0) promptTokens else "نامشخص"}")
        var generationStats: NativeGenerationStats? = null
        val raw = try {
            withContext(Dispatchers.IO) {
                val output = StringBuilder()
                logs.info("ارسال prompt به موتور llama.cpp؛ حداکثر خروجی=640 توکن")
                val systemPrefixTokens = systemPrefixTokenCount(prompt)
                logs.info("KV cache legacy prompt؛ systemPrefixTokens=$systemPrefixTokens")
                NativeLlamaCpp.generate(prompt, 640, 0.1f, 40, 0.9f, 0.05f,
                    cachePrefixTokens = systemPrefixTokens,
                    onStats = { generationStats = it }).collect { output.append(it) }
                val stats = generationStats
                if (stats != null) {
                    val totalTps = if (stats.generationMs > 0) stats.generatedTokens * 1000.0 / stats.generationMs else 0.0
                    val decodeTps = if (stats.decodeMs > 0) stats.generatedTokens * 1000.0 / stats.decodeMs else 0.0
                    logs.info("آمار تولید مدل؛ ورودی=${promptTokens} توکن | خروجی=${stats.generatedTokens} توکن | زمان کل=${stats.generationMs}ms | prefill=${stats.prefillMs}ms | decode=${stats.decodeMs}ms | سرعت کل=${"%.2f".format(java.util.Locale.US, totalTps)} توکن/ثانیه | سرعت decode=${"%.2f".format(java.util.Locale.US, decodeTps)} توکن/ثانیه")
                } else {
                    logs.warn("آمار دقیق توکن خروجی از موتور دریافت نشد؛ مقدار ساختگی ثبت نشد.")
                }
                logs.info("تولید خروجی مدل تمام شد؛ زمان=${System.currentTimeMillis() - started}ms | خروجی=${output.length} نویسه")
                output.toString()
            }
        } catch (t: Throwable) {
            logs.error("خطا هنگام اجرای inference مدل", t)
            throw t
        }

        val stats = generationStats
        val totalTps = stats?.let { if (it.generationMs > 0) it.generatedTokens * 1000.0 / it.generationMs else 0.0 }
        val decodeTps = stats?.let { if (it.decodeMs > 0) it.generatedTokens * 1000.0 / it.decodeMs else 0.0 }
        val performance = JSONObject()
            .put("input_tokens", if (promptTokens >= 0) promptTokens else JSONObject.NULL)
            .put("output_tokens", stats?.generatedTokens ?: JSONObject.NULL)
            .put("generation_ms", stats?.generationMs ?: JSONObject.NULL)
            .put("prefill_ms", stats?.prefillMs ?: JSONObject.NULL)
            .put("decode_ms", stats?.decodeMs ?: JSONObject.NULL)
            .put("generation_tokens_per_second", totalTps ?: JSONObject.NULL)
            .put("decode_tokens_per_second", decodeTps ?: JSONObject.NULL)

        val plan = try {
            AgentPlanParser.parse(raw).also {
                logs.info("برنامه مدل تجزیه شد؛ تعداد مراحل=${it.steps.size} | نیاز به اطلاعات بیشتر=${it.needsClarification}")
            }
        } catch (t: Throwable) {
            logs.error("خروجی مدل JSON معتبر نبود", t)
            return JSONObject().put("report_type", "DINA_AGENT_TEST_REPORT").put("status", "FAILED")
                .put("request", request).put("plan_parse_error", t.message ?: "invalid model output")
                .put("raw_model_output", raw).put("performance", performance).put("simulation_only", true)
                .put("real_accounting_system_touched", false).put("generated_at_epoch_ms", System.currentTimeMillis()).toString(2)
        }

        if (plan.needsClarification) {
            logs.warn("مدل برای ادامه اطلاعات بیشتری درخواست کرده است")
            return report(request, raw, plan, emptyList(), "NEEDS_INPUT", performance)
        }

        val tools = newToolExecutor()
        val results = mutableListOf<JSONObject>()
        var failed = false
        for ((index, step) in plan.steps.withIndex()) {
            logs.info("اجرای مرحله ${index + 1}/${plan.steps.size}: tool=${step.tool}")
            val result = try {
                tools.execute(step)
            } catch (t: Throwable) {
                logs.error("استثنا در ابزار ${step.tool}", t)
                throw t
            }
            if (result.success) logs.info("مرحله ${step.id} موفق: ${result.summary}")
            else logs.error("مرحله ${step.id} ناموفق: ${result.summary}")
            results += JSONObject().put("step_id", step.id).put("tool", step.tool)
                .put("success", result.success).put("summary", result.summary).put("data", result.data)
            if (!result.success) { failed = true; break }
        }
        // Task meaning and requested completion are decided by the model, not inferred by the app.
        val status = if (failed) "FAILED" else "COMPLETED"
        logs.info("پردازش درخواست پایان یافت؛ status=$status")
        return report(request, raw, plan, results, status, performance)
    }

    suspend fun executeRequest(request: String): String {
        check(loaded) { "ابتدا مدل GGUF را بارگذاری کن." }
        require(request.isNotBlank())
        val isLfm3 = loadedPath?.let { File(it).name.contains("lfm3", ignoreCase = true) } == true
        return if (isLfm3) executeLfm3Request(request) else executeLegacyRequest(request)
    }

    /** LFM3 tool-use loop. Tool order is chosen by the model; tool contracts enforce prerequisites. */
    private suspend fun executeLfm3Request(request: String): String = withContext(Dispatchers.IO) {
        logs.info("شروع اجرای چندمرحله‌ای LFM3")
        val started = System.currentTimeMillis()
        val baseMessages = listOf(
            NativeChatMessage(role = "system", content = buildLfm3SystemPrompt()),
            NativeChatMessage(role = "user", content = request.trim())
        )
        val basePrompt = NativeLlamaCpp.formatChat(baseMessages, addAssistant = false, toolsJson = AgentToolRegistry.nativeToolsJson())
        val systemPrefixTokens = systemPrefixTokenCount(basePrompt)
        logs.info("KV cache LFM3؛ persistentSystemPrefixTokens=$systemPrefixTokens")
        val history = mutableListOf<NativeChatMessage>()
        val rawTurns = StringBuilder()
        val planned = mutableListOf<PlannedStep>()
        val executed = mutableListOf<JSONObject>()
        val tools = SimulatedAccountingTools()
        var inputTokens = 0
        var outputTokens = 0
        var generationMs = 0L
        var prefillMs = 0L
        var decodeMs = 0L
        var clarification: String? = null
        var finalAnswer: String? = null
        var candidateFinalAnswer: String? = null
        var finalReview: JSONObject? = null
        var finalReviewAttempts = 0
        var failed = false
        var completed = false
        var parseFailures = 0
        var previousNativeParseError: String? = null
        var consecutiveNativeParseFailures = 0
        var toolFailures = 0
        var contextCompactions = 0
        val contextLimit = runCatching { NativeLlamaCpp.contextLength() }.getOrDefault(8192).coerceAtLeast(4096)
        val inputBudget = (contextLimit - 2200).coerceAtLeast(2048)
        val maxTurns = 16
        var turn = 0

        fun toolResponse(result: ToolResult, tool: String, toolCallId: String? = null): NativeChatMessage {
            val payload = JSONObject()
                .put("tool", tool)
                .put("success", result.success)
                .put("summary", result.summary)
                .put("data", result.data)
            return NativeChatMessage(role = "tool", name = tool, toolCallId = toolCallId,
                content = "<tool_response>\n$payload\n</tool_response>")
        }

        fun assistantHistory(message: com.woogit.aicore.runtime.android.NativeAssistantMessage): NativeChatMessage =
            NativeChatMessage(role = "assistant", content = message.content,
                reasoningContent = message.reasoningContent, toolCalls = message.toolCalls.take(1))

        fun currentConversation(): String =
            NativeLlamaCpp.formatChat(baseMessages + history, addAssistant = true, toolsJson = AgentToolRegistry.nativeToolsJson())

        fun compactContextIfNeeded(): String {
            var prompt = currentConversation()
            var tokens = runCatching { NativeLlamaCpp.countTokens(prompt) }.getOrDefault(0)
            if (tokens > inputBudget && history.isNotEmpty()) {
                contextCompactions++
                logs.warn("LFM3 context نزدیک سقف است؛ خلاصه ابزارها حفظ و تاریخچه قدیمی فشرده می‌شود.")
                val recent = history.takeLast(4)
                val summary = JSONObject()
                    .put("context_summary", "Original user request remains in the first user message. Preserve all facts and completed tool results below.")
                    .put("tool_history", JSONArray(executed))
                    .toString()
                history.clear()
                history += NativeChatMessage(role = "tool", name = "context_summary",
                    content = "<tool_response>\n$summary\n</tool_response>")
                history.addAll(recent)
                prompt = currentConversation()
                tokens = runCatching { NativeLlamaCpp.countTokens(prompt) }.getOrDefault(0)
                if (tokens > inputBudget && history.size > 2) {
                    val lastTwo = history.takeLast(2)
                    history.clear()
                    history += NativeChatMessage(role = "tool", name = "context_summary",
                        content = "<tool_response>\n$summary\n</tool_response>")
                    history.addAll(lastTwo)
                    prompt = currentConversation()
                    tokens = runCatching { NativeLlamaCpp.countTokens(prompt) }.getOrDefault(0)
                }
                logs.info("LFM3 context فشرده شد؛ ورودی جدید=$tokens توکن")
            }
            return prompt
        }

        while (turn < maxTurns && !completed && clarification == null && !failed) {
            turn++
            val conversation = compactContextIfNeeded()
            val promptTokens = runCatching { NativeLlamaCpp.countTokens(conversation) }.getOrDefault(0).coerceAtLeast(0)
            val maxOutputTokens = (contextLimit - promptTokens - 256).coerceAtLeast(256).coerceAtMost(1536)
            val continuationPrefix = if (turn == 1) "" else
                NativeLlamaCpp.formatChat(baseMessages + history, addAssistant = false, toolsJson = AgentToolRegistry.nativeToolsJson())
            val continuationPrefixTokens = if (turn == 1) 0 else
                cachedContinuationPrefixTokenCount(continuationPrefix, conversation)
            inputTokens += promptTokens
            logs.info("LFM3 نوبت $turn/$maxTurns؛ input=$promptTokens | KV system=$systemPrefixTokens | KV continuation=$continuationPrefixTokens | سقف ورودی=$inputBudget | سقف خروجی=$maxOutputTokens | presence_penalty=0.0")
            val turnOutput = StringBuilder()
            var turnStats: NativeGenerationStats? = null
            try {
                NativeLlamaCpp.generate(
                    prompt = conversation,
                    maxTokens = maxOutputTokens,
                    temperature = 0.1f,
                    topK = 50,
                    topP = 0.95f,
                    minP = 0.0f,
                    presencePenalty = 0.0f,
                    cachePrefixTokens = systemPrefixTokens,
                    continuationPrefixTokens = continuationPrefixTokens,
                    onStats = { turnStats = it }
                ).collect { turnOutput.append(it) }
            } catch (t: Throwable) {
                logs.error("خطا در تولید نوبت LFM3 شماره $turn", t)
                failed = true
                break
            }

            val raw = turnOutput.toString()
            turnStats?.let {
                outputTokens += it.generatedTokens
                generationMs += it.generationMs
                prefillMs += it.prefillMs
                decodeMs += it.decodeMs
                logActualKvCache("LFM3 turn $turn", it)
                logs.info("LFM3 نوبت $turn تمام شد؛ خروجی=${it.generatedTokens} توکن، decode=${it.decodeMs}ms")
            }
            if (raw.isBlank()) {
                logs.error("LFM3 خروجی خالی تولید کرد.")
                failed = true
                break
            }

            val parsedMessage = try {
                NativeLlamaCpp.parseAssistantOutput(raw, AgentToolRegistry.nativeToolsJson())
            } catch (t: Throwable) {
                parseFailures++
                consecutiveNativeParseFailures++
                val parseError = t.message ?: "parse failed"
                logs.error("llama.cpp نتوانست پیام LFM3 نوبت $turn را طبق قالب GGUF تجزیه کند؛ فرصت اصلاح=$parseFailures", t)
                rawTurns.append("\n\n--- LFM3 TURN ").append(turn).append(" ---\n")
                    .append(JSONObject().put("native_parse_error", parseError).toString())
                if (parseError == previousNativeParseError || consecutiveNativeParseFailures >= 2) {
                    failed = true
                    logs.error("خطای parser پس از یک تلاش اصلاح تکرار شد؛ برای جلوگیری از تولید بی‌فایده بیشتر، اجرا متوقف شد.")
                    break
                }
                previousNativeParseError = parseError
                history += NativeChatMessage(role = "assistant", content = "The previous assistant response could not be parsed.")
                val feedback = ToolResult(false,
                    "Native chat parser error: $parseError. Return one valid tool call or a concise clarification/final answer.")
                history += toolResponse(feedback, "validation")
                continue
            }
            consecutiveNativeParseFailures = 0
            previousNativeParseError = null
            val safeToolCalls = JSONArray().apply {
                parsedMessage.toolCalls.forEach { call ->
                    put(JSONObject().put("name", call.name).put("arguments", call.arguments).put("id", call.id ?: JSONObject.NULL))
                }
            }
            rawTurns.append("\n\n--- LFM3 TURN ").append(turn).append(" ---\n")
                .append(JSONObject().put("role", parsedMessage.role)
                    .put("content", parsedMessage.content)
                    .put("tool_calls", safeToolCalls).toString())

            val plan = try {
                AgentPlanParser.parse(parsedMessage, maxToolCalls = 1)
            } catch (t: Throwable) {
                parseFailures++
                logs.error("پیام ساختاریافته LFM3 با قرارداد ابزارها سازگار نبود؛ فرصت اصلاح=$parseFailures", t)
                history += assistantHistory(parsedMessage)
                val feedback = ToolResult(false,
                    "Invalid tool response: ${t.message ?: "schema or format error"}. Read the tool schemas and return one corrected valid tool call or a concise clarification question.")
                history += toolResponse(feedback, "validation")
                continue
            }

                        if (plan.needsClarification && plan.steps.isEmpty()) {
                clarification = plan.questions.firstOrNull() ?: "برای ادامه اطلاعات بیشتری لازم است."
                logs.warn("LFM3 اطلاعات تکمیلی درخواست کرد؛ هیچ اقدام قابل اجرایی در این پاسخ وجود نداشت.")
                break
            }
            if (plan.finalAnswer != null) {
                candidateFinalAnswer = plan.finalAnswer
                finalReviewAttempts++
                val reviewerHistory = mutableListOf<NativeChatMessage>()
                var review = reviewFinalResult(
                    request, candidateFinalAnswer.orEmpty(), "CANDIDATE_FINAL",
                    planned, executed, tools, reviewerHistory = reviewerHistory
                )
                while (review.optString("decision") == "REVIEW_ERROR" && finalReviewAttempts < 3) {
                    finalReviewAttempts++
                    review = reviewFinalResult(
                        request, candidateFinalAnswer.orEmpty(), "CANDIDATE_FINAL",
                        planned, executed, tools, reviewerHistory = reviewerHistory
                    )
                }
                finalReview = review
                if (review.optString("decision") == "REVIEW_ERROR") {
                    failed = true
                    logs.error("بازبینی مستقل پس از تلاش مجدد نیز قابل اجرا نبود؛ خطای زیرساختی به LFM3 به‌عنوان مغایرت محتوایی تحمیل نمی‌شود.")
                    break
                }
                val decision = review.optString("decision")
                val consistent = review.optBoolean("execution_consistent", false)
                if (decision in setOf("APPROVE", "REVISE") && consistent) {
                    finalAnswer = review.optString("corrected_final_answer").ifBlank { candidateFinalAnswer.orEmpty() }
                    completed = true
                    logs.info("بازبین نتیجه را تأیید کرد؛ decision=$decision | attempts=$finalReviewAttempts")
                    break
                }
                if (finalReviewAttempts < 3) {
                    logs.warn("بازبین مغایرت یا خطای بازبینی گزارش کرد؛ بازخورد برای اصلاح به LFM3 برمی‌گردد.")
                    history += assistantHistory(parsedMessage)
                    val feedback = JSONObject()
                        .put("review_decision", decision)
                        .put("execution_consistent", consistent)
                        .put("issues", review.optJSONArray("issues") ?: JSONArray())
                        .put("reason", review.optString("reason"))
                        .put("evidence_checked", review.optJSONArray("evidence_checked") ?: JSONArray())
                        .put("retry_instruction", review.optString("retry_instruction"))
                        .put("review_attempt", finalReviewAttempts)
                    history += NativeChatMessage(
                        role = "user",
                        content = "<review_feedback>\n$feedback\n</review_feedback>"
                    )
                    continue
                }
                failed = true
                logs.error("بازبین پس از سه تلاش هنوز نتیجه را تأیید نکرد؛ پاسخ منتشر نمی‌شود.")
                break
            }
            if (plan.steps.isEmpty()) {
                parseFailures++
                history += assistantHistory(parsedMessage)
                history += toolResponse(
                    ToolResult(false, "No executable action was found. Choose an available tool or ask the user a concise clarification question."),
                    "validation"
                )
                continue
            }

            history += assistantHistory(parsedMessage)
            var shouldReplan = false
            for (parsedStep in plan.steps.take(1)) {
                val step = parsedStep.copy(id = (planned.size + 1).toString())
                planned += step
                logs.info("اجرای ابزار LFM3: ${step.tool} | arguments=${step.arguments}")
                val result = tools.execute(step)
                executed += JSONObject()
                    .put("step_id", step.id)
                    .put("tool", step.tool)
                    .put("success", result.success)
                    .put("summary", result.summary)
                    // Snapshot tool evidence at execution time; invoice objects mutate on later state transitions.
                    .put("data", JSONObject(result.data.toString()))
                history += toolResponse(result, step.tool, parsedMessage.toolCalls.firstOrNull()?.id)

                if (result.success) {
                    logs.info("ابزار ${step.tool} موفق: ${result.summary}")
                } else {
                    toolFailures++
                    logs.warn("ابزار ${step.tool} ناموفق؛ پاسخ خطا به مدل برگردانده می‌شود: ${result.summary}")
                    shouldReplan = true
                    break
                }
            }
            if (failed) break
            if (shouldReplan) continue
        }

        if (!completed && clarification == null && !failed && turn >= maxTurns) {
            failed = true
            logs.error("LFM3 به سقف $maxTurns نوبت رسید، بدون پاسخ نهایی یا تکمیل معتبر.")
        }

        val status = when {
            failed -> "FAILED"
            clarification != null -> "NEEDS_INPUT"
            completed -> "COMPLETED"
            else -> "FAILED"
        }
        val performance = JSONObject()
            .put("input_tokens", if (inputTokens > 0) inputTokens else JSONObject.NULL)
            .put("output_tokens", if (outputTokens > 0) outputTokens else JSONObject.NULL)
            .put("generation_ms", generationMs)
            .put("prefill_ms", prefillMs)
            .put("decode_ms", decodeMs)
            .put("generation_tokens_per_second", if (generationMs > 0) outputTokens * 1000.0 / generationMs else JSONObject.NULL)
            .put("decode_tokens_per_second", if (decodeMs > 0) outputTokens * 1000.0 / decodeMs else JSONObject.NULL)
            .put("tool_turns", rawTurns.toString().split("--- LFM3 TURN ").size - 1)
            .put("tool_calls", executed.size)
            .put("tool_failures", toolFailures)
            .put("parse_failures", parseFailures)
            .put("context_limit", contextLimit)
            .put("context_input_budget", inputBudget)
            .put("context_compactions", contextCompactions)
            .put("final_review_attempts", finalReviewAttempts)
            .put("chat_template_source", "loaded_gguf_metadata")
            .put("chat_template_available", runCatching {
                val info = NativeLlamaCpp.chatTemplateInfo()
                info.defaultTemplatePresent || info.toolUseTemplatePresent
            }.getOrDefault(false))
            .put("chat_template_is_explicit", runCatching { NativeLlamaCpp.chatTemplateInfo().templateIsExplicit }.getOrDefault(false))
            .put("chat_template_tool_use_available", runCatching { NativeLlamaCpp.chatTemplateInfo().toolUseTemplatePresent }.getOrDefault(false))
            .put("llama_cpp_revision", runCatching { NativeLlamaCpp.chatTemplateInfo().llamaCppRevision }.getOrDefault("unknown"))
            .put("sampling", JSONObject().put("temperature", 0.1).put("top_k", 50).put("top_p", 0.95).put("min_p", 0.0).put("presence_penalty", 0.0))
            .put("wall_time_ms", System.currentTimeMillis() - started)
        val finalPlan = AgentPlan(
            if (clarification != null) "LFM3 درخواست اطلاعات تکمیلی دارد." else "LFM3 multi-turn tool execution",
            clarification != null,
            if (clarification != null) listOf(clarification) else emptyList(),
            planned,
            rawTurns.toString(),
            finalAnswer
        )
        logs.info("اجرای LFM3 پایان یافت؛ status=$status | tool_calls=${executed.size}")
        val output = JSONObject(report(request, rawTurns.toString(), finalPlan, executed, status, performance))
        finalReview?.let { output.put("final_review", it) }
        if (completed) {
            output.put("final_answer", finalAnswer ?: JSONObject.NULL)
            output.put("status", "COMPLETED")
        } else {
            if (candidateFinalAnswer != null) output.put("candidate_final_answer", candidateFinalAnswer)
            output.put("final_answer", JSONObject.NULL)
            output.put("status", if (clarification != null) "NEEDS_INPUT" else "FAILED")
        }
        output.toString(2)
    }

    /**
     * An independent reviewer session for one candidate. Only retries inside this
     * candidate review are retained; agent history and other candidates are never included.
     * The currently loaded GGUF is reused because this runtime exposes one native model slot.
     */
    private suspend fun reviewFinalResult(
        request: String, candidateAnswer: String, executionStatus: String,
        planned: List<PlannedStep>, executed: List<JSONObject>, tools: AgentToolExecutor,
        reviewerHistory: MutableList<NativeChatMessage>,
        reviewStage: String = "FINAL_RESULT"
    ): JSONObject {
        val evidence = JSONObject()
            .put("original_user_request", request).put("candidate_final_answer", candidateAnswer)
            .put("execution_status", executionStatus).put("review_stage", reviewStage)
            .put("current_invoice", tools.currentInvoiceSnapshot() ?: JSONObject.NULL)
            .put("planned_steps", JSONArray(planned.map { JSONObject().put("id",it.id).put("tool",it.tool).put("arguments",it.arguments) }))
            .put("executed_steps", JSONArray(executed))
            .put("simulation_only", executed.none { it.optBoolean("success") && isRealAccountingTool(it.optString("tool")) })
            .put("real_accounting_system_touched", executed.any { it.optBoolean("success") && isRealAccountingTool(it.optString("tool")) })
        val reviewerMessages = ReviewerOutputContract.buildMessages(evidence)
        val reviewerConversation = reviewerMessages + reviewerHistory
        val prompt = NativeLlamaCpp.formatChat(reviewerConversation, addAssistant = true, enableThinking = false)
        val continuationPrefix = NativeLlamaCpp.formatChat(reviewerConversation, addAssistant = false, enableThinking = false)
        val continuationPrefixTokens = cachedContinuationPrefixTokenCount(continuationPrefix, prompt)
        val started = System.currentTimeMillis()
        val raw = StringBuilder()
        var stats: NativeGenerationStats? = null
        var reviewerParsedContent = ""
        return try {
            val reviewerSystemPrefixTokens = systemPrefixTokenCount(prompt)
            logs.info("KV cache reviewer؛ systemPrefix=$reviewerSystemPrefixTokens | continuationPrefix=$continuationPrefixTokens")
            NativeLlamaCpp.generate(prompt, 1536, 0.0f, 1, 1.0f, 0.0f,
                presencePenalty = 0.0f,
                cachePrefixTokens = reviewerSystemPrefixTokens,
                continuationPrefixTokens = continuationPrefixTokens,
                onStats = { stats = it }).collect { raw.append(it) }
            stats?.let { logActualKvCache("Reviewer $reviewStage", it) }
            val text = raw.toString()
            val parsedMessage = NativeLlamaCpp.parseAssistantOutput(text, enableThinking = false)
            reviewerParsedContent = parsedMessage.content
            require(parsedMessage.toolCalls.isEmpty()) { "Reviewer must return JSON content, not a tool call." }
            val parsed = ReviewerOutputContract.parseAndValidate(parsedMessage.content)
            val decision = parsed.getString("decision").uppercase()
            parsed.put("decision", decision).put("review_stage", reviewStage)
                .put("review_model", loadedPath?.let { File(it).name } ?: "Unknown GGUF")
                .put("review_context", "independent_reviewer_session_per_candidate")
                .put("review_generation_ms", stats?.generationMs ?: JSONObject.NULL)
                .put("review_output_tokens", stats?.generatedTokens ?: JSONObject.NULL)
                .put("review_wall_time_ms", System.currentTimeMillis() - started)
                .put("raw_review_output", reviewerParsedContent)
            logs.info("بازبینی مستقل پایان یافت؛ decision=$decision | stage=$reviewStage | زمان=" + (System.currentTimeMillis()-started) + "ms")
            parsed
        } catch (t: Throwable) {
            val errorMessage = t.message ?: "Reviewer inference or JSON validation failed"
            reviewerHistory += NativeChatMessage(
                role = "assistant",
                content = reviewerParsedContent.ifBlank { "I could not produce a valid review response." }
            )
            reviewerHistory += NativeChatMessage(
                role = "user",
                content = "The previous review attempt could not be completed: ${errorMessage.take(500)}. Re-evaluate the original evidence and return exactly one valid seven-field JSON object. Do not assume the previous decision was correct."
            )
            logs.error("بازبینی مستقل نتیجه ناموفق بود؛ نتیجه بدون تأیید نهایی نمی‌ماند.", t)
            JSONObject()
                .put("decision", "REVIEW_ERROR")
                .put("review_stage", reviewStage)
                .put("execution_consistent", false)
                .put("corrected_final_answer", "")
                .put("issues", JSONArray().put(errorMessage))
                .put("reason", "بازبینی مستقل به دلیل خطای تولید یا اعتبارسنجی JSON کامل نشد.")
                .put("evidence_checked", JSONArray().put("ورودی بازبین").put("محتوای استخراج‌شده بازبین"))
                .put("retry_instruction", "خطای قالب خروجی را اصلاح کن و دوباره شواهد را بررسی کن.")
                .put("review_model", loadedPath?.let { File(it).name } ?: "Unknown GGUF")
                .put("review_context", "independent_reviewer_session_per_candidate")
                .put("review_generation_ms", stats?.generationMs ?: JSONObject.NULL)
                .put("review_output_tokens", stats?.generatedTokens ?: JSONObject.NULL)
                .put("review_wall_time_ms", System.currentTimeMillis() - started)
                .put("raw_review_output", reviewerParsedContent)
        }
    }

    private fun buildPrompt(request: String): String {
        val isLfm3 = loadedPath?.let { File(it).name.contains("lfm3", ignoreCase = true) } == true
        return if (isLfm3) buildLfm3Prompt(request) else buildLegacyJsonPrompt(request)
    }

    /** System instructions are plain content; the active GGUF template owns all message markers. */
    private fun buildLfm3SystemPrompt() = buildString {
        append("""You are Dina, a local accounting task agent. Use only the function tools supplied with this conversation.
Reason carefully about the full request, preserve entities and numeric magnitudes, inspect tool results, and verify the next action. Re-evaluate the original request after every tool result. Keep internal deliberation minimal: do not narrate the plan, restate tool definitions, or debate alternatives that do not change the next action. Before a tool call, use at most one brief sentence of reasoning; then emit the single required tool_call immediately. After a successful tool result, state only the new fact needed to choose the next action. For a clearly singular purchase, quantity is 1 unless the user states otherwise.
Do not produce progress narration before a tool call. Keep thinking concise, and keep tool calls, clarification questions, and final answers concise without skipping necessary checks.
Workflows are not fixed: choose any valid sequence that achieves the request. You may use a different correct route, omit unnecessary steps, or perform independent lookups in either order. Do not call a tool merely to follow a memorized sequence.
Return one tool_call block per assistant response. After receiving its actual result, reassess the full request and decide whether another tool is needed. This is an interaction protocol, not a prescribed workflow: choose any valid next action, or finish/ask for missing information.
Preserve all relevant facts from the complete original user request across every turn. Keep customer and product names in their original language and script, including complete product models and variants.
Extract quantity from the requested number of items; a clearly singular purchase means quantity 1 unless another amount is stated. Do not guess when quantity is ambiguous.
Extract the exact price from the original request. Interpret Persian and Arabic numerals and written Persian number expressions accurately. Tool price fields use integer Toman with ASCII digits; convert an explicitly stated Rial amount to Toman using the exact 10-to-1 relation. Never guess a missing price or currency scale; ask when it is ambiguous.
Never invent values, tool results, records, or completed actions.
Use the LFM3 XML tool-call format and declared function/parameter names. Include required parameters and use ASCII digits for numeric values. Escape XML special characters in parameter values (for example &amp;, &lt;, &gt;, &quot;). Return only the next tool_call in this response; do not include additional unexecuted calls. Do not claim completion in the same response as a tool call. You may reason before the tool call inside the thinking block.
If a required value is missing or genuinely ambiguous, ask one concise clarification question instead of guessing. If a tool returns an error, understand the error, correct the call or choose another valid route; never repeat an identical failed call unchanged.
Accounting tools operate on the real local SQLite ledger: list_accounts, list_journals, set_account_status, create_account, create_journal_draft, create_multi_line_journal_draft, trial_balance, general_ledger, create_fiscal_year, create_period. Business-partner tools are also real SQLite operations: find_customer, find_supplier, list_business_partners, create_business_partner, and set_business_partner_status. Use these tools for actual accounting requests; never fabricate accounts, balances, journal IDs, or report values. For journal creation, resolve exact account codes from list_accounts and preserve the exact amount, currency unit, and date. Journal creation creates a DRAFT only. post_journal, close_period, reopen_period, close_fiscal_year, and reopen_fiscal_year require human approval; if the tool says approval_required, clearly tell the user that the operation is waiting for their approval and never claim it was completed. Do not treat a draft as posted. Only product and invoice tools (find_product, calculate_total, create_invoice, confirm_invoice, send_invoice) remain simulated test tools and must always be described as simulated. Customer and supplier records are real local business-partner records; do not describe their lookup or creation as simulated. Only call confirm_invoice when the original request explicitly asks for confirmation; only call send_invoice when it explicitly asks for sending.
When you need information from the user, after closing the thinking block return exactly one <clarification>...</clarification> block containing the question. This is the only task-specific marker needed for clarification. When the task is complete, close the thinking block and write the complete user-facing answer as ordinary assistant message text; do not wrap a normal final answer in a custom tag.
When the user's goal is complete, provide a concise final answer without another tool call. Write fluent, natural Persian. Distinguish real SQLite accounting operations from simulated invoice operations. State clearly whether a journal is a draft or posted, and whether a high-impact action is waiting for human approval. Never claim an action succeeded unless the tool result confirms it.""".trimIndent())
    }

    private fun buildLfm3Prompt(request: String): String = NativeLlamaCpp.formatChat(
        listOf(
            NativeChatMessage(role = "system", content = buildLfm3SystemPrompt()),
            NativeChatMessage(role = "user", content = request.trim())
        ),
        addAssistant = true,
        toolsJson = AgentToolRegistry.nativeToolsJson()
    )

    private fun buildLegacyJsonPrompt(request: String) = buildString {
        append("<|im_start|>system\n")
        append("""تو یک دستیار حسابداری هستی که با ابزارهای مجاز کار می‌کند.
فقط یک شیء JSON معتبر برگردان؛ هیچ متن یا Markdown بیرون JSON ننویس.
ابزارهای حسابداری واقعی SQLite: list_accounts, list_journals, set_account_status, create_account, create_journal_draft, create_multi_line_journal_draft, post_journal, trial_balance, general_ledger, create_fiscal_year, create_period, close_period, reopen_period, close_fiscal_year, reopen_fiscal_year.
ابزارهای مشتری و تأمین‌کننده (find_customer, find_supplier, list_business_partners, create_business_partner, set_business_partner_status) به اطلاعات واقعی SQLite متصل‌اند. فقط ابزارهای کالا و فاکتور (find_product, calculate_total, create_invoice, confirm_invoice, send_invoice) در این مرحله شبیه‌سازی هستند.
ترتیب مراحل ثابت نیست؛ هر مسیر معتبر و کم‌مرحله را انتخاب کن و بعد از هر نتیجه ابزار دوباره درخواست اصلی را بررسی کن.
برای ساخت سند، ابتدا کد دقیق حساب‌ها را با list_accounts پیدا کن؛ مبلغ و تاریخ را حدس نزن. create_journal_draft فقط پیش‌نویس می‌سازد. ثبت قطعی سند و بستن یا بازگشایی دوره/سال مالی نیازمند تأیید انسانی است؛ نتیجه approval_required را به‌عنوان عملیات انجام‌شده گزارش نکن.
اگر اطلاعات لازم واقعاً مبهم است، needs_clarification=true و steps=[] قرار بده و فقط سؤال ضروری را بنویس.
confirm_invoice و send_invoice فقط در صورت درخواست صریح کاربر مجازند. تمام عملیات مالی واقعی باید با نتیجه ابزار تأیید شوند.""".trimIndent())
        append("\n<|im_end|>\n<|im_start|>user\n")
        append(request.trim())
        append("\n<|im_end|>\n<|im_start|>assistant\n<|channel|>final\n")
    }

    private fun report(request: String, raw: String, plan: AgentPlan, steps: List<JSONObject>, status: String, performance: JSONObject) =
        JSONObject().put("report_type", "DINA_AGENT_TEST_REPORT").put("status", status).put("request", request)
            .put("plan_summary", plan.summary).put("clarification_questions", JSONArray(plan.questions))
            .put("final_answer", plan.finalAnswer ?: JSONObject.NULL)
            .put("planned_steps", JSONArray(plan.steps.map {
                JSONObject().put("id", it.id).put("tool", it.tool).put("arguments", it.arguments)
            }))
            .put("executed_steps", JSONArray(steps)).put("raw_model_output", raw)
            .put("performance", performance)
            .put("model", loadedPath?.let { File(it).name } ?: "Unknown GGUF").put("runtime", "llama.cpp Android")
            .put("execution_backend", "CPU")
            .put("simulation_only", steps.none { it.optBoolean("success") && isRealAccountingTool(it.optString("tool")) })
            .put("real_accounting_system_touched", steps.any { it.optBoolean("success") && isRealAccountingTool(it.optString("tool")) })
            .put("generated_at_epoch_ms", System.currentTimeMillis()).toString(2)

    private fun isRealAccountingTool(name: String): Boolean = name in setOf(
        "list_accounts", "list_journals", "set_account_status", "create_account", "create_journal_draft", "create_multi_line_journal_draft", "trial_balance",
        "general_ledger", "create_fiscal_year", "create_period"
    )
}
