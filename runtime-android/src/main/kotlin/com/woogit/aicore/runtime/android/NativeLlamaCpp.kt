package com.woogit.aicore.runtime.android

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.util.Log
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File

data class NativeGenerationStats(
    val generatedTokens: Int,
    val generationMs: Long,
    val prefillMs: Long,
    val decodeMs: Long,
    val promptTokens: Int,
    val reusedTokens: Int,
    val systemPrefixRequestedTokens: Int,
    val systemPrefixHitTokens: Int,
    val continuationRequestedTokens: Int,
    val continuationHitTokens: Int,
    val cacheHit: Boolean
)


/** A chat message passed to llama.cpp's model-owned chat template. */
data class NativeChatToolCall(val name: String, val arguments: String, val id: String? = null)

data class NativeChatMessage(
    val role: String,
    val content: String = "",
    val name: String? = null,
    val toolCallId: String? = null,
    val reasoningContent: String? = null,
    val toolCalls: List<NativeChatToolCall> = emptyList()
) {
    internal fun toJsonObject(): org.json.JSONObject {
        val value = org.json.JSONObject().put("role", role).put("content", content)
        name?.let { value.put("name", it) }
        toolCallId?.let { value.put("tool_call_id", it) }
        reasoningContent?.let { value.put("reasoning_content", it) }
        if (toolCalls.isNotEmpty()) {
            val calls = org.json.JSONArray()
            toolCalls.forEach { call ->
                val item = org.json.JSONObject()
                    .put("type", "function")
                    .put("function", org.json.JSONObject()
                        .put("name", call.name)
                        .put("arguments", call.arguments))
                call.id?.let { item.put("id", it) }
                calls.put(item)
            }
            value.put("tool_calls", calls)
        }
        return value
    }
}

data class NativeChatTemplateInfo(
    val available: Boolean,
    val defaultTemplatePresent: Boolean,
    val toolUseTemplatePresent: Boolean,
    val templateIsExplicit: Boolean,
    val defaultTemplate: String,
    val toolUseTemplate: String,
    val llamaCppRevision: String,
    val error: String? = null
) {
    companion object {
        internal fun fromJson(raw: String): NativeChatTemplateInfo {
            val json = org.json.JSONObject(raw)
            return NativeChatTemplateInfo(
                available = json.optBoolean("available"),
                defaultTemplatePresent = json.optBoolean("default_template_present"),
                toolUseTemplatePresent = json.optBoolean("tool_use_template_present"),
                templateIsExplicit = json.optBoolean("template_is_explicit"),
                defaultTemplate = json.optString("default_template"),
                toolUseTemplate = json.optString("tool_use_template"),
                llamaCppRevision = json.optString("llama_cpp_revision"),
                error = json.optString("error").takeIf { it.isNotBlank() }
            )
        }
    }
}

data class NativeAssistantMessage(
    val role: String,
    val content: String,
    val reasoningContent: String,
    val toolCalls: List<NativeChatToolCall>
) {
    companion object {
        internal fun fromJson(raw: String): NativeAssistantMessage {
            val json = org.json.JSONObject(raw)
            require(!json.has("error")) { json.optString("error", "Native chat parser failed") }
            val calls = mutableListOf<NativeChatToolCall>()
            val array = json.optJSONArray("tool_calls") ?: org.json.JSONArray()
            for (index in 0 until array.length()) {
                val function = array.optJSONObject(index)?.optJSONObject("function")
                    ?: throw IllegalArgumentException("Native parser returned a malformed tool call at index $index")
                val arguments = function.opt("arguments")
                val argumentsText = when (arguments) {
                    is String -> arguments
                    null, org.json.JSONObject.NULL -> "{}"
                    else -> arguments.toString()
                }
                calls += NativeChatToolCall(
                    function.optString("name"),
                    argumentsText,
                    array.optJSONObject(index)?.optString("id")?.takeIf { it.isNotBlank() }
                )
            }
            return NativeAssistantMessage(
                role = json.optString("role", "assistant"),
                content = json.optString("content"),
                reasoningContent = json.optString("reasoning_content"),
                toolCalls = calls
            )
        }
    }
}

object NativeLlamaCpp {
    private const val TAG = "AIChatRuntime"
    private const val PREFLIGHT_FILE = "ai-chat-model-preflight.txt"
    private var nativeInitialized = false

    const val GPU_LAYERS_MAX = 99

    init {
        Log.i(TAG, "ACTIVATION_NATIVE_LIBRARY_LOAD_STARTED")
        System.loadLibrary("ai_chat_runtime")
        Log.i(TAG, "ACTIVATION_NATIVE_LIBRARY_LOAD_RETURNED")
    }

    /** CPU-only initialization for the Dina agent prototype. */
    private fun ensureNativeInitialized() {
        synchronized(this) {
            Log.i(TAG, "ACTIVATION_NATIVE_INIT_REQUESTED backend=CPU_ONLY previously_initialized=$nativeInitialized")
            nativeInit(false)
            nativeInstallFatalHandlers()
            nativeInitialized = true
            Log.i(TAG, "ACTIVATION_NATIVE_INIT_RETURNED backend=CPU_ONLY")
        }
    }

