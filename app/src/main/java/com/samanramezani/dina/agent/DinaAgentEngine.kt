package com.samanramezani.dina.agent

import com.woogit.aicore.runtime.android.NativeLlamaCpp
import com.woogit.aicore.runtime.android.NativeGenerationStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class DinaAgentEngine(private val logs: AgentLogStore) {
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

    private fun isSendExplicitlyRequested(request: String): Boolean {
        val text = request.lowercase()
        val asks = Regex("(ارسال|بفرست|send|deliver)").containsMatchIn(text)
        val negated = Regex("(بدون\\s*ارسال|ارسال\\s*(نکن|نمی|نشود|نشه)|نفرست|عدم\\s*ارسال|نمی\\s*خوام.*ارسال|do\\s+not\\s+send|don't\\s+send|not\\s+send)").containsMatchIn(text)
        return asks && !negated
    }

    private fun isConfirmationExplicitlyRequested(request: String): Boolean {
        val text = request.lowercase()
        val asks = Regex("(تأیید|تایید|confirm)").containsMatchIn(text)
        val negated = Regex("(بدون\\s*(تأیید|تایید)|تأیید\\s*نکن|تایید\\s*نکن|تأیید\\s*نمی|تایید\\s*نمی|تأیید\\s*نشود|تایید\\s*نشود|do\\s+not\\s+confirm|don't\\s+confirm|confirm\\s+not)").containsMatchIn(text)
        return asks && !negated
    }

    private fun requestsInvoiceCreation(request: String): Boolean {
        val text = request.trim().lowercase()
        val mentionsInvoice = Regex("(فاکتور|صورتحساب|invoice)").containsMatchIn(text)
        val createVerb = Regex("(بساز|بسازید|ساخت|ساختن|ایجاد|ثبت|صدور|صادر|تهیه|create|make|generate|issue)").containsMatchIn(text)
        val shorthandTask = Regex("^(فاکتور|صورتحساب|invoice)(\\s|$)").containsMatchIn(text)
        val asksForExplanation = Regex("(چیست|چیه|چطور|چگونه|توضیح|تعریف|نمونه|قالب|what is|how to|explain)").containsMatchIn(text)
        val negated = Regex("(فاکتور.*(نساز|ایجاد نکن)|صورتحساب.*(نساز|ایجاد نکن)|don't create.*invoice|do not create.*invoice)").containsMatchIn(text)
        return mentionsInvoice && (createVerb || shorthandTask) && !asksForExplanation && !negated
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

        val tools = SimulatedAccountingTools()
        val results = mutableListOf<JSONObject>()
        var failed = false
        for ((index, step) in plan.steps.withIndex()) {
            logs.info("STAGE_BEGIN legacy_tool tool=${step.tool} step=${step.id} index=${index + 1}/${plan.steps.size}")
            logs.info("اجرای مرحله ${index + 1}/${plan.steps.size}: tool=${step.tool}")
            val result = try {
                tools.execute(step).also { logs.info("STAGE_END legacy_tool tool=${step.tool} success=${it.success} summary=${it.summary}") }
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
        val invoiceRequest = requestsInvoiceCreation(request)
        val createdSuccessfully = results.any {
            it.optString("tool") == "create_invoice" && it.optBoolean("success", false)
        }
        val confirmedSuccessfully = results.any {
            it.optString("tool") == "confirm_invoice" && it.optBoolean("success", false)
        }
        val sentSuccessfully = results.any {
            it.optString("tool") == "send_invoice" && it.optBoolean("success", false)
        }
        val status = when {
            failed -> "FAILED"
            invoiceRequest && !createdSuccessfully -> "FAILED"
            isConfirmationExplicitlyRequested(request) && !confirmedSuccessfully -> "FAILED"
            isSendExplicitlyRequested(request) && !sentSuccessfully -> "FAILED"
            else -> "COMPLETED"
        }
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
        val basePrompt = buildLfm3Prompt(request)
        val systemPrefixTokens = systemPrefixTokenCount(basePrompt)
        logs.info("KV cache LFM3؛ persistentSystemPrefixTokens=$systemPrefixTokens")
        val history = mutableListOf<String>()
        val rawTurns = StringBuilder()
        val planned = mutableListOf<PlannedStep>()
        val executed = mutableListOf<JSONObject>()
        val tools = SimulatedAccountingTools()
        val explicitlyRequestsSend = isSendExplicitlyRequested(request)
        val invoiceRequested = requestsInvoiceCreation(request)
        val explicitlyRequestsConfirmation = isConfirmationExplicitlyRequested(request)
        val attempted = mutableMapOf<String, ToolResult>()
        var toolStateVersion = 0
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
        var preConfirmationReviewAttempts = 0
        var failed = false
        var completed = false
        var parseFailures = 0
        var toolFailures = 0
        var contextCompactions = 0
        val contextLimit = runCatching { NativeLlamaCpp.contextLength() }.getOrDefault(8192).coerceAtLeast(4096)
        val inputBudget = (contextLimit - 2200).coerceAtLeast(2048)
        // Generous runaway guard, not a workflow limit: the model chooses all actions and their order.
        val maxTurns = maxOf(24, contextLimit / 128)

        fun toolResponse(result: ToolResult, tool: String): String {
            val payload = JSONObject()
                .put("tool", tool)
                .put("success", result.success)
                .put("summary", result.summary)
                .put("data", result.data)
            return "<|im_start|>tool\n<tool_response>\n" + payload.toString() +
                "\n</tool_response><|im_end|>\n"
        }

        fun assistantHistory(raw: String): String {
            // Keep only the first call in the conversational trace. Any remaining calls
            // are reconsidered after the first real tool result.
            val normalized = raw.trim()
            val firstCall = Regex("<tool_call\\b.*?</tool_call>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(normalized)
            val assistantTurn = if (firstCall != null) normalized.substring(0, firstCall.range.last + 1) else normalized
            val content = assistantTurn.let { if (it.startsWith("<think>")) it else "<think>$it" }
            return "<|im_start|>assistant\n" + content + "<|im_end|>\n"
        }

        fun currentConversation(): String =
            basePrompt + history.joinToString("") + "<|im_start|>assistant\n<think>\n"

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
                history += "<|im_start|>tool\n<tool_response>\n" + summary +
                    "\n</tool_response><|im_end|>\n"
                history.addAll(recent)
                prompt = currentConversation()
                tokens = runCatching { NativeLlamaCpp.countTokens(prompt) }.getOrDefault(0)
                if (tokens > inputBudget && history.size > 2) {
                    val lastTwo = history.takeLast(2)
                    history.clear()
                    history += "<|im_start|>tool\n<tool_response>\n" + summary +
                        "\n</tool_response><|im_end|>\n"
                    history.addAll(lastTwo)
                    prompt = currentConversation()
                    tokens = runCatching { NativeLlamaCpp.countTokens(prompt) }.getOrDefault(0)
                }
                logs.info("LFM3 context فشرده شد؛ ورودی جدید=$tokens توکن")
            }
            return prompt
        }

        for (turn in 1..maxTurns) {
            val conversation = compactContextIfNeeded()
            val promptTokens = runCatching { NativeLlamaCpp.countTokens(conversation) }.getOrDefault(0).coerceAtLeast(0)
            val maxOutputTokens = (contextLimit - promptTokens - 256).coerceAtLeast(256).coerceAtMost(1536)
            val continuationPrefixTokens = if (turn == 1) 0 else cachedContinuationPrefixTokenCount(
                basePrompt + history.joinToString(""), conversation
            )
            inputTokens += promptTokens
            logs.info("LFM3 نوبت $turn/$maxTurns؛ input=$promptTokens | KV system=$systemPrefixTokens | KV continuation=$continuationPrefixTokens | سقف ورودی=$inputBudget | سقف خروجی=$maxOutputTokens | grammar=off | presence_penalty=0.0")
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
                    grammar = null,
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
            rawTurns.append("\n\n--- LFM3 TURN ").append(turn).append(" ---\n").append(raw)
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

            val plan = try {
                AgentPlanParser.parse(raw, maxToolCalls = 1)
            } catch (t: Throwable) {
                parseFailures++
                logs.error("خروجی LFM3 در نوبت $turn با قرارداد ابزارها سازگار نبود؛ فرصت اصلاح=$parseFailures", t)
                history += assistantHistory(raw)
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
                var review = reviewFinalResult(request, candidateFinalAnswer.orEmpty(), "CANDIDATE_FINAL", planned, executed, tools,
                    userRequestedConfirmation = explicitlyRequestsConfirmation, userRequestedSend = explicitlyRequestsSend,
                    invoiceCreationRequested = invoiceRequested)
                while (review.optString("decision") == "REVIEW_ERROR" && finalReviewAttempts < 3) {
                    finalReviewAttempts++
                    review = reviewFinalResult(request, candidateFinalAnswer.orEmpty(), "CANDIDATE_FINAL", planned, executed, tools,
                        userRequestedConfirmation = explicitlyRequestsConfirmation, userRequestedSend = explicitlyRequestsSend,
                        invoiceCreationRequested = invoiceRequested)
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
                    history += assistantHistory(raw)
                    val feedback = JSONObject()
                        .put("review_decision", decision)
                        .put("execution_consistent", consistent)
                        .put("issues", review.optJSONArray("issues") ?: JSONArray())
                        .put("reason", review.optString("reason"))
                        .put("detailed_analysis", review.optString("detailed_analysis"))
                        .put("evidence_checked", review.optJSONArray("evidence_checked") ?: JSONArray())
                        .put("retry_instruction", review.optString("retry_instruction"))
                        .put("review_attempt", finalReviewAttempts)
                    history += "<|im_start|>user\n<review_feedback>\n$feedback\n</review_feedback><|im_end|>\n"
                    continue
                }
                failed = true
                logs.error("بازبین پس از سه تلاش هنوز نتیجه را تأیید نکرد؛ پاسخ منتشر نمی‌شود.")
                break
            }
            if (plan.steps.isEmpty()) {
                parseFailures++
                history += assistantHistory(raw)
                history += toolResponse(
                    ToolResult(false, "No executable action was found. Choose an available tool or ask the user a concise clarification question."),
                    "validation"
                )
                continue
            }

            history += assistantHistory(raw)
            var shouldReplan = false
            for (parsedStep in plan.steps.take(1)) {
                val step = parsedStep.copy(id = (planned.size + 1).toString())
                planned += step
                var confirmationApproval: JSONObject? = null
                if (step.tool == "confirm_invoice") {
                    preConfirmationReviewAttempts++
                    var gate = if (!explicitlyRequestsConfirmation) JSONObject()
                        .put("decision", "REJECT").put("execution_consistent", false).put("confirmation_allowed", false)
                        .put("corrected_final_answer", "")
                        .put("issues", JSONArray().put("کاربر صریحاً درخواست تأیید فاکتور نداده است."))
                        .put("reason", "ساخت فاکتور به معنی اجازه تأیید نیست.")
                        .put("detailed_analysis", "درخواست فقط ساخت فاکتور را مجاز می‌کند. تأیید و ارسال عملیات جداگانه‌اند و نباید از درخواست ساخت استنباط شوند.")
                        .put("evidence_checked", JSONArray().put("درخواست اصلی").put("سیاست مجوز عملیات"))
                        .put("retry_instruction", "فراخوانی confirm_invoice را حذف کن؛ پیش‌نویس DRAFT_SIMULATED را حفظ و همان را در پاسخ نهایی گزارش کن.")
                        .put("approved_invoice_id", "").put("approved_customer_name", "").put("approved_product_name", "")
                        .put("approved_quantity", "").put("approved_total_toman", "").put("review_stage", "PRE_CONFIRMATION")
                    else reviewFinalResult(request, "", "PENDING_CONFIRMATION", planned, executed, tools, "PRE_CONFIRMATION",
                        userRequestedConfirmation = true, userRequestedSend = explicitlyRequestsSend,
                        invoiceCreationRequested = invoiceRequested)
                    while (gate.optString("decision") == "REVIEW_ERROR" && preConfirmationReviewAttempts < 3) {
                        logs.warn("بازبینی پیش از تأیید به علت خطای فنی؛ تلاش مجدد ${preConfirmationReviewAttempts + 1}/3")
                        preConfirmationReviewAttempts++
                        gate = reviewFinalResult(request, "", "PENDING_CONFIRMATION", planned, executed, tools, "PRE_CONFIRMATION",
                            userRequestedConfirmation = true, userRequestedSend = explicitlyRequestsSend,
                            invoiceCreationRequested = invoiceRequested)
                    }
                    finalReview = gate
                    val gateApproved = explicitlyRequestsConfirmation && gate.optString("decision") == "APPROVE" &&
                        gate.optBoolean("execution_consistent", false) && gate.optBoolean("confirmation_allowed", false)
                    if (!gateApproved) {
                        history += toolResponse(ToolResult(false,
                            "Reviewer blocked confirmation. Read reason, detailed_analysis, issues, evidence_checked and retry_instruction. Fix the issue; do not repeat unchanged.",
                            gate), "review_feedback")
                        shouldReplan = true
                        if (preConfirmationReviewAttempts >= 3 || gate.optString("decision") == "REVIEW_ERROR") failed = true
                        break
                    }
                    confirmationApproval = gate
                }
                // A failed call is remembered only for the current tool-state version.
                // Once another tool succeeds, the model may legitimately retry it.
                val signature = "$toolStateVersion|${step.tool}|${step.arguments}"
                val result = when {
                    attempted.containsKey(signature) -> {
                        val previous = attempted[signature]!!
                        if (previous.success) previous
                        else ToolResult(false, "This exact call already failed while tool state was unchanged. Change its arguments or update the required state before retrying.")
                    }
                    step.tool == "send_invoice" && !explicitlyRequestsSend ->
                        ToolResult(false, "Sending is not permitted because the user did not explicitly request sending.")
                    else -> {
                        val invoiceBeforeTool = if (step.tool == "confirm_invoice" || step.tool == "send_invoice") tools.currentInvoiceSnapshot() else null
                        logs.info("STAGE_BEGIN tool=${step.tool} step=${step.id} invoiceId=${invoiceBeforeTool?.optString("invoice_id")} invoiceStatus=${invoiceBeforeTool?.optString("status")} reviewerDecision=${confirmationApproval?.optString("decision")}")
                        logs.info("اجرای ابزار LFM3: ${step.tool} | arguments=${step.arguments}")
                        tools.execute(step, confirmationApproval).also { result ->
                            logs.info("STAGE_END tool=${step.tool} step=${step.id} success=${result.success} summary=${result.summary}")
                            attempted[signature] = result
                            if (result.success) toolStateVersion++
                        }
                    }
                }
                executed += JSONObject()
                    .put("step_id", step.id)
                    .put("tool", step.tool)
                    .put("success", result.success)
                    .put("summary", result.summary)
                    // Snapshot tool evidence at execution time; invoice objects mutate on later state transitions.
                    .put("data", JSONObject(result.data.toString()))
                history += toolResponse(result, step.tool)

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

        if (!completed && clarification == null && !failed) {
            failed = true
            logs.error("LFM3 به سقف ایمنی $maxTurns نوبت رسید، بدون پاسخ نهایی یا تکمیل معتبر.")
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
            .put("pre_confirmation_review_attempts", preConfirmationReviewAttempts)
            .put("chat_template", "lfm3_chatml_xml_thinking")
            .put("tool_generation_grammar_constrained_decoding", false)
            .put("review_generation_grammar_constrained_decoding",
                finalReview?.optBoolean("review_grammar_constrained_decoding", true) ?: true)
            .put("review_generation_grammar_fallback",
                finalReview?.optBoolean("review_grammar_fallback", false) ?: false)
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
     * A fresh, one-shot review inference. It receives only the original request and the
     * final execution evidence; no LFM3 conversation/history is passed to this prompt.
     * The currently loaded GGUF is reused because this runtime exposes one native model slot.
     */
    private fun reviewerJsonGrammar() = """
        root ::= "{" ws "\"decision\"" ws ":" ws decision "," ws "\"execution_consistent\"" ws ":" ws boolean "," ws "\"confirmation_allowed\"" ws ":" ws boolean "," ws "\"corrected_final_answer\"" ws ":" ws string "," ws "\"issues\"" ws ":" ws string-array "," ws "\"reason\"" ws ":" ws string "," ws "\"detailed_analysis\"" ws ":" ws string "," ws "\"evidence_checked\"" ws ":" ws string-array "," ws "\"retry_instruction\"" ws ":" ws string "," ws "\"approved_invoice_id\"" ws ":" ws string "," ws "\"approved_customer_name\"" ws ":" ws string "," ws "\"approved_product_name\"" ws ":" ws string "," ws "\"approved_quantity\"" ws ":" ws string "," ws "\"approved_total_toman\"" ws ":" ws string "}" ws
        decision ::= "\"APPROVE\"" | "\"REVISE\"" | "\"REJECT\""
        boolean ::= "true" | "false"
        string-array ::= "[" ws (string (ws "," ws string)*)? ws "]"
        string ::= "\"" string-char* "\""
        string-char ::= [^\x00-\x1F"\\] | "\\" (["\\/bfnrt] | "u" [0-9a-fA-F] [0-9a-fA-F] [0-9a-fA-F] [0-9a-fA-F])
        ws ::= [ \t\n\r]*
    """.trimIndent()

    /** Extract a JSON object from LFM3 output while ignoring its optional thinking/channel wrappers. */
    private fun extractReviewerJson(raw: String): JSONObject {
        var source = raw.substringBefore("<|im_end|>").trim()
        // LFM3 may emit a free-form <think> section before the requested JSON.
        source = Regex("<think\\b[^>]*>.*?</think>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .replace(source, " ")
        source = source.replace(Regex("<\\|(?:startoftext|im_start|im_end|endoftext|channel)\\|>"), " ")
            .replace(Regex("<\\|[^>]+\\|>"), " ").trim()

        // Scan balanced objects instead of using a greedy regex: braces inside strings/reasoning
        // must not truncate or corrupt the JSON candidate.
        var lastError: Throwable? = null
        for (start in source.indices) {
            if (source[start] != '{') continue
            var depth = 0
            var inString = false
            var escaped = false
            for (index in start until source.length) {
                val ch = source[index]
                if (inString) {
                    if (escaped) escaped = false
                    else if (ch == '\\') escaped = true
                    else if (ch == '"') inString = false
                    continue
                }
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            val candidate = source.substring(start, index + 1)
                            try { return JSONObject(candidate) }
                            catch (t: Throwable) { lastError = t; break }
                        }
                    }
                }
            }
        }
        val preview = source.take(240).replace("\\n", " ")
        throw IllegalArgumentException(
            "Reviewer output did not contain a valid JSON object; chars=${raw.length}; preview=$preview",
            lastError
        )
    }

    private suspend fun reviewFinalResult(
        request: String, candidateAnswer: String, executionStatus: String,
        planned: List<PlannedStep>, executed: List<JSONObject>, tools: SimulatedAccountingTools,
        reviewStage: String = "FINAL_RESULT",
        userRequestedConfirmation: Boolean = false, userRequestedSend: Boolean = false,
        invoiceCreationRequested: Boolean = false
    ): JSONObject {
        val evidence = JSONObject()
            .put("original_user_request", request).put("candidate_final_answer", candidateAnswer)
            .put("execution_status", executionStatus).put("review_stage", reviewStage)
            .put("user_requested_confirmation", userRequestedConfirmation)
            .put("user_requested_send", userRequestedSend).put("invoice_creation_requested", invoiceCreationRequested)
            .put("required_invoice_status", when {
                reviewStage == "PRE_CONFIRMATION" -> "DRAFT_SIMULATED"
                userRequestedSend -> "SENT_SIMULATED"
                userRequestedConfirmation -> "CONFIRMED_SIMULATED"
                invoiceCreationRequested -> "DRAFT_SIMULATED"
                else -> "NO_INVOICE_STATUS_REQUIREMENT"
            })
            .put("current_invoice", tools.currentInvoiceSnapshot() ?: JSONObject.NULL)
            .put("planned_steps", JSONArray(planned.map { JSONObject().put("id",it.id).put("tool",it.tool).put("arguments",it.arguments) }))
            .put("executed_steps", JSONArray(executed))
            .put("simulation_only", true).put("real_accounting_system_touched", false)
        val prompt = buildString {
            append("<|startoftext|><|im_start|>system\n")
            append("""You are a rigorous accounting execution reviewer. This is a fresh stateless review. Use ONLY the evidence JSON. You cannot call tools or invent facts.
This must be a detailed, useful review report, NOT a bare verdict. Write every human-readable field in clear Persian. Be explicit, explain comparisons and name exact values and tool records.
The booleans user_requested_confirmation, user_requested_send and invoice_creation_requested are authoritative application facts; never reinterpret them. A create-only request is complete at DRAFT_SIMULATED. Never demand confirmation, sending or payment unless its corresponding boolean is true. Do not infer confirmation from "create/make/prepare/issue".
Never reject an amount merely because it looks high or unusual. Only flag it if it conflicts with the original request, actual tool evidence, arithmetic, currency scale or an explicit trusted reference. Never invent market prices.
Compare customer, full product/model, quantity, unit price, total, currency, invoice id and status. Recalculate quantity × unit price. Planned calls are not proof; inspect executed_steps and current_invoice.
PRE_CONFIRMATION: approve only when user_requested_confirmation=true, current_invoice exists in DRAFT_SIMULATED, and all values match evidence. Otherwise reject and confirmation_allowed=false. If approved, set confirmation_allowed=true and copy exact invoice id/customer/product/quantity/total into approved_* fields. The app checks them again before execution. corrected_final_answer must be empty.
FINAL_RESULT: verify required_invoice_status. DRAFT_SIMULATED is sufficient for create-only requests. Check candidate answer describes simulated actions only, never real-world completion.
APPROVE means execution and answer are correct; execution_consistent=true. For FINAL_RESULT, corrected_final_answer MUST contain the complete user-facing Persian answer even when no correction is needed. For PRE_CONFIRMATION it MUST be empty.
REVISE is allowed only for FINAL_RESULT when execution is correct but only wording needs correction; execution_consistent=true and corrected_final_answer is the complete corrected Persian answer. Never use REVISE for PRE_CONFIRMATION.
REJECT means concrete evidence mismatch, missing requested action, unsupported claim or unauthorized action; execution_consistent=false and issues lists every concrete issue.
For REJECT, detailed_analysis must explain what user asked, what actual evidence shows, exact mismatch and why it matters. retry_instruction must give ordered actionable steps: preserve correct prior results, identify which tool/argument to change or omit, and state required status. Do not request unasked actions.
For APPROVE, still provide detailed_analysis and evidence_checked. For REVISE, preserve correct execution.
Return exactly one JSON object, no Markdown. Every field is required, in this order:
decision (APPROVE|REVISE|REJECT), execution_consistent (boolean), confirmation_allowed (boolean), corrected_final_answer (string), issues (array of strings), reason (concise Persian), detailed_analysis (thorough Persian), evidence_checked (array), retry_instruction (actionable Persian), approved_invoice_id (string), approved_customer_name (string), approved_product_name (string), approved_quantity (string), approved_total_toman (string).
For FINAL_RESULT set confirmation_allowed=false and all approved_* fields empty.""".trimIndent())
            append("\n<|im_end|>\n<|im_start|>user\n").append(evidence.toString())
            append("\n<|im_end|>\n<|im_start|>assistant\n")
        }
        val started = System.currentTimeMillis()
        logs.info("STAGE_BEGIN reviewer stage=$reviewStage promptChars=${prompt.length} maxTokens=2048")
        val raw = StringBuilder()
        var stats: NativeGenerationStats? = null
        var grammarFallback = false
        return try {
            val reviewerSystemPrefixTokens = systemPrefixTokenCount(prompt)
            logs.info("KV cache reviewer؛ persistentSystemPrefixTokens=$reviewerSystemPrefixTokens")
            try {
                NativeLlamaCpp.generate(prompt, 2048, 0.1f, 20, 0.9f, 0.0f,
                    grammar = reviewerJsonGrammar(), presencePenalty = 0.0f,
                    cachePrefixTokens = reviewerSystemPrefixTokens,
                    onStats = { stats = it }).collect { raw.append(it) }
            } catch (generationError: Throwable) {
                if (generationError.message?.contains("code=13") != true) throw generationError
                grammarFallback = true
                raw.clear()
                stats = null
                logs.warn("Grammar Sampler در Native ساخته نشد؛ بازبینی با تولید آزاد و اعتبارسنجی سخت‌گیرانه JSON دوباره اجرا می‌شود.")
                NativeLlamaCpp.generate(prompt, 2048, 0.1f, 20, 0.9f, 0.0f,
                    grammar = null, presencePenalty = 0.0f,
                    cachePrefixTokens = reviewerSystemPrefixTokens,
                    onStats = { stats = it }).collect { raw.append(it) }
            }
            stats?.let { logActualKvCache("Reviewer $reviewStage", it) }
            val text = raw.toString()
            logs.info("STAGE_END reviewer_generation stage=$reviewStage chars=${text.length} elapsedMs=${System.currentTimeMillis()-started}")
            logs.info("STAGE_BEGIN reviewer_json_parse stage=$reviewStage")
            val parsed = extractReviewerJson(text)
            logs.info("STAGE_END reviewer_json_parse stage=$reviewStage decision=${parsed.optString("decision")}")
            val decision = parsed.optString("decision").uppercase()
            require(decision in setOf("APPROVE","REVISE","REJECT"))
            require(parsed.has("execution_consistent") && parsed.has("confirmation_allowed"))
            require(parsed.optJSONArray("issues") != null && parsed.optJSONArray("evidence_checked") != null)
            require(parsed.optString("reason").isNotBlank() && parsed.optString("detailed_analysis").isNotBlank())
            require(parsed.optString("retry_instruction").isNotBlank() || decision == "APPROVE")
            if (decision == "APPROVE") {
                require(parsed.optBoolean("execution_consistent"))
                if (reviewStage == "PRE_CONFIRMATION") {
                    require(userRequestedConfirmation && parsed.optBoolean("confirmation_allowed"))
                    require(listOf("approved_invoice_id","approved_customer_name","approved_product_name","approved_quantity","approved_total_toman")
                        .all { parsed.optString(it).isNotBlank() })
                }
            } else if (decision == "REVISE") {
                require(reviewStage == "FINAL_RESULT" && parsed.optBoolean("execution_consistent"))
                require(parsed.optString("corrected_final_answer").isNotBlank() && !parsed.optBoolean("confirmation_allowed"))
            } else {
                require(!parsed.optBoolean("execution_consistent") && parsed.optJSONArray("issues")!!.length() > 0)
                require(!parsed.optBoolean("confirmation_allowed"))
            }
            if (reviewStage == "FINAL_RESULT") {
                require(!parsed.optBoolean("confirmation_allowed"))
                require(listOf("approved_invoice_id","approved_customer_name","approved_product_name","approved_quantity","approved_total_toman")
                    .all { parsed.optString(it).isEmpty() })
                if (decision == "APPROVE") require(parsed.optString("corrected_final_answer").isNotBlank())
            }
            parsed.put("decision",decision).put("review_stage",reviewStage)
                .put("review_model",loadedPath?.let { File(it).name } ?: "Unknown GGUF")
                .put("review_context","fresh_single_turn_no_conversation_history")
                .put("review_generation_ms",stats?.generationMs ?: JSONObject.NULL)
                .put("review_output_tokens",stats?.generatedTokens ?: JSONObject.NULL)
                .put("review_wall_time_ms",System.currentTimeMillis()-started).put("raw_review_output",text)
                .put("review_grammar_fallback",grammarFallback)
                .put("review_grammar_constrained_decoding",!grammarFallback)
            logs.info("بازبینی مستقل پایان یافت؛ decision=$decision | stage=$reviewStage | زمان=" + (System.currentTimeMillis()-started) + "ms")
            parsed
        } catch (t: Throwable) {
            logs.error("STAGE_FAILED reviewer stage=$reviewStage elapsedMs=${System.currentTimeMillis()-started}",t)
            logs.error("بازبینی مستقل نتیجه ناموفق بود؛ نتیجه بدون تأیید نهایی نمی‌ماند.",t)
            JSONObject().put("decision","REVIEW_ERROR").put("review_stage",reviewStage)
                .put("execution_consistent",false).put("confirmation_allowed",false).put("corrected_final_answer","")
                .put("issues",JSONArray().put(t.message ?: "Reviewer inference or parsing failed"))
                .put("reason","بازبینی مستقل به دلیل خطای فنی کامل نشد.")
                .put("detailed_analysis","خروجی ساختاریافته بازبین تولید یا اعتبارسنجی نشد. این خطا مغایرت قطعی عملیات را ثابت نمی‌کند، اما تا تکمیل بازبینی اعلام موفقیت یا تأیید عملیات مجاز نیست.")
                .put("evidence_checked",JSONArray().put("ورودی بازبین").put("خروجی خام بازبین"))
                .put("retry_instruction","بازبینی را دوباره اجرا کن؛ اگر خطا تکرار شد عملیات حساس را اجرا نکن و خطای فنی را گزارش بده.")
                .put("approved_invoice_id","").put("approved_customer_name","").put("approved_product_name","")
                .put("approved_quantity","").put("approved_total_toman","")
                .put("review_model",loadedPath?.let { File(it).name } ?: "Unknown GGUF")
                .put("review_context","fresh_single_turn_no_conversation_history")
                .put("review_generation_ms",stats?.generationMs ?: JSONObject.NULL)
                .put("review_output_tokens",stats?.generatedTokens ?: JSONObject.NULL)
                .put("review_wall_time_ms",System.currentTimeMillis()-started).put("raw_review_output",raw.toString())
                .put("review_grammar_fallback",grammarFallback)
                .put("review_grammar_constrained_decoding",!grammarFallback)
        }
    }

    private fun buildPrompt(request: String): String {
        val isLfm3 = loadedPath?.let { File(it).name.contains("lfm3", ignoreCase = true) } == true
        return if (isLfm3) buildLfm3Prompt(request) else buildLegacyJsonPrompt(request)
    }

    /** Build the official LFM3 system/tools/user prefix with thinking enabled by the assistant prefix. */
    private fun buildLfm3Prompt(request: String) = buildString {
        append("<|startoftext|><|im_start|>system\n")
        append("# Tools\n\nYou have access to the following functions:\n\n<tools>\n")
        append(AgentToolRegistry.promptToolsJsonLfm3())
        append("\n</tools>\n\n")
        append("""You are Dina, a local accounting task agent. Use only the functions defined above.
Reason carefully about the full request, preserve entities and numeric magnitudes, compare relevant alternatives, inspect tool results, and verify the next action. Keep reasoning concise and focused on facts that affect the decision; do not repeat the same analysis or narrate obvious steps. Re-evaluate the original request after every tool result.
Do not produce progress narration before a tool call. Keep thinking concise, and keep tool calls, clarification questions, and final answers concise without skipping necessary checks.
Workflows are not fixed: choose any valid sequence that achieves the request. You may use a different correct route, omit unnecessary steps, or perform independent lookups in either order. Do not call a tool merely to follow a memorized sequence.
Return one tool_call block per assistant response. After receiving its actual result, reassess the full request and decide whether another tool is needed. This is an interaction protocol, not a prescribed workflow: choose any valid next action, or finish/ask for missing information.
Preserve all relevant facts from the complete original user request across every turn. Keep customer and product names in their original language and script, including complete product models and variants.
Extract quantity from the requested number of items; a clearly singular purchase means quantity 1 unless another amount is stated. Do not guess when quantity is ambiguous.
Extract the exact price from the original request. Interpret Persian and Arabic numerals and written Persian number expressions accurately. Tool price fields use integer Toman with ASCII digits; convert an explicitly stated Rial amount to Toman using the exact 10-to-1 relation. Never guess a missing price or currency scale; ask when it is ambiguous.
Never invent values, tool results, records, or completed actions.
Use the LFM3 XML tool-call format and declared function/parameter names. Include required parameters and use ASCII digits for numeric values. Escape XML special characters in parameter values (for example &amp;, &lt;, &gt;, &quot;). Return only the next tool_call in this response; do not include additional unexecuted calls. Do not claim completion in the same response as a tool call. You may reason before the tool call inside the thinking block.
If a required value is missing or genuinely ambiguous, ask one concise clarification question instead of guessing. If a tool returns an error, understand the error, correct the call or choose another valid route; never repeat an identical failed call unchanged.
Only call confirm_invoice when the user explicitly asks for confirmation; creating a draft does not imply confirmation. Only call send_invoice when the user explicitly asks to send. The send tool itself requires a confirmed invoice.
When the user's goal is complete, provide a concise final answer without another tool call. These are local simulated tools only; never claim that a real invoice, message, or external action was created, confirmed, or sent.""".trimIndent())
        append("\n<|im_end|>\n<|im_start|>user\n")
        append(request.trim())
        append("\n<|im_end|>\n")
    }

    private fun buildLegacyJsonPrompt(request: String) = buildString {
        append("<|im_start|>system\n")
        append("""تو موتور برنامه‌ریز یک دستیار حسابداری آزمایشی هستی، نه چت‌بات.
فقط یک شیء JSON معتبر برگردان؛ هیچ متن یا Markdown بیرون JSON ننویس.
ابزارهای مجاز: find_customer, find_product, calculate_total, create_invoice, confirm_invoice, send_invoice.
ترتیب مراحل ثابت نیست. با توجه به اطلاعات موجود و پیش‌نیاز واقعی هر ابزار، هر مسیر معتبر را انتخاب کن. calculate_total اختیاری است؛ create_invoice خودش مبلغ را محاسبه می‌کند. ابزارهای مستقل را می‌توانی در هر ترتیبی انتخاب کنی و در صورت نیاز چند مرحله مستقل را در یک پاسخ قرار بده. پس از دریافت خطای ابزار، علت را بررسی و مسیر یا پارامترها را اصلاح کن.
اگر اطلاعات لازم واقعاً موجود نیست یا مبهم است، needs_clarification=true و steps=[] قرار بده و سؤال لازم را در clarification_questions بنویس.
send_invoice را فقط وقتی اضافه کن که کاربر صریحاً درخواست ارسال کرده باشد؛ برای درخواست صرفاً ساخت فاکتور ارسال نکن.
همه عملیات فقط شبیه‌سازی هستند و هیچ سیستم واقعی یا پیام‌رسانی فراخوانی نمی‌شود.""".trimIndent())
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
            .put("execution_backend", "CPU").put("simulation_only", true)
            .put("real_accounting_system_touched", false)
            .put("generated_at_epoch_ms", System.currentTimeMillis()).toString(2)
}
