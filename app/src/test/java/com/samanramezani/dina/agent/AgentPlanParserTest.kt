package com.samanramezani.dina.agent

import org.json.JSONObject
import com.woogit.aicore.runtime.android.NativeAssistantMessage
import com.woogit.aicore.runtime.android.NativeChatToolCall
import org.junit.Assert.*
import org.junit.Test

class AgentPlanParserTest {
    @Test fun parsesJsonWrappedInModelText() {
        val plan = AgentPlanParser.parse("""<|channel|>final
            {"summary":"ساخت فاکتور","needs_clarification":false,"clarification_questions":[],"steps":[{"id":"1","tool":"find_customer","arguments":{"name":"آقای فلانی"}}]}""")
        assertEquals("ساخت فاکتور", plan.summary)
        assertEquals("find_customer", plan.steps.single().tool)
    }

    @Test(expected = IllegalArgumentException::class) fun rejectsUnknownJsonTools() {
        AgentPlanParser.parse("""{"summary":"x","needs_clarification":false,"steps":[{"tool":"send_real_email","arguments":{}}]}""")
    }

    @Test fun parserReassignsSequentialIdsInsteadOfTrustingRepeatedModelIds() {
        val plan = AgentPlanParser.parse("""{"summary":"multi","needs_clarification":false,"steps":[
            {"id":"1","tool":"find_customer","arguments":{"name":"اول"}},
            {"id":"1","tool":"find_customer","arguments":{"name":"دوم"}},
            {"id":"1","tool":"find_customer","arguments":{"name":"سوم"}}
        ]}""")
        assertEquals(listOf("1", "2", "3"), plan.steps.map { it.id })
    }

    @Test fun acceptsJsonClarification() {
        val plan = AgentPlanParser.parse("""{"summary":"اطلاعات ناقص","needs_clarification":true,"clarification_questions":["نام مشتری چیست؟"],"steps":[]}""")
        assertTrue(plan.needsClarification)
        assertEquals(1, plan.questions.size)
    }

    @Test fun parsesLFM3XmlToolCallsAndNumericParameters() {
        val raw = """
            <tool_call>
            <function=find_customer>
            <parameter=name>آقای احمدی</parameter>
            </function>
            </tool_call>
            <tool_call>
            <function=find_product>
            <parameter=name>سرویس خواب</parameter>
            <parameter=quantity>2</parameter>
            <parameter=unit_price_toman>61800000</parameter>
            </function>
            </tool_call>
        """.trimIndent()
        val plan = AgentPlanParser.parse(raw)
        assertEquals(2, plan.steps.size)
        assertEquals("find_customer", plan.steps[0].tool)
        assertEquals("آقای احمدی", plan.steps[0].arguments.getString("name"))
        assertEquals(2L, plan.steps[1].arguments.getLong("quantity"))
        assertEquals(61800000L, plan.steps[1].arguments.getLong("unit_price_toman"))
    }

    @Test(expected = IllegalArgumentException::class) fun rejectsUnknownLFM3Functions() {
        AgentPlanParser.parse("<tool_call><function=transfer_money><parameter=amount>500</parameter></function></tool_call>")
    }

    @Test(expected = IllegalStateException::class)
    fun rejectsAnIncompleteThinkingBlockSoTheAgentCanRetry() {
        AgentPlanParser.parse("<think>Let me inspect the available tools and decide what to call...")
    }

    @Test
    fun parsesNativeFinalContentWithReasoningAlreadySeparated() {
        val message = NativeAssistantMessage(
            role = "assistant",
            content = "فاکتور آزمایشی آماده شد.",
            reasoningContent = "internal reasoning",
            toolCalls = emptyList()
        )
        val plan = AgentPlanParser.parse(message)
        assertEquals("فاکتور آزمایشی آماده شد.", plan.finalAnswer)
        assertTrue(plan.steps.isEmpty())
    }

    @Test
    fun parsesUntaggedPlainTextAsFinalAnswer() {
        val plan = AgentPlanParser.parse("The model returned a normal plain-text answer.")
        assertFalse(plan.needsClarification)
        assertEquals("The model returned a normal plain-text answer.", plan.finalAnswer)
        assertTrue(plan.steps.isEmpty())
    }