    /** One serialized native activation transaction. Native side owns model/context lifetime. */
    @Synchronized
    fun load(path: String, contextLength: Int, gpuLayers: Int, draftPath: String? = null): Int {
        require(gpuLayers in 0..GPU_LAYERS_MAX) { "GPU layer preference must be between 0 and $GPU_LAYERS_MAX" }
        require(path.isNotBlank()) { "Model path must not be blank" }
        val file = File(path)
        require(file.isFile && file.canRead()) { "Model file is not readable: $path" }

        persistModelLoadPreflight(path, contextLength, gpuLayers)
        configurePersistentPrefixCache()
        ensureNativeInitialized()
        Log.i(TAG, "ACTIVATION_LOAD_BEGIN ctx_len=$contextLength gpu_layers=$gpuLayers file=${file.name}")
        return try {
            val result = nativeLoad(path, contextLength, gpuLayers, draftPath)
            Log.i(TAG, "ACTIVATION_LOAD_END result=$result gpu_layers=$gpuLayers")
            result
        } catch (t: Throwable) {
            Log.e(TAG, "ACTIVATION_LOAD_EXCEPTION type=${t::class.java.name} message=${t.message}", t)
            throw t
        }
    }

    @Synchronized
    fun unload() {
        Log.i(TAG, "ACTIVATION_UNLOAD_BEGIN")
        nativeUnload()
        Log.i(TAG, "ACTIVATION_UNLOAD_END")
    }

    /**
     * Keep native sequence snapshots in the app-private, non-backed-up directory.
     * Native code validates model identity, llama.cpp revision, context, and exact
     * token prefix before restoring any state.
     */
    private fun configurePersistentPrefixCache() {
        val appContext = try {
            Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as? Context
        } catch (_: Throwable) { null }
        val directory = appContext?.noBackupFilesDir?.let { File(it, "kv-prefix-cache") }
        if (directory == null || (!directory.isDirectory && !directory.mkdirs())) {
            Log.w(TAG, "NATIVE_KV_CACHE_DIRECTORY unavailable; disk persistence disabled")
            return
        }
        val configured = runCatching { nativeSetCacheDirectory(directory.absolutePath) }.getOrDefault(false)
        Log.i(TAG, "NATIVE_KV_CACHE_DIRECTORY configured=$configured")
    }

    private fun persistModelLoadPreflight(path: String, contextLength: Int, gpuLayers: Int) {
        runCatching {
            val file = File(path)
            val memoryInfo = ActivityManager.MemoryInfo()
            val activityManager = try {
                Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication")
                    .invoke(null) as? Context
            } catch (_: Throwable) { null }
            activityManager?.getSystemService(ActivityManager::class.java)?.getMemoryInfo(memoryInfo)
            val processMemory = Debug.MemoryInfo()
            Debug.getMemoryInfo(processMemory)
            val text = buildString {
                appendLine("MODEL_LOAD_PREFLIGHT")
                appendLine("path=${file.absolutePath}")
                appendLine("file_exists=${file.isFile}")
                appendLine("file_size_bytes=${if (file.isFile) file.length() else -1}")
                appendLine("file_size_mib=${if (file.isFile) file.length() / 1048576.0 else -1.0}")
                appendLine("requested_context=$contextLength")
                appendLine("gpu_layers=$gpuLayers")
                appendLine("backend_mode=CPU_ONLY_OPENCL_SKIPPED")
                appendLine("device_mem_total_bytes=${memoryInfo.totalMem}")
                appendLine("device_mem_available_bytes=${memoryInfo.availMem}")
                appendLine("device_mem_available_mib=${memoryInfo.availMem / 1048576.0}")
                appendLine("device_low_memory=${memoryInfo.lowMemory}")
                appendLine("device_low_memory_threshold_bytes=${memoryInfo.threshold}")
                appendLine("process_pss_kib=${processMemory.totalPss}")
                appendLine("process_private_dirty_kib=${processMemory.totalPrivateDirty}")
            }
            File(System.getProperty("java.io.tmpdir") ?: ".", PREFLIGHT_FILE).apply {
                parentFile?.mkdirs()
                writeText(text)
            }
        }.onFailure {
            Log.w(TAG, "MODEL_LOAD_PREFLIGHT_FAILED type=${it::class.java.name} message=${it.message}")
        }
    }


    /** Actual template metadata read from the currently loaded GGUF. */
    fun chatTemplateInfo(): NativeChatTemplateInfo =
        NativeChatTemplateInfo.fromJson(nativeChatTemplateInfo())

    /** Format typed messages using the active GGUF chat template, not hand-built markers. */
    fun formatChat(messages: List<NativeChatMessage>, addAssistant: Boolean = true, toolsJson: String = "[]", enableThinking: Boolean = true): String {
        require(messages.isNotEmpty()) { "At least one chat message is required." }
        val payload = org.json.JSONArray().apply {
            messages.forEach { put(it.toJsonObject()) }
        }.toString()
        val formatted = nativeFormatChat(payload, toolsJson, addAssistant, enableThinking)
        if (formatted.isBlank()) throw IllegalStateException("Native chat template returned an empty prompt.")
        if (formatted.startsWith("{")) {
            val error = runCatching { org.json.JSONObject(formatted).optString("error") }.getOrNull()
            if (!error.isNullOrBlank()) throw IllegalStateException("Native chat template failed: $error")
        }
        return formatted
    }

