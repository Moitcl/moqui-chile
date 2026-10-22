# Dev/QA Exchange Rate Refresh (ticket #107154)

## Problem

`mchile.currency.Exchangerate` rows (CLF/UF, USD, CLM/UTM -> CLP) are refreshed only lazily:
`get#ExchangeRate` falls through to `fetch#ExchangerateValues`, which either calls the real
Banco Central SOAP webservice (`mchile.bcentral.ws.username` preference set) or GETs
`https://moqui.moit.cl/rest/s1/mchile/currency/exchangerateValues` (`fetch#ExchangerateValuesFromMoit`,
`CurrencyServices.xml`). **Neither path works from an isolated dev/QA box with no outbound network
access or Banco Central credentials.** There is no `ServiceJob` that periodically syncs rates — the
sync is 100% on-demand, gated behind those two external calls.

Consequence: on a long-running dev/QA server that nobody has browsed in a while, the last stored
rate for CLF/USD falls behind "today", and `get#ExchangeRate` errors out
(`date > lastPeriod.thruDate`) — blocking manual browser verification of any currency-conversion
flow (discovered during QA of #107097, 2026-10-18).

Note: this is NOT a gap in the automated Spock suite. `ContractUfUsdPtyWithholdingTests`
(`moit-erp`) and `ExchangerateContractTests` (this component) each self-seed the rate they need at
runtime via `set#ExchangerateValue`, so they are unaffected. The gap is specific to interactive
manual QA in the browser, which has no equivalent self-seeding step.

## Fix: manual refresh service, not a seed file or a ServiceJob

`mchile.CurrencyServices.ensure#CurrentExchangeRates` (`service/mchile/CurrencyServices.xml`) is a
one-shot, idempotent service a QA session runs before testing:

- For each `currencyUomIds` entry (default `['CLF', 'USD']`), if a row already covers `date`
  (default today), it is left untouched (`status: 'already-current'`).
- Otherwise it looks up the most recent known factor and persists it for `date` via the
  canonical writer `set#ExchangerateValue` (`status: 'carried-forward'`), which stamps the
  correct per-series validity window (daily for CLF/USD, monthly for CLM) — see the
  `chile-special-currency-period-semantics` contract.
- If there is no prior rate at all, it is a no-op (`status: 'no-prior-rate'`).
- It **never** calls `get#ExchangeRate`, `fetch#ExchangerateValues`, or any other path that could
  reach an external API.

**Deliberately NOT a `ServiceJob`** (seed data): running this automatically in production would
persist a fabricated/carried-forward rate that could leak into real DTE tax documents. It is a
manual, QA-session-scoped step, matching the AC's "o por un proceso documentado" option.

**Deliberately NOT a `moquichile-test`/`moit-demo` data-file row with an `@rel:today@`
expression** either, for three reasons: (1) the `chile-special-currency-period-semantics` contract
forbids writing `Exchangerate` rows with hand-computed `fromDate`/`thruDate` that bypass
`set#ExchangerateValue` — a static data-file row is exactly that; (2) `standards/backend/
demo-data-refresh.md` explicitly lists exchange rates under "use static dates", not `@rel:`;
(3) a load-time-fresh row loaded by `cleanDb load` would collide with `ContractUfUsdPtyWithholdingTests.
seedExchangerate` / `ExchangerateContractTests`, which rely on controlling the current-period
factor themselves (`get#ExchangeRate` orders by `-fromDate`, so whichever row has the latest
`fromDate` wins).

## How to run it before a QA session

Via the service-run screen (`/apps` admin service test tool), or from a Groovy/REST console with
authorization:

```groovy
ec.service.sync().name("mchile.CurrencyServices.ensure#CurrentExchangeRates")
        .parameters([currencyUomIds: ['CLF', 'USD']]).call()
```

Or via a REST call against the running dev server (see `moqui-runtime-access` skill for deriving
the live port/auth):

```
POST /rest/s1/mchile/currency/ensureCurrentExchangeRates   (if/when exposed via *.rest.xml)
```

(No REST endpoint is wired yet; call the service directly via the service-run screen or Groovy
console until one is added, if ever needed.)

## Suggested cross-reference

`overlay-local-dev-setup.md` (shared `moit` project root, not part of this component's own repo)
would be a good place to add a one-line pointer to this doc under a "before a QA session" or
"known environment quirks" section — left for a session with write access to that shared tree to
add.
