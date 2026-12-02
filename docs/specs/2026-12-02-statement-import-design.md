# Statement import (and export): design — 2026-12-02

Status: **draft for your approval.** Built so far: the PhonePe CSV reader (`core/statement`), test-first. Every product call I made is marked **[A#]** and can be overturned by number.

## 1. Intent

A new user has months of payments in PhonePe, Google Pay or Paytm before they install Vyaya. They download the app's
statement (CSV, Excel or PDF), open it in Vyaya, and Vyaya logs every payment it doesn't already have. Home, Saved,
budgets and People update by themselves, because Vyaya calculates them from entries (CLAUDE.md rule 8.5).

- **Goal:** a first-day user sees their last few months in a minute, correctly, with no payment counted twice.
- **Non-goals (this version):**
  - bank statements;
  - password-locked PDFs;
  - scanned (image) PDFs;
  - arbitrary CSV column mapping;
  - "share to Vyaya" from other apps.
- **Anti-goals:** it fails even if it technically works if:
  - a payment is doubled;
  - one file is partly imported without saying so;
  - a friend's statement, forwarded on WhatsApp, lands in the wrong person's app unnoticed;
  - the statement file or its text stays on the phone after the import;
  - a 400-row import fires a flood of questions or alerts.

## 2. What the four sample files showed

They stay outside the repository. Tests use synthetic files of the same shape (§9).

| File | Shape | Reference | Money in or out | Category | Totals printed |
|---|---|---|---|---|---|
| PhonePe CSV | table: date, time, details, PhonePe id, **UTR**, DEBIT/CREDIT, instrument, amount | UTR (12 digits) | DEBIT/CREDIT column | none | no |
| Paytm Excel | sheet 1: summary; sheet 2: one row per payment, signed amount | UPI Ref No (12 digits) | the sign; self transfers have no sign | **Paytm's tag** (Food, Groceries, Travel…) | yes: paid, received, counts, per account |
| Paytm PDF (69 pages) | the same payments as the Excel file, as a laid-out table | UPI Ref No | "+ Rs" / "- Rs" | Paytm's tag | yes |
| Google Pay PDF | laid-out list | UPI Transaction ID (12 digits) | only the words "Paid to" / "Received from" | none | yes: Sent, Received |

Findings that shape the design:

1. **The 12-digit reference is the bank's RRN**, the same number the SMS and notification capture already stores in
   `upiRef`. Some references start with 0, so they are kept as text. PhonePe's own `T…` id is not used for matching.
   Checked on the samples: the 2 references that appear in both the PhonePe and the Paytm file are the same payments,
   with the same amount and direction.
2. **Most files verify themselves.** Paytm and Google Pay print their totals, and Vyaya checks its own reading against
   them (§5, C9). PhonePe prints none, so a PhonePe file is checked by its shape instead (C9).
3. **The file name says nothing.** Two samples are `DOC-…-WA0001.pdf` (forwarded on WhatsApp), so Vyaya recognises the
   format from the file's content, never from its name.
4. **The PDFs carry real text, not images.** One font encoding (Type0 / Identity-H with a ToUnicode map), Flate
   compression, no encryption, no object streams. A small pure-Kotlin reader in the shared core gets positioned words
   from both (spike done, thrown away).
5. **A statement spans 6–12 months**, not the 2 the user wants, so the user picks a range.
6. **Paytm's PDF has no year on rows** ("30 Nov"). The year comes from the statement period, with rows newest first.
7. **Account suffixes are sometimes 2 digits** ("Airtel Payments Bank - 07"). Vyaya's account mask needs 3–6 digits,
   so these accounts are matched by name.

## 3. Approaches considered (how to read PDFs)

| Approach | Gain | Cost | Pick |
|---|---|---|---|
| **A. A pure-Kotlin reader in the shared core** (inflate, objects, ToUnicode, text positions) | Same result on Android and iPhone. No new dependency. Testable in core. The same inflate also opens `.xlsx` (a zip). | About 800 lines to write and harden. It reads only the PDF shapes we know; others get "can't read". | **✓** |
| B. PdfBox-Android, and PDFKit on iPhone | Reads more PDF variants | Two extractors giving different text per platform; several MB; a large attack surface for untrusted files; supply-chain review | ✗ |
| C. Render pages and OCR them (ML Kit / Vision) | Works on scans | Digit errors on amounts break rule 8.1's promise; a model download may touch the network (rule 8.8) | ✗ |

## 4. The user's journey

```
Settings › Import a statement
┌──────────────────────────────────────────────┐
│ Bring in payments from before Vyaya           │
│ [ Choose file ]   CSV · Excel · PDF           │
│ How to download it:  PhonePe · Google Pay · Paytm
└──────────────────────────────────────────────┘
            ↓ (read on the phone; nothing is saved yet)
┌──────────────────────────────────────────────┐
│ Paytm statement · R. Sharma · ******1234      │  ← whose statement it is (C4)
│ 2 Dec 2025 – 1 Dec 2026                       │
│ ✓ All 312 payments read; matches Paytm's totals │  ← C9
│ Import:  (Last 3 months) 6 months  Everything │  ← C7
│ ─────────────────────────────────────────────│
│ 140 payments · ₹24,310 out · ₹18,200 in       │
│ ✓ 12 already in Vyaya, skipped                │  ← C10
│ ⇄ 3 between your own accounts, not spending   │  ← C13
│ ? 2 may be entries you typed: check in Detected│  ← C11
│ + New account: Airtel Payments Bank ••07 [✓]  │  ← C16
│ [ Import 140 payments ]                       │
└──────────────────────────────────────────────┘
            ↓
  "140 added from your Paytm statement. 2 to check in Detected."  [Undo]
  Settings › Imports: Paytm, 2 Dec, 140 payments  [Undo this import]
```

## 5. Challenges a user can face, and what Vyaya does

Getting the file
- **C1. "I don't know where to download it."** Each app hides it differently. Vyaya gives a short, offline guide per
  app (PhonePe, Google Pay, Paytm). **[A1]** The wording is checked against each app's current version before release.
- **C2. The file came by email or WhatsApp with a meaningless name.** The format is recognised from content (§2.3).
  The system file picker opens Downloads, Drive and WhatsApp's documents. No storage permission is needed.
- **C3. The file is a screenshot, a password-locked PDF, a scanned PDF or an unknown app's statement.** Vyaya
  explains what it found and what it can read, and saves nothing:
  - a locked PDF: "This PDF is locked with a password. Download it again without one from the app, or use its Excel or
    CSV version."
- **C4. It's someone else's statement** (forwarded). The summary shows the name and masked number printed on the
  statement, so the user notices before importing. Vyaya doesn't store them.

Reading it right
- **C5. Dates and times.** Formats differ by app ("02 Dec, 2025", "01/12/2026", "30 Nov" with no year). Times are read
  in the user's home time zone (Settings), so a payment at 11:50 pm on the 31st stays in its month.
  - **[A2]** Statements are taken as Indian Standard Time when the user's zone is Asia/Kolkata, and in the user's zone
    otherwise.
- **C6. Amounts.** "₹2,150", "Rs.12,345.67", "+5,000.00" and "1100.40" are read as exact paise through the existing
  amount reader, never as Float or Double (rule 8.1). Zero, negative or over-limit amounts make the row unreadable (C9).
- **C7. The statement covers a year; the user wants 2 months.** Range chips, with a live count.
  - **[A3]** The default is "Last 3 months" (this month and the two before).
- **C8. Failed, pending or reversed payments.**
  - None of the samples has a failed or pending row, so their wording is unknown. A row whose type Vyaya doesn't know
    refuses the whole file (C9) rather than being guessed or skipped. **[A13]** Skipping them can come later, once a real
    statement shows the wording.
  - A refund ("Refund from Amazon…") is income, linked to its original payment when exactly one matching payment is
    found (`linkedEntryId`).
  - **[A4]** Refunds stay income, like cashback (your earlier decision).
- **C9. Vyaya misread or missed rows.** This is a hard gate.
  - Every row must parse, and when the statement prints totals and counts, Vyaya's sums must equal them to the paisa.
  - On any mismatch nothing is imported: "This Paytm statement doesn't add up as Vyaya reads it (310 of 312
    payments). Nothing was added. Try the Excel version."
  - A file is never partly imported.
  - **PhonePe prints no totals**, so a cut or edited PhonePe file can't be caught by sums. Instead:
    - every row must read;
    - a payment row after the table's end (a blank line) refuses the file;
    - the reader is limited in size before it splits the text.

    A file cut exactly at a row boundary still reads as a shorter statement. The period on the summary screen is the
    user's check.

