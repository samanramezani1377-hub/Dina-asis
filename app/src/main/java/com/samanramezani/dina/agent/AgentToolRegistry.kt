package com.samanramezani.dina.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * Single source of truth for model-visible tool contracts and argument validation.
 * Tool syntax is parsed after generation; no decoding grammar restricts model choices.
 */
object AgentToolRegistry {
    private data class Spec(
        val name: String,
        val description: String,
        val properties: LinkedHashMap<String, JSONObject>,
        val required: List<String> = emptyList()
    )

    private fun stringField(description: String) = JSONObject()
        .put("type", "string").put("description", description)

    private fun integerField(description: String) = JSONObject()
        .put("type", "integer").put("description", description)

    private val specs = listOf(
        Spec("find_customer", "Find a real customer in the local accounting database by exact name.", linkedMapOf(
            "name" to stringField("Complete customer name in the original language and script.")
        ), listOf("name")),
        Spec("find_supplier", "Find a real supplier in the local accounting database by exact name.", linkedMapOf(
            "name" to stringField("Complete supplier name in the original language and script.")
        ), listOf("name")),
        Spec("list_business_partners", "List real customers and suppliers stored in the local accounting database.", linkedMapOf()),
        Spec("create_business_partner", "Create a real customer, supplier or combined business partner in the local accounting database.", linkedMapOf(
            "name" to stringField("Full legal or display name."),
            "kind" to stringField("CUSTOMER, SUPPLIER or BOTH."),
            "phone" to stringField("Optional phone number."),
            "email" to stringField("Optional email address."),
            "national_id" to stringField("Optional national or company identifier."),
            "address" to stringField("Optional postal address."),
            "notes" to stringField("Optional internal notes.")
        ), listOf("name", "kind")),
        Spec("set_business_partner_status", "Activate or deactivate a real customer or supplier by partner code.", linkedMapOf(
            "partner_code" to stringField("Exact partner code returned by list or create."),
            "active" to stringField("Use true or false.")
        ), listOf("partner_code", "active")),
        Spec("find_product", "Select a product by its exact name. Quantity and unit price may be supplied when known or provided later; preserve the full product name.", linkedMapOf(
            "name" to stringField("Complete product name and model in the original language and script."),
            "quantity" to integerField("Optional positive number of units; omit only when the quantity is not yet known."),
            "unit_price_toman" to integerField("Optional positive unit price as an integer number of Toman; omit when the price is not yet known.")
        ), listOf("name")),
        Spec("calculate_total", "Calculate the total for the currently selected product. Quantity and unit_price_toman are optional overrides; when omitted, use the values already stored by find_product. This calculation is useful but is not mandatory if another valid tool can safely calculate the same total.", linkedMapOf(
            "quantity" to integerField("Optional positive quantity override."),
            "unit_price_toman" to integerField("Optional positive unit price override in Toman.")
        )),
        Spec("create_invoice", "Create a simulated draft invoice from the currently selected customer and product. Requires successful customer and product lookups. Computes the total from the selected product, so calculate_total may be used first for an explicit check but is not a mandatory separate step.", linkedMapOf()),
        Spec("confirm_invoice", "Confirm the current simulated draft invoice when the agent determines from the original user request that confirmation is requested. Requires create_invoice to have succeeded.", linkedMapOf()),
        Spec("send_invoice", "Simulate sending an already confirmed invoice. The agent must determine from the original request whether sending is authorized. It never sends a real message.", linkedMapOf(
            "channel" to stringField("Optional simulated delivery channel.")
        )),
        Spec("list_accounts", "Read the actual chart of accounts from the accounting database.", linkedMapOf()),
        Spec("list_journals", "Read actual journal entries and their statuses from the local ledger, including drafts waiting for human posting approval.", linkedMapOf()),
        Spec("set_account_status", "Activate or deactivate an existing account by code. The accounting service validates hierarchy constraints.", linkedMapOf(
            "account_code" to stringField("Existing account code."),
            "active" to stringField("Use true or false.")
        ), listOf("account_code", "active")),
        Spec("create_account", "Create a real chart-of-accounts entry. Use one of ASSET, LIABILITY, EQUITY, REVENUE, EXPENSE. parent_code is optional.", linkedMapOf(
            "code" to stringField("Unique account code."),
            "name" to stringField("Account name."),
            "type" to stringField("Account type: ASSET, LIABILITY, EQUITY, REVENUE or EXPENSE."),
            "parent_code" to stringField("Optional existing parent account code.")
        ), listOf("code", "name", "type")),
        Spec("create_journal_draft", "Create a real balanced two-line journal draft. Amount is in Toman. Dates must be ISO YYYY-MM-DD. This creates a draft only; it does not post it.", linkedMapOf(
            "date_iso" to stringField("Effective date YYYY-MM-DD."),
            "description" to stringField("Journal description."),
            "debit_account_code" to stringField("Existing debit account code."),
            "credit_account_code" to stringField("Existing credit account code."),
            "amount_toman" to integerField("Positive amount in Toman.")
        ), listOf("date_iso", "description", "debit_account_code", "credit_account_code", "amount_toman")),
        Spec("create_multi_line_journal_draft", "Create a real balanced journal draft with two or more debit/credit lines. lines_json must be a JSON array string; each item has account_code, side (DEBIT or CREDIT), and positive amount_toman. Every line is one side only. Amounts are in Toman. Creates a draft only.", linkedMapOf(
            "date_iso" to stringField("Effective date YYYY-MM-DD."),
            "description" to stringField("Journal description."),
            "lines_json" to stringField("JSON array string of line objects: [{\"account_code\":\"1000\",\"side\":\"DEBIT\",\"amount_toman\":1000},{\"account_code\":\"4000\",\"side\":\"CREDIT\",\"amount_toman\":1000}].")
        ), listOf("date_iso", "description", "lines_json")),
        Spec("post_journal", "Post an existing journal draft to the actual ledger. Posting is final and requires an explicit user request.", linkedMapOf(
            "entry_id" to stringField("Exact journal entry ID.")
        ), listOf("entry_id")),
        Spec("trial_balance", "Read the current actual trial balance from posted accounting entries.", linkedMapOf()),
        Spec("general_ledger", "Read the actual general ledger for an account. Use account_code and optional ISO date filters.", linkedMapOf(
            "account_code" to stringField("Account code."),
            "from_date_iso" to stringField("Optional start date YYYY-MM-DD."),
            "through_date_iso" to stringField("Optional end date YYYY-MM-DD.")
        ), listOf("account_code")),
        Spec("create_fiscal_year", "Create a real fiscal year. Date system is neutral; provide ISO dates YYYY-MM-DD.", linkedMapOf(
            "name" to stringField("Fiscal year label."),
            "start_date_iso" to stringField("Start date YYYY-MM-DD."),
            "end_date_iso" to stringField("End date YYYY-MM-DD.")
        ), listOf("name", "start_date_iso", "end_date_iso")),
        Spec("create_period", "Create a real accounting period inside an existing fiscal year.", linkedMapOf(
            "fiscal_year_name" to stringField("Existing fiscal year name."),
            "name" to stringField("Period name."),
            "start_date_iso" to stringField("Start date YYYY-MM-DD."),
            "end_date_iso" to stringField("End date YYYY-MM-DD.")
        ), listOf("fiscal_year_name", "name", "start_date_iso", "end_date_iso")),
        Spec("close_period", "Close an actual accounting period after verifying no draft entries remain in its date range.", linkedMapOf(
            "period_name" to stringField("Period name."),
            "fiscal_year_name" to stringField("Fiscal year name.")
        ), listOf("period_name", "fiscal_year_name")),
        Spec("reopen_period", "Reopen a closed accounting period in an open fiscal year.", linkedMapOf(
            "period_name" to stringField("Period name."),
            "fiscal_year_name" to stringField("Fiscal year name.")
        ), listOf("period_name", "fiscal_year_name")),
        Spec("close_fiscal_year", "Request closing a fiscal year. Final execution requires human approval after every period is closed.", linkedMapOf(
            "fiscal_year_name" to stringField("Fiscal year name.")
        ), listOf("fiscal_year_name")),
        Spec("reopen_fiscal_year", "Request reopening a closed fiscal year. Final execution requires human approval.", linkedMapOf(
            "fiscal_year_name" to stringField("Fiscal year name.")
        ), listOf("fiscal_year_name"))
    )

