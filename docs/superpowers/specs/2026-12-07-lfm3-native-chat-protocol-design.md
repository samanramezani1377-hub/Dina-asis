# LFM3 Native Chat Protocol Design

## Intent
Move LFM3 chat-template formatting and assistant-output protocol parsing from hand-built Kotlin strings and regular expressions into the pinned llama.cpp runtime already bundled by Dina. Keep accounting execution, authorization, JSON validation, and report generation in Kotlin.

## Goals
- Read and report the active GGUF chat-template metadata from the loaded model.
- Format system/user/assistant/tool messages through llama.cpp common chat-template APIs.
- Parse completed LFM3 assistant output through llama.cpp's common chat session/parser and return structured content, reasoning, and tool calls to Kotlin.
- Keep the existing public text-generation API compatible for non-LFM3 models.
- Preserve the existing seven-field Reviewer JSON contract and accounting safety checks.
- Add regression tests for Persian numerals, multiple tool calls, clarification, final answers, malformed/truncated protocol output, and amount mismatch evidence.

## Non-goals
- Do not replace llama.cpp, change model weights, or introduce a new inference engine.
- Do not move accounting/business validation into native code.
- Do not force a fixed tool sequence or constrain the model to one execution path.
- Do not expose private reasoning in user-facing reports.
- Do not change the simulation-only nature of accounting tools.

## Architecture
The active GGUF model supplies its chat template. Native code uses llama.cpp common chat APIs to format typed messages and parse the completed assistant output. JNI exposes a small, versioned bridge to Kotlin. Kotlin owns typed conversation history, tool execution, JSON business-contract validation, retries, and reporting.

The parser is applied to completed generated text initially, after re-tokenizing special markers with the active model vocabulary. This preserves current streaming/inference behavior while removing Kotlin's protocol-marker regexes. If the pinned parser cannot parse a real LFM3 response, the operation returns an explicit structured parse error rather than silently falling back to a second hand-written protocol parser.

## Constraints
- llama.cpp revision remains 19cce6919992fdffd92e0ac152caaf1e2b8f254e.
- Android ABI remains arm64-v8a and existing CPU/OpenCL build policy remains unchanged.
- Runtime has one loaded model/context slot; Reviewer continues to reuse the loaded model.
- The branch starts from lfm-3 and must not alter lfm-3 or main.
- All changes must be validated by Gradle unit tests and Android native build where the environment permits.

## Approaches
1. Keep Kotlin regex parsing and only change prompt strings: lowest effort, but leaves duplicated and fragile protocol logic.
2. Use llama.cpp common chat template/session APIs through JNI: recommended; reuses the pinned runtime and keeps business rules in Kotlin.
3. Replace the runtime or add an external parser dependency: unnecessary scope and added compatibility risk.

## Selected approach
Use approach 2. Add JNI operations for template inspection, chat formatting, and structured assistant-output parsing; integrate them into LFM3 Agent and Reviewer paths. Retain the current JSON schema validator as a separate application-level validator.
