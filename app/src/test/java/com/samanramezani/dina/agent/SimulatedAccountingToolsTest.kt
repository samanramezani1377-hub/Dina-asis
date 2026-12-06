package com.samanramezani.dina.agent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SimulatedAccountingToolsTest {
    @Test fun invoiceRequiresFinalConfirmationBeforeSimulatedSend() {
        val tools = SimulatedAccountingTools()

        val customer = tools.execute(PlannedStep(
            "1", "find_customer", JSONObject().put("name", "آقای احمدی")
        ))
        assertTrue(customer.success)

        val product = tools.execute(PlannedStep(
            "2", "find_product",
            JSONObject().put("name", "سرویس خواب اوونتوس")
                .put("quantity", 1).put("unit_price_toman", 61_800_000L)
        ))
        assertTrue(product.success)

        val total = tools.execute(PlannedStep(
            "3", "calculate_total",
            JSONObject().put("quantity", 1).put("unit_price_toman", 61_800_000L)
        ))
        assertTrue(total.success)
        assertEquals(61_800_000L, total.data.getLong("total_toman"))

        val invoice = tools.execute(PlannedStep("4", "create_invoice", JSONObject()))
        assertTrue(invoice.success)
        assertEquals(61_800_000L, invoice.data.getLong("total_toman"))
        assertEquals("DRAFT_SIMULATED", invoice.data.getString("status"))

        val blockedSend = tools.execute(PlannedStep("5", "send_invoice", JSONObject()))
        assertFalse(blockedSend.success)

        val confirmed = tools.execute(PlannedStep("6","confirm_invoice",JSONObject()), JSONObject().put("review_stage","PRE_CONFIRMATION").put("decision","APPROVE")
            .put("execution_consistent",true).put("confirmation_allowed",true)
            .put("approved_invoice_id",tools.currentInvoiceSnapshot()!!.getString("invoice_id"))
            .put("approved_customer_name","آقای احمدی").put("approved_product_name","سرویس خواب اوونتوس")
            .put("approved_quantity","1").put("approved_total_toman","61800000"))
        assertTrue(confirmed.success)
        assertEquals("CONFIRMED_SIMULATED", confirmed.data.getString("status"))

        val sent = tools.execute(PlannedStep("7", "send_invoice", JSONObject()))
        assertTrue(sent.success)
        assertEquals("SIMULATED_ONLY", sent.data.getString("delivery_status"))
    }

    @Test fun acceptsAlternativeLookupOrderAndDirectInvoiceCreation() {
        val tools = SimulatedAccountingTools()
        assertTrue(tools.execute(PlannedStep(
            "1", "find_product",
            JSONObject().put("name", "سرویس خواب اوونتوس")
                .put("quantity", 1).put("unit_price_toman", 61_800_000L)
        )).success)
        assertTrue(tools.execute(PlannedStep(
            "2", "find_customer", JSONObject().put("name", "آقای احمدی")
        )).success)

        // calculate_total is optional: create_invoice calculates the selected line itself.
        val invoice = tools.execute(PlannedStep("3", "create_invoice", JSONObject()))
        assertTrue(invoice.success)
        assertEquals("DRAFT_SIMULATED", tools.currentInvoiceStatus())
        assertEquals(61_800_000L, invoice.data.getLong("total_toman"))
    }

    @Test fun confirmationToolLeavesRequestAmountValidationToIndependentReviewer() {
        val tools = SimulatedAccountingTools()
        assertTrue(tools.execute(PlannedStep(
            "1", "find_customer", JSONObject().put("name", "آقای احمدی")
        )).success)
        assertTrue(tools.execute(PlannedStep(
            "2", "find_product",
            JSONObject().put("name", "سرویس خواب اوونتوس")
                .put("quantity", 1).put("unit_price_toman", 61_800_000L)
        )).success)
        assertTrue(tools.execute(PlannedStep("3", "create_invoice", JSONObject())).success)

        // The independent reviewer owns amount validation before this state transition.
        val blocked = tools.execute(PlannedStep("4","confirm_invoice",JSONObject()))
        assertFalse(blocked.success)
        val permit = JSONObject().put("review_stage","PRE_CONFIRMATION").put("decision","APPROVE")
            .put("execution_consistent",true).put("confirmation_allowed",true)
            .put("approved_invoice_id",tools.currentInvoiceSnapshot()!!.getString("invoice_id"))
            .put("approved_customer_name","آقای احمدی").put("approved_product_name","سرویس خواب اوونتوس")
            .put("approved_quantity","1").put("approved_total_toman","61800000")
        val result = tools.execute(PlannedStep("4","confirm_invoice",JSONObject()),permit)
        assertTrue(result.success)
        assertEquals("CONFIRMED_SIMULATED",result.data.getString("status"))
    }

    @Test fun confirmationPermitCannotBeReusedForDifferentInvoiceData() {
        val tools = SimulatedAccountingTools()
        tools.execute(PlannedStep("1","find_customer",JSONObject().put("name","آقای احمدی")))
        tools.execute(PlannedStep("2","find_product",JSONObject().put("name","سرویس خواب اوونتوس")
            .put("quantity",1).put("unit_price_toman",61_800_000L)))
        tools.execute(PlannedStep("3","create_invoice",JSONObject()))
        val inv = tools.currentInvoiceSnapshot()!!
        val stale = JSONObject().put("review_stage","PRE_CONFIRMATION").put("decision","APPROVE")
            .put("execution_consistent",true).put("confirmation_allowed",true)
            .put("approved_invoice_id",inv.getString("invoice_id")).put("approved_customer_name","مشتری دیگر")
            .put("approved_product_name","سرویس خواب اوونتوس").put("approved_quantity","1")
            .put("approved_total_toman","61800000")
        assertFalse(tools.execute(PlannedStep("4","confirm_invoice",JSONObject()),stale).success)
        assertEquals("DRAFT_SIMULATED",tools.currentInvoiceStatus())
    }

    @Test fun productCanBeSelectedBeforeItsPriceIsKnown() {
        val tools = SimulatedAccountingTools()
        val selected = tools.execute(PlannedStep(
            "1", "find_product", JSONObject().put("name", "محصولی با قیمت نامشخص")
        ))
        assertTrue(selected.summary, selected.success)
        assertFalse(selected.data.has("unit_price_toman"))

        val blockedDraft = tools.execute(PlannedStep("2", "create_invoice", JSONObject()))
        assertFalse(blockedDraft.success)

        val priced = tools.execute(PlannedStep(
            "3", "find_product", JSONObject().put("name", "محصولی با قیمت نامشخص")
                .put("quantity", 1).put("unit_price_toman", 125_000L)
        ))
        assertTrue(priced.success)
        // Customer lookup is a separate prerequisite; the model may choose this order.
        assertTrue(tools.execute(PlannedStep(
            "4", "find_customer", JSONObject().put("name", "مشتری تست")
        )).success)
        val draft = tools.execute(PlannedStep("5", "create_invoice", JSONObject()))
        assertTrue(draft.summary, draft.success)
        assertEquals(125_000L, draft.data.getLong("total_toman"))
    }

    @Test fun blocksInvoiceWithoutMockRecords() {
        assertFalse(
            SimulatedAccountingTools().execute(
                PlannedStep("1", "create_invoice", JSONObject())
            ).success
        )
    }

    @Test fun acceptsProductLookupWithoutPriceAndDefersInvoiceUntilPriceExists() {
        val tools = SimulatedAccountingTools()
        val result = tools.execute(PlannedStep(
            "1", "find_product", JSONObject().put("name", "محصول بدون قیمت")
        ))
        assertTrue(result.summary, result.success)
        assertFalse(result.data.has("unit_price_toman"))
        assertFalse(tools.execute(PlannedStep("2", "create_invoice", JSONObject())).success)
    }
    @Test fun supportsCustomerFirstAndOptionalCalculateTotalArguments() {
        val tools = SimulatedAccountingTools()
        assertTrue(tools.execute(PlannedStep(
            "1", "find_customer", JSONObject().put("name", "آقای احمدی")
        )).success)
        assertTrue(tools.execute(PlannedStep(
            "2", "find_product",
            JSONObject().put("name", "مبل").put("quantity", 2).put("unit_price_toman", 39_000_000L)
        )).success)

        val total = tools.execute(PlannedStep("3", "calculate_total", JSONObject()))
        assertTrue(total.summary, total.success)
        assertEquals(78_000_000L, total.data.getLong("total_toman"))

        val draft = tools.execute(PlannedStep("4", "create_invoice", JSONObject()))
        assertTrue(draft.success)
        val confirmed = tools.execute(PlannedStep("5","confirm_invoice",JSONObject()), JSONObject().put("review_stage","PRE_CONFIRMATION").put("decision","APPROVE")
            .put("execution_consistent",true).put("confirmation_allowed",true)
            .put("approved_invoice_id",tools.currentInvoiceSnapshot()!!.getString("invoice_id"))
            .put("approved_customer_name","آقای احمدی").put("approved_product_name","مبل")
            .put("approved_quantity","2").put("approved_total_toman","78000000"))
        assertTrue(confirmed.summary, confirmed.success)
        assertEquals("CONFIRMED_SIMULATED", tools.currentInvoiceStatus())
    }

    @Test fun changingCustomerInvalidatesAnExistingDraft() {
        val tools = SimulatedAccountingTools()
        tools.execute(PlannedStep("1", "find_customer", JSONObject().put("name", "مشتری اول")))
        tools.execute(PlannedStep(
            "2", "find_product",
            JSONObject().put("name", "محصول").put("quantity", 1).put("unit_price_toman", 1000L)
        ))
        assertTrue(tools.execute(PlannedStep("3", "create_invoice", JSONObject())).success)
        assertEquals("DRAFT_SIMULATED", tools.currentInvoiceStatus())

        tools.execute(PlannedStep("4", "find_customer", JSONObject().put("name", "مشتری دوم")))
        assertNull(tools.currentInvoiceStatus())
        val staleConfirmation = tools.execute(PlannedStep(
            "5", "confirm_invoice",
            JSONObject().put("expected_customer_name", "مشتری دوم")
                .put("expected_product_name", "محصول").put("expected_total_toman", 1000L)
        ))
        assertFalse(staleConfirmation.success)
    }

}
