# Dina — Professional Double-Entry Accounting (Work in Progress)

This branch is the product-development line for evolving Dina from an offline LFM3 accounting-agent test harness into a Persian-first double-entry accounting application.

**Current state: foundation only. This is not yet a complete accounting application and must not be used for production bookkeeping.** The existing agent screen and synthetic accounting tools have not yet been replaced or connected to the ledger.

## Implemented accounting workspace (in progress)

- Double-entry domain core with integer-only amounts and explicit Rial/Toman units.
- SQLite ledger, chart of accounts, fiscal years and accounting periods.
- Account management UI with create and activate/deactivate operations.
- Manual journal workflow: create a balanced two-line draft, post it after human confirmation, and reverse a posted journal.
- Trial balance and general ledger reports backed by the same SQLite ledger.
- Fiscal-year and accounting-period creation, close and reopen controls.
- A shared `AccountingWorkspace` application facade is used by both the human UI and AI tools.
- Dina AI can read accounts and journals, create accounts, change account status, create journal drafts, create fiscal years/periods, and retrieve ledger reports using real local data.
- AI posting and period/year close/reopen requests are approval-gated; the UI exposes the human confirmation action.
- SQLite schema version 2 includes an additive migration from version 1 for fiscal years and periods.

## Current limitations — not production-ready

- This is an initial vertical slice, not yet a complete professional accounting package.
- Manual journal entry currently supports a simple two-account transaction; multi-line journal editing and live debit/credit totals remain to be built.
- The current UI date fields accept ISO Gregorian dates (YYYY-MM-DD); Persian calendar input/rendering is not implemented yet.
- Sales/purchase invoices, customer/supplier records, receipts/payments, bank reconciliation, inventory/COGS, taxes, and financial statements are not yet connected to the real ledger.
- The legacy invoice AI tools still operate on synthetic data and must be treated as test-only; they do not create real receivables or revenue postings.
- Authentication, user/role permissions, durable audit events, backup/restore and database migration integration tests remain outstanding.
- The app currently uses a local placeholder actor identity; this is not secure multi-user authorization.
- Do not use this prototype for production bookkeeping or autonomous financial actions.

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

Customer and supplier records and the double-entry journal ledger are persisted in the app's local SQLite database. Product lookup and invoice creation, confirmation, and sending remain simulated and are not yet connected to the ledger. This branch is a development prototype, not production accounting software; do not use it as the sole system of record or for autonomous financial actions.


### Business partners (current branch)
Customers and suppliers are persistent SQLite records. Manual UI and AI share the same catalog service for creation, exact-name lookup, listing, activation and deactivation. Product and invoice workflows are still simulated and are not connected to the ledger.