    fun names(): Set<String> = specs.map { it.name }.toSet()

    fun promptToolsJson(): String {
        val tools = mutableListOf<String>()
        specs.forEach { spec ->
            val properties = JSONObject()
            spec.properties.forEach { (name, schema) -> properties.put(name, schema) }
            val parameters = JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .put("additionalProperties", false)
            if (spec.required.isNotEmpty()) parameters.put("required", JSONArray(spec.required))
            val function = JSONObject()
                .put("name", spec.name)
                .put("description", spec.description)
                .put("parameters", parameters)
            tools += JSONObject().put("type", "function").put("function", function).toString()
        }
        // The official Qwen template emits one JSON tool object per line, not a JSON array.
        return tools.joinToString("\n")
    }

    /** OpenAI-compatible tool array consumed by llama.cpp's native chat-template and parser APIs. */
    fun nativeToolsJson(): String = JSONArray().apply {
        promptToolsJson().lineSequence().filter { it.isNotBlank() }.forEach { put(JSONObject(it)) }
    }.toString()

    /** LFM3's chat template expects each tool definition as a bare function object inside <tools>. */
    fun promptToolsJsonLfm3(): String {
        val tools = specs.map { spec ->
            val properties = JSONObject()
            spec.properties.forEach { (name, schema) -> properties.put(name, schema) }
            val parameters = JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .put("additionalProperties", false)
            if (spec.required.isNotEmpty()) parameters.put("required", JSONArray(spec.required))
            JSONObject()
                .put("name", spec.name)
                .put("description", spec.description)
                .put("parameters", parameters)
                .toString()
        }
        return tools.joinToString("\n")
    }

