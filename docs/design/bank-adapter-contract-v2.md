# Bank adapter contract v2 — design note and implementation plan

Status: P1–P4 done 2026-11-19 (branch `adapter-contract-v2`); P5 absorbed; P6, P7 deferred.

## Resume here

Work is done in phases, one commit series per phase, each phase green on its own. Update the
checkbox and the date when a phase lands; the next session starts at the first unchecked phase.

| Phase | Scope | Repo | Status |
|---|---|---|---|
| P1 | Typed inquiry/payment outcome | engine + assembly | [x] 2026-11-19 |
| P2 | Lookup by interbank form | engine | [x] 2026-11-19 |
| P3 | Declared adapter settings | engine | [x] 2026-11-19 |
| P4 | SNAP layer in the engine | engine + assembly | [x] 2026-11-19 |
| P5 | Response profile per SNAP bank | engine + assembly | absorbed (see P5) |
| P6 | Settlement file mapping | engine + assembly | deferred 2026-11-19 |
| P7 | Settlement cut-off | engine | deferred 2026-11-19 |
| P8 | Fee policy | engine | deferred |
| P9 | Key rotation | engine | deferred |

P1 and P2 are independent. P4 needs P1 and P3. P5 needs P4. P6 and P7 are independent of the rest.

## Why

Reviewing a new SNAP bank's specification against the existing SNAP adapter showed that most of
the questions it raises have generic answers, but the current contract gives them nowhere to go:

- **Core reports outcomes as untyped exceptions.** `InquiryService` throws `NotFoundException` for
  "no such VA", "VA retired", "charge paid", "charge cancelled" and "charge expired" alike, and
  `PaymentApplicationService` throws `InvalidPaymentException` for every rejection. An adapter
  cannot answer a bank's distinct codes for *expired* and *already paid* without parsing messages.
- **A replayed payment is indistinguishable from a new one.** `apply()` returns the recorded
  `Payment` either way. Every bank has a code or a convention for "already received"; no adapter
  can use it accurately.
- **Escrow settings only fit banks that all need the same fields.** `EscrowAccount` has one column
  per setting. `partnerId` and `channelId` exist for SNAP banks and nothing reads them. A setting
  only one protocol needs would become a column every escrow carries, and the no-defaults rule
  would force a value onto escrows of banks that have no use for it.
- **SNAP is a public standard, and its implementation sits in the private assembly.** Token
  issuance, signature verification, `X-EXTERNAL-ID` handling, response-code structure and field
  padding come from BI/ASPI SNAP 1.0.2, not from any bank. The next SNAP bank would copy it.
- **Settlement import accepts only the gateway's own canonical CSV.** Each bank's export has to
  be converted by hand before import.

## Principles

1. **Core speaks canonical outcomes; the bank's vocabulary is a table.** Core returns a closed set
   of outcomes. Each adapter maps every outcome to its bank's response. The mapping is data and is
   checked to be exhaustive at startup.
2. **Shared protocol code is a catalogue, selected by id.** A protocol variation (a signature
   method, a padding rule) is implemented once and chosen per escrow by id. It is never copied into
   a bank adapter.
3. **Settings are declared by whoever needs them, and required only there.** An adapter declares
   the settings it reads. An escrow stores values for its adapter's declaration. A missing or
   invalid required value refuses the escrow at enable time and refuses startup for an enabled
   escrow. Nothing is defaulted.
4. **A claim is owned; the owner retrying is not a duplicate.** Any idempotency claim (a
   transport request id, a bank reference) is written in the same transaction as the state change
   it protects and records what it produced. A retry by the same request returns that result.
5. **Prefer settings and tables over overriding code.** A bank adapter that subclasses or copies
   shared behaviour stops receiving fixes to it. Bank-specific code is the last resort, for what
   cannot be declared.
6. **Generic stays public; a bank's protocol stays private.** The engine gets the mechanisms. A
   bank's values (its response table, its settings, its settlement mapping) live with that bank's
   adapter in the private assembly.

## P1 — Typed inquiry/payment outcome

