package com.woogit.aicore.runtime.android

import org.junit.Assert.*
import org.junit.Test

class NativeChatProtocolTest {
    @Test fun serializesTypedToolCallsAsOpenAiCompatibleMessages() {
        val message = NativeChatMessage(
            role = "assistant",
            content = "",
            reasoningContent = "internal",
            toolCalls = listOf(NativeChatToolCall("find_customer", """{"name":"احمدی"}""", "call-1"))
        )
        val json = message.toJsonObject()
        assertEquals("assistant", json.getString("role"))
        assertEquals("internal", json.getString("reasoning_content"))
        val call = json.getJSONArray("tool_calls").getJSONObject(0)
        assertEquals("call-1", call.getString("id"))
        assertEquals("find_customer", call.getJSONObject("function").getString("name"))
        assertEquals("""{"name":"احمدی"}""", call.getJSONObject("function").getString("arguments"))
    }

    @Test fun mapsNativeStructuredAssistantToolCalls() {
        val raw = """{"role":"assistant","content":"","reasoning_content":"hidden","tool_calls":[{"type":"function","function":{"name":"find_product","arguments":"{\"name\":\"تخت\",\"quantity\":1}"},"id":"call-2"}]}"""
        val message = NativeAssistantMessage.fromJson(raw)
        assertEquals("assistant", message.role)
        assertEquals("hidden", message.reasoningContent)
        assertEquals("find_product", message.toolCalls.single().name)
        assertEquals("call-2", message.toolCalls.single().id)
        assertTrue(message.toolCalls.single().arguments.contains("\"quantity\":1"))
    }

    @Test fun mapsPlainFinalContentWithoutProtocolMarkers() {
        val message = NativeAssistantMessage.fromJson("""{"role":"assistant","content":"پاسخ نهایی"}""")
        assertEquals("پاسخ نهایی", message.content)
        assertTrue(message.toolCalls.isEmpty())
    }

    @Test fun mapsActualGgufTemplateMetadata() {
        val info = NativeChatTemplateInfo.fromJson(
            """{"available":true,"default_template_present":true,"tool_use_template_present":false,"template_is_explicit":true,"default_template":"{{ messages }}","tool_use_template":"","llama_cpp_revision":"pinned"}"""
        )
        assertTrue(info.available)
        assertTrue(info.defaultTemplatePresent)
        assertFalse(info.toolUseTemplatePresent)
        assertEquals("pinned", info.llamaCppRevision)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNativeParserErrorPayload() {
        NativeAssistantMessage.fromJson("""{"error":"unsupported template"}""")
    }
}
