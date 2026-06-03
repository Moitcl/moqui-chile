# TestCafHelper: Canonical Test-CAF Setup Pattern

## Overview

`MoquiChile/src/test/groovy/DTE/TestCafHelper.groovy` is the single entry point for all Spock tests that need CAFs (Códigos de Autorización de Folios) and `FiscalTaxDocument` placeholders. It exposes one method:

```groovy
static String ensureTestCaf(ExecutionContext ec,
                            String partyId,
                            String fiscalTaxDocumentTypeEnumId,
                            int folioAmount = 1000)
```

Under the hood it delegates to `mchile.sii.dte.DteFolioTestServices.generate#TestCaf`, which produces a real RSA keypair, registers `FiscalTaxDocument` rows for the full range, and activates the CAF in one call.

## Why It Exists

Before this helper, each DTE test class hand-rolled its own CAF setup: hardcoded PKCS#1 PEM blobs, manual `create#mchile.dte.Caf`, per-folio `create#mchile.dte.FiscalTaxDocument` loops, and `refreshCafDates` to keep the FA recent. That added ~900 lines of duplicated infrastructure across five Spock classes and hid bugs:

- A latent PKCS#1/PKCS#8 mismatch in the synthetic CAF generator (see framework-guide.md § "RSA Private Key PEM Header Must Match Encoding") was never exercised by tests because no test went through the service path.
- Test classes that shared a RUT silently produced unusable CAFs because `load#CafInternal` skips FTDs by ID alone (see [[moquichile-caf-folio-ftd-scoping]]).

Routing all test CAF creation through one helper means a regression in `generate#TestCaf` / `load#CafInternal` surfaces uniformly across the whole DTE suite instead of hiding behind copy-pasted blobs.

## Behavior

1. **Reuse**: If an active CAF for `(partyId, ftdtEnum)` already exists with `fechaAutorizacion` within ~5 months, returns its `cafId` without creating another.
2. **Cross-party RUT scoping**: Otherwise, computes the next safe `desde` by querying `Caf.hasta` for all CAFs that share this party's RUT and DTE type. This avoids FTD-ID collisions when two test parties use the same RUT (see [[moquichile-caf-folio-ftd-scoping]]).
3. **Service call**: Invokes `mchile.sii.dte.DteFolioTestServices.generate#TestCaf` with the computed `desde` (or `null` if the RUT is fresh) and the requested `folioAmount`.
4. **Soft failure**: Logs a warning and clears errors on failure, returning `null` so callers can keep going (but typically the test will fail downstream when it tries to issue a DTE — that's the desired loud failure).

## Usage

In `setupSpec`:

```groovy
private void initializeTestData() {
    // ... create Party, Organization, PartyRole, PartyIdentification, PartyDteParams ...

    TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-33", 1000) // Factura Electrónica
    TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-39", 1000) // Boleta Electrónica
    TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-61", 1000) // Nota de Crédito
}
```

The party must already have a valid `PartyIdentification` (RUT with correct check digit) registered before the helper runs — `generate#TestCaf` resolves the RUT via `get#RutForParty`.

## Assumptions

- The test DB is in a clean+loaded state (run `./gradlew cleanDb load` before tests). The helper does **not** attempt to compensate for stale CAFs or FTDs left over from aborted runs.
- The test party has a valid RUT registered via `create#mantle.party.PartyIdentification` (with `disableEntityEca()` if the RUT is shared with another test class).
- Tests issue at most `folioAmount` DTEs per type — default 1000 is enough for any single test class.

## Do Not

- **Don't** hand-roll CAFs via `create#mchile.dte.Caf` and per-folio `create#FiscalTaxDocument` loops. That pattern bypasses `load#CafInternal` and won't catch service-level regressions.
- **Don't** pass a synthetic PEM key into `Caf.privateKey`. The service generates a real keypair; using a hardcoded one defeats the regression coverage and reintroduces the PKCS#1/PKCS#8 trap.
- **Don't** specify `desde` manually unless you have a very specific reason — the helper's RUT-scoped calculation is the safer default.

## Related

- `MoquiChile/src/test/groovy/DTE/DteFolioTestServicesTests.groovy` — service-level regression test that exercises `generate#TestCaf` end-to-end (parses the produced key, signs a sample TED, verifies against the RSAPK).
- `MoquiChile/service/mchile/sii/dte/DteFolioTestServices.xml` — `generate#TestCaf` service.
- `MoquiChile/service/mchile/sii/dte/DteFolioServices.xml` — `load#CafInternal` and `get#Folio`.
- [[moquichile-caf-folio-ftd-scoping]] — explains why RUT-scoped `desde` is necessary.
