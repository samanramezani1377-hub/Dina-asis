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

        if (request.contains("فاکتور") || request.contains("صورتحساب")) {
            val required = listOf("find_customer", "find_product", "calculate_total", "create_invoice", "confirm_invoice")
            val actual = plan.steps.map { it.tool }
            val explicitlyRequestsSend = request.contains("ارسال") || request.contains("بفرست") ||
                request.contains("send", ignoreCase = true)
            val expected = if (explicitlyRequestsSend) required + "send_invoice" else required
            if (actual != expected) {
                val reason = "مراحل فاکتور ناقص، اضافه یا نامرتب است؛ مراحل لازم: ${expected.joinToString(" -> ")}"
                logs.error(reason + " | برنامه مدل: ${actual.joinToString(" -> ")}")
                return JSONObject(report(request, raw, plan, emptyList(), "FAILED", performance))
                    .put("plan_validation_error", reason).toString(2)
            }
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
        val finalConfirmed = results.any {
            it.optString("tool") == "confirm_invoice" && it.optBoolean("success", false)
        }
        val explicitlyRequestsSend = request.contains("ارسال") || request.contains("بفرست") ||
            request.contains("send", ignoreCase = true)
        val sentSuccessfully = results.any {
            it.optString("tool") == "send_invoice" && it.optBoolean("success", false)
        }
        val invoiceRequest = request.contains("فاکتور") || request.contains("صورتحساب")
        val status = if (failed || (invoiceRequest && (!finalConfirmed || (explicitlyRequestsSend && !sentSuccessfully)))) "FAILED" else "COMPLETED"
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
        logs.info("شروع اجرای چندمرحله‌ای BotPsy؛ حداکثر ۸ نوبت ابزار/پاسخ")
        val started = System.currentTimeMillis()
        val basePrompt = buildBotPsyPrompt(request)
        val history = mutableListOf<String>()
        val rawTurns = StringBuilder()
        val planned = mutableListOf<PlannedStep>()
        val executed = mutableListOf<JSONObject>()
        val tools = SimulatedAccountingTools()
        val explicitlyRequestsSend = request.contains("ارسال") || request.contains("بفرست") ||
            request.contains("send", ignoreCase = true)
        val invoiceRequested = request.contains("فاکتور") || request.contains("صورتحساب") ||
            request.contains("invoice", ignoreCase = true)
        val explicitlyRequestsConfirmation = request.contains("تأیید") || request.contains("تایید") ||
            request.contains("confirm", ignoreCase = true)
        val attempted = mutableMapOf<String, ToolResult>()
        var inputTokens = 0
        var outputTokens = 0
        var generationMs = 0L
        var prefillMs = 0L
        var decodeMs = 0L
        var clarification: String? = null
        var finalAnswer: String? = null
        var failed = false
        var completed = false
        var parseFailures = 0
        var toolFailures = 0
        var contextCompactions = 0
        val contextLimit = runCatching { NativeLlamaCpp.contextLength() }.getOrDefault(8192).coerceAtLeast(4096)
        val inputBudget = (contextLimit - 2200).coerceAtLeast(2048)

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
            val complete = if (raw.contains("</think>", ignoreCase = true)) raw else raw + "</think>\n\n"
            return "<|im_start|>assistant\n<think>\n" + complete + "<|im_end|>\n"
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

        for (turn in 1..8) {
            val conversation = compactContextIfNeeded()
            val promptTokens = runCatching { NativeLlamaCpp.countTokens(conversation) }.getOrDefault(0).coerceAtLeast(0)
            inputTokens += promptTokens
            logs.info("BotPsy نوبت $turn/8؛ input=$promptTokens | سقف ورودی=$inputBudget | سقف خروجی=2048 | grammar=on | presence_penalty=1.5")
            val turnOutput = StringBuilder()
            var turnStats: NativeGenerationStats? = null
            try {
                NativeLlamaCpp.generate(
                    prompt = conversation,
                    maxTokens = 2048,
                    temperature = 0.3f,
                    topK = 20,
                    topP = 0.95f,
                    minP = 0.0f,
                    grammar = AgentToolRegistry.botPsyGrammar(),
                    presencePenalty = 1.5f,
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
                if (parseFailures >= 2) {
                    failed = true
                    break
                }
                continue
            }

            if (plan.needsClarification) {
                clarification = plan.questions.firstOrNull() ?: "برای ادامه اطلاعات بیشتری لازم است."
                logs.warn("BotPsy اطلاعات تکمیلی درخواست کرد.")
                break
            }
            if (plan.finalAnswer != null) {
                val invoiceStatus = tools.currentInvoiceStatus()
                val goalSatisfied = when {
                    invoiceRequested && explicitlyRequestsSend -> invoiceStatus == "SENT_SIMULATED"
                    invoiceRequested && explicitlyRequestsConfirmation -> invoiceStatus == "CONFIRMED_SIMULATED" || invoiceStatus == "SENT_SIMULATED"
                    invoiceRequested -> invoiceStatus in setOf("DRAFT_SIMULATED", "CONFIRMED_SIMULATED", "SENT_SIMULATED")
                    else -> true
                }
                if (!goalSatisfied) {
                    logs.warn("BotPsy پاسخ نهایی داد اما وضعیت ابزارها هنوز هدف کاربر را برآورده نمی‌کند؛ فرصت ادامه داده می‌شود.")
                    history += "<|im_start|>assistant\n<think>\n" + raw + "<|im_end|>\n"
                    val expected = when {
                        explicitlyRequestsSend -> "SENT_SIMULATED"
                        explicitlyRequestsConfirmation -> "CONFIRMED_SIMULATED"
                        else -> "DRAFT_SIMULATED or a later invoice state"
                    }
                    history += toolResponse(
                        ToolResult(false, "The requested invoice goal is not complete. Current invoice status=$invoiceStatus; required status=$expected. Continue using any valid tool sequence, or ask the user for missing information."),
                        "goal_validation"
                    )
                    continue
                }
                finalAnswer = plan.finalAnswer
                completed = true
                logs.info("BotPsy پاسخ نهایی تولید کرد و وضعیت ابزارها هدف درخواست را تأیید می‌کند.")
                break
            }
            if (plan.steps.isEmpty()) {
                parseFailures++
                history += "<|im_start|>assistant\n<think>\n" + raw + "<|im_end|>\n"
                history += toolResponse(
                    ToolResult(false, "No executable action was found. Choose an available tool or ask the user a concise clarification question."),
                    "validation"
                )
                if (parseFailures >= 2) {
                    failed = true
                    break
                }
                continue
            }

            history += "<|im_start|>assistant\n<think>\n" + raw + "<|im_end|>\n"
            var shouldReplan = false
            for (step in plan.steps) {
                planned += step
                val signature = step.tool + "|" + step.arguments.toString()
                val result = when {
                    step.tool == "send_invoice" && !explicitlyRequestsSend ->
                        ToolResult(false, "Sending is not permitted because the user did not explicitly request sending.")
                    attempted.containsKey(signature) -> {
                        val previous = attempted[signature]!!
                        if (previous.success) previous
                        else ToolResult(false, "This exact tool call already failed. Do not repeat it unchanged; correct its arguments or choose another valid action.")
                    }
                    else -> {
                        logs.info("اجرای ابزار BotPsy: ${step.tool} | arguments=${step.arguments}")
                        tools.execute(step).also { result ->
                            if (result.success && step.tool in setOf("find_customer", "find_product", "calculate_total")) {
                                attempted.keys.removeAll {
                                    it.startsWith("create_invoice|") || it.startsWith("confirm_invoice|") || it.startsWith("send_invoice|")
                                }
                            }
                            if (result.success && step.tool in setOf("create_invoice", "confirm_invoice", "send_invoice")) {
                                attempted[signature] = result
                            }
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
                    if (toolFailures >= 4) {
                        failed = true
                    }
                    break
                }
            }
            if (failed) break
            if (shouldReplan) continue
        }

        if (!completed && clarification == null && !failed) {
            failed = true
            logs.error("BotPsy به سقف ۸ نوبت رسید، بدون پاسخ نهایی یا تکمیل معتبر.")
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
            .put("chat_template", "qwen3.5_botpsy_thinking")
            .put("grammar_constrained_decoding", true)
            .put("sampling", JSONObject().put("temperature", 0.3).put("top_k", 20).put("top_p", 0.95).put("min_p", 0.0).put("presence_penalty", 1.5))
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
        report(request, rawTurns.toString(), finalPlan, executed, status, performance)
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
Think before acting. Choose the next action based on the user's goal, available information, tool results, and each tool's documented prerequisites.
Workflows are not fixed: choose any valid sequence that achieves the request. You may use a different correct route, omit unnecessary steps, or perform independent lookups in either order. Do not call a tool merely to follow a memorized sequence.
For a multi-step task, make one next tool call at a time and wait for its tool response before deciding what to do next. After every tool response, reassess the task and choose the most appropriate next action; do not assume that a fixed next tool is mandatory.
Preserve all relevant facts from the complete original user request across every turn. Keep customer and product names in their original language and script, including complete product models and variants.
Extract quantity from the requested number of items; a clearly singular purchase means quantity 1 unless another amount is stated. Do not guess when quantity is ambiguous.
Extract the exact price from the original request. Interpret Persian and Arabic numerals and written Persian number expressions accurately. Tool price fields use integer Toman with ASCII digits; convert an explicitly stated Rial amount to Toman using the exact 10-to-1 relation. Never guess a missing price or currency scale; ask when it is ambiguous.
Never invent values, tool results, records, or completed actions.
Use the exact Qwen XML tool-call format and only declared function/parameter names. Include every required parameter. Write numeric parameter values with ASCII digits. Do not add text after a tool call. You may reason before a tool call inside the thinking block.
If a required value is missing or genuinely ambiguous, ask one concise clarification question instead of guessing. If a tool returns an error, understand the error, correct the call or choose another valid route; never repeat an identical failed call unchanged.
Only call send_invoice when the user explicitly asks to send. The send tool itself requires a confirmed invoice.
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
برای هر درخواست ساخت فاکتور دقیقاً پنج مرحله زیر را به همین ترتیب تولید کن:
1) find_customer با name مشتری.
2) find_product با name محصول، quantity و unit_price_toman به عدد صحیح تومان.
3) calculate_total با quantity و unit_price_toman.
4) create_invoice با arguments خالی.
5) confirm_invoice به عنوان آخرین مرحله با expected_customer_name، expected_product_name و expected_total_toman.
اگر نام مشتری، محصول یا مبلغ مشخص نیست، needs_clarification=true و steps=[] قرار بده و سؤال لازم را در clarification_questions بنویس.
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
