# Dina Asis — Local Accounting Agent Test

Android test harness for a local, offline accounting task agent. All accounting tools are mocked; no production accounting system, messaging service, payment gateway, or network API is called.

## Test branch: BotPsy-0.8B

This branch adds a BotPsy model profile while retaining the existing Qwen JSON-plan path.

- Model: [qvac/BotPsy-0.8B](https://huggingface.co/qvac/BotPsy-0.8B)
- GGUF files: [qvac/BotPsy-0.8B-GGUFs](https://huggingface.co/qvac/BotPsy-0.8B-GGUFs)
- Recommended first test: `botpsy-0.8b-q8_0.gguf` (~812 MB).
- Smaller comparison: `botpsy-0.8b-q4_k_m-imat.gguf` (~529 MB).
- The model is Dense Qwen3.5-family, not MoE.
- The pinned llama.cpp revision is `9871df5911a03a813518bcd623ee2eba91bf32aa`; it contains the `qwen35` model implementation and recurrent/hybrid context handling.
- Native runtime remains CPU-only for this agent app, arm64-v8a only, Vulkan disabled.

The app detects the BotPsy prompt profile from the selected GGUF filename containing `botpsy`. The model importer now preserves the selected filename instead of renaming every GGUF to a Qwen filename.

## BotPsy integration

- BotPsy profile prompts for its XML-style `<tool_call>` / `<function=...>` / `<parameter=...>` format.
- `AgentPlanParser` supports both the legacy JSON plan and BotPsy XML tool calls.
- Numeric accounting arguments are parsed as integers; unknown tools and malformed numeric parameters are rejected.
- Plain-text BotPsy responses are treated as clarification requests rather than being executed.
- Invoice calls are checked for the exact ordered sequence: customer lookup, product lookup, total calculation, draft creation, and final confirmation.
- `send_invoice` is accepted only when the user explicitly asks to send; the mock still does not contact anyone.
- Reports include the actual selected GGUF filename and inference performance returned by llama.cpp.

Important limitation: the current prototype generates one plan response and then executes the parsed local tool sequence. It does not yet implement a fully interactive multi-turn tool-response loop in which the model observes each tool result and decides the next call. The tests verify parsing and local execution contracts, not the model's real-world accuracy.

## Install and test

1. Download `botpsy-0.8b-q8_0.gguf` from the GGUF repository.
2. Transfer the file to the Android device.
3. Build and install the debug APK from this branch.
4. In Dina, choose the GGUF file and load it using CPU.
5. Test a complete invoice request with explicit customer, product, quantity, and Toman amount.
6. Review the report and execution logs. Compare Q8_0 with Q4_K_M using the same requests.

Suggested test cases:
- Complete invoice with all required fields.
- Missing customer, product, or amount (must ask for clarification).
- Multiple quantity and unit-price arithmetic.
- Explicit send request (must simulate send only after confirmation).
- Attempted unknown tool or mismatched confirmation values (must fail safely).

## Build and CI

GitHub Actions runs unit tests, Android lint, debug APK assembly, and verifies that the APK contains only the arm64-v8a native ABI. Pushes to `test/**` trigger the workflow.

Workflow: `.github/workflows/android.yml`

## Safety

All customer/product records are synthetic. Invoice creation, confirmation, and sending are simulated. No live accounting records are read or modified. Do not use this prototype for autonomous financial actions.
