package com.samanramezani.dina.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * Strict, independently testable contract for the final-result reviewer.
 * The model returns only the decision payload; runtime metadata is added by the engine.
 */
internal object ReviewerOutputContract {
    private val thinkBlock = Regex("<think\\b[^>]*>.*?</think>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    // Ignore only known ChatML/LFM3 transport wrappers outside the JSON payload.
    // Arbitrary natural-language commentary remains a contract violation.
    private val protocolEnvelope = Regex("""(?:<\|(?:startoftext|im_start|im_end|endoftext|channel|meta_sep|meta_start)\|>|</\|(?:startoftext|im_start|im_end|endoftext|channel|meta_sep|meta_start)\|>)(?:assistant|user|system|tool|analysis|final)?|</answer>""", RegexOption.IGNORE_CASE)
    private val allowedDecisions = setOf("APPROVE", "REVISE", "REJECT")

    fun buildPrompt(evidence: JSONObject, previousFormatError: String? = null): String = buildString {
        append("<|startoftext|><|im_start|>system\n")
        append(
            """You are an independent reviewer of a simulated accounting task.
Use ONLY the evidence JSON supplied by the user message. Treat original_user_request as the authority for what the user wanted. Tool calls are evidence, not proof of authorization. Do not invent records, prices, actions, or facts.

Review the complete original request in its original language. Decide whether the actual executed actions and candidate answer satisfy it. Write the corrected answer in fluent, natural Persian; fix obvious wording or transcription errors rather than copying them. For a created but unconfirmed invoice, clearly say it is a پیش‌نویس فاکتور آزمایشی and do not imply confirmation or sending. Distinguish creating a draft from confirming it and sending it. Check customer, complete product/model, quantity, unit price, total, currency, invoice identifier and status when relevant. Recalculate quantity × unit price. Compare stated amounts using the exact currency scale. Never reject a price merely because it seems high; flag it only when evidence shows a mismatch. Planned steps alone do not prove execution. Inspect executed_steps and current_invoice. Ensure simulated work is never described as a real-world action.

Choose exactly one decision:
- APPROVE: execution and candidate answer are correct; execution_consistent=true. corrected_final_answer is the complete, accurate Persian user-facing answer.
- REVISE: execution is correct and only the wording of the answer needs correction; execution_consistent=true. corrected_final_answer is the complete corrected Persian answer.
- REJECT: evidence proves a concrete execution mismatch, omitted requested action, unsupported claim, or action outside the user's authorization; execution_consistent=false. issues must name each concrete mismatch. retry_instruction must explain the correction while preserving valid prior results. Never ask for an action the user did not request.

Keep any internal reasoning private and brief. Close the thinking block with </think>, then output one compact JSON object as the complete final message. Do not expose chain-of-thought, Markdown, code fences, or explanatory prose before or after the JSON. The runtime may append standard LFM3 message-ending tokens; those are transport markers, not part of the JSON. Use exactly these seven keys and these value types:
{
  "decision": "APPROVE",
  "execution_consistent": true,
  "corrected_final_answer": "پاسخ کامل فارسی",
  "issues": [],
  "reason": "دلیل روشن و کوتاه به فارسی",
  "evidence_checked": ["درخواست اصلی", "نتیجه ابزارها"],
  "retry_instruction": ""
}
All seven keys are required. Keep reason concise. evidence_checked should list only evidence actually inspected. For APPROVE and REVISE, issues may be empty and retry_instruction must be an empty string. For REJECT, issues must be non-empty and retry_instruction must be actionable. Do not add any other keys. Ensure valid JSON escaping and close the object.""".trimIndent()
        )
        append("\n<|im_end|>\n<|im_start|>user\n")
        append(evidence.toString())
        if (!previousFormatError.isNullOrBlank()) {
            append("\n\nPREVIOUS_OUTPUT_FORMAT_ERROR: ")
            append(JSONObject.quote(previousFormatError.take(500)))
            append("\nCorrect the format error above. Re-evaluate the evidence; do not assume the previous decision was correct.")
        }
        append("\n<|im_end|>\n<|im_start|>assistant\n<think>\n")
    }

    /**
     * Accepts an optional closed think block and known ChatML/LFM3 transport wrappers.
     * Requires exactly one JSON object; arbitrary prose before or after it is rejected.
     * Never truncates at the first im_end.
     */
    fun parseAndValidate(raw: String): JSONObject {
        require(raw.isNotBlank()) { "Reviewer output is empty." }
        val source = thinkBlock.replace(raw, " ").trim()
        require(!source.contains("<think", ignoreCase = true)) {
            "Reviewer thinking block is unclosed; output may be truncated."
        }

        val objects = mutableListOf<String>()
        var start = -1
        var depth = 0
        var inString = false
        var escaped = false
        for (index in source.indices) {
            val ch = source[index]
            if (start < 0) {
                if (ch == '{') {
                    start = index
                    depth = 1
                    inString = false
                    escaped = false
                }
                continue
            }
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
                        objects += source.substring(start, index + 1)
                        start = -1
                    }
                }
            }
        }
        require(start < 0 && depth == 0) { "Reviewer JSON object is incomplete or truncated." }
        require(objects.size == 1) { "Reviewer must return exactly one JSON object; found ${objects.size}." }

        val candidate = objects.single()
        val objectStart = source.indexOf(candidate)
        val outside = (source.substring(0, objectStart) + source.substring(objectStart + candidate.length)).trim()
        val unexplainedOutside = protocolEnvelope.replace(outside, "").trim()
        require(unexplainedOutside.isEmpty()) {
            "Reviewer returned text outside the JSON object (after removing known protocol wrappers)."
        }

        val parsed = try {
            JSONObject(candidate)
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