Not counting anything twice
- **C10. Payments Vyaya already captured** (notifications or SMS since install), or the same statement imported again.
  - The same 12-digit reference and amount means the same payment, and it is skipped.
  - Without a reference, the existing rules apply: amount, type and a time window, and the payee chooses among several
    candidates.
  - Re-importing the same file adds nothing and says "Already in Vyaya".
- **C11. Payments the user typed in, or recurring entries** (rent). These may or may not be the same payment, so they
  go to Detected for the user to decide (the existing "possible duplicate" rule), never silently.
- **C12. Two statements that overlap.** An app's statement can also list payments made in another app. Paytm's file
  lists money received "via Other UPI App - PhonePe", and those payments are in PhonePe's file too, with the same
  reference. When the user imports both files, the reference rule (C10) keeps one.
- **C13. Money between the user's own accounts.**
  - Paytm's "Self Transfer" rows become transfers (not spending, not income).
  - A credit "Received from <the statement owner's own name>" is offered as a transfer, ticked by default.
  - **[A5]** It is not silently converted: the owner's name could be a namesake.
- **C14. Undo, then import again.** The existing rule keeps a deleted payment deleted when its message comes back.
  Entries removed by "Undo import" are excluded from it, so importing the file again works.

Making it useful
- **C15. 400 payments with no category.**
  - Paytm's own tags are mapped to Vyaya's categories (Food → Food, Groceries → Groceries, Travel / Taxi / Commute /
    Fuel → Transport…).
  - The user's merchant memory applies first ("Swiggy → Food").
  - **[A6]** Everything else stays uncategorised in this version; a "sort your top payees" step is proposed for later
    (§8).