    @Test fun parsesExplicitLFM3ClarificationTag() {
        val plan = AgentPlanParser.parse("<clarification>لطفاً مبلغ فاکتور را مشخص کنید.</clarification>")
        assertTrue(plan.needsClarification)
        assertTrue(plan.questions.single().contains("مبلغ"))
        assertTrue(plan.steps.isEmpty())
    }

    @Test fun parsesPlainLfm3FinalMessageAfterThinking() {
        val plan = AgentPlanParser.parse("reasoning</think>\n\nفاکتور آزمایشی آماده شد.<|im_end|>")
        assertFalse(plan.needsClarification)
        assertEquals("فاکتور آزمایشی آماده شد.", plan.finalAnswer)
    }

    @Test fun optionalFollowUpQuestionDoesNotTurnACompletedAnswerIntoClarification() {
        val plan = AgentPlanParser.parse("reasoning</think>\n\nفاکتور آزمایشی با مبلغ ۶۱٬۸۰۰٬۰۰۰ تومان آماده شد.\nآیا می‌خواهید آن را تأیید کنم؟")
        assertFalse(plan.needsClarification)
        assertTrue(plan.finalAnswer!!.contains("آیا می‌خواهید"))
    }

    @Test fun directMissingInformationQuestionRemainsClarification() {
        val plan = AgentPlanParser.parse("reasoning</think>\n\n<clarification>نام مشتری چیست؟</clarification>")
        assertTrue(plan.needsClarification)
        assertEquals("نام مشتری چیست؟", plan.questions.single())
    }

    @Test fun Lfm3CanLimitExecutionToTheFirstToolCallAndReplanAfterItsResult() {
        val raw = "<tool_call><function=find_customer><parameter=name>اول</parameter></function></tool_call>" +
            "<tool_call><function=find_product><parameter=name>دوم</parameter></function></tool_call>"
        val plan = AgentPlanParser.parse(raw, maxToolCalls = 1)
        assertEquals(1, plan.steps.size)
        assertEquals("find_customer", plan.steps.single().tool)
    }

    @Test fun allowsCalculateTotalWithoutOverrides() {
        val plan = AgentPlanParser.parse("<tool_call><function=calculate_total>\n</function></tool_call>")
        assertEquals("calculate_total", plan.steps.single().tool)
    }

    @Test fun allowsProductLookupBeforeQuantityAndPriceAreKnown() {
        val step = AgentPlanParser.parse(
            "<tool_call><function=find_product><parameter=name>سرویس خواب</parameter></function></tool_call>"
        ).steps.single()
        assertEquals("سرویس خواب", step.arguments.getString("name"))
        assertFalse(step.arguments.has("quantity"))
        assertFalse(step.arguments.has("unit_price_toman"))
    }

    @Test fun exposesLfm3ToolDefinitionsInTheExpectedBareFunctionShape() {
        val first = JSONObject(AgentToolRegistry.promptToolsJsonLfm3().lineSequence().first())
        assertEquals("find_customer", first.getString("name"))
        assertTrue(first.has("description"))
        assertTrue(first.has("parameters"))
        assertFalse(first.has("type"))
        assertFalse(first.has("function"))
    }

    @Test fun exposesToolSchemasWithoutConstrainingModelGeneration() {
        val schemas = AgentToolRegistry.promptToolsJson()
        assertTrue(schemas.contains("calculate_total"))
        assertFalse(schemas.contains("expected_total_toman"))
        assertTrue(schemas.contains("find_customer"))
        assertTrue(schemas.contains("send_invoice"))
    }

