# Release notes

Changes an operator, a consumer application or an adapter assembly has to act on. Newest first.
There are no version numbers; entries are dated, and the production commit carries a calver tag.

## 2026-12-24

Fixes from a full code review. Flyway migrations V17–V21.

### Adapter assemblies (compile-time and startup)

- Spring Boot 4.1.4 → 4.2.1 (Spring Framework 7.1, Spring Security 7.2, Flyway 12.11), and the
  Thymeleaf Spring Security extras one patch ahead of it (3.1.8). An assembly sets the same parent
  version and, if it wants the extras patch, the same property: a property in this pom does not
  reach a build that only depends on the jar.
- Tests: REST Assured 6 → 7. JSON path support is an optional module there now
  (`io.rest-assured:json-path-gpath`), and `NumberReturnType` moved to
  `io.restassured.common.config`. An assembly's tests need both changes. Playwright 1.60 → 1.66.
- htmx 2.0.4 → 4.0.2. The admin UI uses it in one place (an adapter's settings, swapped in by
  provider). htmx 4 swaps error responses into the target by default; `fragments.html` sets
  `noSwap` for 4xx and 5xx, so a page that adds htmx attributes of its own keeps the old behaviour.
  Attribute inheritance is explicit in htmx 4 (`hx-target:inherited`), which matters to anyone
  who added inherited attributes in a fork.
- Spring Boot 4.1.0 → 4.1.4. 4.1.0 resolves Tomcat, Spring Framework, Spring Security, Jackson
  and Netty versions with published vulnerabilities, among them an authorization bypass through
  trailing-slash path normalisation in Boot's request matchers (fixed in 4.1.3). An assembly that
  names its own `spring-boot-starter-parent` version must move with the engine.
- `BankCallbackRecorder.record` takes a fifth argument, `CallbackShape` (`adapter/spi`): the
  properties that must never be stored (`secretFields`, redacted at any depth) and the top-level
  properties holding the action, the VA number and the bank reference. The recorder previously
  knew one bank's names for all of these; any other adapter had its signature stored as sent and
  its indexed columns left null. An adapter that signs in a header passes an empty set. Rows an
  adapter stored before this still hold what was stored: scrub them in that adapter's assembly
  (V20 does it for the demo adapter).
- `EscrowAccountRepository.findByClientId` is removed. A client id is not unique across escrows;
  use `findByProviderAndClientIdAndEnabledTrue`.
- `BankAdapterRegistry` refuses to start when two adapters declare the same `inboundPath`.
- `SettlementSource.fetch` is abandoned and its thread interrupted after
  `gateway.reconciliation.pull.fetch-timeout-seconds`. A source must set its own connect and read
  timeouts. A credit with a blank VA number or reference, or a null amount, fails the pull.
- `EscrowResolver.resolveForVaNumber` also resolves the interbank form of a number.
- `InquiryResult` gains `cumulativePaid` and `payableAmount`. Answer the bank with
  `payableAmount`: what is still owed for a CLOSED charge, the nominal amount for an OPEN one.
  `remainingAmount` is null for an OPEN charge; an adapter that passed it to the bank, or
  subtracted it from `totalAmount`, must change.

### Configuration

- New required property `gateway.reconciliation.pull.fetch-timeout-seconds` (120 in the bundled
  `application.yml`). An assembly that replaces that file must add it; there is no default.
- `spring.task.scheduling.pool.size` is 4. Scheduled jobs no longer share one thread.

### Consumer applications

- Webhook payloads gain three properties:
  - `sequence` — the event's place among its charge's events, from 1 without gaps;
  - `occurredAt` — ISO-8601 instant the event happened;
  - `activeVaCount` — how many VAs the charge can be paid through as of the event.
- A charge's events are delivered in `sequence` order: a later event is not sent while an earlier
  one is pending. An earlier event that has failed for good does not hold later ones, and a
  replay of it arrives after them — compare `sequence` with the last one applied.
