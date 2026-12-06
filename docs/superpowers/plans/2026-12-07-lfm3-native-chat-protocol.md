# LFM3 Native Chat Protocol Implementation Plan

> **For agentic workers:** Execute task-by-task using the native inline workflow. Steps use checkbox syntax.

**Goal:** Replace Dina's manually assembled LFM3 prompt/protocol parsing with the pinned llama.cpp common chat-template and chat-session APIs while preserving accounting behavior.

**Architecture:** JNI exposes GGUF template metadata, typed-message formatting, and structured parsing of completed assistant output. Kotlin stores typed chat messages and consumes parsed assistant messages; JSON and accounting validation remain in Kotlin.

**Tech Stack:** Kotlin/JVM, Android JNI C++, llama.cpp common/chat API at 19cce6919992fdffd92e0ac152caaf1e2b8f254e, JUnit 4.

**Spec:** docs/superpowers/specs/2026-12-07-lfm3-native-chat-protocol-design.md

## Global Constraints
- Keep llama.cpp pinned to 19cce6919992fdffd92e0ac152caaf1e2b8f254e.
- Keep Android ABI arm64-v8a and current CPU/OpenCL build settings.
- Do not change the legacy non-LFM3 generation path.
- Keep accounting tools simulated and preserve user authorization checks.
- Do not surface reasoning text in user-facing output.
- Do not introduce a fixed tool order or over-restrict model planning.

## Review Focus
- GGUF has no chat template or an unsupported template.
- Output is truncated inside a thinking block or XML tool call.
- Assistant emits multiple tool calls; only executed calls may enter history.
- Persian/Arabic digits and separators occur in numeric arguments.
- Reviewer output contains valid JSON plus message-ending tokens, or malformed/duplicate JSON keys.

---

### Task 1: Native chat protocol bridge

**Files:**
- Modify: `runtime-android/src/main/cpp/native_runtime_android_safe.cpp`
- Modify: `runtime-android/src/main/kotlin/com/woogit/aicore/runtime/android/NativeLlamaCpp.kt`
- Test: `runtime-android/src/test/java/com/woogit/aicore/runtime/android/NativeChatProtocolTest.kt`

**Interfaces:**
- Produces: `NativeLlamaCpp.chatTemplateInfo(): NativeChatTemplateInfo`
- Produces: `NativeLlamaCpp.formatChat(messages: List<NativeChatMessage>, addAssistant: Boolean): String`
- Produces: `NativeLlamaCpp.parseAssistantOutput(raw: String): NativeAssistantMessage`

- [ ] Add JVM tests for typed message serialization and protocol result mapping.
- [ ] Add JNI access to the loaded model's default and tool-use template metadata.
- [ ] Add JNI formatting using `common_chat_templates_init` and `common_chat_templates_apply`.
- [ ] Add JNI parsing using `common_chat_session`, `common_chat_input_tokenize`, and `common_chat_msg::to_json_oaicompat`.
- [ ] Return explicit errors for absent template, unsupported format, invalid message input, or malformed output.
- [ ] Run runtime unit tests and Android native build.

### Task 2: Typed LFM3 Agent conversation

**Files:**
- Modify: `app/src/main/java/com/samanramezani/dina/agent/DinaAgentEngine.kt`
- Modify: `app/src/main/java/com/samanramezani/dina/agent/AgentPlanParser.kt`
- Test: `app/src/test/java/com/samanramezani/dina/agent/AgentPlanParserTest.kt`

**Interfaces:**
- Consumes: Native chat bridge from Task 1.
- Produces: typed user/assistant/tool history; tool calls extracted from `NativeAssistantMessage`.

- [ ] Add failing tests for structured tool-call mapping, plain final content, clarification, and malformed native parse errors.
- [ ] Replace manual LFM3 history concatenation with typed messages formatted through the GGUF template.
- [ ] Parse generated assistant turns through native parser; map returned tool calls to existing validated `PlannedStep` values.
- [ ] Keep first-tool-call execution policy and re-plan after each actual tool result.
- [ ] Preserve the full original request and only append tool results that actually executed.
- [ ] Run app unit tests and build.

### Task 3: Reviewer migration and JSON contract

**Files:**
- Modify: `app/src/main/java/com/samanramezani/dina/agent/ReviewerOutputContract.kt`
- Modify: `app/src/main/java/com/samanramezani/dina/agent/DinaAgentEngine.kt`
- Test: `app/src/test/java/com/samanramezani/dina/agent/ReviewerOutputContractTest.kt`

**Interfaces:**
- Consumes: native template formatter and parser from Task 1.
- Preserves: seven-field Reviewer JSON contract.

- [ ] Add tests for native parsed content with valid JSON, transport endings, malformed JSON, extra keys, and duplicate keys.
- [ ] Build Reviewer system/user messages as typed messages and let GGUF template create assistant generation prefix.
- [ ] Validate only parsed assistant content as JSON; do not strip Think or ChatML wrappers with Kotlin regex.
- [ ] Add explicit duplicate-key detection and retain all current semantic decision checks.
- [ ] Keep Reviewer evidence isolated from hidden reasoning and preserve current retry/error feedback.
- [ ] Run app unit tests and build.

### Task 4: Integration diagnostics and regression coverage

**Files:**
- Modify: `app/src/main/java/com/samanramezani/dina/agent/DinaAgentEngine.kt`
- Modify: `runtime-android/src/main/cpp/native_runtime_android_safe.cpp`
- Test: Agent and Reviewer tests.

- [ ] Report actual GGUF template metadata and parser mode rather than a hardcoded template label.
- [ ] Add regression coverage for 61,800,000 versus 61,000,000 Toman evidence and ensure the Reviewer rejects a proven mismatch.
- [ ] Add truncated Think/tool-call and multiple-tool-call regression cases.
- [ ] Run full Gradle unit tests, assembleDebug, and inspect CI results.
- [ ] Review the complete branch diff and record any verification that cannot run in the available environment.