    @Test fun parsesEscapedXmlValuesAndPersianDigitsWithoutGrammarConstraints() {
        val raw = """
            <tool_call>
            <function=find_product>
            <parameter=name>سرویس &lt;مدل&gt; &amp; تخت</parameter>
            <parameter=quantity>۲</parameter>
            <parameter=unit_price_toman>۶۱٬۸۰۰٬۰۰۰</parameter>
            </function>
            </tool_call>
        """.trimIndent()
        val step = AgentPlanParser.parse(raw).steps.single()
        assertEquals("سرویس <مدل> & تخت", step.arguments.getString("name"))
        assertEquals(2L, step.arguments.getLong("quantity"))
        assertEquals(61800000L, step.arguments.getLong("unit_price_toman"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsAnUnclosedToolCallAndReturnsAParserErrorForModelFeedback() {
        AgentPlanParser.parse("<tool_call><function=find_customer><parameter=name>احمدی</parameter></function>")
    }

    @Test fun allowsDirectInvoiceCreationWithoutASeparateCalculationStep() {
        val step = AgentPlanParser.parse("<tool_call><function=create_invoice></function></tool_call>").steps.single()
        assertEquals("create_invoice", step.tool)
        assertTrue(step.arguments.length() == 0)
    }

    @Test fun exposesToolDefinitionsInNativeLlamaCppSchemaShape() {
        val tools = org.json.JSONArray(AgentToolRegistry.nativeToolsJson())
        val first = tools.getJSONObject(0)
        assertEquals("function", first.getString("type"))
        assertEquals("find_customer", first.getJSONObject("function").getString("name"))
        assertTrue(first.getJSONObject("function").has("parameters"))
    }


    @Test(expected = IllegalArgumentException::class)
    fun rejectsJsonPlanWhenNativeParserDidNotExtractToolCalls() {
        AgentPlanParser.parse(NativeAssistantMessage("assistant", """{"steps":[]}""", "", emptyList()))
    }


    @Test fun exposesLiveAccountingToolsForSharedManualAndAiWorkspace() {
        val names = AgentToolRegistry.names()
        listOf(
            "list_accounts", "list_journals", "set_account_status", "create_account",
            "create_journal_draft", "create_multi_line_journal_draft", "post_journal", "trial_balance", "general_ledger",
            "create_fiscal_year", "create_period", "close_period", "reopen_period",
            "close_fiscal_year", "reopen_fiscal_year"
        ).forEach { assertTrue("Missing tool: $it", it in names) }
    }

    @Test fun validatesLiveJournalDraftToolArgumentsAndPositiveTomanAmount() {
        val valid = PlannedStep("1", "create_journal_draft", org.json.JSONObject()
            .put("date_iso", "2026-12-12")
            .put("description", "هزینه حمل")
            .put("debit_account_code", "5000")
            .put("credit_account_code", "1000")
            .put("amount_toman", 250000L))
        assertNull(AgentToolRegistry.validate(valid))

        val invalid = PlannedStep("2", "create_journal_draft", org.json.JSONObject()
            .put("date_iso", "2026-12-12")
            .put("description", "هزینه حمل")
            .put("debit_account_code", "5000")
            .put("credit_account_code", "1000")
            .put("amount_toman", 0L))
        assertNotNull(AgentToolRegistry.validate(invalid))
    }

    @Test fun validatesMultiLineJournalToolContract() {
        val valid = PlannedStep("multi", "create_multi_line_journal_draft", org.json.JSONObject()
            .put("date_iso", "2026-12-12")
            .put("description", "ثبت هزینه و مالیات")
            .put("lines_json", """[{"account_code":"5000","side":"DEBIT","amount_toman":1000},{"account_code":"2100","side":"CREDIT","amount_toman":1000}]"""))
        assertNull(AgentToolRegistry.validate(valid))
        val missing = PlannedStep("multi-missing", "create_multi_line_journal_draft", org.json.JSONObject()
            .put("date_iso", "2026-12-12").put("description", "سند"))
        assertNotNull(AgentToolRegistry.validate(missing))
    }
    @Test fun validatesBusinessPartnerTools() {
        val create = PlannedStep("partner-create", "create_business_partner", org.json.JSONObject()
            .put("name", "شرکت آزمایشی").put("kind", "SUPPLIER"))
        assertNull(AgentToolRegistry.validate(create))
        val missingName = PlannedStep("partner-invalid", "create_business_partner", org.json.JSONObject()
            .put("kind", "CUSTOMER"))
        assertNotNull(AgentToolRegistry.validate(missingName))
        val supplier = PlannedStep("supplier-find", "find_supplier", org.json.JSONObject()
            .put("name", "تأمین‌کننده نمونه"))
        assertNull(AgentToolRegistry.validate(supplier))
    }

}