**Change (as built).**
- `InquiryRejection`: `VA_NOT_FOUND`, `VA_RETIRED`, `CHARGE_PAID`, `CHARGE_CANCELLED`,
  `CHARGE_EXPIRED`. `InquiryService.inquire()` throws `InquiryRejectedException(reason, message)`,
  a `NotFoundException`.
- `PaymentRejection`: `VA_RETIRED`, `CHARGE_PAID`, `CHARGE_CANCELLED`, `CHARGE_EXPIRED`,
  `AMOUNT_MISMATCH`, `AMOUNT_NOT_POSITIVE`. `apply()` throws `PaymentRejectedException(reason,
  message)`, an `InvalidPaymentException`. A number unknown to the escrow stays a plain
  `NotFoundException`: one exception class cannot extend both parents, and that refusal is about
  the number, not the charge.
- A retired VA whose charge is paid (a sibling settled it) reports `CHARGE_PAID`, on inquiry and on
  payment: to the payer the bill is paid, whichever bank's VA settled it.
- `apply()` returns `AppliedPayment(Payment payment, boolean replayed)`. `replayed` is true on both
  idempotency hits (before and after the charge lock).
- The replayed payment is loaded with its charge. Before, it came back with a lazy charge, and an
  adapter reading it after the transaction answered the bank's resend with a 500.
- Exception messages are unchanged: some adapters send them to their bank verbatim.
- `reverse()` keeps its current exceptions; reversal is out of scope here.

**Callers.** Demo adapter (this repo) and every adapter in the assembly. Reconciliation recovery
calls `apply()` too: it must treat `replayed` as "already recorded". The return-type change breaks
the assembly build, which is intended: the assembly update ships the same day.

**Live adapters keep their wire behaviour.** An adapter already serving production maps every new
outcome to exactly the response it sends today, including a replayed payment answered as the
original success. P1 is a refactor for them. Using a more precise code for one reason is a separate,
deliberate change per bank, decided against that bank's expected behaviour.

**Compatibility.** The new exceptions subclass the old ones permanently, so an adapter that only
catches `NotFoundException` / `InvalidPaymentException` answers exactly as before instead of letting
a new type escape as a 500. Adapters that care about the reason map it in an exhaustive `switch`
with no `default`, so a reason added later breaks their build rather than reaching a bank as the
wrong code.

**Build note.** After installing a changed engine, build an adapter assembly with `clean`: an
incremental compile kept stale classes and reported success against the new signatures.

**Tests.** Demo adapter end-to-end: one case per rejection reason, plus a replayed notification
answered with the demo bank's "already received" code. Existing payment tests assert the reason,
not the message text.

**Done when** no adapter or service inspects an exception message to decide a response.

## P2 — Lookup by interbank form

**Change (as built).** `VaNumberResolver` serves inquiry, payment and reversal. One query matches
the input against `vaNumber` or `interbankVaNumber`; when it matched only the interbank form, a
second query loads every generation of the resolved number, because generations allocated before the
interbank form was stored carry none and idempotency must see them all. An input that resolves to
more than one VA number is refused with `IllegalStateException` naming the escrow: a layout error,
never a choice. Refusal messages still quote the number as the bank sent it. Reconciliation is
unchanged; settlement files are normalised by P6.

V13 adds `(escrow, interbank_va_number)` and a full `(escrow, va_number)` index. The only index on
the number before was the partial ACTIVE-only unique one, which cannot serve a read across
generations.

**Escrow resolution is unchanged.** `EscrowResolver` keeps matching on prefix and digit length.
Adapters that resolve the escrow from the number before calling core therefore still refuse an
interbank-form number at resolution, exactly as today. Accepting the interbank form for such an
adapter is a separate, deliberate change, because a bank may route an interbank lookup differently
from a payment.

No adapter in the assembly stripped prefixes, so nothing was removed there.

**Tests.** Inquiry and payment by both forms; the ambiguity case refuses; generation rules
(ACTIVE preferred, idempotency across generations) hold for both forms.

## P3 — Declared adapter settings

**Done 2026-11-19 (as built).**
- `BankAdapter.settings()` returns `List<SettingSpec(key, type, required, secret, allowed,
  description)>`; no default method, so every adapter states its list, empty when it needs none.
  Types: `STRING`, `INTEGER`, `DURATION`, `ENUM`, `PEM_PUBLIC_KEY`.
