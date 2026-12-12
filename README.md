# Dina — Professional Double-Entry Accounting (Work in Progress)

This branch is the product-development line for evolving Dina from an offline LFM3 accounting-agent test harness into a Persian-first double-entry accounting application.

**Current state: foundation only. This is not yet a complete accounting application and must not be used for production bookkeeping.** The existing agent screen and synthetic accounting tools have not yet been replaced or connected to the ledger.

## Accounting foundation added in this branch

- Typed account, money, journal line and journal entry models.
- Integer-only monetary amounts; no floating-point arithmetic.
- Explicit currency and Rial/Toman unit metadata.
- Validation that journal entries contain at least two lines, each line has exactly one positive debit or credit, and total debits equal total credits.
- Draft → post workflow with open-period policy checks.
- Posted-entry correction through a linked reversal entry; original entries are marked reversed rather than silently edited.
- SQLite ledger schema with foreign keys, unique journal numbers, line constraints, and transactional posting/reversal storage.
- Unit tests for balanced/unbalanced entries, invalid lines, closed periods, reversal, mixed currency and arithmetic overflow.

## Current limitations

- The accounting core is not yet wired into the main Compose UI.
- Company setup, fiscal-year management, a full chart of accounts, journal editor, ledger views, trial balance and financial statements are still roadmap work.
- SQLite schema is at version 1; migrations, backup/restore and database-level integrity verification remain to be implemented.
- User identity, roles, permissions and approval workflow are not yet implemented. The current approver string is not an authentication mechanism.
- Existing invoice tools are still synthetic and are not yet posting real journal entries.
- AI is not yet connected to the new ledger; future AI operations must create drafts only and require human approval before posting.

See [product scope](docs/accounting/PRODUCT_SCOPE.md) and [implementation roadmap](docs/accounting/IMPLEMENTATION_ROADMAP.md).

---

# Dina Asis — LFM3 Local Accounting Agent Test

Android test harness for a local, offline accounting task agent. All accounting tools are mocked; no production accounting system, messaging service, payment gateway, or network API is called.

## LFM3 test branch

This branch replaces the BotPsy model profile with **LiquidAI/LFM3-1.7B** while preserving the original BotPsy branch and the legacy JSON-plan path.

- Model: [LiquidAI/LFM3-1.7B](https://huggingface.co/LiquidAI/LFM3-1.7B)
- GGUF repository: [LiquidAI/LFM3-1.7B-GGUF](https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF)
- First recommended phone test: **Q4_K_M** (about 1.05 GB); Q5_K_M (about 1.26 GB) is a higher-quality comparison.
- Model architecture: LFM3 tri-hybrid (short convolutions + sliding-window and global attention), 1.73B parameters.
- Native runtime is pinned to llama.cpp commit `19cce6919992fdffd92e0ac152caaf1e2b8f254e`, which adds LFM3-1.7B GGUF architecture support.
- Native runtime remains CPU-only for this agent app, arm64-v8a only; Vulkan is disabled. The existing OpenCL build configuration is retained but the app requests zero GPU layers.
- The model is text-only. The official language list does not include Persian, so Persian accounting accuracy must be measured rather than assumed.

The model weights are not bundled in the APK; import the GGUF from device storage using Dina's model picker. The app selects the LFM3 profile when the imported GGUF filename contains `lfm3` (case-insensitive). Keep the original LFM3 model filename when importing it; do not rename it to a generic name.

## LFM3 integration

- Uses LFM3's ChatML prefix, including the `<|startoftext|>` BOS token and the assistant `<think>` generation prefix.
- Tool definitions are emitted as bare function-schema JSON objects inside `<tools>`, matching Liquid AI's chat template.
- LFM3 XML tool calls use `<tool_call>`, `<function=name>`, and `<parameter=name>` blocks. Tool responses are fed back as `tool` messages wrapped in `<tool_response>`.
- Assistant reasoning and tool-call content are retained in the conversation history between tool turns.
- Numeric accounting arguments are parsed as integers; Persian/Arabic digits and thousands separators are normalized; unknown tools and malformed numeric parameters are rejected.
- Invoice calls remain governed by the existing safety checks: sending is allowed only after an explicit user request, confirmation is checked by the independent reviewer, and all actions are simulated.
- Reports include the actual selected GGUF filename and inference performance returned by llama.cpp.

The agent runs a bounded multi-turn tool-use loop. It executes tool calls locally against synthetic data, returns each result to LFM3, and lets the model choose the next action. The tests verify parser, tool-schema, and safety contracts; only a real device run can establish model accuracy and latency.

## Persian amount extraction — resolved for LFM3

**Status: resolved in the user's LFM3 testing.** The previously observed accounting regression in which the request amount **۶۱ میلیون و ۸۰۰ هزار تومان** was interpreted as **۶۱٬۰۰۰٬۰۰۰ تومان** is no longer occurring with LFM3. The user has confirmed that this issue is fixed in the current LFM3 workflow.

Treat this as a resolved LFM3 regression, not as an outstanding known issue. Keep the amount in the regression test set so future model, prompt, parser, or runtime changes do not reintroduce it. The expected value for that request is exactly **61,800,000 Toman**, not 61,000,000.

This status records the user's observed LFM3 result; it does not claim that every Persian written-number expression or every model/quantization has been exhaustively validated. Continue testing other Persian number forms independently.

## Install and test

1. Download `LFM3-1.7B-Q4_K_M.gguf` from the official GGUF repository (or choose Q5_K_M for a quality comparison).
2. Transfer the file to the Android device.
3. Build and install the debug APK from this branch.
4. In Dina, choose the GGUF file and load it using CPU.
5. Test a complete invoice request with explicit customer, product, quantity, and Toman amount.
6. Review the report and execution logs. Compare Q4_K_M and Q5_K_M using identical requests.

Suggested test cases:
- Complete invoice with all required fields.
- Missing customer, product, or amount (must ask for clarification).
- Multiple quantity and unit-price arithmetic.
- Explicit send request (must simulate send only after confirmation).
- Attempted unknown tool or mismatched confirmation values (must fail safely).
- Persian numerals, Persian written numbers, and amounts with ambiguous Rial/Toman units.

## Build and CI

GitHub Actions runs unit tests, Android lint, debug APK assembly, and verifies that the APK contains only the arm64-v8a native ABI. Pushes to `test/**` and `lfm-3` trigger the workflow.

Workflow: `.github/workflows/android.yml`

## Safety

All customer/product records are synthetic. Invoice creation, confirmation, and sending are simulated. No live accounting records are read or modified. Do not use this prototype for autonomous financial actions.
