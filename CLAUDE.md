# CLAUDE.md — payment-gateway

Multi-bank Virtual Account gateway. Read this before changing code.

## What this is

A unified VA collection API for Indonesian institutions, with per-bank adapters behind it. Self-hosted; the operator holds the bank relationships and settlement accounts. The gateway never holds funds.

## Stack

Spring Boot 4 · Java 25 · PostgreSQL 18 + Flyway · Spring WebClient · Thymeleaf + HTMX + Tailwind (admin UI). Namespace `com.artivisi.paymentgateway`.

## Domain model (escrow-centric)

`EscrowAccount` is the core unit — one bank biller. It carries everything structural:

- bank/provider (selects the adapter)
- API credentials: client id, client secret, keys, mTLS
- `hostingModel`: `SELF_HOSTED` (Model 1) | `BANK_HOSTED` (Model 2)
- transport + auth: REST/JSON | SOAP/XML; SNAP | proprietary
- endpoints (sandbox / prod)
- settlement: physical bank account
- number space: company id + prefix + digit layout (allocation strategy, slot width, payer width + padding) — the gateway allocates within it
- grouping tags: merchant, institution — labels for reporting/attribution, **not** aggregates

Other entities:

- `Charge` — the unit of money owed, created by a `Consumer`. Carries `payer`, `type` (`OPEN` | `CLOSED`), `amount` (target), `cumulativePaid`, `status`, `expiresAt` (**soft** — see below), and `consumerReference` (the consumer's own bill id; unique per consumer — idempotency key). A charge is payable through **one or more** sibling `VirtualAccount`s across different escrows (pay-via-any-bank). Type and amount live here, not on the VA, because they describe one debt regardless of which bank rail settles it. One escrow hosts both charge types simultaneously.
- `VirtualAccount` — one bank payment instrument for a charge: `charge` + `escrowAccount` (selects the adapter) + gateway-allocated `vaNumber` (composed in the escrow's number space from the charge's payer and slot keys — see VA number allocation) + `status`. The effective amount answered on inquiry is `charge.amount − charge.cumulativePaid` for a CLOSED charge and `charge.amount` for an OPEN one (`InquiryResult.payableAmount`). A single-bank charge is just a charge with one VA.
- `Payment` — one received transaction, against a `VirtualAccount` (and its `charge`). One settles a CLOSED charge; many accumulate for OPEN.
- `Consumer` — a client application (registration, academic, …): client id/secret + webhook URL. Creates charges, receives notifications.
- `ReconciliationRun`, `AuditEvent`.

Settlement is per escrow account (the bank account sits on the escrow). Per-institution settlement = separate escrow accounts grouped by the `institution` tag. There is no first-class `Merchant`/`Institution`/`BankConnection` aggregate — those are grouping tags only.

## BankProvider adapter contract

```
hostingModel(): SELF_HOSTED | BANK_HOSTED
transport+codec (REST/JSON | SOAP/XML), auth/signing (SNAP | proprietary)

SELF_HOSTED (Model 1) — gateway is VA source of truth:
  onInquiry(vaNumber) -> BillDetails | NOT_FOUND      // bank -> gateway
  onPaymentNotification(payload) -> ack               // bank -> gateway

BANK_HOSTED (Model 2) — bank is VA source of truth:
  createVa(virtualAccount) -> ack | rejected          // gateway -> bank
  cancelVa(virtualAccount)                             // gateway -> bank
  onPaymentNotification(payload) -> ack               // bank -> gateway

reconciliation: SettlementSource.fetch(escrow, period) [optional] | importStatement(file)
```

**Real bank adapters are not in this repository.** A bank's integration specification arrives under
that bank's terms, and its message shapes, checksums and response codes come straight out of it — so
they live in a private assembly that depends on this engine as a library and builds the deployable
jar. This repository ships the seam, the SNAP layer, and two worked adapters for invented banks:

- `adapter/spi/BankAdapter` — what a controller cannot express: the provider it serves, its hosting
  model, the path its bank calls, and the **settings it reads from an escrow** (`SettingSpec`s, stored
  encrypted in `adapter_settings`). `BankAdapterRegistry` collects them and **refuses to start** when
  an enabled escrow names a provider no adapter claims, or carries settings its adapter's declaration
  rejects, because the alternative is a bank posting payments to a 404 while the money sits settled.
- Core refuses with a **reason** (`InquiryRejection`, `PaymentRejection`) and reports a replayed
  notification (`AppliedPayment.replayed()`); each adapter maps reasons to its bank's codes in an
  exhaustive `switch`. Exception messages reach some banks verbatim: changing one is a wire change.
- `adapter/snap` — BI/ASPI SNAP 1.0.2, which is a public standard and not any bank's: token issuance,
  both signature modes, the timestamp window, partner/channel checks, and the `X-EXTERNAL-ID` claim
  that commits with the work it guards (`SnapExchange`). Traced to `docs/snap/snap-1.0.2.json` by
  `@SnapSpec`. A SNAP bank's adapter keeps only what the standard leaves to the bank.
- `adapter/demo` — a complete `SELF_HOSTED` REST/JSON adapter for an invented bank, deliberately as
  awkward as a real one. It is the reference for writing the next adapter, the engine's own
  end-to-end test subject, and the payment simulator for non-production environments.
- `adapter/demosnap` — the same for an invented SNAP bank: the reference for a SNAP adapter and the
  SNAP layer's end-to-end test subject.

Design and phase status: `docs/design/bank-adapter-contract-v2.md`.

Anything that must know which banks exist asks the registry: the callback IP allowlist derives both
its URL patterns and its known providers from the adapters present. Hardcoding them was how an
adapter added privately ended up with no allowlist protection at all.

The `BANK_HOSTED` path (e.g. BNI) is part of the interface; implement it when a bank-hosted deal
lands. The demo adapter deliberately does not pretend to demonstrate it, because the engine does not
implement it yet either.

`Payment` creation branches on the escrow's `hostingModel`:
- `SELF_HOSTED` → allocate in space + check local availability → reserve locally (gateway answers inquiries).
- `BANK_HOSTED` → allocate in space → `createVa` at bank → reserve on success (bank is authoritative; gateway keeps a VA↔payment mirror for notification matching + reconciliation).

## Charge lifecycle & pay-via-any-bank

A `Charge` is payable through 1..N sibling `VirtualAccount`s, one per target escrow. The gateway owns the single-debt invariant across siblings so consumers never reimplement double-payment prevention or shared-balance accounting:

- **CLOSED** — the first full payment marks the charge `PAID`; all sibling VAs are cancelled.
- **OPEN** — each payment adds to `cumulativePaid` (**shared across siblings**); the charge **never auto-completes** — there is no cap, no terminal `PAID` state, siblings stay `ACTIVE` indefinitely. This is for a standing/always-active account (e.g. a donation VA), where `amount` is a nominal display target, not an enforced ceiling: inquiry always offers `amount`, and an OPEN charge has no remaining amount (null in the inquiry result and the webhook, left out of outstanding totals). Capped, target-amount billing across multiple payments is the **consumer's** concern: the receivables application holds the schedule and reprices one CLOSED charge over time. There is deliberately no `INSTALLMENT` type — it existed until 2026-08, never carried a production charge, and a bank-side instalment VA is bank-specific.
- Cancelling/repricing a sibling is a **local state change** for `SELF_HOSTED` escrows (the gateway answers inquiries) — no bank call, no cross-bank race in the common path. A cancelled VA's next inquiry returns `NOT_FOUND`.
- Payment handling locks per charge and serializes. Residual race: two `SELF_HOSTED` banks settling a CLOSED charge near-simultaneously can both clear before either notification is processed — the second is flagged as an overpayment/duplicate discrepancy for out-of-band refund, **never silently accepted** (fail loud).
- `BANK_HOSTED` siblings make a cancel race a bank-side payment in flight; resolved through reconciliation recovery (paid-not-notified / notified-not-settled). Defer until a bank-hosted deal lands.

One webhook is emitted per received payment (carrying cumulative + remaining); the charge reaching `PAID` is a terminal event.

**Collectability changes are webhooks too.** A charge going `CANCELLED` — whoever asked for it: the
consumer, an operator in the admin UI, or an ops repair script — emits `CHARGE_CANCELLED`. The
gateway owns collectability (is there a live VA, which generation, can this be paid now) because only
it can enforce `uq_va_escrow_number_active` across every consumer. The consumer owns the debt (is it
owed, how much, is it forgiven) — the gateway deliberately never decides that, which is why expiry is
soft. Those are different questions, so a consumer necessarily keeps a local mirror of charge state,
and **that mirror must be derived from these events, never independently authored**. Without the
event a consumer that did not initiate the cancellation is simply never told: its books keep billing
a debt whose VA is dead, and only diffing the two databases reveals it. Emit on every cancellation
path, including ones the consumer itself triggered — a consumer applying an event it caused is
idempotent, while a missing event is silent divergence.

## Expiry is soft

`expiresAt` is enforced **at read time**: inquiry and payment both refuse a charge past its date. The
sweep retires the charge's VAs — a VA number is scarce and must be free for the next bill — but
**never changes the charge's status**. The debt is still owed, and a charge whose status was flipped
to EXPIRED could never afterwards be observed as "eventually paid", which silently biases collection
analysis against exactly the aged bills such analysis exists to measure. Extending a deadline is
therefore just moving the date; there is no status to unwind.

This also matches the systems being replaced: the self-hosted adapters derive expiry at read time and
leave the bill's own state alone, while a `BANK_HOSTED` bank (BNI) is *sent* the expiry at VA creation
and enforces it itself — so the field is required there regardless of our own policy.

## VA number allocation

**The gateway allocates VA numbers; consumers never compute them.** Decided 2026-09-19, reversing
the earlier consumer-computes design; implemented in `VaNumberAllocator` (issue #1). A consumer
sends `payerKey` + `slotKey` on the charge and names the escrows in `accounts`; it never sends a
number and never receives a layout.

The split follows what each side knows. Everything specific to a bank's number space — company id,
prefix, total digits, segment widths, padding, how the interbank form is composed — lives on the
escrow, and the gateway is the only component that knows it. The consumer supplies only
bank-agnostic facts it owns:

- `payerKey` — its stable identifier for the payer;
- `slotKey` — a short numeric key distinguishing a payer's concurrent VAs. The consumer maps its own
  vocabulary (bill category, invoice type) to slots; the gateway never learns what a slot means.

The gateway composes one number per target escrow, each in that escrow's own layout, and returns
`vaNumber` plus `interbankVaNumber` per account. A consumer must never concatenate a prefix itself:
that copies a bank fact out of the escrow, and it is right only until the layout changes or a second
escrow exists.

The one strategy is `PAYER_ENCODED`: `vaPrefix + leftPad(slotKey, slotDigits) +
pad(payerKey, payerDigits, payerPadding)`. It is deterministic — the same payer and slot get the same
number on every charge, because payers keep that number in their banking app. `payerPadding`
(`LEFT` | `RIGHT`) is explicit per escrow; `RIGHT` exists to reproduce numbers already issued under
that rule. A non-numeric key, or one that overflows its segment, is rejected rather than truncated.
There is no sequential ("last number") strategy; add one when a deployment without standing payer
identities needs it, allocating the counter inside the charge-create transaction so a rejected
charge does not burn a number.

`interbankVaNumber` is composed too, as `interbankPrefix + vaNumber`, and stored on the VA rather
than derived at read time — a payer is told the number once, so a later prefix change must not
rewrite what past charges reported. An empty `interbankPrefix` means the interbank form *is* the
number; null means nobody has said, and the allocator refuses.

**An incomplete layout is refused, never filled in.** The layout cannot be derived from anything the
gateway holds, so `VaNumberAllocator` names the escrow and the missing field instead of guessing a
segment width — a guessed width composes a well-formed number belonging to a different payer, which
the bank accepts and settles. Escrows that predate this (V12 sets `allocation_strategy` and leaves
the rest null) therefore cannot be enabled until an operator records the layout they have been
issuing under; the layout is frozen *once set* and VAs exist, which is deliberately not the same as
frozen whenever VAs exist.

**The 409 on a number conflict is structured, not prose:** a ProblemDetail with
`code: VA_NUMBER_BUSY`, `escrowCode`, `vaNumber`, and — only when the holding charge is the same
consumer's — `heldByConsumerReference`. Once a consumer no longer computes the number, that refusal
is the only way it can find the bill it needs to supersede, and reading it out of a sentence would
make the wording part of the contract. Another consumer's reference is withheld; a cross-consumer
clash on a shared escrow is an operator's problem.

**The 400s from allocation are coded the same way, by whose problem they are.** `KEY_UNENCODABLE`
(with `field` and `escrowCode`) is a payer or slot key the layout cannot hold — a fact about the
request, which the consumer passes back to its own sender. `ESCROW_LAYOUT_INCOMPLETE` is an escrow
that cannot allocate at all — the operator's to fix, never reported upstream as a bad request. An
**empty `vaPrefix` is a layout, not a gap**: a bank whose numbers carry no prefix has an empty one,
and treating it as unconfigured refused every charge through such an escrow.

**VA numbers are reusable.** A number may back several `VirtualAccount`s over time (one per successive charge), but at most **one ACTIVE** per escrow+number (enforced by `uq_va_escrow_number_active`); the rest are retired (PAID/CANCELLED/EXPIRED). Every lookup is therefore **generation-aware**: inquiry resolves the ACTIVE generation; payment/reversal/reconciliation prefer the ACTIVE generation and check idempotency across all generations of the number. Never assume a `(escrow, vaNumber)` maps to a single VA row.

## Reconciliation

End-of-day, per escrow account: ingest the bank's settlement, match credits to payments, recover paid-not-notified payments (mark paid + forward webhook), and flag notified-not-settled, amount mismatch, duplicate, and unmatched credit. Report per escrow and per institution.

**Settlement input is a downloaded file, not an API.** Indonesian banks generally don't expose a settlement pull endpoint — ops download a CSV from the bank's cash-management portal (or a PDF statement). The primary path is the **CSV import** (`/reconciliations/import`) of the gateway's canonical layout. A per-bank file mapping and a per-escrow cut-off are **deferred** (2026-11-19): the one live bank's per-payment export is incomplete and is reconciled by an ops script instead; revisit with a bank that delivers a complete file for automated import (design note, P6/P7). Prefer CSV over parsing PDFs in-app.

Where a bank's transaction list can be fetched, its private assembly publishes a `SettlementSource` (`adapter/spi`). `SettlementPullService` runs it nightly (`gateway.reconciliation.pull`) for every finished day in the catch-up window without a completed pull, and on request from the admin page. A pull is **always report-only**: nobody reviews the list first, so it must not create payments. A fetch that fails is a `FAILED` run with its reason and a dashboard alert, never an empty list.

## Principles

- **Fail loud, no fallbacks.** Missing or invalid config errors explicitly. No default bank, no fallback adapter, no silent default values anywhere.
- **Never log secrets or signatures.**
- **Never hold funds.** Settlement is bank → merchant directly (own-the-rail).
- Runtime config (escrows, consumers) is persisted and validated on use.

## Testing

**Local container engine is OrbStack** (back from Apple Container on 2026-10-31). Testcontainers
detects it through the Docker socket with no `~/.testcontainers.properties`; Ryuk runs normally.

Functional-first: RestAssured + Testcontainers + Playwright. The bank-facing path is covered here
against the demo adapter; each real adapter's tests live with that adapter in its private assembly,
which depends on this repository's **test-jar** so those tests run against the same container, stub
and seeding rather than a copy that drifts.

## Security / DevSecOps

SpotBugs (0 findings), CodeQL, OWASP ZAP DAST, OWASP Dependency-Check, SonarCloud. Frontend: native `fetch` + a thin wrapper; no npm HTTP libraries.

**Admin auth (PCI control baseline — not in PCI scope, no card data; see `docs/security/pci-dss.md`).** Spring Security gates `/admin`: per-operator accounts, bcrypt + min-12 passwords, lockout, 15-min idle session, forced password change + **TOTP MFA** on first login, fail-loud bootstrap admin (no default credential). Every `AuditEvent` carries the authenticated actor. Authorization is **permission-based**: a fixed `Permission` enum (feature → permission, checked via `hasAuthority`), with **data-driven roles** (`role`/`role_permission`, one per operator) editable at runtime via the admin Roles UI — built-in `ADMIN`/`OPERATOR`/`AUDITOR` seeded, custom roles addable.

**Bank-callback access control.** Callback authentication differs per bank and some carry none at all; which bank is which belongs with that bank's adapter, not here. App-layer **per-provider IP allowlist** (`bank_ip_rule`, admin-managed) gates `/api/bank/*` plus whatever paths the registered adapters declare — source IP not allowlisted → 403, no rule = unrestricted. Needs `server.forward-headers-strategy` + a trusted proxy behind a load balancer.

## Governance

Apache 2.0, generic product, **public**. Briefly private on 2026-08-26 while production data was
removed from the tree and from history; the history was rewritten and force-pushed, so commit SHAs
predating that no longer resolve.

No client names, credentials, endpoints, or sample data; neutral domain naming throughout. The
product ships to more than one operator — anything deployment-specific belongs in the deploy repo,
and **a bank's protocol belongs in a private adapter assembly**, not here. Removing the launch
adapters from HEAD on 2026-09-29 does not remove them from this repository's history; only a rewrite
and a recreated remote would, and the detached public fork is beyond the reach of either.
Test fixtures count, and they are how every leak so far happened: a real settlement account number,
a payer name, and the operator's bank-assigned company id all reached this repo as fixture values.
A third party's name in a fixture is PII whatever the repository's visibility.

**One fork was detached and remains public** (`syahdafahreza/payment-gateway`, last pushed
2026-07-29). The rewrite cannot reach it. The account number and payer name both entered on
2026-08-25 and are absent from it; the company id entered 2026-06-26 and is in it, so that value is
public regardless of what this repository does.

## Build sequence

0. **Scaffold** — SB4/Java25, PostgreSQL+Flyway, escrow + consumer registry (runtime admin), fail-loud config.
1. **Core** — `Charge` + sibling-VA lifecycle (create / validate / reserve / inquiry / cancel / expire), the charge types (OPEN, CLOSED), shared-cumulative accounting + first-paid-cancels-siblings; Consumer API; webhook-forward framework.
2. **Adapters** — the `BankAdapter` seam, the registry's fail-loud check, and the demo bank
   (inquiry + payment notification, self-hosted). Real banks are built in a private assembly.
3. **Reconciliation** — settlement pull/import, matching, discrepancy handling + recovery, for all three banks.
4. **Web admin UI** — escrow + consumer management, transaction list, reconciliation dashboard, audit log.
