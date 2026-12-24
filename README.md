# payment-gateway

Self-hosted, multi-bank Virtual Account (VA) payment gateway for Indonesian institutions. Client applications integrate once against a unified API; per-bank adapters behind it speak each bank's own protocol — SNAP, proprietary REST/JSON, or SOAP/XML. It runs on the operator's own infrastructure: the operator holds the bank relationships and the settlement accounts, and the gateway never holds funds.

## Problem

Institutions that collect via VA (campuses, hospitals, foundations) otherwise choose between:

- **SaaS aggregators** — a per-transaction fee on every collection. On enrollment-scale amounts (tuition, building fees) that fee is large in absolute terms.
- **Direct per-bank integration** — a separate, differently-shaped integration for each bank, and no unified reconciliation across them.

This gateway provides one API across many banks, self-hosted, with no per-transaction middleman fee — only the bank's own cost — and a single reconciliation view.

## Scope

- **Channel:** Virtual Account, inbound collection.
- **Banks:** any bank with an adapter. Adapters for real banks are built from those banks' own
  integration specifications and live in private assemblies. This repository ships the adapter seam,
  the SNAP 1.0.2 layer (a public BI/ASPI standard, so it is shared rather than copied per bank), and
  two worked adapters for invented banks, one proprietary REST/JSON and one SNAP. SOAP/XML is a
  supported shape too.
- **Out of scope:** QRIS (percentage MDR is prohibitive for enrollment-scale amounts; flat VA pricing fits that case), outbound disbursement (separate product), credit cards, e-wallets.

## VA hosting models

Selected per escrow account; both supported:

- **Gateway-hosted (Model 1)** — the gateway holds the VA registry. The bank calls the gateway to resolve a VA number (returns payer name + bill, or not-found) and to notify payment. No VA registration at the bank.
- **Bank-hosted (Model 2)** — the bank holds the VA registry. The gateway registers each VA at the bank on creation; the bank validates payments against its own records and notifies the gateway only on payment.

## Charge types

A **charge** is one bill — a single amount owed by one payer. The type is set per charge:

- **Open** — persistent, free amount, accepts repeated payments; it never auto-completes.
- **Closed** — fixed amount, single payment, closes on settlement.

Billing a target amount over several payments is the client application's concern: it reprices one
closed charge over time.

## Pay via any bank

One charge is payable through **1..N sibling virtual accounts**, one per target bank (escrow). The payer can settle at whichever bank is convenient, and the gateway owns the single-debt invariant so consumers never reimplement double-payment prevention:

- **Closed** — the first full payment marks the charge paid and cancels every sibling VA.
- **Open** — payments share one cumulative balance across siblings, and the siblings stay active.
- A near-simultaneous double settlement at two banks is flagged as an overpayment discrepancy for out-of-band refund — never silently accepted.

## VA number allocation

The gateway allocates VA numbers; client applications stay bank-agnostic. Each escrow account carries its bank's number space — company id, prefix, total digits, segment widths and padding. A client supplies only facts it owns: a stable payer key (e.g. a member or student id) and a short slot key that separates one payer's concurrent VAs (e.g. by bill category). The gateway composes one number per target bank, each in that bank's layout, and returns both the VA number and its interbank form. The same payer and slot always get the same number, so a payer can keep it saved in their banking app. A key that is not numeric, or too long for the segment the layout leaves it, is refused rather than truncated: a truncated key composes a well-formed number belonging to a different payer. Implemented in [#1](https://github.com/artivisi/payment-gateway/issues/1).

## Reconciliation

End-of-day cross-check of recorded payments against the bank's actual settlement, per escrow account: matches each credit to a payment, recovers dropped notifications (paid but not notified), and flags amount mismatches, duplicates, and unmatched credits. Reporting per escrow account and per institution grouping.

Indonesian banks generally do not expose a settlement-pull API — settlement is a **CSV exported from the bank's cash-management portal** (or a statement), uploaded to the reconciliation importer. Per-bank CSV column/format mapping is the open work here.

## Admin & access control

A Thymeleaf admin UI manages escrows, consumers, charges/payments, reconciliation, webhooks, operators, and the audit log.

- **Operator accounts** with **permission-based roles** — a fixed permission vocabulary (feature → permission) bundled into **data-driven roles** (ADMIN / OPERATOR / AUDITOR built-in, plus custom roles created at runtime). One role per operator.
- **TOTP MFA** required for all operators; forced password change + MFA enrolment on first login. bcrypt passwords, account lockout, idle-session timeout. No default credential — the first admin is seeded from required config.
- **Bank-callback IP allowlist** — per-provider source-IP rules (managed in the UI) gate the bank endpoints, replacing network-layer filtering for banks whose protocol carries weak or no message-level authentication. Both the guarded paths and the known providers come from the adapters present, so an adapter added by a private assembly is covered without editing the engine.
- Every audited action records the authenticated operator. This is a PCI-DSS-aligned control baseline; the app is out of PCI scope (no card data). See [`docs/security/pci-dss.md`](docs/security/pci-dss.md).

## Running