- `escrow_account.adapter_settings`: **one AES-GCM encrypted JSON document** through the existing
  secret cipher, not `jsonb`. Which keys are secret is the adapter's knowledge and a JPA converter
  cannot ask it, so the whole document is encrypted; settings are never queried by content.
- Migration **V14 is a Flyway Java migration** (`config.migration.V14__escrow_adapter_settings`,
  a Spring bean): every existing escrow needs an *encrypted* empty document and the key lives in
  the application. Backfill is tested against a schema migrated to V13 with a row in it.
- `AdapterSettings` checks an escrow against its adapter. Unknown keys and malformed values are
  always refused; missing required values are refused for an enabled escrow (create, enable, update
  while enabled) and allowed for a disabled one. Refusals name escrow, provider and key, and never
  echo the value.
- Creating an escrow now requires its adapter in the build (an escrow is created enabled). Before,
  the API accepted one for an absent provider and the next restart refused to boot.
- Startup: `BankAdapterRegistry.afterSingletonsInstantiated()` checks every enabled escrow and
  reports all failures at once. Not `@PostConstruct`: loading the entity decrypts, and the cipher
  registers itself in another bean's `@PostConstruct`.
- `EscrowAccount.setting(key)` returns the value or throws.
- Secrets are write-only: a secret left blank on update keeps its stored value (the rule
  `clientSecret` already follows); any other blank removes the setting. The audit log records the
  set of keys, never values. The API response carries `adapterSettingKeys` only, never a value.
- **API change:** `adapterSettings` is a required field of the escrow create and update requests
  (`{}` when the adapter declares none). No ops script in the deploy repo calls these endpoints.
- Admin forms render the declared fields as `setting.<key>`; the create form swaps them by HTMX when
  the provider changes. An `ENUM` starts on an empty option, never a preselected value.

Not done here: moving `partnerId`, `channelId` and the key columns into settings (P4, SNAP escrows
only, after checking production), and dropping those columns (a later release).

Noticed, out of scope: `EscrowResolver` considers disabled escrows as candidates, so a retired
escrow sharing a number space can make resolution ambiguous.

## P4 — SNAP layer in the engine

**Done 2026-11-19 (as built).** Package `adapter/snap`, bank-neutral:
- `SnapTokenService` — `access-token/b2b`, RSA-signed request checked against the escrow's public
  key, 900 s TTL, timestamp window applied. **Scoped by provider**: every SNAP adapter serves the
  same path shape, and without the scope one bank's client could take a token from another
  adapter's endpoint and call its services.
- `SnapSignatures` — token signature; transaction signature `hmac-sha512` (binds the access token)
  or `rsa-sha256` (does not); both accept Base64 and hex, told apart by length.
- `SnapGuard` — bearer token (provider-scoped), signature in the escrow's declared mode,
  `X-TIMESTAMP` with a required offset and within `snap.timestampWindow`, `X-PARTNER-ID` and
  `CHANNEL-ID` against the escrow's settings, mandatory headers. Failures are `SnapRefusal`s
  carrying HTTP status and case code; the adapter adds its service code.
- `SnapExchange` — the `X-EXTERNAL-ID` claim, the work and the recorded response commit in **one
  transaction**; a refused request leaves no claim, so the bank's retry is processed. A reuse of an
  id today is answered by a per-adapter `Policy`: `CONFLICT` (the standard's 409) or `REPLAY` (the
  same body gets the recorded response; a different body is a conflict). The SNAP day is computed in
  Asia/Jakarta, not the server's zone. V15 adds `request_hash`, `response_status`, `response_body`
  to `snap_external_id`, nullable for rows written before it.
- `SnapSettings.SPECS` — `snap.signature`, `snap.partnerId`, `snap.channelId`,
  `snap.timestampWindow`; all required. A padding-width setting was dropped: the layer strips
  padding on input and echoes the bank's own padded values back.
- `SnapVa` — standard VA message records, padding strip, `virtualAccountTrxType` from `ChargeType`,
  amounts with two decimals.
