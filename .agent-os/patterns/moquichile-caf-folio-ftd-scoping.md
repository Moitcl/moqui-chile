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

## Parent-CAF / Child-Issuer Invariants

When a tenant hierarchy splits CAF ownership from issuance — CAFs registered to a parent (tenant), DTEs issued by a child sibling sharing the parent's RUT via `PrtOrgRollup` — three invariants must hold or `get#Folio`'s parent-chain fallback (`DteFolioServices.xml:198-272`) silently breaks.

### Invariant 1: `Ftd-NotIssued` / `Ftd-Blocked` placeholders track the **CAF owner**, not the future issuer

`get#Folio` iterates the candidate party chain `[requestedPartyId, ...ancestors via PrtOrgRollup]` and, for each `Caf` row found at `cafOwnerPartyId`, looks up placeholders with `issuerPartyId = cafOwnerPartyId` in the CAF's folio range. If the placeholders' `issuerPartyId` was moved off the CAF owner ahead of time, the lookup returns empty and the CAF is auto-deactivated as "utilizado completo".

**Anti-pattern**: a bulk migration that rebinds every `FiscalTaxDocument.issuerPartyId` from the parent to a child *before filtering by status* — the truly-issued rows are correctly rebound, but the unused placeholders are stranded.

```xml
<!-- WRONG: rebinds NotIssued/Blocked placeholders too -->
<entity-find entity-name="mchile.dte.FiscalTaxDocument" list="ftdList">
    <econdition field-name="issuerPartyId" value="PARENT_TENANT"/>
</entity-find>

<!-- CORRECT: only rebind FTDs representing actual past activity -->
<entity-find entity-name="mchile.dte.FiscalTaxDocument" list="ftdList">
    <econdition field-name="issuerPartyId" value="PARENT_TENANT"/>
    <econdition field-name="statusId" operator="not-in" value="Ftd-NotIssued,Ftd-Blocked"/>
</entity-find>
```

`get#Folio` performs the rebind to the descendant **per-folio at issuance time** (`DteFolioServices.xml:258-264`). That is the only legitimate place where a placeholder's `issuerPartyId` should diverge from its CAF's owner.

### Invariant 2: revert paths must restore `issuerPartyId` to the CAF owner

Any service that resets `statusId` to `Ftd-NotIssued` (`delete#Dte`, etc.) must also reset `issuerPartyId` back to the matching `Caf.issuerPartyId` for that RUT + folio range. Without this, the placeholder is left pinned to the descendant; the next `get#Folio` call walking the parent chain looks up by `cafEntry.issuerPartyId` (parent), finds zero matches, and falsely deactivates the CAF.

```xml
<!-- in delete#Dte before entity-update -->
<entity-find entity-name="mchile.dte.Caf" list="cafForRevertList" limit="1">
    <econdition field-name="fiscalTaxDocumentTypeEnumId" from="dteEv.fiscalTaxDocumentTypeEnumId"/>
    <econdition field-name="desde" operator="less-equals" from="dteEv.fiscalTaxDocumentNumber"/>
    <econdition field-name="hasta" operator="greater-equals" from="dteEv.fiscalTaxDocumentNumber"/>
    <econdition field-name="rut" from="dteEv.issuerPartyIdValue"/>
    <select-field field-name="issuerPartyId"/>
</entity-find>
<if condition="cafForRevertList &amp;&amp; cafForRevertList.first().issuerPartyId != dteEv.issuerPartyId">
    <set field="dteEv.issuerPartyId" from="cafForRevertList.first().issuerPartyId"/>
</if>
```

Audit the same fix into any other path that resets a `FiscalTaxDocument` to `Ftd-NotIssued` — at the time of writing, candidates include `DteFolioServices.xml:362` and `DteGenerationServices.xml:1601`.

### Invariant 3: agent `PartyRelationship.toPartyId` must point at the actual issuer

`filterOrgIds` and `resolve#AuthenticatedIssuerParty` derive the effective issuer from the user's `PrtAgent` relationships. After a parent-issuer→child-issuer split, any pre-existing `PrtAgent` row whose `toPartyId` is still the parent will continue to drive `idEmisor=parent` into generation services, defeating the chain fallback and triggering the placeholder-not-found path described above. Rebinding these rows (or scoping them to a specific sibling) must be part of the same migration that moves issued FTDs.

### Invariant 4: `get#PartyIdByRut`'s ownership scoping must walk the rollup chain

`mchile.GeneralServices.get#PartyIdByRut` (`GeneralServices.xml:283-396`) restricts candidate Party rows by `ownerPartyId IN ['_NA_', organizationPartyIdAsOwnerWhenCreating]`. In a single-tenant project that's fine, but for a tenant-hierarchical project where a descendant issuer (`VITACURA_FARMACIA`) looks up an ancestor-owned Party (`VITACURA`'s RUT row, `owner_party_id=VITACURA`), this scoping excludes the ancestor and the service returns "No existe organización con RUT X". The fix is to expand `organizationPartyIdAsOwnerWhenCreating` via `moitutils.OrgStructureServices.expand#ParentOrganizationList` so the rollup chain is included.

