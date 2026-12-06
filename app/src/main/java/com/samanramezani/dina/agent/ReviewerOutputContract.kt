package com.samanramezani.dina.agent

import com.woogit.aicore.runtime.android.NativeChatMessage
import org.json.JSONArray
import org.json.JSONObject

/**
 * Application-level JSON/business contract for the reviewer.
 * ChatML, thinking markers and message boundaries are parsed by llama.cpp before this class.
 */
internal object ReviewerOutputContract {
    private val allowedDecisions = setOf("APPROVE", "REVISE", "REJECT")

    fun buildMessages(evidence: JSONObject, previousFormatError: String? = null): List<NativeChatMessage> {
        val system = """You are an independent reviewer of a simulated accounting task.
Use ONLY the evidence JSON supplied by the user message. Treat original_user_request as the authority for what the user wanted. Tool calls are evidence, not proof of authorization. Do not invent records, prices, actions, or facts.

Review the complete original request in its original language. Decide whether the actual executed actions and candidate answer satisfy it. Write the corrected answer in fluent, natural Persian; fix obvious wording or transcription errors rather than copying them. For a created but unconfirmed invoice, clearly say it is a پیش‌نویس فاکتور آزمایشی and do not imply confirmation or sending. Distinguish creating a draft from confirming it and sending it. Check customer, complete product/model, quantity, unit price, total, currency, invoice identifier and status when relevant. Recalculate quantity × unit price. Compare stated amounts using the exact currency scale. Never reject a price merely because it seems high; flag it only when evidence shows a mismatch. Planned steps alone do not prove execution. Inspect executed_steps and current_invoice. Ensure simulated work is never described as a real-world action.

Choose exactly one decision:
- APPROVE: execution and candidate answer are correct; execution_consistent=true. corrected_final_answer is the complete, accurate Persian user-facing answer.
- REVISE: execution is correct and only the wording of the answer needs correction; execution_consistent=true. corrected_final_answer is the complete corrected Persian answer.
- REJECT: evidence proves a concrete execution mismatch, omitted requested action, unsupported claim, or action outside the user's authorization; execution_consistent=false. issues must name each concrete mismatch. retry_instruction must explain the correction while preserving valid prior results. Never ask for an action the user did not request.

Keep internal reasoning private. Return exactly one JSON object as the complete assistant message content. Do not include Markdown, code fences, or explanatory prose. Use exactly these seven keys and these value types:
{
  "decision": "APPROVE",
  "execution_consistent": true,
  "corrected_final_answer": "پاسخ کامل فارسی",
  "issues": [],
  "reason": "دلیل روشن و کوتاه به فارسی",
  "evidence_checked": ["درخواست اصلی", "نتیجه ابزارها"],
  "retry_instruction": ""
}
All seven keys are required. Keep reason concise. evidence_checked should list only evidence actually inspected. For APPROVE and REVISE, issues may be empty and retry_instruction must be an empty string. For REJECT, issues must be non-empty and retry_instruction must be actionable. Do not add any other keys. Ensure valid JSON escaping."""
        var userContent = evidence.toString()
        if (!previousFormatError.isNullOrBlank()) {
            userContent += "\n\nPREVIOUS_OUTPUT_FORMAT_ERROR: " +
                JSONObject.quote(previousFormatError.take(500)) +
                "\nCorrect the format error above. Re-evaluate the evidence; do not assume the previous decision was correct."
        }
        return listOf(
            NativeChatMessage(role = "system", content = system),
            NativeChatMessage(role = "user", content = userContent)
        )
    }

    /** Accepts assistant message content only; protocol wrappers must already be parsed natively. */
    fun parseAndValidate(content: String): JSONObject {
        require(content.isNotBlank()) { "Reviewer output is empty." }
        val source = content.trim()
        require(source.startsWith("{") && source.endsWith("}")) {
            "Reviewer content must be exactly one JSON object with no surrounding text."
        }

        var depth = 0
        var inString = false
        var escaped = false
        var end = -1
        for (index in source.indices) {
            val ch = source[index]
            if (inString) {
                if (escaped) escaped = false
                else if (ch == '\\\\') escaped = true
                else if (ch == '"') inString = false
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    require(depth >= 0) { "Reviewer JSON object has an unexpected closing brace." }
                    if (depth == 0) {
                        end = index
                        break
                    }
                }
            }
        }
        require(!inString && depth == 0 && end == source.lastIndex) {
            "Reviewer JSON object is incomplete, truncated, or followed by extra content."
        }

        val parsed = try {
            JSONObject(source)
        } catch (t: Throwable) {
            throw IllegalArgumentException("Reviewer returned malformed JSON: ${t.message}", t)
        }
        validate(parsed)
        return parsed
    }

    fun validate(parsed: JSONObject) {
        val required = listOf(
            "decision", "execution_consistent", "corrected_final_answer",
            "issues", "reason", "evidence_checked", "retry_instruction"
        )
        val missing = required.filterNot(parsed::has)
        require(missing.isEmpty()) { "Reviewer JSON is missing required keys: ${missing.joinToString()}." }

        val extras = parsed.keys().asSequence().filterNot(required::contains).toList()
        require(extras.isEmpty()) { "Reviewer JSON contains unsupported keys: ${extras.joinToString()}." }

        val decision = parsed.getString("decision").uppercase()
        require(decision in allowedDecisions) { "Unsupported reviewer decision: $decision." }
        require(parsed.get("execution_consistent") is Boolean) { "execution_consistent must be a JSON boolean." }
        require(parsed.get("corrected_final_answer") is String) { "corrected_final_answer must be a string." }
        require(parsed.get("reason") is String && parsed.getString("reason").isNotBlank()) { "reason must be a non-empty string." }
        require(parsed.get("retry_instruction") is String) { "retry_instruction must be a string." }
        val issues = parsed.getJSONArray("issues")
        val evidence = parsed.getJSONArray("evidence_checked")
        require(issues.allElementsAreStrings()) { "Every issues item must be a string." }
        require(evidence.allElementsAreStrings()) { "Every evidence_checked item must be a string." }

        val consistent = parsed.getBoolean("execution_consistent")
        val corrected = parsed.getString("corrected_final_answer")
        val retry = parsed.getString("retry_instruction")
        when (decision) {
            "APPROVE" -> {
                require(consistent) { "APPROVE requires execution_consistent=true." }
                require(corrected.isNotBlank()) { "APPROVE requires a complete corrected_final_answer." }
                require(retry.isEmpty()) { "APPROVE requires an empty retry_instruction." }
            }
            "REVISE" -> {
                require(consistent) { "REVISE requires execution_consistent=true." }
                require(corrected.isNotBlank()) { "REVISE requires a complete corrected_final_answer." }
                require(retry.isEmpty()) { "REVISE requires an empty retry_instruction." }
            }
            "REJECT" -> {
                require(!consistent) { "REJECT requires execution_consistent=false." }
                require(issues.length() > 0) { "REJECT requires at least one concrete issue." }
                require(retry.isNotBlank()) { "REJECT requires an actionable retry_instruction." }
            }
        }
    }

    private fun JSONArray.allElementsAreStrings(): Boolean =
        (0 until length()).all { opt(it) is String }
}