- `remainingAmount` in the webhook payload is null for an OPEN charge. It used to be
  `totalAmount - cumulativePaid`, negative once payments passed the nominal amount.
- Only a 2xx response counts as delivery. A 3xx was previously recorded as delivered; it is now a
  failed attempt, retried and finally `FAILED`. The endpoint must answer 2xx without redirecting.
- A delivery is addressed to the consumer's current webhook URL at each attempt, replays included.
- `PAYMENT_REVERSED` on a charge whose VA number has since been issued to a newer charge: the
  reversal is applied, the charge returns to `ACTIVE`, and `activeVaCount` is 0. The consumer
  decides whether to open a new charge for the debt.
- `POST /api/charges/{id}/cancel`, `/reprice` and `/extend` can answer 409 with
  `code: CONCURRENT_CHANGE` when the charge changed during the request. Retry the request.
- `POST /api/charges/{id}/extend` answers 400 when another charge now holds the VA number.
- `POST /api/charges` sent twice at once with the same `consumerReference`: both requests get the
  one charge. The slower one could instead get 409 `VA_NUMBER_BUSY` with its own reference in
  `heldByConsumerReference`, when the first committed between its two reads.

### Operators

- A TOTP code is accepted once. MFA failures count toward lockout.
- A session ends when its operator is disabled, locked, or has a different set of permissions
  than at login.
- Importing a settlement file and starting a pull need the new permission `RECONCILIATION_MANAGE`.
  It is granted to the built-in `ADMIN` and `OPERATOR` roles; add it to custom roles that need
  it. Device-token management needs `OPERATOR_MANAGE`.
- A settlement CSV must begin with the header line `vaNumber,bankReference,amount,transactionTime`
  and every row must have exactly four columns.
- A reconciliation run that fails is kept with status `FAILED` and its reason.
- Recovery from a settlement file judges a charge's deadline by the credit's `transactionTime`,
  not by when the file is imported: a payment made in time is recovered although the deadline has
  since passed. A credit older than the charge now holding its VA number is reported as
  `RECOVERY_FAILED` and applied to neither charge; before, it was applied to the newer one.
- New discrepancy type `SETTLED_AFTER_REVERSAL`: the bank settled a payment the gateway holds as
  reversed.
- The dashboard's outstanding total counts CLOSED charges only.
- Device tokens authenticate only `/api/escrow-accounts`, `/api/consumers` and
  `/api/analysis-reports`.
- Two enabled escrows of one provider sharing a client id: SNAP token requests for it are refused
  (401) and the escrow codes are logged. Disable one.
- The admin UI sends a `Content-Security-Policy` (scripts and other resources from its own origin
  only, no inline script), `Permissions-Policy`, and the three cross-origin isolation headers. A
  branding overlay that loads a font, image or script from another host, or adds inline script,
  is refused by the browser: serve those files from the branding static location. Inline styles
  still work. A reverse proxy that sets its own `Content-Security-Policy` should stop.
- A page's behaviour is attached in `static/js/admin.js` by `data-` attribute (`data-copy`,
  `data-print`, `data-navigate`); a template with an inline `<script>` or `on…=` handler fails the
  build's tests.

### Database

- `charge.version` and `virtual_account.version` are `not null` with no default. A script that
  inserts into either table with SQL must set `version = 0`.
- `webhook_delivery.charge_sequence` is `not null` and unique per charge. A script that inserts
  a delivery must number it after the charge's last.
- V20 rewrites stored demo-adapter callbacks. `ck_bank_callback_source_ip` (V11) is `NOT VALID`,
  which exempts old rows from validation but not from the check on `UPDATE`, so V20 fails on a
  database that still holds demo callbacks recorded before V11 (rows with a null `source_ip`).
  Before migrating such a database, delete those rows, or drop the constraint, migrate, and add
  it back as V11 defines it. The same applies to any script that updates old `bank_callback` rows.
