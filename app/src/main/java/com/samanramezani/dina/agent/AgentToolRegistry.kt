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
        Spec("find_customer", "Find a customer by the exact name supplied by the user. This lookup can be performed before or after product lookup.", linkedMapOf(
            "name" to stringField("Complete customer name in the original language and script.")
        ), listOf("name")),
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
