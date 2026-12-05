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

    /** BotPsy tool-use loop: execute one call, return its result, then ask for the next action. */
    private suspend fun executeBotPsyRequest(request: String): String = withContext(Dispatchers.IO) {
        logs.info("شروع اجرای چندمرحله‌ای BotPsy؛ حداکثر ۸ نوبت ابزار")
        val started = System.currentTimeMillis()
        val conversation = StringBuilder(buildBotPsyPrompt(request))
        val rawTurns = StringBuilder()
        val planned = mutableListOf<PlannedStep>()
        val executed = mutableListOf<JSONObject>()
        val tools = SimulatedAccountingTools()
        val invoiceRequest = request.contains("فاکتور") || request.contains("صورتحساب")
        val explicitlyRequestsSend = request.contains("ارسال") || request.contains("بفرست") ||
            request.contains("send", ignoreCase = true)
        val requiredInvoiceTools = if (explicitlyRequestsSend)
            listOf("find_customer", "find_product", "calculate_total", "create_invoice", "confirm_invoice", "send_invoice")
        else listOf("find_customer", "find_product", "calculate_total", "create_invoice", "confirm_invoice")
        var inputTokens = 0
        var outputTokens = 0
        var generationMs = 0L
        var prefillMs = 0L
        var decodeMs = 0L
        var clarification: String? = null
        var failed = false
        var completed = false
        var invoiceIndex = 0

        for (turn in 1..8) {
            logs.info("BotPsy نوبت " + turn + "/8؛ ارسال prompt به llama.cpp | سقف خروجی=2048 توکن")
            inputTokens += runCatching { NativeLlamaCpp.countTokens(conversation.toString()) }.getOrDefault(0).coerceAtLeast(0)
            val turnOutput = StringBuilder()
            var turnStats: NativeGenerationStats? = null
            try {
                NativeLlamaCpp.generate(
                    conversation.toString(), 2048, 0.3f, 20, 0.95f, 0.0f,
                    onStats = { turnStats = it }
                ).collect { turnOutput.append(it) }
            } catch (t: Throwable) {
                logs.error("خطا در تولید نوبت BotPsy شماره " + turn, t)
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
                logs.info("BotPsy نوبت " + turn + " تمام شد؛ خروجی=" + it.generatedTokens + " توکن، decode=" + it.decodeMs + "ms")
            }
            if (raw.isBlank()) {
                logs.error("BotPsy خروجی خالی تولید کرد.")
                failed = true
                break
            }

            val plan = try {
                AgentPlanParser.parse(raw)
            } catch (t: Throwable) {
                logs.error("تجزیه tool-call در نوبت " + turn + " ناموفق بود", t)
                failed = true
                break
            }

            if (plan.needsClarification) {
                clarification = plan.questions.firstOrNull() ?: raw.trim()
                if (invoiceRequest && invoiceIndex == requiredInvoiceTools.size) {
                    completed = true
                    clarification = null
                } else if (!invoiceRequest && executed.isNotEmpty()) {
                    completed = true
                    clarification = null
                } else if (executed.isEmpty()) {
                    logs.warn("BotPsy برای ادامه اطلاعات بیشتری درخواست کرد.")
                } else {
                    logs.warn("BotPsy پس از دریافت نتیجه ابزار، ادامه کار را متوقف کرد.")
                }
                break
            }

            if (plan.steps.isEmpty()) {
                if (executed.isNotEmpty() && (!invoiceRequest || invoiceIndex == requiredInvoiceTools.size)) {
                    completed = true
                } else {
                    failed = true
                }
                break
            }

            conversation.append("<|im_start|>assistant\n").append(raw).append("\n<|im_end|>\n")
            for (step in plan.steps) {
                if (invoiceRequest) {
                    val expected = requiredInvoiceTools.getOrNull(invoiceIndex)
                    if (step.tool != expected) {
                        logs.error("ترتیب ابزار BotPsy نامعتبر است؛ انتظار=" + expected + "، دریافت=" + step.tool)
                        failed = true
                        break
                    }
                }
                if (step.tool == "send_invoice" && !explicitlyRequestsSend) {
                    logs.error("ارسال بدون درخواست صریح کاربر رد شد.")
                    failed = true
                    break
                }
                // Complete deterministic fields from the user's original request when the
                // model omits them. Never invent a price: only use an explicit amount in the request.
                val executionStep = if (step.tool == "find_product") {
                    val args = JSONObject(step.arguments.toString())
                    if (!args.has("quantity") && Regex("(یک|یه|يك|1)\\s*(عدد|سرویس|ست)?").containsMatchIn(request)) {
                        args.put("quantity", 1)
                    }
                    if (!args.has("unit_price_toman")) {
                        extractExplicitTomanAmount(request)?.let { args.put("unit_price_toman", it) }
                    }
                    PlannedStep(step.id, step.tool, args)
                } else step
                planned += executionStep
                logs.info("اجرای ابزار BotPsy: " + step.tool)
                val result = try {
                    tools.execute(executionStep)
                } catch (t: Throwable) {
                    logs.error("استثنا در ابزار " + step.tool, t)
                    failed = true
                    break
                }
                executed += JSONObject()
                    .put("step_id", step.id)
                    .put("tool", step.tool)
                    .put("success", result.success)
                    .put("summary", result.summary)
                    .put("data", result.data)
                if (result.success) logs.info("ابزار " + step.tool + " موفق: " + result.summary)
                else {
                    logs.error("ابزار " + step.tool + " ناموفق: " + result.summary)
                    failed = true
                    break
                }
                if (invoiceRequest) invoiceIndex++
                val toolPayload = JSONObject()
                    .put("tool", step.tool)
                    .put("success", result.success)
                    .put("summary", result.summary)
                    .put("data", result.data)
                conversation.append("<|im_start|>tool\n")
                    .append(toolPayload.toString())
                    .append("\n<|im_end|>\n<|im_start|>assistant\n<|channel|>analysis\n")
            }
            if (failed) break
            if (invoiceRequest && invoiceIndex == requiredInvoiceTools.size) {
                completed = true
                break
            }
        }

        if (!completed && !failed && clarification == null) {
            failed = true
            logs.error("BotPsy به سقف ۸ نوبت رسید، بدون اینکه اجرای کار را کامل کند.")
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
            .put("wall_time_ms", System.currentTimeMillis() - started)
        val finalPlan = AgentPlan(
            if (clarification != null) "BotPsy درخواست اطلاعات تکمیلی دارد." else "BotPsy multi-turn tool execution",
            clarification != null,
            if (clarification != null) listOf(clarification) else emptyList(),
            planned,
            rawTurns.toString()
        )
        logs.info("اجرای BotPsy پایان یافت؛ status=" + status + " | tool_calls=" + executed.size)
        report(request, rawTurns.toString(), finalPlan, executed, status, performance)
    }

    /** Extract an unambiguous price explicitly stated in the user's request. */
    private fun extractExplicitTomanAmount(text: String): Long? {
        val normalized = text
            .replace('۰', '0').replace('۱', '1').replace('۲', '2').replace('۳', '3')
            .replace('۴', '4').replace('۵', '5').replace('۶', '6').replace('۷', '7')
            .replace('۸', '8').replace('۹', '9')
            .replace('٠', '0').replace('١', '1').replace('٢', '2').replace('٣', '3')
            .replace('٤', '4').replace('٥', '5').replace('٦', '6').replace('٧', '7')
            .replace('٨', '8').replace('٩', '9')
        val million = Regex("(\\d+)\\s*میلیون").find(normalized)?.groupValues?.get(1)?.toLongOrNull()
        val thousand = Regex("(\\d+)\\s*هزار").find(normalized)?.groupValues?.get(1)?.toLongOrNull()
        if (million != null || thousand != null) {
            val total = (million ?: 0L) * 1_000_000L + (thousand ?: 0L) * 1_000L
            if (total > 0L && normalized.contains("تومان")) return total
        }
        val numeric = Regex("(\\d[\\d,،]*)\\s*تومان").find(normalized)
            ?.groupValues?.get(1)?.replace(",", "")?.replace("،", "")?.toLongOrNull()
        return numeric?.takeIf { it > 0L }
    }

    private fun buildPrompt(request: String): String {
        val botPsy = loadedPath?.let { File(it).name.contains("botpsy", ignoreCase = true) } == true
        return if (botPsy) buildBotPsyPrompt(request) else buildLegacyJsonPrompt(request)
    }

    /**
     * BotPsy was fine-tuned for explicit XML-style tool calls. Keep the tool
     * contract local and require a complete ordered call sequence across
     * bounded turns; the parser still validates every tool/argument.
     */
    private fun buildBotPsyPrompt(request: String) = buildString {
        append("<|im_start|>system\n")
        append("""You are Dina, a local accounting task agent. You must use only the tools listed below.
Return tool calls only, using exactly this format for every call:
<tool_call>
<function=find_customer>
<parameter=name>Customer name</parameter>
</function>
</tool_call>
Do not invent tools, fields, customer records, products, prices, or successful results.
For an invoice request, emit ONE next tool call only, then wait for its tool_response before choosing the next call.
Required order: find_customer(name), find_product(name, quantity, unit_price_toman), calculate_total(quantity, unit_price_toman), create_invoice(), confirm_invoice(expected_customer_name, expected_product_name, expected_total_toman).
For find_product, ALWAYS include all three parameters. Example:
<tool_call>
<function=find_product>
<parameter=name>سرویس خواب اوونتوس</parameter>
<parameter=quantity>1</parameter>
<parameter=unit_price_toman>61800000</parameter>
</function>
</tool_call>
Never omit quantity or unit_price_toman when they are stated or directly inferable from the user's request.
Use integer Toman values with no separators for numeric parameters.
The customer, product, quantity, and price must match the user's request exactly. Preserve names and product descriptions in the original language and script; never translate or shorten them. For a product with both a type and a model name, keep the full phrase (for example: سرویس خواب اوونتوس), not only the generic type. Treat a singular product phrase such as one service as quantity 1 unless the user states otherwise.
If any required value is missing or ambiguous, do not call tools; return a concise clarification question as plain text.
Only add send_invoice if the user explicitly requests sending. It must come after confirm_invoice.
These are local simulated tools only. Never claim that a real invoice was created, confirmed, or sent.""".trimIndent())
        append("\n<|im_end|>\n<|im_start|>user\n")
        append(request.trim())
        append("\n<|im_end|>\n<|im_start|>assistant\n<|channel|>analysis\n")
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
