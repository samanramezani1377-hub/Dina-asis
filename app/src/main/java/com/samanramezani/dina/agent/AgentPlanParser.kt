package com.samanramezani.dina.agent

import org.json.JSONObject

/** Accepts the prototype JSON plan and BotPsy's XML-style tool-call payload. */
object AgentPlanParser {
    private val allowedTools = setOf("find_customer", "find_product", "calculate_total", "create_invoice", "confirm_invoice", "send_invoice")
    private val toolCallRegex = Regex("<tool_call>(.*?)</tool_call>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val functionRegex = Regex("<function\\s*=\\s*([a-zA-Z0-9_]+)\\s*>", RegexOption.IGNORE_CASE)
    private val parameterRegex = Regex("<parameter\\s*=\\s*([a-zA-Z0-9_]+)\\s*>(.*?)</parameter>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

    fun parse(modelOutput: String): AgentPlan {
        val calls = toolCallRegex.findAll(modelOutput).toList()
        if (calls.isNotEmpty()) {
            val steps = calls.mapIndexed { index, match ->
                val body = match.groupValues[1]
                val tool = functionRegex.find(body)?.groupValues?.get(1)
                    ?: error("BotPsy tool call #\${index + 1} has no function name.")
                require(tool in allowedTools) { "Disallowed model tool: $tool" }
                val args = JSONObject()
                parameterRegex.findAll(body).forEach { parameter ->
                    val name = parameter.groupValues[1]
                    val value = parameter.groupValues[2].trim()
                        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
                    args.put(name, coerceValue(name, value))
                }
                PlannedStep((index + 1).toString(), tool, args)
            }
            return AgentPlan("BotPsy tool-call plan", false, emptyList(), steps, modelOutput)
        }

        if (modelOutput.isNotBlank() && !modelOutput.contains('{')) {
            // Never expose the model's private <think> block as a user-facing question.
            // If generation ended before </think>, treat it as an incomplete response.
            val thinkStart = modelOutput.indexOf("<think>", ignoreCase = true)
            val thinkEnd = modelOutput.indexOf("</think>", ignoreCase = true)
            val visible = when {
                thinkStart >= 0 && thinkEnd < 0 -> ""
                thinkEnd >= 0 -> modelOutput.substring(thinkEnd + "</think>".length)
                else -> modelOutput
            }.replace(Regex("<\\|(?:im_start|im_end|channel|final)[^>]*>"), "").trim()
            val question = visible.ifBlank { "مدل نتوانست فراخوانی ابزار معتبری تولید کند؛ پاسخ ناقص بود." }
            return AgentPlan("Clarification requested by BotPsy", true, listOf(question), emptyList(), modelOutput)
        }
        val jsonText = extractJson(modelOutput)
        val root = JSONObject(jsonText)
        val questions = root.optJSONArray("clarification_questions")?.let { array ->
            (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
        }.orEmpty()
        val array = root.optJSONArray("steps")
        val steps = (0 until (array?.length() ?: 0)).map { i ->
            val item = array!!.getJSONObject(i)
            val tool = item.getString("tool")
            require(tool in allowedTools) { "Disallowed model tool: $tool" }
            PlannedStep(item.optString("id", "step-" + (i + 1)), tool, item.optJSONObject("arguments") ?: JSONObject())
        }
        val needs = root.optBoolean("needs_clarification", false)
        require(needs || steps.isNotEmpty()) { "Model produced no executable steps." }
        return AgentPlan(root.optString("summary", "Plan generated."), needs, questions, steps, jsonText)
    }

    private fun coerceValue(name: String, raw: String): Any {
        if (name in setOf("quantity", "unit_price_toman", "expected_total_toman")) {
            return raw.replace(",", "").replace("_", "").toLongOrNull()
                ?: error("Invalid numeric parameter $name: $raw")
        }
        if (raw.equals("true", true)) return true
        if (raw.equals("false", true)) return false
        return raw
    }

    private fun extractJson(text: String): String {
        val start = text.indexOf('{')
        require(start >= 0) { "Model output contains neither tool_call nor JSON." }
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
        }
        error("Model JSON is incomplete.")
    }
}