- **C16. Accounts.** "Paid by HDFC Bank 1234" matches an account with that mask. An unknown one is offered as a new
  account, ticked by default **[A7]**. Paytm's 2-digit suffixes are matched by name.
- **C17. Money sent to a person.** Is it spending, a loan or a split? It is imported as spending, uncategorised.
  Incoming money from people is imported as income.
  - **[A8]** No "Did Rahul pay you back?" question per row: a statement can hold dozens.
  - The summary says how many were person-to-person, so the user can review them.
- **C18. Past months change.** Saved and budget progress for those months are recalculated (rule 8.5). The import
  sends no budget alerts.

Safety
- **C19. Huge or hostile files** (zip bombs, endless PDFs, 10-year exports). Hard limits:
  - file size 20 MB;
  - 300 PDF pages;
  - 50 MB inflated in total;
  - 20,000 rows.

  Reading runs off the main thread and can be cancelled. Text is cleaned as it enters (SEC-010). The CSV export
  already neutralises formulas.
- **C20. Privacy.**
  - The file is copied to app storage, read and deleted at once.
  - Nothing from it is logged.
  - Only the fields an entry has are kept: payee, amount, time, reference, account, and the user's own UPI note as the
    note.
  - The statement's email, phone and the other side's UPI ID are not stored.
  - Import sits behind the app lock.
- **C21. The app is killed mid-import.** The whole import is one database transaction, so it is either all there or
  not at all.
- **C22. A notification arrives mid-import.** The import takes the same lock as capture, so the two never interleave.

## 6. How it fits the code

1. **A new module `core/statement`**, pure Kotlin, compiled for iOS:
   - `Inflate` (RFC 1951), `ZipReader`, `XlsxReader` (shared strings plus one sheet; numbers as decimal text);
   - `CsvReader` (BOM, quotes, CRLF);
   - `PdfText` (objects, Flate, ToUnicode, positioned words; refuses encryption and object streams);
   - format readers: `PhonePeCsv`, `PaytmXlsx`, `PaytmPdf`, `GPayPdf`, `VyayaCsv`.

   Each returns a `Statement`:
   - the app;
   - the owner as printed;
   - the period;
   - rows: time, amount (paise), direction, payee, reference, account label, tag, note, and whether it is a
     self-transfer, failed or refund;
   - the printed totals.

   `Detect` picks the reader from content.
