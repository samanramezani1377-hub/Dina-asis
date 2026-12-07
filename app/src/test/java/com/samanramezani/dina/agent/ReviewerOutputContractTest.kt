package com.samanramezani.dina.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReviewerOutputContractTest {
    @Test fun continuationCacheRequiresAnExactSerializedPrefix() {
        assertTrue(isExactContinuationPrefix("system+evidence", "system+evidence+assistant+retry"))
        assertFalse(isExactContinuationPrefix("system+assistant", "system+evidence+assistant+retry"))
        assertFalse(isExactContinuationPrefix("", "system+evidence+assistant"))
    }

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

    @Test fun validatesContentReturnedByNativeMessageParser() {
        assertEquals("APPROVE", ReviewerOutputContract.parseAndValidate(valid()).getString("decision"))
    }

    @Test fun rejectsTransportMarkersWhenPassedAsAssistantContent() {
        val raw = "<|im_start|>assistant\\n" + valid() + "<|im_end|>"
        try {
            ReviewerOutputContract.parseAndValidate(raw)
            fail("Transport markers must be removed by the native parser, not Kotlin")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("exactly one JSON object"))
        }
    }

    @Test fun rejectsTruncatedJson() {
        try {
            ReviewerOutputContract.parseAndValidate(valid().dropLast(2))
            fail("Expected truncated JSON to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("JSON object"))
        }
    }

    @Test fun rejectsProseBeforeJson() {
        try {
            ReviewerOutputContract.parseAndValidate("Here is the result: " + valid())
            fail("Expected surrounding prose to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("exactly one JSON object"))
        }
    }

    @Test fun rejectsLfm3TransportEnvelopeInTheJsonValidator() {
        val raw = valid() + "</|channel|>final</answer>"
        try {
            ReviewerOutputContract.parseAndValidate(raw)
            fail("Native parser must remove transport envelope before JSON validation")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("exactly one JSON object"))
        }
    }

    @Test fun rejectsNaturalLanguageAfterJson() {
        try {
            ReviewerOutputContract.parseAndValidate(valid() + "\nThe answer is approved.")
            fail("Natural-language commentary after JSON must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("exactly one JSON object"))
        }
    }

    @Test fun rejectsMultipleJsonObjects() {
        try {
            ReviewerOutputContract.parseAndValidate(valid() + valid())
            fail("Expected multiple objects to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("extra content"))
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

    @Test fun reviewerPromptUsesTypedMessagesAndSevenFieldContractWithoutTransportTokens() {
        val messages = ReviewerOutputContract.buildMessages(JSONObject().put("original_user_request", "فاکتور بساز"))
        assertEquals(listOf("system", "user"), messages.map { it.role })
        assertFalse(messages.first().content.contains("<|im_start|>"))
        assertFalse(messages.first().content.contains("</think>"))
        assertTrue(messages.first().content.contains("\"decision\": \"APPROVE\""))
        assertFalse(messages.first().content.contains("confirmation_allowed"))
        assertFalse(messages.first().content.contains("approved_invoice_id"))
        assertFalse(messages.first().content.contains("detailed_analysis"))
    }

    @Test fun retryPromptIncludesPreviousFormatErrorWithoutAssumingPriorDecision() {
        val messages = ReviewerOutputContract.buildMessages(JSONObject().put("original_user_request", "فاکتور بساز"), "JSON incomplete")
        assertTrue(messages.last().content.contains("PREVIOUS_OUTPUT_FORMAT_ERROR"))
        assertTrue(messages.last().content.contains("do not assume the previous decision was correct"))
    }
}