    /** Returns a human-readable validation error, or null when arguments match the schema. */
    fun validate(step: PlannedStep): String? {
        val spec = specs.firstOrNull { it.name == step.tool }
            ?: return "Unknown tool: ${step.tool}"
        val args = step.arguments
        val allowed = spec.properties.keys
        val unknown = args.keys().asSequence().filter { it !in allowed }.toList()
        if (unknown.isNotEmpty()) return "Unknown parameter(s) for ${step.tool}: ${unknown.joinToString()}"
        val missing = spec.required.filter { !args.has(it) || args.isNull(it) }
        if (missing.isNotEmpty()) return "Missing required parameter(s) for ${step.tool}: ${missing.joinToString()}"
        for ((key, schema) in spec.properties) {
            if (!args.has(key) || args.isNull(key)) continue
            when (schema.optString("type")) {
                "string" -> if (args.opt(key) !is String || args.optString(key).isBlank()) {
                    return "Parameter $key for ${step.tool} must be a non-empty string."
                }
                "integer" -> {
                    val value = args.opt(key)
                    val number = when (value) {
                        is Number -> value.toLong()
                        is String -> value.toLongOrNull()
                        else -> null
                    } ?: return "Parameter $key for ${step.tool} must be an integer."
                    if (number <= 0L) return "Parameter $key for ${step.tool} must be greater than zero."
                    if (key == "quantity" && number > Int.MAX_VALUE) return "Parameter quantity is too large."
                }
            }
        }
        return null
    }

}
