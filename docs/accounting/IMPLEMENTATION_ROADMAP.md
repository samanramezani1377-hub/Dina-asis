# Implementation Roadmap

## Phase 0 — Preserve and isolate
- [x] Create a dedicated branch from the latest LFM3 agent commit.
- [ ] Keep the existing LFM3 runtime and test harness working during the accounting migration.
- [ ] Replace synthetic accounting tools only after the real ledger services are available.

## Phase 1 — Double-entry domain core
- [x] Account and journal domain models
- [x] Debit/credit validation and balanced-entry invariant
- [x] Draft, post, reverse and closed-period rules
- [x] Unit tests for invalid and valid postings

## Phase 2 — Durable accounting storage
- [x] SQLite schema with foreign keys and database transactions
- [ ] Versioned migrations and seed chart of accounts
- [x] Configurable chart-of-accounts catalog with parent/type/code validation
- [x] Account activation/deactivation rules
- [x] Atomic posting and immutable posted entries
- [ ] Backup and restore verification

## Phase 3 — Accounting application UI
- [ ] Dashboard and company setup
- [ ] Chart of accounts
- [ ] Journal entry editor with live debit/credit totals
- [x] Trial balance calculation service (UI integration pending)
- [ ] General ledger query and UI integration
- [ ] Fiscal year/period controls

## Phase 4 — Business operations
- [ ] Sales and purchase documents
- [ ] Cash/bank, receipts and payments
- [ ] Customer/supplier subledgers
- [ ] Inventory, costing and returns
- [ ] Tax configuration

## Phase 5 — Financial reporting
- [ ] Profit and loss
- [ ] Balance sheet
- [ ] Cash flow
- [ ] Receivable/payable aging
- [ ] Inventory and audit reports

## Phase 6 — AI accounting copilot
- [ ] Read-only accounting query tools
- [ ] Draft transaction proposals
- [ ] Human approval and permission enforcement
- [ ] Evidence-linked explanations and audit logs

## Acceptance gates
- Every posted journal entry balances exactly.
- Posting and reversal are atomic and durable.
- A posted entry cannot be edited or deleted through any application path.
- Trial balance total debits equal total credits.
- Financial reports reconcile to the ledger.
- App restart, migration, backup and restore preserve ledger integrity.
- AI cannot post, alter or delete ledger data without an explicit authorized human action.
