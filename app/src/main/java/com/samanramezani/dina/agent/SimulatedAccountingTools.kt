package com.samanramezani.dina.agent

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Local-only mocks. No real accounting system or network is accessed. */
class SimulatedAccountingTools {
    private var customer: JSONObject? = null
    private var product: JSONObject? = null
    private var invoice: JSONObject? = null

    fun currentInvoiceStatus(): String? = invoice?.optString("status")?.takeIf { it.isNotBlank() }
    fun currentInvoiceSnapshot(): JSONObject? = invoice?.let { JSONObject(it.toString()) }

    fun execute(step: PlannedStep, confirmationApproval: JSONObject? = null): ToolResult = when (step.tool) {
        "find_customer" -> findCustomer(step.arguments)
        "find_product" -> findProduct(step.arguments)
        "calculate_total" -> calculateTotal(step.arguments)
        "create_invoice" -> createInvoice()
        "confirm_invoice" -> confirmInvoice(confirmationApproval)
        "send_invoice" -> simulateSend(step.arguments)
        else -> ToolResult(false, "ابزار ناشناخته")
    }

    private fun findCustomer(args: JSONObject): ToolResult {
        val name = args.optString("name").trim()
        if (name.isBlank()) return ToolResult(false, "نام مشتری مشخص نشده است.")
        if (customer?.optString("name") != name) invoice = null
        customer = JSONObject().put("id", "TEST-CUSTOMER-001").put("name", name).put("record_type", "MOCK")
        return ToolResult(true, "مشتری آزمایشی پیدا شد: $name", customer!!)
    }

    private fun findProduct(args: JSONObject): ToolResult {
        val name = args.optString("name").trim()
        if (name.isBlank()) return ToolResult(false, "نام محصول مشخص نشده است.")
        val sameProduct = product?.optString("name") == name
        val hasRequestedQuantity = args.has("quantity") && !args.isNull("quantity")
        val requestedQuantity = if (hasRequestedQuantity) args.optInt("quantity", 0) else 0
        val quantity = if (hasRequestedQuantity) requestedQuantity
            else if (sameProduct) product?.optInt("quantity", 0) ?: 0 else 0
        val hasRequestedPrice = args.has("unit_price_toman") && !args.isNull("unit_price_toman")
        val requestedPrice = if (hasRequestedPrice) args.optLong("unit_price_toman", 0L) else 0L
        if ((hasRequestedQuantity && requestedQuantity <= 0) || (hasRequestedPrice && requestedPrice <= 0L)) {
            return ToolResult(false, "تعداد یا قیمت واحد محصول معتبر نیست.")
        }
        val existingPrice = if (sameProduct) product?.optLong("unit_price_toman", 0L) ?: 0L else 0L
        val unitPrice = if (hasRequestedPrice) requestedPrice else existingPrice
        val existingQuantity = if (sameProduct) product?.optInt("quantity", 0) ?: 0 else 0
        val changed = !sameProduct || (hasRequestedQuantity && existingQuantity != quantity) ||
            (hasRequestedPrice && existingPrice != requestedPrice)
        if (changed) invoice = null
        val selected = JSONObject().put("id", "TEST-PRODUCT-A").put("name", name).put("record_type", "MOCK")
        if (quantity > 0) selected.put("quantity", quantity)
        if (unitPrice > 0L) selected.put("unit_price_toman", unitPrice)
        product = selected
        val quantityText = if (quantity > 0) " × $quantity" else "؛ تعداد هنوز مشخص نشده است"
        val priceText = if (unitPrice > 0L) "؛ هر واحد $unitPrice تومان" else "؛ قیمت واحد هنوز مشخص نشده است"
        return ToolResult(true, "محصول آزمایشی انتخاب شد: $name$quantityText$priceText", JSONObject(selected.toString()))
    }

    private fun calculateTotal(args: JSONObject): ToolResult {
        val current = product ?: return ToolResult(false, "ابتدا محصول باید پیدا شود.")
        val quantity = args.optInt("quantity", current.optInt("quantity", 0))
        val unit = args.optLong("unit_price_toman", current.optLong("unit_price_toman", 0L))
        if (quantity <= 0 || unit <= 0L) return ToolResult(false, "تعداد یا قیمت برای محاسبه معتبر نیست.")
        val changed = current.optInt("quantity", 0) != quantity || current.optLong("unit_price_toman", 0L) != unit
        val total = try {
            Math.multiplyExact(quantity.toLong(), unit)
        } catch (_: ArithmeticException) {
            return ToolResult(false, "مبلغ کل از محدوده عددی قابل پشتیبانی بیشتر است.")
        }
        if (changed) invoice = null
        current.put("quantity", quantity).put("unit_price_toman", unit)
        return ToolResult(true, "جمع آزمایشی: $total تومان", JSONObject()
            .put("quantity", quantity).put("unit_price_toman", unit).put("total_toman", total))
    }

