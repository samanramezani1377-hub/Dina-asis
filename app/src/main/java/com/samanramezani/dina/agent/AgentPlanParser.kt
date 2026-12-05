package com.samanramezani.dina.agent

import org.json.JSONObject

/** Parses Qwen-style XML tool calls or a normal final/clarification response. */
object AgentPlanParser {
    private val allowedTools = AgentToolRegistry.names()
    private val toolCallRegex = Regex("<tool_call>(.*?)</tool_call>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val functionRegex = Regex("<function\\s*=\\s*([a-zA-Z0-9_]+)\\s*>", RegexOption.IGNORE_CASE)
    private val parameterRegex = Regex("<parameter\\s*=\\s*([a-zA-Z0-9_]+)\\s*>(.*?)</parameter>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

    fun parse(modelOutput: String): AgentPlan {
        val calls = toolCallRegex.findAll(modelOutput).toList()
        val callStarts = Regex("<tool_call\\b", RegexOption.IGNORE_CASE).findAll(modelOutput).count()
        require(callStarts == calls.size) { "A tool_call block is incomplete; close every tool_call before returning." }
        if (calls.isEmpty() && Regex("<(function|parameter)\\s*=", RegexOption.IGNORE_CASE).containsMatchIn(modelOutput)) {
            error("Tool-like output is missing the required <tool_call> envelope.")
        }
        if (calls.isNotEmpty()) {
            val steps = calls.mapIndexed { index, match ->
                val body = match.groupValues[1]
                val functions = functionRegex.findAll(body).toList()
                require(functions.size == 1) { "Tool call #${index + 1} must contain exactly one function name." }
                require(Regex("</function>", RegexOption.IGNORE_CASE).containsMatchIn(body)) {
                    "Tool call #${index + 1} has no closing function tag."
                }
                val tool = functions.single().groupValues[1]
                require(tool in allowedTools) { "Disallowed model tool: $tool" }
                val args = JSONObject()
                val parameterMatches = parameterRegex.findAll(body).toList()
                val parameterStarts = Regex("<parameter\\s*=", RegexOption.IGNORE_CASE).findAll(body).count()
                require(parameterStarts == parameterMatches.size) {
                    "Tool call #${index + 1} contains an incomplete parameter tag."
                }
                parameterMatches.forEach { parameter ->
                    val name = parameter.groupValues[1]
                    val value = decodeXmlValue(parameter.groupValues[2].trim())
                    require(!args.has(name)) { "Duplicate parameter $name in $tool." }
                    args.put(name, coerceValue(name, value))
                }
                val step = PlannedStep((index + 1).toString(), tool, args)
                AgentToolRegistry.validate(step)?.let { error(it) }
                step
            }
            return AgentPlan("BotPsy tool-call plan", false, emptyList(), steps, modelOutput)
        }

        val thinkStart = modelOutput.indexOf("<think>", ignoreCase = true)
        val thinkEnd = modelOutput.indexOf("</think>", ignoreCase = true)
        if (thinkStart >= 0 && thinkEnd < 0) error("Thinking block is incomplete; no action was produced.")
        val visible = when {
            thinkEnd >= 0 -> modelOutput.substring(thinkEnd + "</think>".length)
            else -> modelOutput
        }.replace(Regex("<\\|(?:im_start|im_end|channel|final)[^>]*>"), "").trim()
        val jsonSource = if (thinkEnd >= 0) visible else modelOutput
        val jsonStart = jsonSource.indexOf('{')
        val jsonPrefix = if (jsonStart >= 0) jsonSource.substring(0, jsonStart).replace("<|channel|>final", "").trim() else "not-json"
        val jsonCandidate = jsonStart >= 0 && jsonPrefix.isEmpty()
        if (modelOutput.isNotBlank() && !jsonCandidate) {
            require(visible.isNotBlank()) { "Model produced neither a tool call nor a final response." }
            val isQuestion = visible.contains('؟') || visible.contains('?') ||
                visible.startsWith("لطفاً") || visible.contains("مشخص کنید") || visible.contains("بفرمایید") ||
                visible.contains("کدام") || visible.contains("چه مقدار")
            if (thinkEnd < 0 && !isQuestion) {
                error("BotPsy thinking block ended before its closing token; output is incomplete.")
            }
            return if (isQuestion) {
                AgentPlan("Clarification requested by BotPsy", true, listOf(visible), emptyList(), modelOutput)
            } else {
                AgentPlan("BotPsy final response", false, emptyList(), emptyList(), modelOutput, visible)
            }
        }

        val root = JSONObject(extractJson(jsonSource))
        val questions = root.optJSONArray("clarification_questions")?.let { array ->
            (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
        }.orEmpty()
        val array = root.optJSONArray("steps")
        val steps = (0 until (array?.length() ?: 0)).map { i ->
            val item = array!!.getJSONObject(i)
            val tool = item.getString("tool")
            require(tool in allowedTools) { "Disallowed model tool: $tool" }
            val step = PlannedStep(item.optString("id", "step-" + (i + 1)), tool, item.optJSONObject("arguments") ?: JSONObject())
            AgentToolRegistry.validate(step)?.let { error(it) }
            step
        }
        val needs = root.optBoolean("needs_clarification", false)
        require(needs || steps.isNotEmpty()) { "Model produced no executable steps." }
        return AgentPlan(root.optString("summary", "Plan generated."), needs, questions, steps, modelOutput)
    }

    private fun decodeXmlValue(raw: String): String {
        // Decode ampersand last so an intentionally escaped entity is decoded only once.
        return raw.replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
    }

    private fun coerceValue(name: String, raw: String): Any {
        if (name in setOf("quantity", "unit_price_toman", "expected_total_toman")) {
            val asciiDigits = raw.map { ch ->
                when (ch) {
                    in '۰'..'۹' -> ('0'.code + (ch.code - '۰'.code)).toChar()
                    in '٠'..'٩' -> ('0'.code + (ch.code - '٠'.code)).toChar()
                    else -> ch
                }
            }.joinToString("")
            return asciiDigits.replace(",", "").replace("_", "").replace("٬", "").toLongOrNull()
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