Prerequisites: JDK 25, Docker (for the test suite's Testcontainers), PostgreSQL 18 (or use the bundled `compose.yml` for local Postgres).

Required configuration (no defaults — the app fails to start if any is missing):

| Variable | Purpose |
|---|---|
| `GATEWAY_DB_URL` / `GATEWAY_DB_USERNAME` / `GATEWAY_DB_PASSWORD` | PostgreSQL connection |
| `GATEWAY_SECRET_KEY` | Base64-encoded 32-byte AES-256 key; encrypts stored secrets |
| `GATEWAY_ADMIN_USERNAME` / `GATEWAY_ADMIN_PASSWORD` | Bootstrap admin, seeded when no operator exists |

```bash
# Build + run the full test suite (Testcontainers spins up PostgreSQL 18; needs Docker)
mvn verify

# Run locally (Flyway applies migrations on startup)
GATEWAY_DB_URL=jdbc:postgresql://localhost:5432/gateway \
GATEWAY_DB_USERNAME=gateway GATEWAY_DB_PASSWORD=gateway \
GATEWAY_SECRET_KEY=$(head -c32 /dev/urandom | base64) \
GATEWAY_ADMIN_USERNAME=admin GATEWAY_ADMIN_PASSWORD='change-me-on-first-login' \
mvn spring-boot:run
```

The admin UI is at `/admin`. On first login the bootstrap admin must change its password and enrol MFA.

## Architecture

The gateway's consumer is typically not an end application but a receivables system — e.g. the sibling [account-receivable](../account-receivable) subledger — which fronts the source systems, opens a charge per receivable, and applies the collected cash. Any application can also consume the API directly.

```mermaid
flowchart TD
  S1[Source system: registration]
  S2[Source system: academic]
  AR[account-receivable<br/>receivables subledger · gateway consumer]
  subgraph GW[payment-gateway]
    API[Unified API<br/>create / inquiry / cancel]
    CORE[VA registry · allocation · lifecycle<br/>open / closed]
    NOTIF[Notification handler<br/>to consumer webhooks]
    RECON[Reconciliation<br/>settlement match · discrepancy · recovery]
    ADMIN[Web admin<br/>escrows · consumers · transactions · recon · audit]
    ADP[Bank adapters<br/>Model 1 / Model 2 · SNAP · REST/JSON · SOAP/XML]
  end
  B1[Bank A<br/>SNAP/REST]
  B2[Bank B<br/>REST/JSON]
  B3[Bank C<br/>SOAP/XML]
  S1 -->|raise receivable| AR
  S2 -->|raise receivable| AR
  AR -->|create charge + VAs| API
  API --> CORE --> ADP
  ADP --> B1
  ADP --> B2
  ADP --> B3
  B1 -->|inquiry / payment| ADP
  B2 -->|inquiry / payment| ADP
  B3 -->|inquiry / payment| ADP
  ADP --> NOTIF
  NOTIF -->|payment webhook| AR
  ADP --> RECON
```

## Stack

- Spring Boot 4 · Java 25
- PostgreSQL 18 + Flyway
- Spring WebClient
- Spring Security (operator auth, TOTP MFA)
- Thymeleaf + HTMX + Tailwind (admin)
- Testcontainers + RestAssured + Playwright (tests); the engine publishes its integration-test harness as a test-jar so adapter assemblies test against the same setup

## Status

Active development.

Implemented:

- charge + sibling-VA lifecycle and Consumer API
- webhook delivery (signed, retried, per-consumer isolation)
- gateway-side VA number allocation, and lookup by either form of the number
- the adapter seam: a fail-loud registry, declared per-escrow adapter settings (encrypted), typed
  refusal reasons and replay reporting; two worked adapters (real banks: private assemblies)
- the SNAP 1.0.2 layer: token, both signature modes, timestamp window, X-EXTERNAL-ID idempotency
- soft expiry with a sweep that retires VAs
- reconciliation with CSV import
- admin UI with operator auth, RBAC and MFA

Open:

- per-bank settlement file mapping and cut-off (deferred: settlement input is a manual portal
  download today; revisit with a bank that delivers files for automated import)
- outbound settlement pull (only if a bank offers it)
- bank-hosted (Model 2) adapters

Design and phase status: [`docs/design/bank-adapter-contract-v2.md`](docs/design/bank-adapter-contract-v2.md).

The adapter SPI, the webhook payload and the configuration change without a deprecation period.
What each change requires of an adapter assembly, a consumer application or an operator is in
[`RELEASE-NOTES.md`](RELEASE-NOTES.md); read it before updating a fork or a deployment.

## Statistics

As of 2026-12-23. Line counts are physical lines, including blanks and comments.

| Area | Count |
|---|---|
| Main Java | 185 files, 10,842 lines |
| Test Java | 53 files, 6,299 lines |
| Test methods | 212 in 33 classes (22 classes drive the admin UI through Playwright) |
| Admin UI templates (Thymeleaf) | 32 files, 2,324 lines |
| Flyway migrations | 15 files, 504 lines |
| Database tables | 19 |
| JPA entities | 18 |
| HTTP handler methods | 83 (20 in 9 REST controllers, 63 in 15 admin UI controllers) |
| Admin permissions | 14 |
| `@SnapSpec` traceability annotations | 20 |
| CI workflows | 5 (build/test, CodeQL, Dependency-Check, SonarCloud, ZAP) |
| Maven dependencies | 21 |
| Commits | 109 (2026-06-24 to 2026-12-22) |

## License

Apache 2.0.