2. **`StatementImport.plan(statement, existing entries, accounts, merchant memory, range, now)`** gives an `ImportPlan`:
   - entries to add;
   - payments skipped as already there;
   - transfers;
   - review items for Detected;
   - new accounts;
   - the reconciliation result.

   It reuses `Capture`'s matching rules through a new entry point for already-structured rows (no filters, no message
   parsing).
3. **`ImportStore.apply(plan)`** runs in one Room transaction under the capture lock. It records the import, with its
   entry ids, in a local `imports` table (not in backups). `ImportStore.undo(importId)` soft-deletes those entries,
   except ones the user has edited since; it asks about those.
4. **`EntrySource.STATEMENT`** marks imported entries. "Why was this logged?" then says "From your Paytm statement,
   imported 2 Dec". These change together:
   - `Capture.CAPTURED`, so a later SMS import de-duplicates against them;
   - the CSV export's Source column;
   - **backup schema v5**, with a migration and a round-trip test (rule 8.7).

   v1–v4 files still restore.
5. **Room version bump** for `imports`, with a migration test.
6. **UI:** shared Compose screens (import, summary, result, imports list) and an Android file picker. The iPhone picker
   comes with iPhone backups (both need the iOS document picker).

## 7. Decisions I made (overturn any by number)

| # | Decision |
|---|---|
| A1 | Offline "how to download" guide per app |
| A2 | Statement times read in the user's home zone (IST by default) |
| A3 | Default range: last 3 months (this month and the two before) |
| A4 | Refunds are income, linked to the original when unique |
| A5 | "Received from <owner's name>" offered as a transfer, ticked; Paytm "Self Transfer" always a transfer |
| A6 | Categories only from Paytm's tags and merchant memory in v1 |
| A7 | New accounts offered, ticked by default |
| A8 | No per-row repayment questions or budget alerts during import |
| A9 | A file that doesn't reconcile with its own printed totals is refused whole |
| A10 | Imported entries get a new source, STATEMENT (backup v5), rather than pretending to be SMS |
| A11 | Formats in v1: PhonePe CSV, Paytm Excel, Paytm PDF, Google Pay PDF, and Vyaya's own CSV |
| A13 | A row of a type Vyaya doesn't know (failed, pending, anything new) refuses the file, rather than being skipped |
| A14 | Details in a wording Vyaya doesn't know (not "Paid to", "Payment to" or "Received from") give no payee, since the text may hold a phone number |

## 8. Export: what exists, and what I propose (your choice)

Exists today:
- Settings › Export spreadsheet: every entry as CSV, formula-safe, Excel-friendly.
- Backup and restore: JSON lines, optionally encrypted.

Proposed:
- **E1. A date range on the spreadsheet export** (this month, last month, last 3 months, custom, everything). For
  sharing a period with family or an accountant.
- **E2. Vyaya's own CSV can be imported back**, through this same import (A11). Rows whose `id` is already in Vyaya are
  skipped. This also serves as a template for people moving from another tracker or a spreadsheet. The CSV header
  stays as it is.
- **E3. "Share" after export** (the system share sheet), as well as saving to a file.
- **E4 (later).** A monthly PDF summary (in, out, Saved, top categories).

**[A12]** I'd build E1 and E2 with this feature; E3 and E4 after.

## 9. How it's built and tested (CLAUDE.md rules 1–4)

Order: CSV readers → Excel (inflate, zip) → plan and reconciliation → database apply and undo → Android screens → PDF
reader → export E1/E2. Each step is test-first.

- **Unit:**
  - a reader per format on synthetic fixtures built to the samples' shape;
  - `Inflate` against the JVM's Deflater (property test);
  - reconciliation;
  - de-dup against captured, typed and recurring entries;
  - same payee and amount one minute apart with different references (two payments);
  - a reference starting with 0;
  - Paytm's year inference across December–January.
- **Local only:** a test reads your real files from a path outside the repository when it is set, and skips otherwise.
  It checks that the Paytm PDF and Excel give identical rows, and that every file reconciles.
- **Integration:**
  - the import on an in-memory Room database;
  - undo and re-import;
  - an import racing a capture;
  - backup v5 round trip.
- **Simulation:** thousands of synthetic users each import overlapping statements on top of captured payments. Checks:
  zero doubles, zero misses, and Saved equal to an independent ledger.
- Both Android and iOS targets run before anything is called done. Then the break phase report.