    private fun createInvoice(): ToolResult {
        val c = customer ?: return ToolResult(false, "مشتری آزمایشی پیدا نشده است.")
        val p = product ?: return ToolResult(false, "محصول آزمایشی پیدا نشده است.")
        val quantity = p.optLong("quantity", 0L)
        val unitPrice = p.optLong("unit_price_toman", 0L)
        if (quantity <= 0L || unitPrice <= 0L) {
            return ToolResult(false, "برای ساخت فاکتور، تعداد و قیمت واحد معتبر محصول باید مشخص باشند.")
        }
        val total = try {
            Math.multiplyExact(quantity, unitPrice)
        } catch (_: ArithmeticException) {
            return ToolResult(false, "مبلغ فاکتور از محدوده عددی قابل پشتیبانی بیشتر است.")
        }
        if (total <= 0L) return ToolResult(false, "مبلغ فاکتور معتبر نیست.")
        val existing = invoice
        if (existing != null && existing.optLong("total_toman", -1L) == total &&
            existing.optJSONObject("customer")?.optString("name") == c.optString("name") &&
            existing.optJSONArray("items")?.optJSONObject(0)?.optString("name") == p.optString("name")) {
            return ToolResult(true, "فاکتور متناظر از قبل وجود دارد؛ همان فاکتور حفظ شد.", existing)
        }
        invoice = JSONObject()
            .put("invoice_id", "TEST-INV-" + UUID.randomUUID().toString().take(8).uppercase())
            .put("customer", c).put("items", JSONArray().put(p))
            .put("total_toman", total).put("status", "DRAFT_SIMULATED")
        return ToolResult(true, "پیش‌نویس فاکتور آزمایشی ساخته شد؛ مبلغ $total تومان", invoice!!)
    }

    private fun confirmInvoice(approval: JSONObject?): ToolResult {
        val inv = invoice ?: return ToolResult(false, "پیش‌نویس فاکتور برای تأیید وجود ندارد.")
        if (approval == null || approval.optString("review_stage") != "PRE_CONFIRMATION" ||
            approval.optString("decision") != "APPROVE" || !approval.optBoolean("execution_consistent", false) ||
            !approval.optBoolean("confirmation_allowed", false)) {
            return ToolResult(false, "تأیید فاکتور بدون مجوز معتبر بازبینی مستقل مجاز نیست.")
        }
        val currentCustomer = inv.optJSONObject("customer")?.optString("name").orEmpty()
        val currentProduct = inv.optJSONArray("items")?.optJSONObject(0)
        val matches = approval.optString("approved_invoice_id") == inv.optString("invoice_id") &&
            approval.optString("approved_customer_name") == currentCustomer &&
            approval.optString("approved_product_name") == currentProduct?.optString("name").orEmpty() &&
            approval.optString("approved_quantity") == currentProduct?.optInt("quantity", 0).toString() &&
            approval.optString("approved_total_toman") == inv.optLong("total_toman", -1L).toString()
        if (!matches) return ToolResult(false, "مجوز بازبین با شناسه یا اطلاعات فاکتور فعلی تطابق ندارد؛ تأیید مسدود شد.")
        if (inv.optString("status") != "DRAFT_SIMULATED") {
            return ToolResult(false, "فقط پیش‌نویس فاکتور را می‌توان تأیید کرد؛ وضعیت فعلی=${inv.optString("status")}.")
        }
        inv.optJSONObject("customer") ?: return ToolResult(false, "مشتری فاکتور موجود نیست.")
        val items = inv.optJSONArray("items") ?: return ToolResult(false, "اقلام فاکتور موجود نیستند.")
        if (items.length() == 0 || items.optJSONObject(0) == null) return ToolResult(false, "محصول فاکتور موجود نیست.")
        val actualTotal = inv.optLong("total_toman", -1L)
        if (actualTotal <= 0L) return ToolResult(false, "مبلغ فاکتور معتبر نیست.")
        inv.put("status", "CONFIRMED_SIMULATED")
            .put("confirmation", "INDEPENDENT_REVIEW_APPROVED")
            .put("confirmed_total_toman", actualTotal)
        return ToolResult(true, "بازبین مستقل اجازه تأیید داد؛ فاکتور آزمایشی با مبلغ $actualTotal تومان تأیید شد.", inv)
    }
    private fun simulateSend(args: JSONObject): ToolResult {
        val inv = invoice ?: return ToolResult(false, "فاکتور آزمایشی برای ارسال وجود ندارد.")
        if (inv.optString("status") != "CONFIRMED_SIMULATED") {
            return ToolResult(false, "فاکتور قبل از ارسال باید تأیید نهایی شود.")
        }
        val channel = args.optString("channel", "ارسال آزمایشی")
        inv.put("status", "SENT_SIMULATED").put("delivery_channel", channel)
        return ToolResult(true, "ارسال فقط شبیه‌سازی شد؛ هیچ فاکتور واقعی ارسال نشد.",
            JSONObject().put("invoice_id", inv.getString("invoice_id"))
                .put("delivery_status", "SIMULATED_ONLY").put("channel", channel))
    }
}
