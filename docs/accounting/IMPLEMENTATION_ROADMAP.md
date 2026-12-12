# Implementation Roadmap

## Phase 0 — Preserve and isolate
- [x] Create a dedicated branch from the latest LFM3 agent commit.
- [x] Keep the LFM3 runtime and test harness available while the accounting workspace is introduced.
- [x] Preserve legacy invoice tools as explicitly simulated test tools; do not represent them as live accounting.

## Phase 1 — Double-entry domain core
- [x] Account and journal domain models
- [x] Debit/credit validation and balanced-entry invariant
- [x] Draft, post, reverse and closed-period rules
- [x] Unit tests for valid and invalid postings
- [x] Trial balance and general ledger calculation services

## Phase 2 — Durable accounting storage
- [x] SQLite schema with foreign keys and database transactions
- [x] Version 1-to-2 additive migration for fiscal years and accounting periods
- [x] Configurable chart-of-accounts catalog with parent/type/code validation
- [x] Account activation/deactivation rules
- [x] Atomic posting and immutable posted entries
- [ ] Database integration tests and migration verification against an existing v1 database
- [ ] Backup and restore verification
- [ ] Durable audit event store

## Phase 3 — Shared manual accounting workspace and AI tools
- [x] Launch the accounting workspace as the main app screen
- [x] Dashboard and starter chart-of-accounts action
- [x] Manual account creation and activation/deactivation
- [x] Manual balanced two-account journal draft creation
- [x] Manual journal posting and reversal controls
- [x] Trial balance and general ledger UI
- [x] Fiscal year and period creation, close and reopen UI
- [x] Shared AccountingWorkspace facade used by manual UI and AI tools
- [x] AI tools for account/journal listing, account creation/status, journal drafts, fiscal years/periods and ledger reports
- [x] Human approval gate for AI-requested posting and period/year close/reopen
- [ ] Multi-line journal editor with live debit/credit totals
- [ ] Full account editing, parent hierarchy UI and opening balances
- [ ] Persian calendar input/rendering and localized date handling
- [ ] Integration tests for AI tool gateway against a temporary SQLite database

## Phase 4 — Business operations
- [ ] Real customer and supplier master data
- [ ] Sales and purchase documents with generated journal drafts
- [ ] Cash/bank, receipts and payments
- [ ] Customer/supplier subledgers and aging
- [ ] Inventory, costing, returns and COGS
- [ ] Tax configuration and tax postings

## Phase 5 — Financial reporting
- [ ] Profit and loss
- [ ] Balance sheet
- [ ] Cash flow
- [ ] Receivable/payable aging
- [ ] Inventory and audit reports
- [ ] Export and print layouts

## Phase 6 — AI accounting copilot
- [x] Shared typed tool execution path through accounting application services
- [x] Read-only account, journal and report tools
- [x] Draft journal and account-management tools
- [x] Human approval gate for high-impact posting and period/year lifecycle actions
- [ ] Evidence-linked approval screen showing source request, accounts, amount and ledger impact
- [ ] Role-aware permissions and real user identity
- [ ] Natural-language query coverage for all business modules
- [ ] Document/image extraction into reviewed drafts

## Acceptance gates
- Every posted journal entry balances exactly.
- Posting and reversal are atomic and durable.
- A posted entry cannot be edited or deleted through any application path.
- Trial balance total debits equal total credits.
- Financial reports reconcile to the ledger.
- App restart, migration, backup and restore preserve ledger integrity.
- AI cannot bypass application services or silently perform a human-approval-gated action.
- Manual UI and AI tool calls produce the same persisted records and validation outcomes.
- The prototype is not considered production-ready until authentication, audit, backup/restore, migration and business-module tests pass.


## Delivered in the current branch
- Multi-line balanced journal drafts through the shared workspace, manual editor and AI tool.
- Persistent business partners (customer, supplier or both) with SQLite schema migration v2 → v3.
- Shared manual/AI create, exact-name lookup, list and activation-status operations for business partners.

## Next implementation slice
- Product/service catalog and units.
- Sales and purchase invoice drafts linked to persistent business partners.
- Invoice line totals, discounts, taxes and validation.
- Generate balanced journal drafts from invoice documents through the shared application service; keep final posting behind human approval.