- `SnapWebConfig` — resolves `SnapGuard.Headers` as a handler parameter.
- `docs/snap/snap-1.0.2.json` and `README.md` are back in this repository (bank mentions removed),
  with `SnapSpecIndexTest` checking that every `@SnapSpec` id exists and is cited by a test.
- `adapter/demosnap` — an invented SNAP bank on the layer (policy `REPLAY`, `paymentRequestId` as
  the payment key, `trxDateTime` required and parsed). End-to-end tests cover token, both signature
  modes and encodings, the window, partner check, replay, conflict, a refused request not spending
  its id, a payment without a reference, and another adapter's escrow refused a token.

Not moved: `partnerId` / `channelId` escrow columns stay (unused) until a cleanup release; SNAP
escrows carry them as settings instead.

`BankCallbackRecorder` filled its indexed columns, and chose what to redact, from one bank's field
names. Since 2026-12-24 the adapter passes a `CallbackShape` naming them (see `RELEASE-NOTES.md`).
Still open: its `save` is annotated `REQUIRES_NEW` but called on `this`, so the annotation has no
effect.

## P5 — Response profile per SNAP bank

**Mostly absorbed by P1 and P4.** What the plan called a profile is, as built:
- outcome → code: the adapter's exhaustive `switch`es over `InquiryRejection` / `PaymentRejection`
  (a missing case fails the build, which is stronger than a startup check);
- replayed payment and reused `X-EXTERNAL-ID`: the adapter's `SnapExchange.Policy` and core's
  `AppliedPayment.replayed()`;
- name length, amount shown for `OPEN`, extra response fields: a few lines in the adapter.

Left for a real need: a shared data structure for optional response fields (reason objects, bill
details, free texts, extra codes inside `additionalInfo`) once a second SNAP bank needs the same
ones. Until then they are adapter code.

## P6, P7 — deferred (2026-11-19)

Settlement input today is manual: an operator downloads the bank's export from its web portal and
uploads it. The one live bank's per-payment export is an xlsx with gross amounts, and it is
incomplete (settled payments are absent from it consistently), so feeding it into the engine's
reconciliation would report false notified-not-settled rows on every run; an ops script reconciles
it instead. A declared mapping (P6) and a per-escrow cut-off (P7) pay off only when a bank delivers a
complete settlement file the engine imports, ideally automatically (SFTP or API). Revisit both, and
how the cut-off is obtained, with that bank. The sketches below are kept for that.

**Update 2026-12-15.** The live bank's transaction list turned out to be readable over HTTP, so it is
fetched instead of uploaded: `SettlementSource` (`adapter/spi`), implemented in the assembly, run
nightly by `SettlementPullService`, report-only. The list is still incomplete, so a
`NOTIFIED_NOT_SETTLED` row means "check the statement". P6 and P7 stay deferred for imported files.

## P6 — Settlement file mapping

**Change.** A `SettlementMapping` declared per adapter (resource in the adapter jar): delimiter,
header row, column for VA number, reference, journal number, amount, transaction time; date
pattern and zone; amount format (decimal and grouping separators); rows to skip (balance lines,
debits). The import endpoint takes the escrow, applies its adapter's mapping and produces the
existing `SettlementCredit` rows. The current canonical CSV stays as the mapping of the demo bank.

An escrow-level override exists only if one bank's export is shown to differ per account.

**Tests.** A sample export per format, including a malformed row (refused with the row number) and
an amount in Indonesian grouping (`1.250.000,00`).

## P7 — Settlement cut-off

**Change.** `escrow_account.settlement_cutoff` (local time, `Asia/Jakarta`). The reconciliation
period for date D runs from the cut-off on D−1 to the cut-off on D. Required before reconciliation
runs for the escrow; refused, never assumed to be midnight.

**Deployment.** The migration adds the column empty. Every escrow that reconciles today needs its
cut-off recorded before this release goes out, or its next reconciliation is refused.

## Deferred

- **P8 Fee policy.** `settlementFee` is a flat amount. When a bank charges tiered or percentage
  fees, introduce a `FeePolicy` interface with `flat` as the core implementation, selected by id.
  Fee amount stays separate from how reconciliation books it.
- **P9 Key rotation.** One public key per escrow means a window of failed signatures when a bank
  rotates. Hold a second key with a validity start, accept either during the overlap.
