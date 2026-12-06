package com.samanramezani.dina.agent

import org.json.JSONObject
import com.woogit.aicore.runtime.android.NativeAssistantMessage

/** Parses LFM3 XML tool calls or a normal final/clarification response. */
object AgentPlanParser {
    private val allowedTools = AgentToolRegistry.names()
    private val toolCallRegex = Regex("<tool_call>(.*?)</tool_call>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val functionRegex = Regex("<function\\s*=\\s*([a-zA-Z0-9_]+)\\s*>", RegexOption.IGNORE_CASE)
    private val parameterRegex = Regex("<parameter\\s*=\\s*([a-zA-Z0-9_]+)\\s*>(.*?)</parameter>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

    /**
     * Production LFM3 path: consumes the structured message emitted by llama.cpp.
     * No ChatML, thinking, or XML transport markers are interpreted in Kotlin.
     */
    fun parse(message: NativeAssistantMessage, maxToolCalls: Int? = null): AgentPlan {
        require(message.role == "assistant") { "Native chat parser returned a non-assistant message." }
        if (message.toolCalls.isNotEmpty()) {
            val selected = if (maxToolCalls == null) message.toolCalls else message.toolCalls.take(maxToolCalls.coerceAtLeast(1))
            val steps = selected.mapIndexed { index, call ->
                require(call.name in allowedTools) { "Disallowed model tool: ${call.name}" }
                val args = try {
                    JSONObject(call.arguments)
                } catch (t: Throwable) {
                    throw IllegalArgumentException("Native tool arguments for ${call.name} are not valid JSON: ${t.message}", t)
                }
                val step = PlannedStep((index + 1).toString(), call.name, args)
                AgentToolRegistry.validate(step)?.let { error(it) }
                step
            }
            return AgentPlan("LFM3 native tool-call plan", false, emptyList(), steps, message.content)
        }

        val visible = message.content.trim()
        if (visible.startsWith("<clarification>", ignoreCase = true) &&
            visible.endsWith("</clarification>", ignoreCase = true)) {
            val question = visible.substringAfter(">", "").substringBeforeLast("</clarification>").trim()
            require(question.isNotBlank()) { "Clarification content is empty." }
            return AgentPlan("Clarification requested by LFM3", true, listOf(question), emptyList(), message.content)
        }
        require(visible.isNotBlank()) {
            "Native assistant message contains neither a tool call, clarification, nor final content."
        }
        require(!(visible.startsWith("{") && visible.endsWith("}"))) {
            "LFM3 returned a JSON plan as plain content instead of native structured tool_calls."
        }
        return AgentPlan("LFM3 native final response", false, emptyList(), emptyList(), message.content, visible)
    }

    fun parse(modelOutput: String, maxToolCalls: Int? = null): AgentPlan {
        val allCalls = toolCallRegex.findAll(modelOutput).toList()
        val callStarts = Regex("<tool_call\\b", RegexOption.IGNORE_CASE).findAll(modelOutput).count()
        require(callStarts == allCalls.size) { "A tool_call block is incomplete; close every tool_call before returning." }
        val calls = if (maxToolCalls == null) allCalls else allCalls.take(maxToolCalls.coerceAtLeast(1))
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
            return AgentPlan("LFM3 tool-call plan", false, emptyList(), steps, modelOutput)
        }

        val thinkStart = modelOutput.indexOf("<think>", ignoreCase = true)
        val thinkEnd = modelOutput.indexOf("</think>", ignoreCase = true)
        if (thinkStart >= 0 && thinkEnd < 0) error("Thinking block is incomplete; no action was produced.")

        // LFM3's normal assistant response is plain message content after </think>.
        // Only clarification needs a task-level marker; final answers do not need a custom wrapper.
        val visibleSource = if (thinkEnd >= 0) {
            modelOutput.substring(thinkEnd + "</think>".length)
        } else {
            modelOutput
        }
        val visible = visibleSource
            .replace(Regex("<\\|(?:im_end|endoftext)\\|>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<\\|channel\\|>\\s*final", RegexOption.IGNORE_CASE), "")
            .replace(Regex("</\\|(?:channel|im_end)\\|>", RegexOption.IGNORE_CASE), "")
            .replace("</answer>", "", ignoreCase = true)
            .trim()

        val clarificationMatch = Regex(
            "<clarification\\s*>(.*?)</clarification>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).find(visible)
        val legacyFinalMatch = Regex(
            "<final_answer\\s*>(.*?)</final_answer>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).find(visible)
        require(clarificationMatch == null || legacyFinalMatch == null) {
            "Model output cannot contain both clarification and final_answer."
        }
        if (clarificationMatch != null) {
            val question = decodeXmlValue(clarificationMatch.groupValues[1].trim())
            require(question.isNotBlank()) { "Clarification tag is empty." }
            return AgentPlan("Clarification requested by LFM3", true, listOf(question), emptyList(), modelOutput)
        }
        if (legacyFinalMatch != null) {
            val finalText = decodeXmlValue(legacyFinalMatch.groupValues[1].trim())
            require(finalText.isNotBlank()) { "Final answer is empty." }
            return AgentPlan("LFM3 final response", false, emptyList(), emptyList(), modelOutput, finalText)
        }

        val jsonStart = visible.indexOf('{')
        val jsonPrefix = if (jsonStart >= 0) visible.substring(0, jsonStart).trim() else "not-json"
        val jsonCandidate = jsonStart >= 0 && jsonPrefix.isEmpty()
        if (!jsonCandidate) {
            val finalText = decodeXmlValue(visible)
            require(finalText.isNotBlank()) { "Model produced neither a tool call nor a final response." }
            return AgentPlan("LFM3 final response", false, emptyList(), emptyList(), modelOutput, finalText)
        }

        val root = JSONObject(extractJson(visible))
        val questions = root.optJSONArray("clarification_questions")?.let { array ->
            (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
        }.orEmpty()
        val array = root.optJSONArray("steps")
        val steps = (0 until (array?.length() ?: 0)).map { i ->
            val item = array!!.getJSONObject(i)
            val tool = item.getString("tool")
            require(tool in allowedTools) { "Disallowed model tool: $tool" }
            val step = PlannedStep((i + 1).toString(), tool, item.optJSONObject("arguments") ?: JSONObject())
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
