package com.samanramezani.dina.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * Single source of truth for model-visible tool contracts, argument validation,
 * and the optional llama.cpp grammar used for BotPsy calls.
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
        Spec("find_customer", "Find a customer by the exact name supplied by the user. This lookup can be performed before or after product lookup.", linkedMapOf(
            "name" to stringField("Complete customer name in the original language and script.")
        ), listOf("name")),
        Spec("find_product", "Find/select a product using the exact product name, quantity, and unit price in Toman. Preserve the full product name.", linkedMapOf(
            "name" to stringField("Complete product name and model in the original language and script."),
            "quantity" to integerField("Positive number of units."),
            "unit_price_toman" to integerField("Positive unit price as an integer number of Toman.")
        ), listOf("name", "quantity", "unit_price_toman")),
        Spec("calculate_total", "Calculate the total for the currently selected product. Quantity and unit_price_toman are optional overrides; when omitted, use the values already stored by find_product. This calculation is useful but is not mandatory if another valid tool can safely calculate the same total.", linkedMapOf(
            "quantity" to integerField("Optional positive quantity override."),
            "unit_price_toman" to integerField("Optional positive unit price override in Toman.")
        )),
        Spec("create_invoice", "Create a simulated draft invoice from the currently selected customer and product. Requires successful customer and product lookups. Computes the total from the selected product, so calculate_total may be used first for an explicit check but is not a mandatory separate step.", linkedMapOf()),
        Spec("confirm_invoice", "Validate and confirm the current simulated draft invoice against the expected customer name, product name, and total in Toman. Requires create_invoice to have succeeded.", linkedMapOf(
            "expected_customer_name" to stringField("Exact customer name expected on the invoice."),
            "expected_product_name" to stringField("Exact product name expected on the invoice."),
            "expected_total_toman" to integerField("Expected total as an integer number of Toman.")
        ), listOf("expected_customer_name", "expected_product_name", "expected_total_toman")),
        Spec("send_invoice", "Simulate sending an already confirmed invoice. This action is permitted only when the user explicitly requested sending. It never sends a real message.", linkedMapOf(
            "channel" to stringField("Optional simulated delivery channel.")
        ))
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

    /**
     * GBNF constrains the response to a Qwen-style thinking block followed by
     * either one schema-valid tool call or a normal final/clarification answer.
     * Tool names and parameter names are closed sets; argument values remain free text.
     */
    fun botPsyGrammar(): String = """
root ::= think-content "</think>" "\n\n" action
think-content ::= think-char*
think-char ::= [^<] | "<" [^/]
action ::= tool-call | final-answer
tool-call ::= "<tool_call>\n" function-call "</tool_call>"
function-call ::= find-customer | find-product | calculate-total | create-invoice | confirm-invoice | send-invoice
find-customer ::= "<function=find_customer>\n<parameter=name>\n" text "</parameter>\n</function>"
find-product ::= "<function=find_product>\n" product-parameters "</function>"
product-parameters ::= product-name product-quantity product-price | product-name product-price product-quantity | product-quantity product-name product-price | product-quantity product-price product-name | product-price product-name product-quantity | product-price product-quantity product-name
product-name ::= "<parameter=name>\n" text "</parameter>\n"
product-quantity ::= "<parameter=quantity>\n" number "</parameter>\n"
product-price ::= "<parameter=unit_price_toman>\n" number "</parameter>\n"
calculate-total ::= "<function=calculate_total>\n" calculate-parameters "</function>"
calculate-parameters ::= calc-quantity | calc-price | calc-quantity calc-price | calc-price calc-quantity
calc-quantity ::= "<parameter=quantity>\n" number "</parameter>\n"
calc-price ::= "<parameter=unit_price_toman>\n" number "</parameter>\n"
create-invoice ::= "<function=create_invoice>\n</function>"
confirm-invoice ::= "<function=confirm_invoice>\n" confirm-parameters "</function>"
confirm-parameters ::= confirm-customer confirm-product confirm-total | confirm-customer confirm-total confirm-product | confirm-product confirm-customer confirm-total | confirm-product confirm-total confirm-customer | confirm-total confirm-customer confirm-product | confirm-total confirm-product confirm-customer
confirm-customer ::= "<parameter=expected_customer_name>\n" text "</parameter>\n"
confirm-product ::= "<parameter=expected_product_name>\n" text "</parameter>\n"
confirm-total ::= "<parameter=expected_total_toman>\n" number "</parameter>\n"
send-invoice ::= "<function=send_invoice>\n</function>" | "<function=send_invoice>\n<parameter=channel>\n" text "</parameter>\n</function>"
number ::= [0-9]+
text ::= text-char+
text-char ::= [^<] | "<" [^/]
final-answer ::= final-char+
final-char ::= [^<] | "<" [^/]
""".trimIndent()
}
