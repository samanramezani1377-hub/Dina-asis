# Dina — Professional Double-Entry Accounting

## Product direction

This branch evolves the existing offline Android agent prototype into a Persian-first, professional accounting application. The accounting ledger is the source of truth. The LFM3 agent is an assistant that may prepare proposed operations, but it must never be the accounting engine or bypass accounting validation.

## Non-negotiable accounting invariants

1. Every posted journal entry has at least two lines.
2. Every line has exactly one positive side: debit or credit.
3. Total debits equal total credits for each posted entry, in the same currency.
4. Posted entries are immutable. Corrections use linked reversal and replacement entries; no silent edits or deletes.
5. Every posting is atomic and durable.
6. Every posting references existing, active accounts and an open fiscal period.
7. Amounts use integer minor units, never floating point. The initial company currency is IRR/Toman-aware, with explicit currency and unit metadata to prevent Rial/Toman ambiguity.
8. User authorization is enforced by application services, not by model prompts.
9. AI-generated journal proposals remain drafts until a human explicitly approves posting.
10. Audit events record who/what initiated, approved, posted, reversed, and exported each operation.

## Functional scope

### Accounting foundation
- Company profile, fiscal years and periods
- Chart of accounts with hierarchical codes and account types
- Double-entry journal, draft/post/reverse workflow
- General ledger, account activity, trial balance
- Opening balances and closing entries
- Accounting policies for dates, currency, rounding and locked periods

### Daily operations
- Sales invoices, purchase bills, receipts and payments
- Customers, suppliers, products/services, warehouses and inventory valuation
- Cash, bank, cash transfers and bank reconciliation
- Accounts receivable/payable and aging
- Discounts, returns, taxes and configurable tax accounts
- Cost of goods sold and inventory movements

### Reporting
- Trial balance
- General ledger and journal register
- Profit and loss
- Balance sheet
- Cash flow
- Receivables/payables aging
- Inventory valuation and movement
- Period comparisons and exportable reports

### Controls and usability
- Persian RTL interface and Persian calendar support
- Role-based permissions and approval thresholds
- Audit trail and data backup/restore
- Import/export with validated templates
- Search, filters, attachments and document numbering
- Offline-first storage; network sync is a later, explicit capability

### AI assistant
- Read-only questions over authorized accounting data
- Drafting transactions and explaining proposed debit/credit lines
- Tool calls go through typed application services
- No direct SQL access, no direct ledger mutation, no autonomous posting
- Every proposed action shows source, amounts, accounts and expected ledger impact
- Reviewer checks evidence, but cannot replace human authorization

## Delivery strategy

Build and verify in vertical slices. The first slice is a deterministic double-entry domain core and automated tests. The next slice adds durable SQLite persistence and migrations, then the chart-of-accounts and journal UI. Operational documents and reports are built only on top of posted ledger events.

This is a product roadmap, not a claim that the current prototype is already production-ready. Tax, payroll, statutory reporting, and localization requirements must be validated for the target jurisdiction before commercial deployment.