Two callers in particular were rewired to pass the **CAF owner** rather than the issuer (`generaBoleta.groovy` and `generaFactura.groovy`, calling `load#DteFromDom`): when the issuer is a descendant of the CAF holder, `get#Folio` returns `cafOwnerPartyId` and that should flow through as `organizationPartyIdAsOwnerWhenCreating`. Passing the descendant would force the unrelated Party `278517` / placeholder collision risk because the descendant doesn't own the tenant's RUT.

### Diagnostic signature for the bug

A `generate#Boleta` (or any DTE generation) request logs *several* `Código de Asignación de Folios (CAF) <id> utilizado completo, marcando como inactivo` lines in succession, then ends with `No hay folios disponibles para DTE tipo …`. The fresh `Caf` rows had valid ranges and were just registered — but their placeholders are owned by a different party than the CAF.

## Reading Back: Which Issued DTEs Consumed a Given Party's CAFs

The invariants above are the **write** side. There is a matching **read** rule. Because `get#Folio`
rebinds `issuerPartyId` from the CAF owner to the actual issuer at issuance time (Invariant 1,
`DteFolioServices.xml:302-308`), an **issued** `FiscalTaxDocument.issuerPartyId` identifies the *issuer
sub-unit*, **not** the CAF owner. So any query that wants "the DTEs that consumed folios from a specific
party's CAF pool" — e.g. a consumption-rate / folio-runway estimate — **cannot** filter by
`issuerPartyId = thatParty`: that misses every DTE a `PrtOrgRollup` descendant issued from the parent's
shared CAF (the row's `issuerPartyId` is now the descendant), and, if broadened to the RUT, wrongly
includes DTEs a sibling issued from its *own* CAF under the same RUT.

The only durable link from an issued DTE back to its CAF owner is the **folio number**: it falls inside
the `[desde, hasta]` range of the `Caf` that owns it. Folios are unique only **within a RUT** (see the
RUT-scoped-PK section above), so the correct scoping is **RUT + the party's own CAF folio ranges**:

1. `issuerPartyIdValue = <resolved RUT>` (folios are unique per RUT, so this bounds the search), **and**
2. `fiscalTaxDocumentNumber` ∈ the union of `[desde, hasta]` of `Caf` rows where `issuerPartyId =
   <thatParty>` for the doc type — **all statuses**, since a 90-day-old issuance may come from a
   now-exhausted/inactive CAF.

Never scope such a read by `issuerPartyId`. Build the range union with the condition factory (an
`OR` of per-CAF `desde ≤ n ≤ hasta` conjunctions):

```groovy
// mchile.dte.FiscalTaxDocument issued from CAFs owned by `organizationPartyId` (consumption-rate scan)
def EC = org.moqui.entity.EntityCondition   // aliased: nested <script>, no import allowed
def ecf = ec.entity.conditionFactory
def ranges = ec.entity.find("mchile.dte.Caf")
        .condition("issuerPartyId", organizationPartyId)
        .condition("fiscalTaxDocumentTypeEnumId", fiscalTaxDocumentTypeEnumId)
        .selectField("desde").selectField("hasta").list()
if (!ranges) { issuedDteList = []; return }
def find = ec.entity.find("mchile.dte.FiscalTaxDocument")
        .condition("issuerPartyIdValue", rutSinFormato)               // RUT scope, NOT issuerPartyId
        .condition("fiscalTaxDocumentTypeEnumId", fiscalTaxDocumentTypeEnumId)
        .condition("statusId", "Ftd-Issued")
        .condition("date", EC.GREATER_THAN_EQUAL_TO, sinceTs)
def rangeConds = ranges.collect { r ->
    ecf.makeCondition([ ecf.makeCondition("fiscalTaxDocumentNumber", EC.GREATER_THAN_EQUAL_TO, r.desde),
                        ecf.makeCondition("fiscalTaxDocumentNumber", EC.LESS_THAN_EQUAL_TO,  r.hasta) ], EC.AND)
}
find.condition(ecf.makeCondition(rangeConds, EC.OR))
issuedDteList = find.list()
```

Live instance: `moit.erp.sii.dte.DteHealthCheckServices.get#FolioDetail` (the CafAutoRequest "Check
Folio Detail" report) uses exactly this to estimate `expectedDailyIssuance`; scoping it by `issuerPartyId`
undercounts descendant issuance and inflates the "will expire before use" forecast. For the condition-
factory API (`EC.AND`/`EC.OR` static fields, and why a nested `<script>` can't `import`), see
`framework-guide.md` § "`conditionFactory.makeCondition` Requires the `ComparisonOperator` Enum" and
§ "Gotcha: A Bare Groovy `continue` Inside an `<iterate>` `<script>`".

## Related

- `MoquiChile/service/mchile/sii/dte/DteFolioServices.xml` — `load#CafInternal` (line ~109), `get#Folio` (line ~174)
- `MoquiChile/service/mchile/sii/dte/DteGenerationServices.xml` — `delete#Dte` revert path (line ~1034)
- `MoquiChile/src/test/groovy/DTE/TestCafHelper.groovy` — canonical test-side workaround
- `MoquiChile/src/test/groovy/DTE/DteFolioParentChildScopingTests.groovy` — regression coverage for the three invariants above
- [[moquichile-rut-eeca]] — RUT uniqueness enforcement at the PartyIdentification layer (separate concern)
