package com.samanramezani.dina.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReviewerOutputContractTest {
    private fun valid(decision: String = "APPROVE"): String = when (decision) {
        "APPROVE" -> """{"decision":"APPROVE","execution_consistent":true,"corrected_final_answer":"فاکتور آزمایشی با مبلغ ۶۱٬۸۰۰٬۰۰۰ تومان آماده شد.","issues":[],"reason":"عملیات با درخواست و شواهد مطابقت دارد.","evidence_checked":["درخواست اصلی","نتیجه ابزارها","فاکتور فعلی"],"retry_instruction":""}"""
        "REVISE" -> """{"decision":"REVISE","execution_consistent":true,"corrected_final_answer":"فاکتور به‌صورت آزمایشی ساخته شد و هنوز ارسال نشده است.","issues":[],"reason":"فقط متن پاسخ نیاز به اصلاح داشت.","evidence_checked":["درخواست اصلی","وضعیت فاکتور"],"retry_instruction":""}"""
        else -> """{"decision":"REJECT","execution_consistent":false,"corrected_final_answer":"","issues":["مبلغ فاکتور با مبلغ صریح درخواست متفاوت است."],"reason":"شواهد اختلاف مبلغ را نشان می‌دهد.","evidence_checked":["درخواست اصلی","مبلغ ثبت‌شده"],"retry_instruction":"مبلغ را از درخواست اصلی استخراج و پیش‌نویس را با مبلغ صحیح اصلاح کن."}"""
    }

    @Test fun parsesApproveJson() {
        assertEquals("APPROVE", ReviewerOutputContract.parseAndValidate(valid()).getString("decision"))
    }

    @Test fun parsesReviseJson() {
        assertEquals("REVISE", ReviewerOutputContract.parseAndValidate(valid("REVISE")).getString("decision"))
    }

    @Test fun parsesRejectJson() {
        assertEquals("REJECT", ReviewerOutputContract.parseAndValidate(valid("REJECT")).getString("decision"))
    }

    @Test fun extractsJsonAfterClosedThinkAndChatMlEndMarker() {
        val raw = "<|im_start|>assistant\n<think>تحلیل داخلی طولانی</think><|channel|>final\n" +
            valid() + "<|im_end|>"
        assertEquals("APPROVE", ReviewerOutputContract.parseAndValidate(raw).getString("decision"))
    }

    @Test fun rejectsUnclosedThinkBlock() {
        val raw = "<think>تحلیل طولانی و ناقص\n" + valid()
        try {
            ReviewerOutputContract.parseAndValidate(raw)
            fail("Expected unclosed think block to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("unclosed"))
        }
    }

    @Test fun rejectsTruncatedJson() {
        try {
            ReviewerOutputContract.parseAndValidate(valid().dropLast(2))
            fail("Expected truncated JSON to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("incomplete"))
        }
    }

    @Test fun rejectsProseBeforeJson() {
        try {
            ReviewerOutputContract.parseAndValidate("Here is the result: " + valid())
            fail("Expected surrounding prose to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("outside"))
        }
    }

    @Test fun acceptsObservedLfm3ClosingProtocolEnvelope() {
        val raw = valid() + "</|channel|>final</answer>"
        assertEquals("APPROVE", ReviewerOutputContract.parseAndValidate(raw).getString("decision"))
    }

    @Test fun rejectsNaturalLanguageAfterJson() {
        try {
            ReviewerOutputContract.parseAndValidate(valid() + "\nThe answer is approved.")
            fail("Natural-language commentary after JSON must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("outside"))
        }
    }

    @Test fun rejectsMultipleJsonObjects() {
        try {
            ReviewerOutputContract.parseAndValidate(valid() + valid())
            fail("Expected multiple objects to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("exactly one"))
        }
    }

    @Test fun rejectsApproveWithFalseConsistency() {
        val broken = valid().replace("\"execution_consistent\":true", "\"execution_consistent\":false")
        try {
            ReviewerOutputContract.parseAndValidate(broken)
            fail("APPROVE with false consistency must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("APPROVE requires"))
        }
    }

    @Test fun rejectsRejectWithoutConcreteIssue() {
        val broken = JSONObject(valid("REJECT"))
            .put("issues", JSONArray())
            .toString()
        try {
            ReviewerOutputContract.parseAndValidate(broken)
            fail("REJECT without issues must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("at least one"))
        }
    }

    @Test fun rejectsObsoleteAndUnknownFields() {
        val broken = valid().replace("\"issues\":", "\"confirmation_allowed\":false,\"issues\":")
        try {
            ReviewerOutputContract.parseAndValidate(broken)
            fail("Obsolete field must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("unsupported keys"))
        }
    }

    @Test fun promptUsesNativeLfm3ThinkingPrefixAndCompactSevenFieldContract() {
        val prompt = ReviewerOutputContract.buildPrompt(JSONObject().put("original_user_request", "فاکتور بساز"))
        assertTrue(prompt.endsWith("<|im_start|>assistant\n<think>\n"))
        assertTrue(prompt.contains("Close the thinking block with </think>"))
        assertTrue(prompt.contains("\"decision\": \"APPROVE\""))
        assertFalse(prompt.contains("confirmation_allowed"))
        assertFalse(prompt.contains("approved_invoice_id"))
        assertFalse(prompt.contains("detailed_analysis"))
    }

    @Test fun retryPromptIncludesPreviousFormatErrorWithoutAssumingPriorDecision() {
        val prompt = ReviewerOutputContract.buildPrompt(JSONObject().put("original_user_request", "فاکتور بساز"), "JSON incomplete")
        assertTrue(prompt.contains("PREVIOUS_OUTPUT_FORMAT_ERROR"))
        assertTrue(prompt.contains("do not assume the previous decision was correct"))
    }
}
