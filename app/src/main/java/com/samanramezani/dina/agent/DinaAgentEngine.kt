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
                NativeLlamaCpp.generate(prompt, 640, 0.1f, 40, 0.9f, 0.05f,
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
        val botPsy = loadedPath?.let { File(it).name.contains("botpsy", ignoreCase = true) } == true
        return if (botPsy) executeBotPsyRequest(request) else executeLegacyRequest(request)
    }

    /** BotPsy tool-use loop. Tool order is chosen by the model; tool contracts enforce prerequisites. */
    private suspend fun executeBotPsyRequest(request: String): String = withContext(Dispatchers.IO) {
        logs.info("شروع اجرای چندمرحله‌ای BotPsy")
        val started = System.currentTimeMillis()
        val basePrompt = buildBotPsyPrompt(request)
        val history = mutableListOf<String>()
        val rawTurns = StringBuilder()
        val planned = mutableListOf<PlannedStep>()
        val executed = mutableListOf<JSONObject>()
        val tools = SimulatedAccountingTools()
        val explicitlyRequestsSend = isSendExplicitlyRequested(request)
        val invoiceRequested = requestsInvoiceCreation(request)
        val explicitlyRequestsConfirmation = isConfirmationExplicitlyRequested(request)
        val invoiceGoalRequested = invoiceRequested || explicitlyRequestsSend || explicitlyRequestsConfirmation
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
        var reviewAttempts = 0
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
            return "<|im_start|>user\n<tool_response>\n" + payload.toString() +
                "\n</tool_response><|im_end|>\n"
        }

        fun assistantHistory(raw: String): String {
            val calls = Regex("<tool_call>.*?</tool_call>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                .findAll(raw).map { it.value.trim() }.toList()
            val content = if (calls.isNotEmpty()) calls.joinToString("\n")
                else raw.substringAfter("</think>", raw).trim()
            return "<|im_start|>assistant\n" + content + "<|im_end|>\n"
        }

        fun currentConversation(): String =
            basePrompt + history.joinToString("") + "<|im_start|>assistant\n<think>\n"

        fun compactContextIfNeeded(): String {
            var prompt = currentConversation()
            var tokens = runCatching { NativeLlamaCpp.countTokens(prompt) }.getOrDefault(0)
            if (tokens > inputBudget && history.isNotEmpty()) {
                contextCompactions++
                logs.warn("BotPsy context نزدیک سقف است؛ خلاصه ابزارها حفظ و تاریخچه قدیمی فشرده می‌شود.")
                val recent = history.takeLast(4)
                val summary = JSONObject()
                    .put("context_summary", "Original user request remains in the first user message. Preserve all facts and completed tool results below.")
                    .put("tool_history", JSONArray(executed))
                    .toString()
                history.clear()
                history += "<|im_start|>user\n<tool_response>\n" + summary +
                    "\n</tool_response><|im_end|>\n"
                history.addAll(recent)
                prompt = currentConversation()
                tokens = runCatching { NativeLlamaCpp.countTokens(prompt) }.getOrDefault(0)
                if (tokens > inputBudget && history.size > 2) {
                    val lastTwo = history.takeLast(2)
                    history.clear()
                    history += "<|im_start|>user\n<tool_response>\n" + summary +
                        "\n</tool_response><|im_end|>\n"
                    history.addAll(lastTwo)
                    prompt = currentConversation()
                    tokens = runCatching { NativeLlamaCpp.countTokens(prompt) }.getOrDefault(0)
                }
                logs.info("BotPsy context فشرده شد؛ ورودی جدید=$tokens توکن")
            }
            return prompt
        }

        for (turn in 1..maxTurns) {
            val conversation = compactContextIfNeeded()
            val promptTokens = runCatching { NativeLlamaCpp.countTokens(conversation) }.getOrDefault(0).coerceAtLeast(0)
            val maxOutputTokens = (contextLimit - promptTokens - 256).coerceAtLeast(256).coerceAtMost(3072)
            inputTokens += promptTokens
            logs.info("BotPsy نوبت $turn/$maxTurns؛ input=$promptTokens | سقف ورودی=$inputBudget | سقف خروجی=$maxOutputTokens | grammar=off | presence_penalty=0.0")
            val turnOutput = StringBuilder()
            var turnStats: NativeGenerationStats? = null
            try {
                NativeLlamaCpp.generate(
                    prompt = conversation,
                    maxTokens = maxOutputTokens,
                    temperature = 0.2f,
                    topK = 40,
                    topP = 0.95f,
                    minP = 0.0f,
                    grammar = null,
                    presencePenalty = 0.0f,
                    onStats = { turnStats = it }
                ).collect { turnOutput.append(it) }
            } catch (t: Throwable) {
                logs.error("خطا در تولید نوبت BotPsy شماره $turn", t)
                failed = true
                break
            }

            val raw = turnOutput.toString()
            rawTurns.append("\n\n--- BOTPSY TURN ").append(turn).append(" ---\n").append(raw)
            turnStats?.let {
                outputTokens += it.generatedTokens
                generationMs += it.generationMs
                prefillMs += it.prefillMs
                decodeMs += it.decodeMs
                logs.info("BotPsy نوبت $turn تمام شد؛ خروجی=${it.generatedTokens} توکن، decode=${it.decodeMs}ms")
            }
            if (raw.isBlank()) {
                logs.error("BotPsy خروجی خالی تولید کرد.")
                failed = true
                break
            }

            val plan = try {
                AgentPlanParser.parse(raw)
            } catch (t: Throwable) {
                parseFailures++
                logs.error("خروجی BotPsy در نوبت $turn با قرارداد ابزارها سازگار نبود؛ فرصت اصلاح=$parseFailures", t)
                history += assistantHistory(raw)
                val feedback = ToolResult(false,
                    "Invalid tool response: ${t.message ?: "schema or format error"}. Read the tool schemas and return one corrected valid tool call or a concise clarification question.")
                history += toolResponse(feedback, "validation")
                continue
            }

            if (plan.needsClarification) {
                clarification = plan.questions.firstOrNull() ?: "برای ادامه اطلاعات بیشتری لازم است."
                logs.warn("BotPsy اطلاعات تکمیلی درخواست کرد.")
                break
            }
            if (plan.finalAnswer != null) {
                candidateFinalAnswer = plan.finalAnswer
                val invoiceStatus = tools.currentInvoiceStatus()
                val goalSatisfied = when {
                    invoiceGoalRequested && explicitlyRequestsSend -> invoiceStatus == "SENT_SIMULATED"
                    invoiceGoalRequested && explicitlyRequestsConfirmation -> invoiceStatus == "CONFIRMED_SIMULATED" || invoiceStatus == "SENT_SIMULATED"
                    invoiceRequested -> invoiceStatus in setOf("DRAFT_SIMULATED", "CONFIRMED_SIMULATED", "SENT_SIMULATED")
                    else -> true
                }
                if (!goalSatisfied) {
                    logs.warn("BotPsy پاسخ نهایی داد اما هدف اجرایی کامل نیست؛ فرصت ادامه داده می‌شود.")
                    history += assistantHistory(raw)
                    val expected = when {
                        explicitlyRequestsSend -> "SENT_SIMULATED"
                        explicitlyRequestsConfirmation -> "CONFIRMED_SIMULATED"
                        else -> "DRAFT_SIMULATED or a later invoice state"
                    }
                    history += toolResponse(
                        ToolResult(false, "The requested goal is not complete. Current invoice status=$invoiceStatus; required status=$expected. Continue with any valid tool sequence or ask for missing information."),
                        "goal_validation"
                    )
                    continue
                }
                reviewAttempts++
                val review = reviewFinalResult(request, candidateFinalAnswer.orEmpty(), "CANDIDATE_FINAL", planned, executed)
                finalReview = review
                val decision = review.optString("decision")
                val consistent = review.optBoolean("execution_consistent", false)
                if (decision in setOf("APPROVE", "REVISE") && consistent) {
                    finalAnswer = review.optString("corrected_final_answer").ifBlank { candidateFinalAnswer.orEmpty() }
                    completed = true
                    logs.info("بازبین نتیجه را تأیید کرد؛ decision=$decision | attempts=$reviewAttempts")
                    break
                }
                if (reviewAttempts < 3) {
                    logs.warn("بازبین مغایرت یا خطای بازبینی گزارش کرد؛ بازخورد برای اصلاح به BotPsy برمی‌گردد.")
                    history += assistantHistory(raw)
                    val feedback = JSONObject()
                        .put("review_decision", decision)
                        .put("execution_consistent", consistent)
                        .put("issues", review.optJSONArray("issues") ?: JSONArray())
                        .put("reason", review.optString("reason"))
                        .put("retry_instruction", review.optString("retry_instruction").ifBlank { "Re-check the original request against every executed tool result. Correct any wrong or missing facts using any valid tool route, then return a new final answer for independent review." })
                        .put("review_attempt", reviewAttempts)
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
            for (parsedStep in plan.steps) {
                val step = parsedStep.copy(id = (planned.size + 1).toString())
                planned += step
                if (step.tool == "confirm_invoice") {
                    reviewAttempts++
                    val gate = reviewFinalResult(
                        request, "", "PENDING_CONFIRMATION", planned, executed, "PRE_CONFIRMATION"
                    )
                    finalReview = gate
                    val gateApproved = gate.optString("decision") == "APPROVE" &&
                        gate.optBoolean("execution_consistent", false)
                    if (!gateApproved) {
                        logs.warn("بازبین مستقل پیش از تأیید فاکتور مغایرت یافت؛ اجرای confirm_invoice متوقف و بازخورد به BotPsy برگردانده شد.")
                        history += toolResponse(
                            ToolResult(false, "Independent reviewer blocked confirmation. Correct the request/evidence mismatch using any valid route, then try again.", gate),
                            "review_feedback"
                        )
                        shouldReplan = true
                        if (reviewAttempts >= 3) failed = true
                        break
                    }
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
                        logs.info("اجرای ابزار BotPsy: ${step.tool} | arguments=${step.arguments}")
                        tools.execute(step).also { result ->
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
                    .put("data", result.data)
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
            logs.error("BotPsy به سقف ایمنی $maxTurns نوبت رسید، بدون پاسخ نهایی یا تکمیل معتبر.")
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
            .put("tool_turns", rawTurns.toString().split("--- BOTPSY TURN ").size - 1)
            .put("tool_calls", executed.size)
            .put("tool_failures", toolFailures)
            .put("parse_failures", parseFailures)
            .put("context_limit", contextLimit)
            .put("context_input_budget", inputBudget)
            .put("context_compactions", contextCompactions)
            .put("review_attempts", reviewAttempts)
            .put("chat_template", "qwen3.5_botpsy_thinking")
            .put("grammar_constrained_decoding", false)
            .put("sampling", JSONObject().put("temperature", 0.2).put("top_k", 40).put("top_p", 0.95).put("min_p", 0.0).put("presence_penalty", 0.0))
            .put("wall_time_ms", System.currentTimeMillis() - started)
        val finalPlan = AgentPlan(
            if (clarification != null) "BotPsy درخواست اطلاعات تکمیلی دارد." else "BotPsy multi-turn tool execution",
            clarification != null,
            if (clarification != null) listOf(clarification) else emptyList(),
            planned,
            rawTurns.toString(),
            finalAnswer
        )
        logs.info("اجرای BotPsy پایان یافت؛ status=$status | tool_calls=${executed.size}")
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

    private val reviewerJsonGrammar = """
        root ::= "{" ws "\"decision\"" ws ":" ws decision "," ws "\"execution_consistent\"" ws ":" ws boolean "," ws "\"corrected_final_answer\"" ws ":" ws string "," ws "\"issues\"" ws ":" ws string_array "," ws "\"reason\"" ws ":" ws string "," ws "\"retry_instruction\"" ws ":" ws string "}" ws
        decision ::= "\"APPROVE\"" | "\"REVISE\"" | "\"REJECT\""
        boolean ::= "true" | "false"
        string_array ::= "[" ws (string (ws "," ws string)*)? ws "]"
        string ::= "\"" [^"]* "\""
        ws ::= [ \t\n]*
    """.trimIndent()

    /**
     * A fresh, one-shot review inference. It receives only the original request and the
     * final execution evidence; no BotPsy conversation/history is passed to this prompt.
     * The currently loaded GGUF is reused because this runtime exposes one native model slot.
     */
    private suspend fun reviewFinalResult(
        request: String,
        candidateAnswer: String,
        executionStatus: String,
        planned: List<PlannedStep>,
        executed: List<JSONObject>,
        reviewStage: String = "FINAL_RESULT"
    ): JSONObject {
        val evidence = JSONObject()
            .put("original_user_request", request)
            .put("candidate_final_answer", candidateAnswer)
            .put("execution_status", executionStatus)
            .put("review_stage", reviewStage)
            .put("planned_steps", JSONArray(planned.map {
                JSONObject().put("id", it.id).put("tool", it.tool).put("arguments", it.arguments)
            }))
            .put("executed_steps", JSONArray(executed))
            .put("simulation_only", true)
            .put("real_accounting_system_touched", false)
        val prompt = buildString {
            append("<|im_start|>system\n")
            append("""You are an independent final-result reviewer. This is a new, stateless review: you have no conversation history or memory. Use only the evidence in the next message.
Audit the candidate against the ORIGINAL USER REQUEST and actual executed tool results, not merely against the model's plan. You do not execute tools and must not invent facts.
The evidence includes review_stage. For PRE_CONFIRMATION, audit the pending confirm_invoice arguments against the original request and all preceding executed tool results. Only approve confirmation if the user explicitly requested confirmation and every material fact is supported. Decide whether confirmation is safe BEFORE the confirmation tool runs; do not require a final answer, and leave corrected_final_answer empty when approved. Reject any missing or mismatched amount, product/model, customer, or quantity and give BotPsy a precise retry_instruction. For FINAL_RESULT, also audit the candidate final answer.
Carefully interpret the user's language, including Persian number words, Persian/Arabic digits, magnitude words such as thousand and million, currency units, full product model names, customer names, quantity, and requested action. Compare the meaning and scale of amounts in the request with product arguments, calculated totals, invoice data, and final answer. For example, a phrase meaning 61 million and 800 thousand Toman means 61,800,000 Toman, not 61,800 Toman. This is a general language-understanding task, not a special-case rule.
Check that complete product names and model/variant suffixes are preserved; customer, quantity, unit price, total, and action status agree; and simulated actions are never described as real-world actions.
If any material fact in executed evidence conflicts with or omits a fact required by the original request, choose REJECT, set execution_consistent=false, list each concrete mismatch in issues, and provide a precise retry_instruction for BotPsy. BotPsy will receive your feedback and choose how to correct its own plan and tool calls.
If execution is correct but candidate wording alone needs correction, choose REVISE, set execution_consistent=true, and provide a corrected concise answer.
Choose APPROVE only when both execution evidence and candidate answer faithfully match the original request.
Return exactly one JSON object with fields: decision (APPROVE, REVISE, REJECT), execution_consistent (boolean), corrected_final_answer (string), issues (array of strings), reason (string), retry_instruction (string). Use an empty string when a field is not applicable. No markdown and no extra text.""".trimIndent())
            append("\n<|im_end|>\n<|im_start|>user\n")
            append(evidence.toString())
            append("\n<|im_end|>\n<|im_start|>assistant\n<|channel|>final\n")
        }
        val started = System.currentTimeMillis()
        val raw = StringBuilder()
        var stats: NativeGenerationStats? = null
        return try {
            NativeLlamaCpp.generate(
                prompt = prompt,
                maxTokens = 1024,
                temperature = 0.1f,
                topK = 20,
                topP = 0.9f,
                minP = 0.0f,
                grammar = reviewerJsonGrammar,
                presencePenalty = 0.0f,
                onStats = { stats = it }
            ).collect { raw.append(it) }
            val text = raw.toString()
            val start = text.indexOf('{')
            val end = text.lastIndexOf('}')
            require(start >= 0 && end > start) { "Reviewer returned no JSON object." }
            val parsed = JSONObject(text.substring(start, end + 1))
            val decision = parsed.optString("decision").uppercase()
            require(decision in setOf("APPROVE", "REVISE", "REJECT")) { "Reviewer returned an unknown decision." }
            require(parsed.has("execution_consistent")) { "Reviewer omitted execution_consistent." }
            require(parsed.optJSONArray("issues") != null) { "Reviewer omitted issues array." }
            if (decision != "REJECT") {
                require(parsed.optBoolean("execution_consistent")) { "Reviewer could not verify execution consistency." }
                if (reviewStage == "FINAL_RESULT") {
                    require(parsed.optString("corrected_final_answer").isNotBlank()) { "Reviewer omitted corrected_final_answer." }
                }
            } else {
                require(!parsed.optBoolean("execution_consistent")) { "Reviewer rejected without marking execution inconsistent." }
                require(parsed.optJSONArray("issues")!!.length() > 0) { "Reviewer rejected without concrete issues." }
                require(parsed.optString("retry_instruction").isNotBlank()) { "Reviewer omitted retry_instruction." }
            }
            parsed.put("decision", decision)
                .put("review_stage", reviewStage)
                .put("review_model", loadedPath?.let { File(it).name } ?: "Unknown GGUF")
                .put("review_context", "fresh_single_turn_no_conversation_history")
                .put("review_generation_ms", stats?.generationMs ?: JSONObject.NULL)
                .put("review_output_tokens", stats?.generatedTokens ?: JSONObject.NULL)
                .put("review_wall_time_ms", System.currentTimeMillis() - started)
                .put("retry_instruction", parsed.optString("retry_instruction"))
                .put("raw_review_output", text)
            logs.info("بازبینی مستقل پایان یافت؛ decision=$decision | زمان=${System.currentTimeMillis() - started}ms")
            parsed
        } catch (t: Throwable) {
            logs.error("بازبینی مستقل نتیجه ناموفق بود؛ نتیجه بدون تأیید نهایی نمی‌ماند.", t)
            JSONObject()
                .put("decision", "REVIEW_ERROR")
                .put("review_stage", reviewStage)
                .put("execution_consistent", false)
                .put("issues", JSONArray().put(t.message ?: "Reviewer inference or parsing failed"))
                .put("reason", "Independent final review could not be completed.")
                .put("retry_instruction", "Re-evaluate the original request and execution evidence; do not claim success until the independent review can be completed.")
                .put("review_model", loadedPath?.let { File(it).name } ?: "Unknown GGUF")
                .put("review_context", "fresh_single_turn_no_conversation_history")
                .put("review_generation_ms", stats?.generationMs ?: JSONObject.NULL)
                .put("review_output_tokens", stats?.generatedTokens ?: JSONObject.NULL)
                .put("review_wall_time_ms", System.currentTimeMillis() - started)
                .put("raw_review_output", raw.toString())
        }
    }

    private fun buildPrompt(request: String): String {
        val botPsy = loadedPath?.let { File(it).name.contains("botpsy", ignoreCase = true) } == true
        return if (botPsy) buildBotPsyPrompt(request) else buildLegacyJsonPrompt(request)
    }

    /** Build the official Qwen-style system/tools/user prefix with thinking enabled by the assistant prefix. */
    private fun buildBotPsyPrompt(request: String) = buildString {
        append("<|im_start|>system\n")
        append("# Tools\n\nYou have access to the following functions:\n\n<tools>\n")
        append(AgentToolRegistry.promptToolsJson())
        append("\n</tools>\n\n")
        append("""You are Dina, a local accounting task agent. Use only the functions defined above.
Think carefully and thoroughly before acting. Take enough reasoning time to interpret the full request, preserve entities and numeric magnitudes, compare alternatives, inspect tool results, and verify that the next action is justified. Do not truncate or rush reasoning merely to make responses shorter. Re-evaluate the complete original request after every tool result. Avoid circular repetition, but never omit a necessary verification step just to be brief.
Do not produce progress narration before a tool call. Use the thinking block for full internal analysis. Keep externally visible tool calls, clarification questions, and final answers concise; concise output must not mean shallow reasoning.
Workflows are not fixed: choose any valid sequence that achieves the request. You may use a different correct route, omit unnecessary steps, or perform independent lookups in either order. Do not call a tool merely to follow a memorized sequence.
For a multi-step task, you may return multiple tool calls in one response when their order and inputs are already clear. If an action depends on a tool result, call the needed tool and wait for its result before deciding the dependent action. Reassess after every tool response; no fixed sequence is required.
Preserve all relevant facts from the complete original user request across every turn. Keep customer and product names in their original language and script, including complete product models and variants.
Extract quantity from the requested number of items; a clearly singular purchase means quantity 1 unless another amount is stated. Do not guess when quantity is ambiguous.
Extract the exact price from the original request. Interpret Persian and Arabic numerals and written Persian number expressions accurately. Tool price fields use integer Toman with ASCII digits; convert an explicitly stated Rial amount to Toman using the exact 10-to-1 relation. Never guess a missing price or currency scale; ask when it is ambiguous.
Never invent values, tool results, records, or completed actions.
Use the Qwen XML tool-call format and declared function/parameter names. Include required parameters and use ASCII digits for numeric values. Escape XML special characters in parameter values (for example &amp;, &lt;, &gt;, &quot;). You may return multiple tool_call blocks when appropriate. Do not claim completion in the same response as tool calls. You may reason before tool calls inside the thinking block.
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
