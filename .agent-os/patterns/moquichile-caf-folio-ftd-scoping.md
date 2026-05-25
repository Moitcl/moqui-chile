# FiscalTaxDocument IDs Are RUT-Scoped, Not Party-Scoped

## Overview

`load#CafInternal` (in `MoquiChile/service/mchile/sii/dte/DteFolioServices.xml`) builds the primary key for each placeholder `FiscalTaxDocument` row as:

```
fiscalTaxDocumentId = "${tipoDte}-${rutNoDv}-${folio}"
```

— for example, `39-55555555-1` for Boleta Electrónica, RUT `55555555-5`, folio 1.

The PK **does not include `issuerPartyId`**. Two distinct parties that happen to share a RUT (common in tests and in tenant rollups) will produce identical FTD IDs for the same `(tipo, folio)` pair.

## The Collision

Inside `load#CafInternal`:

```groovy
existingFtd = ec.entity.find("mchile.dte.FiscalTaxDocument")
        .condition("fiscalTaxDocumentId", fiscalTaxDocumentId)
        .disableAuthz().one()
if (existingFtd) continue
```

If Party A already loaded a CAF with folios 1–1000 for RUT 55555555-5 + Ftdt-39, the FTD rows `39-55555555-1..1000` exist with `issuerPartyId = A`. When Party B (same RUT) imports a new CAF with overlapping range 1–1000, the loop sees every FTD as "existing" and **silently skips them all** — leaving Party B's `Caf` row with a range but **zero usable FTDs** for its own `issuerPartyId`.

`get#Folio` then can't find any `Ftd-NotIssued` rows whose `issuerPartyId` matches Party B, immediately deactivates the CAF (`utilizado completo`), and returns `No hay folios disponibles para DTE tipo …`.

## When This Hits

- Test classes that share a RUT (e.g., several DTE Spock specs all using `55555555-5` for the issuer party).
- Tenant hierarchies where a parent and one of its children both register the same RUT.
- Anywhere a "shared RUT" PR pattern was used to bypass `check#Rut` via `disableEntityEca()` for test setup.

## Diagnostic Signature

- The `mchile.dte.Caf` row exists with a valid `desde`/`hasta` range.
- But `select count(*) from fiscal_tax_document where issuer_party_id = '<your-party>' and fiscal_tax_document_type_enum_id = '<type>'` returns 0 inside the CAF range.
- `get#Folio` logs `Código de Asignación de Folios (CAF) X utilizado completo, marcando como inactivo` even though the CAF was just created.

## Fixes

### For production code

`load#CafInternal` should fail loudly when an existing FTD ID is owned by a different `issuerPartyId`, rather than silently skipping. Until then, callers must ensure their CAF ranges don't overlap with any other party's ranges *for the same RUT*.

### For tests

Use the [`TestCafHelper`](#related) pattern: it computes `desde` from `max(Caf.hasta)` scoped by **RUT** (not partyId) before calling `generate#TestCaf`, so each test party gets a non-overlapping range.

```groovy
// In TestCafHelper.ensureTestCaf
int maxHasta = ec.entity.find("mchile.dte.Caf")
        .condition("rut", rutSinFormato)
        .condition("fiscalTaxDocumentTypeEnumId", fiscalTaxDocumentTypeEnumId)
        .disableAuthz().list()
        .collect { ((it.hasta ?: "0") as String).toInteger() }.max() ?: 0
if (maxHasta > 0) desde = maxHasta + 1
```

## Related

- `MoquiChile/service/mchile/sii/dte/DteFolioServices.xml` — `load#CafInternal` (line ~109), `get#Folio` (line ~174)
- `MoquiChile/src/test/groovy/DTE/TestCafHelper.groovy` — canonical test-side workaround
- [[moquichile-rut-eeca]] — RUT uniqueness enforcement at the PartyIdentification layer (separate concern)