    /** Parse a complete assistant turn through llama.cpp's common_chat_session parser. */
    fun parseAssistantOutput(raw: String, toolsJson: String = "[]", enableThinking: Boolean = true): NativeAssistantMessage {
        require(raw.isNotBlank()) { "Assistant output is empty." }
        return NativeAssistantMessage.fromJson(nativeParseAssistantOutput(raw, toolsJson, enableThinking))
    }

    fun countTokens(prompt: String): Int = nativeCountTokens(prompt)

    fun generate(prompt: String, maxTokens: Int, temperature: Float, topK: Int, topP: Float, minP: Float, cachePrefixTokens: Int = 0, continuationPrefixTokens: Int = 0, presencePenalty: Float = 0.0f, onStats: ((NativeGenerationStats) -> Unit)? = null): Flow<String> = callbackFlow {
        val listener = object : TokenListener {
            override fun onToken(token: String) {
                // JNI callbacks are synchronous and cannot suspend. The default callbackFlow
                // buffer is bounded; ignoring trySend's failure silently drops generated text
                // when native decode outruns the collector. Output is already bounded by
                // maxTokens, so an unlimited fused channel preserves every token in order.
                val result = trySend(token)
                if (result.isFailure && !result.isClosed) {
                    Log.e(TAG, "STREAM_TOKEN_ENQUEUE_FAILED: generated token was not queued")
                }
            }
            override fun onGenerationStats(
                generatedTokens: Int, generationMs: Long, prefillMs: Long, decodeMs: Long,
                promptTokens: Int, reusedTokens: Int,
                systemPrefixRequestedTokens: Int, systemPrefixHitTokens: Int,
                continuationRequestedTokens: Int, continuationHitTokens: Int,
                cacheHit: Boolean
            ) {
                onStats?.invoke(NativeGenerationStats(
                    generatedTokens, generationMs, prefillMs, decodeMs,
                    promptTokens, reusedTokens,
                    systemPrefixRequestedTokens, systemPrefixHitTokens,
                    continuationRequestedTokens, continuationHitTokens, cacheHit
                ))
            }
        }
        val worker = launch {
            val result = nativeGenerate(prompt, maxTokens, temperature, topK, topP, minP, presencePenalty, cachePrefixTokens, continuationPrefixTokens, listener)
            if (result == 0 || result == 9) {
                close()
            } else {
                val detail = when (result) {
                    7 -> "sampler chain initialization failed"
                    else -> "native generation failed"
                }
                close(IllegalStateException("llama.cpp $detail: code=$result"))
            }
        }
        awaitClose {
            if (!worker.isCompleted) {
                // callbackFlow cancellation does not interrupt a blocking JNI call.
                // Stop the native decode and wait for it to return before releasing
                // the Flow, otherwise the next generation can race the previous one.
                nativeStop()
                runBlocking { worker.join() }
            }
        }
    }.buffer(Channel.UNLIMITED)

    @Synchronized
    fun stop() = nativeStop()
    fun runtimeInfo(): String = nativeRuntimeInfo()
    fun contextLength(): Int = nativeContextLength()

    private interface TokenListener {
        fun onToken(token: String)
        fun onGenerationStats(
            generatedTokens: Int, generationMs: Long, prefillMs: Long, decodeMs: Long,
            promptTokens: Int, reusedTokens: Int,
            systemPrefixRequestedTokens: Int, systemPrefixHitTokens: Int,
            continuationRequestedTokens: Int, continuationHitTokens: Int,
            cacheHit: Boolean
        )
    }
    @JvmStatic private external fun nativeSetCacheDirectory(path: String): Boolean
    @JvmStatic private external fun nativeInit(enableGpu: Boolean)
    @JvmStatic private external fun nativeInstallFatalHandlers()
    @JvmStatic private external fun nativeLoad(path: String, contextLength: Int, gpuLayers: Int, draftPath: String?): Int
    @JvmStatic private external fun nativeChatTemplateInfo(): String
    @JvmStatic private external fun nativeFormatChat(messagesJson: String, toolsJson: String, addAssistant: Boolean, enableThinking: Boolean): String
    @JvmStatic private external fun nativeParseAssistantOutput(output: String, toolsJson: String, enableThinking: Boolean): String
    @JvmStatic private external fun nativeCountTokens(prompt: String): Int
    @JvmStatic private external fun nativeGenerate(prompt: String, maxTokens: Int, temperature: Float, topK: Int, topP: Float, minP: Float, presencePenalty: Float, cachePrefixTokens: Int, continuationPrefixTokens: Int, listener: TokenListener): Int
    @JvmStatic private external fun nativeStop()
    @JvmStatic private external fun nativeUnload()
    @JvmStatic private external fun nativeRuntimeInfo(): String
    @JvmStatic private external fun nativeContextLength(): Int
}
