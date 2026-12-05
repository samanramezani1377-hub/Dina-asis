package com.samanramezani.dina.agent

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

    @Test fun acceptsJsonClarification() {
        val plan = AgentPlanParser.parse("""{"summary":"اطلاعات ناقص","needs_clarification":true,"clarification_questions":["نام مشتری چیست؟"],"steps":[]}""")
        assertTrue(plan.needsClarification)
        assertEquals(1, plan.questions.size)
    }

    @Test fun parsesBotPsyXmlToolCallsAndNumericParameters() {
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

    @Test(expected = IllegalArgumentException::class) fun rejectsUnknownBotPsyFunctions() {
        AgentPlanParser.parse("<tool_call><function=transfer_money><parameter=amount>500</parameter></function></tool_call>")
    }

    @Test fun doesNotExposeThinkingAsClarificationWhenOutputIsTruncated() {
        val plan = AgentPlanParser.parse("<think>Let me inspect the available tools and decide what to call...")
        assertTrue(plan.needsClarification)
        assertEquals("مدل نتوانست فراخوانی ابزار معتبری تولید کند؛ پاسخ ناقص بود.", plan.questions.single())
    }

    @Test fun treatsPlainBotPsyTextAsClarification() {
        val plan = AgentPlanParser.parse("لطفاً مبلغ فاکتور را مشخص کنید.")
        assertTrue(plan.needsClarification)
        assertTrue(plan.questions.single().contains("مبلغ"))
        assertTrue(plan.steps.isEmpty())
    }
}
