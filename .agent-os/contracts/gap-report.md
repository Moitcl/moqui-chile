# MoquiChile Data-Contracts Gap Report

> **Regenerated 2026-06-17 by `/contract-discover` (full component-wide re-discovery).**
> Supersedes the earlier DTE-scoped gap report. The first discovery focused on the DTE core
> (11 concepts); this pass swept the whole component (currency, geo, holidays, POS/till,
> payments, CAF, SII session/audit, invoice, party/giro) and deduped against the now-13
> first-pass contracts.

## Current enforcement state

- **Enforced (2):** `dte-sent-rec-status`, `dte-envio-status` — authored this session
  (statusCode-collision fix + `get#TieneReclamos`; `Ftde-Procesed` typo fix + RCOF-block bug
  fixes + `get#ValidEnvioStatusList`). Both verified green against the full MoquiChile suite.
- **Draft, first (DTE-scoped) discovery (11):** caf-available-folio-read, dte-codigo-referencia,
  dte-email-processing-status-seed, dte-sent-auth-status, dte-trackid-correlation-key,
  entity-filter-dte-tenant-scope, fiscal-tax-document-issued-status,
  fiscal-tax-document-type-sii-code, invoice-gross-net-mode, national-tax-identifier-lookup,
  rut-check-digit-validity.
- **Draft, this re-discovery (47):** catalogued below.

## Re-discovery run summary

179 raw findings across 7 inventory readers → 51 candidate concepts (after dedup vs the 13
existing) → **47 confirmed, 4 rejected**. 59 agents, ~4.1M tokens.

Severity: **high 2 · medium 43 · low 2**.

## New concepts — priority index

### High
- **`product-vat-exemption-category`** — 
- **`dte-doc-type-business-classification-lists`** — 

### Medium

- `chile-vat-rate-iva-line` — 
- `chile-currency-exchange-rate` — 
- `chile-special-currency-period-semantics` — 
- `chile-comuna-region-geo-resolution` — 
- `chile-holiday-workeffort` — 
- `till-shift-lifecycle-status` — 
- `till-shift-document-status-type` — 
- `payment-instrument-chile-enum` — 
- `productstore-payment-glaccount-mapping` — 
- `counterpart-role-typing` — 
- `org-internal-role-issuer-discriminator` — 
- `party-dte-certificate-delegation` — 
- `sii-sentinel-rut` — 
- `sii-access-log-audit` — 
- `sii-token-session-credential` — 
- `sii-production-environment-flag` — 
- `guia-despacho-fiscal-document-extension` — 
- `fiscal-tax-document-content-type` — 
- `ftd-modification-status` — 
- `ftd-sii-action-deadline` — 
- `ftd-forma-pago-enum` — 
- `referencia-dte-type-discriminator` — 
- `dte-envio-type-enum` — 
- `dte-envio-internal-id-correlation` — 
- `dte-envio-fiscal-document-membership` — 
- `dte-envio-retry-bookkeeping` — 
- `sii-reception-estado-codes` — 
- `dte-item-type-extensions` — 
- `dte-content-storage-base-url` — 
- `dte-import-owner-selection-setting` — 
- `caf-auto-request-config` — 
- `caf-folio-rollup-owner-rebind` — 
- `caf-folio-reservation-key` — 
- `caf-crypto-identity-payload` — 
- `caf-validity-6month-window` — 
- `invoice-status-dte-lifecycle` — 
- `invoice-item-dte-rounding-reconciliation` — 
- `fiscal-tax-document-term-extension` — 
- `boleta-net-gross-xml-indicator` — 
- `dte-schema-validation-failure-notification` — 
- `dte-generation-user-preferences` — 
- `party-business-activity-giro` — 
- `postal-tax-contact-purpose` — 

### Low

- `bcentral-dataseries-mapping` — 
- `product-barcode-identification` — 

## Per-concept findings

_Each draft contract YAML is in this directory as `<slug>.yml` (`status: draft`)._


---

### product-vat-exemption-category — _high_

## product-vat-exemption-category (domain-invariant) — CONFIRMED, status: draft

**Shared fact (>=1 writer AND >=1 reader): YES.**

Writers (seed/admin):
- `data/GlAccountsAndSettings.xml:1630-1638` — defines `ClVatTaxAfecto` / `ClVatTaxExento` ProductCategory rows (`productCategoryTypeEnumId="PctTax"`, `ownerPartyId="_NA_"`) plus `_NA_` ProductCategoryMember rows.
- `data/ACADteData.xml:64` — `PartySettingType partySettingTypeId="moit.dte.ProductDefaultIsExento" defaultValue="false"`.
- `data/ZaaDemoDteDataBase.xml:138-148` — demo ProductCategoryMember rows linking products to `ClVatTaxAfecto`.

Readers:
- Canonical predicate `mchile.sii.dte.DteInternalServices.check#Afecto` — `service/mchile/sii/dte/DteInternalServices.xml:698-731`. Encodes the full precedence: PartySetting default first, then membership in `ClVatTaxAfecto`/`ClVatTaxExento` flips it; null product -> default.
- `service/mchile/sii/dte/DteGenerationServices.xml:1306`, `:1484` — call `check#Afecto` (compliant).
- `service/mchile/sii/dte/DteLoadServices.xml:706` — calls `check#Afecto` (compliant).
- `src/main/groovy/cl/moit/dte/MoquiDTEUtils.groovy:207-211` — calls `check#Afecto`, feeds `indicadorExento` / `totalExento` / `totalAfecto` into the emitted DTE XML (compliant).

**Not covered by the 13 existing contracts.** Distinct from `invoice-gross-net-mode` (#11: gross/net amount mode, not VAT applicability) and from any VAT-rate concept (the 0.19 rate lives in `get#VatTaxRate`, a separate fact). No existing contract addresses membership-driven afecto/exento applicability.

### DRIFT (high-value)
`service/mchile/TaxServices.xml` re-implements the exact membership+default decision **inline, twice**, instead of calling the canonical `check#Afecto`:
- `calculate#SalesTaxChileInternal` — `service/mchile/TaxServices.xml:49-68` (reads `moit.dte.ProductDefaultIsExento`, then `entity-find ProductCategoryMember ... productCategoryId in ClVatTaxExento,ClVatTaxAfecto`, `continue` on exento).
- `calculate#SalesTaxForInvoice` — `service/mchile/TaxServices.xml:151-169` (same logic, copied).

These two copies diverge subtly from `check#Afecto`'s precedence (e.g. `check#Afecto` lets a `ClVatTaxAfecto` membership override an issuer default of exento; the TaxServices copies short-circuit only on `ClVatTaxExento` first-match without the symmetric afecto-override branch). A single VAT-exempt/affected product can therefore be taxed inconsistently between the tax-calc path and the DTE-emission path.

### Remediation
1. Add `MoquiChile/.agent-os/contracts/product-vat-exemption-category.yml` (draft above).
2. Refactor `calculate#SalesTaxChileInternal` and `calculate#SalesTaxForInvoice` in `service/mchile/TaxServices.xml` to call `check#Afecto` per item (delegate to `moqui-service-implementation-specialist`), eliminating the two inline copies.
3. Add `ProductVatExemptionCategoryContractTests` Spock class exercising membership-override, default-fallback, and default-setting-type-exists invariants; wire into `validateContracts`. Promote draft -> enforced once green.

---

### dte-doc-type-business-classification-lists — _high_

## Gap: dte-doc-type-business-classification-lists (domain-invariant) — CONFIRMED

**Concept**: DTE document types (`fiscalTaxDocumentTypeEnumId`, `Ftdt-NN`) are classified into
business groupings that drive generation, libro (CV/Guia) building, party inversion, gross-mode,
reference validity, and screen filtering. Two layers:
- **Seeded parent groupings** (the writer): `Ftdt-DTE` / `Ftdt-DT` / `Ftdt-Ref` with each type's
  `parentEnumId` — `entity/DteEntities.xml:161-163` (parents) and `:164-220+` (per-type assignment).
- **Hand-rolled business IN-lists** (the readers): constituye-venta, compra, boleta, guia, notas, export.

**Shared (≥1 writer AND ≥1 reader)**: YES.
- Writer: `entity/DteEntities.xml:161-163,164-220` seeds the parent groupings.
- Readers (services/groovy): `generaLibroCV.groovy:45-52,93,99,108,119` (compra/ventas/solo-detalles/notas
  lists + `parentEnumId IN [Ftdt-DT,Ftdt-DTE]` at line 45), `loadDteFromDom.groovy:377` (`parentEnumId in
  ['Ftdt-DT','Ftdt-DTE'] -> esTipoTributario`), `generaFactura.groovy:21` (`dteConstituyeVentaTypeList`),
  `:1428` (`parentEnumId in ['Ftdt-DT','Ftdt-DTE']`), `generaLibroGuia.groovy:43` (`['Ftdt-50','Ftdt-52']`),
  `DteGenerationServices.xml:252,256,357,372,417,503,622,802,806`, `DteLoadServices.xml:580`,
  `DteEnvioServices.xml:350,428`, `DteCommServices.xml:637,1624`.
- Readers (screens, ~15): `FindDTE.xml:73`, `EmittedDTE.xml:81`, `FindDTETerceros.xml:160`,
  `LoadDte.xml:99,270`, `Boletas/Boletas.xml:198`, `Facturacion/Facturacion.xml:186`,
  `GuiaDespacho/GuiaDespacho.xml:206`, `NotaCredito/NotaCredito.xml:132`, `NotaDebito/NotaDebito.xml:73,105`,
  `FindCAF.xml:63,94`, `CafAutoRequest.xml:60`, `DTEValida/Validador/valida.xml:62`,
  `Party/EditThirdParty.xml:631`.

**Not covered by existing 13**: `fiscal-tax-document-type-sii-code` covers only the `enumCode`↔SII numeric
mapping (`get#SiiCode`). This concept is the orthogonal *grouping/behavior-list* invariant layered on top
of the same enum — a different fact. No overlap with codigo-referencia, gross-net, or status contracts.

**Drift evidence (why this is high severity)**:
- *Constituye-venta diverges across two writers of the "same" fact*:
  `generaFactura.groovy:21` → `['Ftdt-101,102,109,110,30,32,33,34,35,38,39,41']` (12 types),
  but `DteGenerationServices.xml`/`DteLoadServices.xml:580` constituye-venta-style list →
  `['Ftdt-101,102,109,110,111,112,30,32,33,34,35,38,39,41,43,46']` (adds 111,112,43,46). Same business
  question, two answers.
- *The named `dteConstituyeVentaTypeList` literal is itself duplicated and drifted*:
  `generaFactura.groovy:21` and `generaBoleta.groovy:15` each hard-code their own copy of the SAME
  named list (plus a stale copy in `DeprecatedDTEServices/…/generaCasoPruebaBoleta.groovy`). They had
  silently diverged — the boleta copy carried a `'Ftd-41'` typo (dropping `Ftdt-41` from the guard)
  until ticket 101726 fixed it. Two copies of one named list is exactly the drift a single finder prevents.
- *Screen type-lists diverge*: `FindDTE.xml:73` →
  `['Ftdt-33,34,61,56,52,110,112']` vs `EmittedDTE.xml:81` → `['Ftdt-33,34,61,56,52,110']` (drops 112).
- *Ventas vs compras electronic-info lists* in `generaLibroCV.groovy:49-50` are independent literals that
  must be hand-kept against the SII type catalog; any new Ftdt-NN requires editing ~20 sites by hand.

**Remediation**: Introduce a single canonical finder
`DteInternalServices.get#DteTypeClassification` (PROPOSED) returning, for a given type or as sets:
parent group (electronic/paper/ref derived from `parentEnumId`) plus the business sublists
(constituyeVenta, compra, boleta, guia, nota, export). Refactor the inline literal IN-lists in the
services/groovy/screens above to call it (or to read `parentEnumId` where the grouping is the parent).
**`constituyeVenta` is conditional, not a flat set**: a Guía de Despacho (`Ftdt-52`) constitutes venta
only when `indTrasladoEnumId in ['IndTraslado-1','IndTraslado-9']` (operación constituye venta / venta
para exportación); other traslados are exempt (see the `generaFactura.groovy` duplicate-sale guard and
the `DteInternalServices.xml` sale-requires-invoice rule, ticket 101726). The finder must therefore gate
`Ftdt-52` on `IndTraslado` (e.g. an optional `indTrasladoEnumId` param) instead of returning
`constituyeVenta` as a plain type list.
Add `DteDocTypeClassificationContractTests` asserting every Ftdt-NN has a grouping parent and that the
service result matches the seeded groupings, then promote draft → enforced and wire `validateContracts`.
Reconcile the two divergent constituye-venta lists and the FindDTE/EmittedDTE lists as part of the refactor.

---

### chile-vat-rate-iva-line — _medium_

## chile-vat-rate-iva-line (NEW, domain-invariant) — severity: medium

**Confirmed SHARED & NEW.** The Chilean IVA fact (19% rate + the `ItemVatTax`/`CL_SII` tax line) is written by ≥3 services and read by ≥8 services/screens, and none of the 13 existing contracts cover the rate constant, the `ItemVatTax` line-type marker, or the `CL_SII` tax authority. `invoice-gross-net-mode` is orthogonal (it pins the gross/net indicator, not the tax-line structure).

**Writers (materialize the line):**
- `service/mchile/TaxServices.xml:29-32` — OrderItem `itemTypeEnumId='ItemVatTax'`, `taxAuthorityId='CL_SII'`, `sourcePercentage=vatTaxRate*100`
- `service/mchile/TaxServices.xml:176-177` — InvoiceItem `ItemVatTax` / `CL_SII`
- `service/mchile/sii/dte/DteLoadServices.xml:690` — InvoiceItem `ItemVatTax` on DTE import

**Rate source:** `service/mchile/TaxServices.xml:83` (`get#VatTaxRate` → `0.19`), consumed via service-call in `DteGenerationServices.xml:1255,1450` and groovy generators (`parseDte.groovy:61`, `generaFactura.groovy:63`, `generaBoleta.groovy:41`, `generaLibroCV.groovy:43`, `generaLibroGuia.groovy:103`).

**Readers (exclude/consume the line):**
- `screen/MChileAdmin/DTEAdmin/NotaDebito/DetalleFacturaNotaDebito.xml:75` — `itemTypeEnumId not-in ItemSalesTax,ItemVatTax`
- `service/mchile/sii/dte/DteReferenceServices.xml:27` — same exclusion (hand-rolled, duplicated literal)
- `service/mchile/sii/dte/DteGenerationServices.xml:302,1479,1549` — special-cases `ItemVatTax`
- `service/mchile/sii/dte/groovy/generaFactura.groovy:147,165` — sums `ItemVatTax`

**Seed (referenced ids exist):** `data/AABAdministrative.xml:38` defines `TaxAuthority taxAuthorityId="CL_SII"`; `data/l10n-udm.xml:768` localizes the `ItemVatTax` enum.

**Drift evidence:**
1. The exclusion list `not-in ItemSalesTax,ItemVatTax` is hand-rolled as a literal in at least two readers (`DetalleFacturaNotaDebito.xml:75`, `DteReferenceServices.xml:27`) with no shared finder — adding a third tax item-type would silently miss one site.
2. The 19% rate is centralized in `get#VatTaxRate`, but the deprecated path re-hardcodes `0.19` in dozens of places (`service/mchile/sii/DeprecatedDTEServices/DTECertification.xml:287,325,585,...`) and a comment in `DteGenerationServices.xml:296` echoes `× 0.19` — a rate change would not propagate to those literals.

**Remediation:** Add a canonical finder for the VAT line (`get#VatLineForInvoice`, marked `# PROPOSED`) and a shared "tax item-type exclusion set" so readers stop duplicating `ItemSalesTax,ItemVatTax`. Enforce via `ChileVatRateIvaLineContractTests` (rate==0.19 from `get#VatTaxRate`; written lines have `ItemVatTax`+`CL_SII`; recompute leaves exactly one VAT line) and a `validateContracts` grep gate flagging any non-deprecated `* 0.19` literal outside `get#VatTaxRate`.

---

### chile-currency-exchange-rate — _medium_

## chile-currency-exchange-rate (payload + entity-shape) — NEW, uncovered

**Verified shared, NEW concept.** `mchile.currency.Exchangerate` (entity/CurrencyEntities.xml:4-18) is the canonical CLP conversion factor: PK `(fromCurrencyUomId, toCurrencyUomId, exchangerateTypeEnumId=MchXrtDefault, fromDate)`, `thruDate` validity window, `factor` not-null. It is entirely outside the DTE/folio/RUT/status domains of the 13 existing MoquiChile contracts.

**Writers (>=1):**
- `set#ExchangerateValue` — `service/mchile/CurrencyServices.xml:135` `store#mchile.currency.Exchangerate ... exchangerateTypeEnumId:'MchXrtDefault'` (period-aligned fromDate/thruDate computed @115-133).
- `fetch#ExchangerateValues` — `CurrencyServices.xml:139-237` drives writes from the Banco Central data-series collector (`@206`) and the Moit REST fallback (`@231-234`).

**Readers (>=1, cross-component):**
- `get#ExchangeRate` (canonical scalar read) — `CurrencyServices.xml:60-65` and `:89-94` date-filtered `mchile.currency.Exchangerate` query → returns `factor` as `value`.
- Rate-range REST payload `get#ExchangerateValues` — `CurrencyServices.xml:290-405`, exposed at `service/mchile.rest.xml:23-26`; same shape parsed back by `fetch#ExchangerateValuesFromMoit` (`:281-285`).
- Cross-component consumers (all call `get#ExchangeRate`): `mchile/sii/dte/DteGenerationServices.xml:1443`, `mchile/InvoiceServices.xml:53,60-65`, `mercadopublico/.../CertificadoRecepcionConformeServices.xml` + screen `CrcDetail.xml:321,793,958,1021`, `moit-dte/.../DteProcessingBusinessLogicServices.xml`, `moit-erp/.../DteCertificationStep3Services.xml` + `PayrollPeriodServices.xml`, `moit-utils/.../RecurringOrderServices.xml`.

**Drift / risk evidence:**
1. **No canonical read enforced for the entity** — `get#ExchangeRate` is the de-facto canonical scalar read, but the rate-range API (`get#ExchangerateValues.xml:320-330,392-402`) and `fetch#ExchangerateValues` (`:89-94`) each hand-roll their own `entity-find` against `Exchangerate` with subtly different econditions (`date-filter valid-date` vs. `fromDate<=thru AND thruDate>=from`). No single canonical read; econditions are duplicated in 3 places → drift surface.
2. **`exchangerateTypeEnumId` write/read asymmetry** — writers hard-code `MchXrtDefault` (`:135`); the entity PK defaults it (`CurrencyEntities.xml:7`); readers pass it as `ignore-if-empty` (`:63,92`). The "rate type" is effectively a constant but is modeled as a variable PK — an undocumented invariant that callers silently rely on.
3. **CLP-only invariant is enforced only in one path** — `get#ExchangerateValues` rejects non-CLP targets (`:312`), but `set#ExchangerateValue` accepts an arbitrary `toCurrencyUomId` (`:108-109`), so non-CLP rows could be written and would never be read by the CLP-only consumers. No contract guards this.
4. **Remote payload trust** — `fetch#ExchangerateValuesFromMoit` (`:281-286`) `JsonSlurper.parseText` of an external endpoint with no shape validation before re-storing via `set#ExchangerateValue`; a payload-shape contract (this contract) is the natural guard.

**Remediation:** Author the contract (draft above), then designate `get#ExchangeRate` as the canonical scalar read and add a canonical rate-range finder so the three hand-rolled `Exchangerate` econditions collapse to one; add `ExchangerateContractTests` asserting factor-not-null, CLP-only target, MchXrtDefault stamping, and payload round-trip; wire into `validateContracts`. Then promote draft → enforced.

---

### chile-special-currency-period-semantics — _medium_

### chile-special-currency-period-semantics (domain-invariant) — severity: medium

**Status:** CONFIRMED new shared concept. Genuine 1-writer / multi-reader invariant, not covered by any of the 13 existing MoquiChile contracts (all DTE / party / tax). The "exchange-rate-value" contract referenced in the candidate rationale does **not** exist on disk (`.agent-os/contracts/` contains no `exchange-rate*` file), so there is no duplication — this is the first contract touching the `mchile.currency.Exchangerate` series.

**The fact:** Chilean special currency series have fixed validity-period rules — CLF (UF) daily-from-the-10th, CLM (UTM) monthly-from-the-1st, CLA (UTA) = CLM × 12. Seed data confirms all three Uom rows exist (`data/Currency.xml:16,18,20`: CLF=UF, CLM=UTM, CLA=UTA).

**Writer (single source of the persisted window):**
- `service/mchile/CurrencyServices.xml:115-136` — `set#ExchangerateValue` snaps `fromDate` to month-1 for CLM (else keeps the day) and computes `thruDate` as +1 month for CLM / +1 day for CLF & others, minus 1ms. This is the only writer of `Exchangerate.fromDate/thruDate`.

**Readers re-deriving the SAME rules (drift surface — Calendar logic duplicated, not delegated):**
- `service/mchile/CurrencyServices.xml:451-474` — `get#ExchangeratePeriodDates` branches `CLF/CLM/CLA`: CLM & CLA → day-1 + 1 month; CLF → day-10 with the `day-of-month <= 9 ⇒ prior month` rule. This is the natural canonical read.
- `service/mchile/CurrencyServices.xml:52-56` — `get#ExchangeRate` derives `CLA` as `get#ExchangeRate(CLM) * 12` (the "never stored, always derived" half of the invariant).
- `service/mchile/CurrencyServices.xml:155-187` — `fetch#ExchangerateValues` re-implements CLF day-10 / else day-1 snapping in a private `<script>` instead of calling `get#ExchangeratePeriodDates`.
- `service/mchile/CurrencyServices.xml:331-381` — `get#ExchangerateValues` rate-range iterator steps per-CLF/CLM (day vs month) with its own inline Calendar arithmetic.

**Drift evidence:** The same per-series snapping logic (CLF→10th, CLM→1st/+month, CLA→×12) is hand-rolled in **four** independent code blocks in one file (115-132, 155-187, 331-381, 451-473). They agree today, but each is maintained separately — a change to one (e.g. CLF's `<=9` boundary) will silently diverge from the others. `get#ExchangeRate` consumers exist cross-component (e.g. `mercadopublico/screen/CertificadoRecepcionConforme/CrcDetail.xml`, `moit-erp` payroll), so a divergence in the window math propagates to screens and payroll.

**Remediation:** (1) Adopt `get#ExchangeratePeriodDates` as the single canonical period finder; refactor the `fetch#ExchangerateValues` (155-187) and `get#ExchangerateValues` (331-381) inline snapping to call it. (2) Keep `set#ExchangerateValue` as the sole writer and have it delegate its window computation to the same finder so writer and reader can never disagree. (3) Add `CurrencyPeriodContractTests` asserting the four invariants (CLM monthly window, CLF day-10 anchor, CLA = CLM×12, finder-matches-writer) and register under `validateContracts`. Severity **medium**: no current correctness bug, but four duplicated copies of a regulatory date rule consumed by screens/payroll is a real latent-drift hazard.

---

### chile-comuna-region-geo-resolution — _medium_

## chile-comuna-region-geo-resolution (NEW, medium)

**Verified shared concept** — distinct from all 13 existing MoquiChile contracts (none touch geographic/Geo resolution).

**Writers (resolve comuna name -> Geo.geoId, store on address):**
- `service/mchile/GeneralServices.xml:445-450` — `create#UnknownOrganization` calls `find#Comuna(comuna)` then `store#PartyContactInfo` with `stateProvinceGeoId=comunaId, countryGeoId='CHL'`.
- `service/mchile/SaleServices.xml:668-672` — `create#Counterpart` calls `create#PostalAddress` with `stateProvinceGeoId` (passed from caller; UI feeds it from the region/comuna dropdowns).
- `service/mchile/sii/dte/groovy/loadDteFromDom.groovy:116-118` — inbound DTE import: `find#Comuna(comunaReceptor)` -> `stateProvinceGeoId=comunaResult?.geoId` on `PostalTax` address.

**Readers:**
- `service/mchile/GeoServices.xml:99-139` — `find#Comuna`: `GeoAssocAndToDetail` with `geoTypeEnumId=GEOT_MUNICIPALITY`, `geoAssocTypeEnumId=GAT_REGIONS`, `geoId='CHL'`, after applying inline `nombresAlternativosComunas` map.
- `service/mchile/GeoServices.xml:141-162` — `find#Region`: same triplet with `geoTypeEnumId=GEOT_REGION`.
- `service/mchile/GeoServices.xml:52-72` — `get#ComunaFromGeoId`: reverse `geoId -> geoName`.
- `service/mchile/GeoServices.xml:17-50` — `get#GeoRegionsForDropDown`: same `GAT_REGIONS`/`GEOT_*` triplet feeding UI dropdowns.
- `service/mchile/sii/dte/DteGenerationServices.xml:543-554` — reverse read for `comunaReceptor` on DTE generation.

**Drift / bugs found:**
1. **`find#Region` references an undefined variable** — `GeoServices.xml:148-149` does `if condition="regionName.toLowerCase() in nombresAlternativosComunas.keySet()"` and `nombresAlternativosComunas[...]`, but `nombresAlternativosComunas` is **only defined inside `find#Comuna`** (line 114). In `find#Region` it is null -> `.keySet()` NPE / null-chain. The region-specific map `nombresAlternativosRegiones` is defined (line 147) but never used. Latent bug: region normalization is effectively broken.
2. **Normalization map is not a single shared source** — the alternative-name map is redefined inline per finder (and the region one is unused), so the same input name can normalize differently (or fail) depending on which finder runs. Violates "same normalization map" invariant.
3. **No canonical view-entity/finder for the triplet** — the `GeoAssocAndToDetail` econdition triplet (`GEOT_MUNICIPALITY`/`GEOT_REGION` + `GAT_REGIONS` + `geoId='CHL'`) is hand-rolled in at least 4 services. A drift in any one (e.g. omitting `geoId='CHL'`) would silently widen results across countries.
4. **Writers don't all funnel through the resolver** — `create#Counterpart` accepts `stateProvinceGeoId` directly from the caller without re-validating it is a CHL comuna Geo, so a non-comuna geoId could be persisted.

**Remediation:**
- Extract the alternative-name normalization map into one shared source (a single service or seed-backed lookup) consumed by both `find#Comuna` and `find#Region`; fix `find#Region` to use it (replace the null `nombresAlternativosComunas` reference, wire in `nombresAlternativosRegiones`).
- Introduce a canonical read (view-entity `mchile.party.ChileanAddressGeoDetail` wrapping the GeoAssocAndToDetail triplet, or a single `resolve#ChileanGeo` finder) and route all consumers/dropdowns through it so the triplet is defined once.
- Add the `ChileComunaRegionGeoResolutionContractTests` Spock class with the four invariants (round-trip, both triplets, normalization) and wire `validateContracts`.
- Severity **medium**: a real latent NPE in `find#Region` and inconsistent normalization, but comuna (the high-traffic DTE path) currently works; bounded blast radius.

---

### chile-holiday-workeffort — _medium_

### chile-holiday-workeffort (domain-invariant) — severity: medium

**Status:** confirmed NEW shared concept (>=1 writer, >=1 reader), outside the 13 existing MoquiChile contracts (business-calendar domain, no DTE/RUT/folio overlap).

**Writers (the holiday WorkEffort shape):**
- `service/mchile/HolidayServices.xml:60-87` — `calculate#Holidays` iterates `HolidaysChile` enum members and `store#WorkEffort` with `workEffortId="CHL_${year}_${enumId}"`, `purposeEnumId='WepHoliday'`, `workEffortTypeEnumId='WetEvent'`, `allDayStart=cal.time`, plus `WorkEffortCategoryAppl` rows (lines 80-85).
- `service/mchile/HolidayServices.xml:553-575` — `create#YearHolidays` finds `CHL_${year}_%` / `WepHoliday` / `WetEvent`, and only delegates to `calculate#Holidays` when none exist (idempotent backfill).
- `service/Holiday.secas.xml:5-31` — two SECAs call `create#YearHolidays` for each year in range before `get#FutureBusinessDay` / `get#NextBusinessDay`.
- Seed catalog: `data/AABAdministrative.xml:90-114` (`EnumerationType HolidaysChile` + members) and `:82-89` (`WorkEffortCategory HolidayChl*`).

**Readers (resolve "is this date a holiday?"):**
- `service/mchile/BusinessHoursServices.xml:61-74` and `:96-109` — `is#BusinessTime`.
- `service/mchile/BusinessHoursServices.xml:252-267` — `get#BusinessMinutesBetween`.
- (plus `add#BusinessHours`, same file) — all three hand-roll `ec.entity.find('mantle.work.effort.WorkEffortAndCategoryAppl').condition('purposeEnumId','WepHoliday').condition('allDayStart', <date>)`.

**Drift / why a contract helps (remediation):**
1. **No canonical read.** The holiday-on-a-date lookup is duplicated inline in at least 3 places across `BusinessHoursServices.xml` (lines 61-74, 94-109, 252-267) with *non-identical* condition assembly — two copies build the org/category OR-group via `ec.entity.conditionFactory.makeCondition(...)` (lines 64-73, 99-108) while a third uses the `.disjunction()...endCondition()` builder (lines 257-261). Equivalent today, but two divergent code paths for one invariant is exactly the drift a contract prevents. Remediation: extract a `find#HolidaysOnDate` finder service (marked PROPOSED in the draft) and route all three readers through it.
2. **No enforcement of the row shape.** The `CHL_<year>_<enumId>` / `WepHoliday` / `WetEvent` / `allDayStart` shape is an implicit convention shared between the writer and the `create#YearHolidays` existence-probe (`like 'CHL_${year}_%'`). A `*ContractTests` Spock class should pin the row shape, `HolidaysChile` enum membership, the idempotency of `create#YearHolidays`, and that the canonical read matches `allDayStart`.

**Severity: medium** — duplicated read logic with two divergent condition builders is a real maintenance hazard, but the writers are centralized and the data shape is currently consistent, so there is no active data corruption.

---

### till-shift-lifecycle-status — _medium_

## till-shift-lifecycle-status (domain-invariant) — CONFIRMED, severity: medium

**Concept**: POS cash-drawer shift lifecycle on `moit.erp.till.TillShift.statusId`
(`TillShiftPlanned -> TillShiftOpen -> TillShiftClosing -> TillShiftClosed`),
the POS sellability gate. Distinct from all 13 existing (DTE/RUT/CAF) contracts.

**Shared fact (writers AND readers, multiple files/domains)**
- Status set + flow seeded in `moit-utils/entity/POSEntities.xml:64-72` (StatusType `TillShift`, 4 StatusItems, 3 StatusFlowTransitions Open→Closing→Closed).
- Writers (all in `MoquiChile/service/mchile/TillServices.xml`): `open#Till` → `TillShiftOpen` (:71, refuses 2nd open :51-53); `stop#Shift` Open→`TillShiftClosing` (:413, guard :407-409); `close#Till` Closing→`TillShiftClosed` (:159, guard :124-126).
- Readers (cross-domain): gate `check#TillOpen` requires `TillShiftOpen` (TillServices.xml:390); `SaleServices.xml` invokes it in 5 sale/payment flows (:29,50,155,249,597) and reads `TillShiftOpen` for default-till resolution (:693); `FinancialTasksServices.xml` filters `TillShiftClosed` and derives `tillActive`/`tillWaitingToClose` (:39,90-91,120,172-173); `get#TillClosingInfo` derives the same flags (TillServices.xml:239-240). L10n descriptions in `data/l10n-moit-erp.xml:887-889`.

**Drift evidence**
1. **Duplicated closing-state derivation** — the exact `tillActive = statusId=='TillShiftOpen'` / `tillWaitingToClose = statusId in ['TillShiftClosing']` / `tillReadyToClose` switch-and-flag block is copy-pasted in `TillServices.xml:238-244` (get#TillClosingInfo) and `FinancialTasksServices.xml:89-95` (get#AllTillClosingInfo) and again around :170-173. No single canonical read for these flags → status semantics can drift between the two screens that consume them.
2. **No `TillShiftPlanned` writer** — the status is seeded and is the StatusFlowTransition entry node (`POSEntities.xml:66,70`) but no service ever creates a shift in `TillShiftPlanned`; `create#TillShift` is always called with `TillShiftOpen` (open#Till :71). Seeded transition `Planned->Open` is effectively dead → drift between declared flow and code.
3. **Status checks are string literals, not flow-driven** — guards compare `statusId != 'TillShiftClosing'` etc. inline (TillServices.xml:124,407,390); none consult `StatusFlowTransition`, so a renamed/added status would silently bypass the guard.

**Remediation**
- Adopt `check#TillOpen` as the single sellability gate (already true in SaleServices — lock it via the contract's `forbidden_writes`).
- Extract the closing-state flag derivation into one shared finder (e.g. `get#TillClosingInfo`) and have `FinancialTasksServices` call it instead of re-implementing, eliminating drift #1.
- Either implement a `TillShiftPlanned` creation path or drop the seeded `Planned->Open` transition + StatusItem (resolve drift #2).
- Add `TillShiftLifecycleContractTests` Spock class asserting the seeded-set membership and the three guarded transitions; wire `validateContracts`.

---

### till-shift-document-status-type — _medium_

## till-shift-document-status-type (NEW, confirmed shared)

**Concept**: POS `moit.erp.till.TillShiftDocument` keyed by the composite `(statusId × documentTypeEnumId)` — statuses `{TsdCollectedAtTill, TsdDelivered, TsdPending, TsdMissing}` × types `{TsdtCheck, TsdtCardVoucher}` — driving till-closing counts and `tillReadyToClose`.

**Shared (writer ∧ reader) — verified**:
- Writers (create at `TsdCollectedAtTill`): `add#Payment` `SaleServices.xml:180-188`; `add#PrePayment` `SaleServices.xml:272-280`. Status mutators: `update#DocumentStatus` `TillServices.xml:345-358`, `update#DocumentStatusBulk` `TillServices.xml:303-343` (anyStatus → IN list of the 4 statuses, `:320-336`).
- Readers (8-cell `'${statusId}-${documentTypeEnumId}'` switch): `get#TillClosingInfo` `TillServices.xml:204-244`; FinancialTasks aggregation `FinancialTasksServices.xml:55-95`; `get#AllPayments` `FinancialTasksServices.xml:137-177`.
- Seed of record (moit-utils): StatusType `TillShiftDocument` + 4 StatusItems and EnumerationType `TillShiftDocumentType` + 2 enums in `moit-utils/entity/POSEntities.xml:92-108`; entity at `:76-108`.

**Not a duplicate**: all 13 existing MoquiChile contracts are DTE/SII/CAF/RUT/tenant-scope concepts; none touch POS till settlement. No overlap.

**Drift evidence (remediation rationale)**:
1. The ~30-line composite `switch` is **triplicated** verbatim: `TillServices.xml:206-236`, `FinancialTasksServices.xml:57-87`, `FinancialTasksServices.xml:139-169`. No canonical read — a 5th status or 3rd type must be edited in 3 places or it `addError("unknown case…")` and blocks closing.
2. Reader **inconsistency**: `get#TillClosingInfo` reads base entity `TillShiftDocument`; the two FinancialTasks readers read view-entity `TillShiftDocumentAndPaymentAndCheck` — same composite logic over a different source, not centralized.
3. Cross-component ownership split: entity + status/enum seed live in `moit-utils`, but every writer and reader of the composite lives in `MoquiChile` — contract placed with MoquiChile (the composite-logic owner); writers/readers must stay in sync with the moit-utils seed.

**Remediation**: Promote `get#TillClosingInfo` (or extract a shared `count#TillShiftDocuments`) as the single canonical read; refactor both `FinancialTasksServices` switches to call it. Add `TillShiftDocumentContractTests` covering status/type domain validity, the collected-blocks-close predicate, and exhaustiveness of the composite. Then flip status draft → enforced.

---

### payment-instrument-chile-enum — _medium_

## payment-instrument-chile-enum (domain-invariant) — NEW, CONFIRMED

**Concept**: The PaymentInstrument enum set used by the Chile POS + DTE flow is a shared closed vocabulary: the mantle base instruments (`PiCash`, `PiCreditCard`, `PiDebitCard`, `PiPersonalCheck`, `PiCompanyCheck`) plus three Chile/DTE extensions seeded locally (`PiLetra`, `PiPersonalCheckDate`, `PiCompanyCheckDate`). Multiple writers stamp it onto `mantle.account.payment.Payment.paymentInstrumentEnumId`; multiple readers branch on it.

**Shared (writer ≥1, reader ≥1) — verified on disk**:
- Writers: `service/mchile/SaleServices.xml` (`add#Payment` / `add#PrePayment`, instrument-driven branches at lines 176, 183, 192, 226, 268, 275, 285, 317); `service/mchile/TransbankServices.xml:219-232` (`create#mantle.account.payment.Payment` with `PiDebitCard`/`PiCreditCard`); seed `data/ACADteData.xml:52-54` (the three DTE extension enums) and `data/GlAccountsAndSettings.xml:1535-1564` (`ProductStorePaymentGlAccount` Pi*→GlAccount).
- Readers: `service/mchile/sii/dte/DteGenerationServices.xml:1180-1217` (`get#PaymentMethodInfo` maps every Pi* to a SII `medioPago`/`formaPago` pair); `service/mchile/TillServices.xml:59,67` (`PiCash` ProductStorePaymentGlAccount lookup); `service/mchile/FinancialTasksServices.xml:116` (`get#AllPayments` filters on `paymentInstrumentEnumId`).

**Not a duplicate**: none of the 13 existing MoquiChile contracts touch payment instruments (they cover CAF folios, DTE reference/status state machines, RUT identity, gross/net mode, doc-type SII codes, tenant scope).

**Drift evidence (why a contract is warranted)**:
1. **No single canonical read** — the instrument→SII (`medioPago`,`formaPago`) mapping lives only as an inline `if`-chain inside `get#PaymentMethodInfo` (DteGenerationServices.xml:1180-1217). A new instrument can be seeded (ACADteData.xml:52-54) and accepted by a writer without a corresponding mapping branch, silently falling through to the `else` default `medioPago=PE / formaPago=2` (line 1214-1216) — wrong SII forma-de-pago on the DTE.
2. **Instrument list duplicated across readers with no shared source** — the POS branch lists (`['PiPersonalCheck','PiCompanyCheck']`, `['PiCreditCard','PiDebitCard']` in SaleServices.xml:176/183/226/268/275/317) and the `get#PaymentMethodInfo` switch (DteGenerationServices.xml) are maintained independently; FinancialTasksServices.xml:101 even keeps the valid set in a comment. Adding/removing an instrument requires hand-editing several files with no enforcement.
3. **Seed-vs-code coupling unguarded** — `PiLetra`/`Pi*CheckDate` are only meaningful because both the seed row (ACADteData.xml) and the DTE branch (DteGenerationServices.xml:1194,1198,1206) agree; nothing fails the build if one side drifts.

**Remediation**:
- Promote `get#PaymentMethodInfo` to the canonical read for the instrument→SII mapping; have it derive from a seeded map (or assert completeness) rather than an inline chain, so an unmapped Pi* errors instead of defaulting to `PE/2`.
- Add `PaymentInstrumentChileEnumContractTests` asserting (a) the three extension enums are seeded, (b) every POS-reachable Pi* yields a non-null `(medioPago, formaPago)`, (c) check instruments are handled consistently.
- Wire `validateContracts` to require the seed rows + mapping branches stay in sync.

---

### productstore-payment-glaccount-mapping — _medium_

## Gap: productstore-payment-glaccount-mapping (CONFIRMED — new shared contract)

**Concept.** `ProductStorePaymentGlAccount` (PK `productStoreId` + `paymentInstrumentEnumId`) configures, per store and per payment instrument: the GL account to post to (`glAccountId`), whether the payment doubles as a tax receipt / requires a voucher refnum (`voucherTaxReceiptType`), whether cash change may be handed out (`allowsHandingCashChange`), and a default-full-payment flag (`defaultFullPayment`). Definition: `moit-utils/entity/POSEntities.xml:33-47`; view: `moit-utils/entity/POSViewEntities.xml:74-82`.

**Shared (>=1 writer AND >=1 reader).** It is read by multiple, independent readers:
- `add#Payment` — GL override (`SaleServices.xml:159-161,166`), voucher gating (`:169-173`), cash-change gating (`:208-219`).
- `add#PrePayment` — same fields (`SaleServices.xml:253-255,259,261-265`).
- `open#Till` — requires a `PiCash` row and uses its `glAccountId` as the Till `FinancialAccount.postToGlAccountId` (`TillServices.xml:57-70`).
- POS screens drive the payment-instrument dropdowns from the `...AndEnumeration` view: `moit-utils .../AddPaymentDetail.xml:323,344,368,412`, `OrderDetail.xml:370,391,415,459`, `PurchaseOrderDetail.xml:362,387,432`.
The fact is **written as configuration** (one row per store/instrument) but no setup service or seed file ships it in-tree — only an l10n string for the "Undefined ProductStorePaymentGlAccount" error (`MoquiChile/data/l10n-moit-erp.xml:822`). That missing canonical writer is itself the contract's chief value.

**Not a duplicate.** None of the 13 existing MoquiChile contracts cover POS payment-GL config; all of them are DTE/folio/RUT/tenant-scope concepts. This is a POS accounting-config payload outside DTE scope.

**Drift evidence (file:line).**
- *Package/name inconsistency.* Entity package is `moitutils` (`POSEntities.xml:33`), yet services reference `mchile.ProductStorePaymentGlAccount` (`SaleServices.xml:159,253`; `TillServices.xml:57,67`) and screens reference the view under **two different** prefixes — `tfpos.ProductStorePaymentGlAccountAndEnumeration` (`AddPaymentDetail.xml:323…`, `OrderDetail.xml:370…`) and `mchile.ProductStorePaymentGlAccountAndEnumeration` (`PurchaseOrderDetail.xml:362…`). Moqui resolves entities by short name so these still work, but the prefixes are inconsistent and misleading.
- *No canonical writer / no enforced PiCash row.* `open#Till` hard-errors at runtime when the `PiCash` row is missing (`TillServices.xml:61-70`) — an invariant currently enforced only by a service-time guard, not by seed/contract.
- *Hand-rolled reads.* Every consumer hand-rolls its own `entity-find` with ad-hoc econditions; no shared canonical finder.

**Remediation.** (1) Promote this draft to `documented`; (2) add a canonical writer service (`configure#ProductStorePaymentGlAccount`) and/or seed coverage so the required `PiCash`+`glAccountId` row is guaranteed per store; (3) normalize the entity/view references to the real `moitutils.` package (drop the spurious `tfpos.` / `mchile.` prefixes) and route screen/service reads through the `ProductStorePaymentGlAccountAndEnumeration` view; (4) add the `ProductStorePaymentGlAccountContractTests` Spock class with the four invariants and wire `validateContracts`. Owner placement: the entity lives in `moit-utils` (shared), but the behavioral readers live in `MoquiChile` — confirm with the team which component owns the contract file before enforcing.

---

### counterpart-role-typing — _medium_

## counterpart-role-typing (NEW, confirmed) — severity: medium

**Concept:** A trading counterpart's side (buyer vs seller/supplier) is encoded in `mantle.party.PartyRole.roleTypeId` (Customer vs Supplier/Vendor). This type both governs `orderPart.customerPartyId` vs `orderPart.vendorPartyId` assignment and is the filter key for counterpart lists and RUT candidate lookups.

**Shared (writers + readers confirmed against disk):**
- Writers:
  - `service/mchile/SaleServices.xml:661` — `create#Counterpart` → `create#mantle.party.PartyRole` with `roleTypeId:counterpartType`.
  - `service/mchile/SaleServices.xml:605-609` — `change#Counterpart` branches on `counterpartType == 'Customer'` to set `orderPart.customerPartyId` else `orderPart.vendorPartyId`.
  - `service/mchile/GeneralServices.xml:396,410` — `create#UnknownOrganization` writes PartyRole with `roleTypeId=createRoleTypeId` (default `Vendor`, GeneralServices.xml:297).
- Readers:
  - `service/mchile/SaleServices.xml:543` — `get#CounterpartList` filters on `roles.roleTypeId:counterpartType`.
  - `service/mchile/GeneralServices.xml:329-335` — `get#PartyIdByRut` retains only candidates that have a PartyRole with the requested `roleTypeId`.
  - `service/mchile/PurchaseServices.xml:43,50` — supplier-side wrappers call `get#CounterpartList`/`change#Counterpart` with `counterpartType:'Supplier'`.
  - `screen/MChileAdmin/DTEAdmin/FindDTE.xml:130` and `screen/MChileAdmin/DTEAdmin/NotaCredito/NotaCredito.xml:110,117` — `searchPartyList` drop-downs pass `roleTypeId:'Customer,OrgInternal'` / `'Supplier,Vendor,OrgInternal'`.

**Not a duplicate:** Distinct from `national-tax-identifier-lookup` / `rut-check-digit-validity` (those are PartyIdentification RUT identity/DV, not PartyRole typing) and from tenant/OrgInternal scoping contracts.

**Drift evidence:**
1. **No canonical read.** Each reader hand-rolls the role-type filter in a different shape: `get#CounterpartList` builds a raw OpenSearch query string `' AND roles.roleTypeId:' + counterpartType` (SaleServices.xml:543), while `get#PartyIdByRut` does an inline `mantle.party.PartyRole` entity-find + `retainAll` (GeneralServices.xml:330-335), and the screens pass comma-joined role lists straight into `searchPartyList`. No shared view-entity/finder owns "parties typed by counterpart role."
2. **Type vocabulary is inconsistent across the seam.** The seller side is `Supplier` in `create#Counterpart` (SaleServices.xml:615/637) and in the supplier wrappers (PurchaseServices.xml:43), but `Vendor` for the orderPart field and PartyRelationship (SaleServices.xml:680) and as the `createRoleTypeId` default (GeneralServices.xml:297), and the NotaCredito drop-down lumps `Supplier,Vendor,OrgInternal` together. A consumer filtering for only one literal can silently miss counterparts written under the other.
3. **orderPart side assignment is reachable outside change#Counterpart.** `customerPartyId`/`vendorPartyId` are also set directly in PurchaseServices.xml:28-33 and read in 90/194 without going through the type-aware setter, so the "type drives side" rule is not enforced centrally.

**Remediation:** Promote a single canonical read (finder service or PartyRole-by-type view-entity) that all readers (get#CounterpartList, get#PartyIdByRut candidate filter, the searchPartyList drop-downs) route through, normalizing the Supplier/Vendor synonym set in one place. Add `CounterpartRoleTypingContractTests` asserting (a) create#Counterpart writes a PartyRole matching counterpartType, (b) change#Counterpart maps Customer→customerPartyId and Supplier/Vendor→vendorPartyId, (c) get#CounterpartList returns only parties with the requested role. Severity medium: no current data-loss bug, but the Supplier/Vendor synonym split plus three divergent hand-rolled reads is a latent miscategorization/drift risk on a shared seam.

---

### org-internal-role-issuer-discriminator — _medium_

## org-internal-role-issuer-discriminator (NEW — domain-invariant)

**Concept:** A `mantle.party.PartyRole` row with `roleTypeId='OrgInternal'` on the issuer/receiver party is the single fact that discriminates own-organization (tenant) DTEs from third-party DTEs. Written during org setup (seed/demo `data/ZaaDemoDteDataBase.xml:21`, test data `data/TestDteData.xml:14`), read across services and screens to branch behavior.

**Shared (>=1 writer AND >=1 reader): confirmed.**
- Writers: `data/ZaaDemoDteDataBase.xml:21`, `data/TestDteData.xml:14`, `data/TestEmailProcessingData.xml:91` (and the org-setup service path that grants OrgInternal to a new tenant child).
- Readers (own-vs-third-party branch): `service/mchile/sii/dte/DteGenerationServices.xml:1108-1109` (`delete#Dte`), `service/mchile/sii/dte/groovy/loadDteFromDom.groovy:63,133`, `service/mchile/sii/dte/DteEnvioServices.xml:26-27`, `service/mchile/sii/dte/DteEnvioProcessingServices.xml:636-637`.
- Readers (screen derivation `isFromPartyOrgInternal -> organizationPartyId + EngItemsSales/Purchase`): `DetalleBoleta.xml:34-37,62-69`, `DetalleFactura.xml:34-37,62-69`, `NotaDebito/DetalleFacturaNotaDebito.xml:65-68,96-103`.

**Distinct from existing 13:** not RUT identity (`national-tax-identifier-lookup`, `rut-check-digit-validity`) — it classifies the party's *role*, not its tax id; not `entity-filter-dte-tenant-scope` — that scopes which rows are visible, this classifies an already-visible issuer party.

**Drift evidence:**
1. No canonical read — every reader hand-rolls `PartyRole[partyId, roleTypeId:'OrgInternal']`, duplicated ~10 times across services and screens (the four screen sites are byte-for-byte copies).
2. **Active bug:** `service/mchile/sii/dte/DteCommServices.xml:154-155` queries with `auto-field-map="[partyId:..., roleId:'OrgInternal']"` — `PartyRole`'s PK is `roleTypeId`, not `roleId`, so `issuerRoleInternal`/`receiverRoleInternal` silently never resolve. A canonical finder would have prevented this.
3. Inconsistent inputs: some readers test the issuer (`DteGenerationServices`, `DteEnvioProcessingServices`), screens test `invoice.fromPartyId` — the same concept reached via different keys with no shared definition.

**Remediation:** introduce `get#IsPartyOrgInternal(partyId) -> isOrgInternal` (canonical finder) and route all listed consumers through it (fixing the `roleId` bug at `DteCommServices.xml:154-155`); add `OrgInternalRoleContractTests` and wire `validateContracts`. Severity medium: behavior is currently correct on the main delete/import/screen paths, but the duplicated lookups plus the live `roleId` typo make this fragile and already partially broken.

---

### party-dte-certificate-delegation — _medium_

## party-dte-certificate-delegation (NEW — domain-invariant)

**Concept:** A `PartyDteParams` row is a "DTE-generator party" iff `(certData AND passCert set) OR useCertificateFromPartyId set` — self-referencing certificate delegation, gated for external use by `allowCertificateUseByThirdParties`.

**Shared (writer + readers):**
- Writer: `DteCertificateServices.store#Certificate` writes `certData`/`passCert` (`service/mchile/sii/dte/DteCertificateServices.xml:82-84`). Delegation pointer `useCertificateFromPartyId` + `allowCertificateUseByThirdParties` are set via generic entity CRUD (no dedicated writer — see remediation).
- Canonical reader: `DteInfoServices.get#DteGeneratorParties` (`service/mchile/sii/dte/DteInfoServices.xml:197-207`), consumed by `DteEnvioServices.xml:104-105,650-651` and `DteCommServices.xml:1738-1739`.

**Not covered by the 13 existing contracts** — none address certificate ownership/delegation or the generator-party universe.

**Drift evidence:**
- `screen/MChileAdmin/DTEAdmin/FindDTE.xml:79-82` — hand-rolls `certData is-not-null OR useCertificateFromPartyId is-not-null` (omits the `passCert` branch the finder describes; inconsistent with the canonical finder).
- `screen/MChileAdmin/DTEAdmin/FindCAF.xml:54-56` — identical hand-rolled 2-branch predicate.
- `screen/MChileAdmin/DTEAdmin/CafAutoRequest.xml:38,52,97,127` — same `PartyDteParamsAndPartyDetail` lookups (several without the predicate at all — risk of listing non-generator parties).
- `service/mchile/sii/dte/DteInternalServices.xml:473-483` — **divergent predicate**: adds a third OR-branch `siiPass is-not-null` that the canonical `get#DteGeneratorParties` does NOT include. Two services disagree on what "DTE-capable party" means → silent drift.
- `service/mchile/sii/dte/DteInternalServices.xml:72-86` — delegation-resolution + `allowCertificateUseByThirdParties != 'Y'` gate logic lives only here, untested against the contract.

**Remediation:**
1. Make `get#DteGeneratorParties` the single canonical read; have FindDTE/FindCAF/CafAutoRequest call it (or a thin view-entity wrapping the OR-predicate) instead of inline `<econditions combine="or">`.
2. Reconcile `DteInternalServices.xml:473-483` — either fold the `siiPass` branch into the canonical definition (and update the finder's description) or drop it; the two must not diverge.
3. Add a dedicated `delegate#Certificate` writer so `useCertificateFromPartyId`/`allowCertificateUseByThirdParties` go through one validated path (asserts target holds a cert).
4. Add `PartyDteCertificateDelegationContractTests` covering own-cert, delegated, target-exists, and external-flag-gated cases; wire into `validateContracts`.

---

### sii-sentinel-rut — _medium_

## sii-sentinel-rut — SII sentinel RUT + generic reserved-RUT routing (CONFIRMED, new)

**Status:** Confirmed shared domain-invariant. Not covered by the 13 existing contracts.
`national-tax-identifier-lookup` only covers generic RUT/RUN→Party mapping by `partyIdTypeEnumId`;
it does NOT carry the *semantics* that `60803000-K`==SII / route-to-SII, nor the generic
`55555555-5`/`66666666-6` import-gate rules. This is a separate fact.

**Writers (≥1):**
- `data/AABAdministrative.xml:33-37` — seeds `CL_SII` Party/Organization + `PtidNationalTaxId idValue="60803000-K"` (the canonical anchor).
- `service/mchile/sii/SIIServices.xml:17-34` (`get#RutEspeciales`) — defines `rutList`/`rutMap` incl. `55555555-5`, `66666666-6`.
- `service/mchile/sii/dte/DteEnvioServices.xml:371,387` — `genera#EnvioDte`/`genera#EnvioBoleta` stamp `rutReceptor` default `60803000-K`.
- `service/mchile/sii/dte/DteEnvioProcessingServices.xml:453-454,554-555` — stamp `issuerPartyId=CL_SII` from `rutEmisor=='60803000-K'`.

**Readers (≥1):**
- `service/mchile/sii/dte/DteCommServices.xml:63,70,93,538,1607` — send routing on `rutReceptor=='60803000-K'` (SII vs receiver), plus seed `receiverPartyId:'CL_SII'` at l.1932.
- `service/mchile/sii/dte/groovy/generaEnvioDte.groovy:24` and `generaEnvioBoleta.groovy:24,82,144` — `rutReceptor=='60803000-K' ? 'CL_SII' : null`.
- `service/mchile/sii/dte/groovy/enviaSiiEnvioDte.groovy:17`, `enviaSiiEnvioBoleta.groovy:16` — abort guard `rutReceptor != '60803000-K'`.
- `service/mchile/sii/dte/groovy/loadDteFromDom.groovy:39,76,78` — `rutEmisor/rutReceptor in reserved.rutList`; generic-RUT import gate (`66666666-6` only on Ftdt-39/41).
- `service/mchile/sii/dte/groovy/processEnvioDte.groovy:95` — `rutReceptorCaratula in ['60803000-K','60803000-k']`.

**Drift evidence:**
1. **No canonical read.** `60803000-K` is a bare string literal in ~15 sites (verified via grep) rather than read from `CL_SII`'s seeded `PartyIdentification` (`AABAdministrative.xml:37`). The seed value and the literals can silently diverge — nothing ties them together.
2. **Inconsistent casing handling.** `processEnvioDte.groovy:95` matches BOTH `'60803000-K'` and `'60803000-k'`, but every other reader (`DteCommServices.xml:63/70/93/538/1607`, `DteEnvioProcessingServices.xml:453/554`, the `genera*`/`enviaSii*` groovy guards) compares against the uppercase literal ONLY. An XML carrying `60803000-k` would route correctly in one path and be misrouted/rejected in the others.
3. **Split definition of the generic-RUT set.** `loadDteFromDom.groovy:78` and `DteGenerationServices.xml:516-539` hard-code `'55555555-5'`/`'66666666-6'` literals, while `SIIServices.get#RutEspeciales` is the declared source of the reserved set (`reserved.rutList`). The membership predicate is centralized but the *behavioral* literals are not.

**Remediation:** Introduce the proposed `get#SiiSentinel` finder (returns `CL_SII` + sentinel RUT read from `PartyIdentification`, plus `isSiiRut`/`isReservedReceiverRut` predicates with case-insensitive DV handling). Replace the ~15 literal comparisons. Immediate low-risk fix: normalize all sentinel comparisons to be case-insensitive (align the other readers with `processEnvioDte.groovy`). Promote draft→enforced with `SiiSentinelRutContractTests` once the finder exists.

---

### sii-access-log-audit — _medium_

## sii-access-log-audit (NEW, draft) — severity: medium

**Concept**: `SiiAccessLog` (mchile.sii) — immutable SII-interaction audit/telemetry record. Each SII folio/CAF/token/auth call writes one row classified by a three-enum taxonomy: `purposeEnumId` (SiiAccessPurpose), `authenticationTypeEnumId` (SiiAccessAuthenticationType), `resultEnumId` (SiiAccessResult: `SiiartSuccess` vs the `SiiartFailure` subtree). The enum taxonomy is the contract. Distinct from the 13 existing contracts — none of them is an audit/telemetry concept; this is orthogonal to the dte-envio / sent-auth / sent-rec status machines.

**Shared?** Yes. Writer ≥1 and Reader ≥1, both verified against disk:
- Writers (create#SiiAccessLog, requireNewTransaction): `service/mchile/sii/SIIServices.xml:103,106,171,188`; `service/mchile/sii/dte/DteFolioServices.xml:410,425,470,520,610,647,654,743,751,913,921`; and `moit-dte/screen/.../BoletasHonorarios/ValidateSiiPassword.xml:34`.
- Reader: `moit-dte/screen/MoitDteSiteAdmin/TenantManagement/SiiAccess.xml:91-124` — `section-iterate` over SiiAccessPurpose enumIds, then `entity-find`/`entity-find-count` on SiiAccessLog filtering `resultEnumId == 'SiiartSuccess'` (first/last successful) vs `!= 'SiiartSuccess'` (fail count, last failure).
- Seed taxonomy: `entity/DteEntities.xml:1492-1517` (SiiAccessPurpose, SiiAccessAuthenticationType, SiiAccessResult + SiiartFailure children).

**Drift / risk**:
1. **No canonical read.** There is no view-entity or finder service for SiiAccessLog. The reporting screen (`SiiAccess.xml:94,102,110,116`) hand-rolls 4 separate econdition queries per purpose, hard-coding the `SiiartSuccess` literal and the success/failure partition inline. Any new "SII access status" surface must re-derive the same partition logic from scratch — high duplication / divergence risk.
2. **Literal enumId fan-out.** `resultEnumId` literals (`SiiartRestClientFailure`, `SiiartSuccess`, and `authenticator.failureEnumId` mapped externally in `cl.moit.sii.SiiAuthenticator`) are scattered across SIIServices.xml and DteFolioServices.xml with no compile-time/seed check that the written enum exists — a typo or a `failureEnumId` not in the SiiAccessResult seed would FK-violate or silently mis-bucket in the report.
3. **Cross-component split.** Entity, seed, and the bulk of writers live in MoquiChile; the reader screen and one writer live in sibling `moit-dte`. The contract belongs in MoquiChile (owner of entity + taxonomy), but the canonical read, once created, must be consumed by the moit-dte screen.

**Remediation**:
- Introduce the canonical read (a `get#SiiAccessStatusByPurpose` finder, or a `SiiAccessLogStatus` view-entity computing first/last-success + fail-since-success) so `SiiAccess.xml` stops hand-rolling the success/failure partition; replace the 4 ad-hoc finds with one canonical call.
- Add `SiiAccessLogAuditContractTests` asserting (a) every written purpose/authType/result enumId is seeded, (b) the SiiartSuccess-vs-failure partition holds, (c) rows are create-only/immutable. Wire under `validateContracts`.
- Flip to `documented` once the finder/view-entity + Spock class land; `enforced` once consumers are migrated to the canonical read.

---

### sii-token-session-credential — _medium_

## sii-token-session-credential (payload) — CONFIRMED, draft

**Concept**: SII session access requires a transient `TOKEN` credential minted by signing a SII seed (`get#Token` / `get#TokenBoleta`) and attached to every subsequent SII query as a Cookie/`cookie` header formatted `TOKEN=${token}`.

**Genuinely shared** (>=1 writer AND >=1 reader):
- Producers (mint token): `service/mchile/sii/dte/DteCommServices.xml:1334-1404` (`get#Token`, out-param `token` parsed at :1398), `get#TokenBoleta` (caller at :1004, :1165), `get#TokenBoletaInternal` (:1511, :1514).
- Consumers (attach as cookie):
  - `DteCommServices.xml:647-653` — `verifica#DocumentoEnSii`: `Token` from `tokenMap.token`, passed via mimeHeaders cookie.
  - `DteCommServices.xml:1004-1023` — `verifica#EnvioBoleta`: REST `restClient.addHeader("Cookie", "TOKEN=${token}")`.
  - `DteCommServices.xml:1165-1184` — `verifica#Boleta`: same REST Cookie pattern.
  - `DteConsultaAceptacionReclamoWebServiceServices.xml:52-60` — `consultar#DocDteCedible`: `token = "TOKEN=${tokenMap.token}"` then `mimeHeaders:[cookie:token]`.

**Not covered by the 13 existing contracts**: distinct from `dte-trackid-correlation-key` (a DB-persisted join key on `DteEnvio.trackId`); this is a transient transport credential, never persisted. No status-enum or entity-field overlap with the other 12.

**Drift / inconsistency evidence (remediation targets)**:
1. **Header-name / format drift**: the cookie value is hand-assembled inline at each call site with two distinct prefixes — `"TOKEN=${token}"` (REST, :1023/:1184) vs `"TOKEN=${tokenMap.token}"` (SOAP, ...ReclamoWebService :53) — and two different transport keys (REST `Cookie` header vs SOAP `mimeHeaders[cookie]` / `headers[cookie]`). No single helper guarantees the `TOKEN=` prefix; a caller can omit it silently.
2. **Field-name drift across consumers**: some callers bind the value into a field named `Token` (capital T, :648, and the SOAP default `headers:[cookie:Token]` at ...ReclamoWebService :74) while others use `token` (lowercase). This casing mismatch is exactly the kind of silent breakage a payload contract should pin.
3. **No shared canonical formatter**: there is no `format#SiiCookie` / canonical read that produces the `TOKEN=${token}` Cookie value, so the invariant lives implicitly in 4+ call sites.

**Remediation note**: Promote to `documented`, then introduce a canonical formatter (e.g. `get#SiiCookieHeader` returning `TOKEN=${token}`) that all consumers must use, normalize the `Token`/`token` field-name casing, and add `SiiTokenSessionCredentialContractTests` asserting (a) token minted only via signed-seed path, (b) every consumer emits a `TOKEN=`-prefixed cookie, (c) prod/cert token-endpoint routing matches `*IsProduction`.

---

### sii-production-environment-flag — _medium_

## sii-production-environment-flag (NEW — confirmed shared domain-invariant)

**Concept**: Per-party SII environment flags (`dteIsProduction` / `boletaIsProduction` / `bheIsProduction`) derived as `systemIsProduction && (PartySetting moit.dte.{Dte,Boleta,Bhe}IsProduction == 'true')`, resolved nearest-ancestor-first over `PrtOrgRollup`. They select the SII endpoint host (palena=production vs maullin=certification) for every outbound call and gate certification-only sending/UI.

**Shared (>=1 writer AND >=1 reader): YES**
- Writers (resolvers/producers): `DteInternalServices.resolve#IsProductionFlags` (`service/mchile/sii/dte/DteInternalServices.xml:319-354`), `check#ProductionEnvironment` (`:461-506`), and `load#DteConfig` which sets the flags via the resolver (`:163-169`). Underlying persisted inputs: per-party `PartySetting` rows + the `moquichile.dte.systemIsProduction` system property (`:339`,`:469`).
- Readers: `DteFolioServices.request#NewCaf` host literal `isProduction ? 'palena.sii.cl' : 'maullin.sii.cl'` (`DteFolioServices.xml:382-387`); `DteCommServices` prod-vs-cert branches (`DteCommServices.xml:647-653`, `:820-828`, `:1292-1300`); `DteEnvioServices.create#EnvioDteReceiver` send-gate on `systemIsProduction` (`DteEnvioServices.xml:313,326-327`); `enviaSiiEnvioDte.groovy` upload URL palena/maullin by `dteIsProduction` (`groovy/enviaSiiEnvioDte.groovy:29-34`); `DTEAdmin.xml:9` `check#ProductionEnvironment` out-map gating subscreens.

**Not covered by any of the 13 existing contracts: YES** — environment/host selection is orthogonal to folio, reference codes, email status, envio/auth/rec status, trackId, tenant scope, issued status, type-SII-code, gross/net mode, RUT identity, and RUT check-digit. No existing `.agent-os/contracts/*.yml` references palena/maullin/production.

**Drift evidence**
- The production->host mapping is hand-rolled at three independent sites and is NOT centralized: `DteFolioServices.xml:387` (`'palena.sii.cl'`/`'maullin.sii.cl'`), `enviaSiiEnvioDte.groovy:31,33` (full upload URIs), and the verifica/seed branch pairs in `DteCommServices.xml` (`#...Production` vs `#...Certification` services). A new SII call can pick the wrong host without any structural check catching the inconsistency.
- `check#ProductionEnvironment` recomputes the same `systemIsProduction && settingValue=='true'` derivation independently from `resolve#IsProductionFlags` (`DteInternalServices.xml:497-503` vs `:344-352`) — duplicated logic that can drift.
- The `PartySettingType` rows `moit.dte.DteIsProduction` / `BoletaIsProduction` / `BheIsProduction` are looked up (`:485-493`) but **no seed file declaring them was found on disk** in this component — a missing/external producer (possibly migration-created); marked `# PROPOSED` in the draft.

**Remediation**: Promote `resolve#IsProductionFlags` (per-party) + `check#ProductionEnvironment` (system + per-party map) as the canonical reads; introduce a single host-resolver finder (e.g. `get#SiiHost(isProduction)`) so the palena/maullin literals stop being copy-pasted, and have `DteFolioServices` / `enviaSiiEnvioDte.groovy` / `DteCommServices` consume it. Add `SiiProductionEnvironmentFlagContractTests` asserting flag derivation, host consistency, and the send-gate; locate or seed the three `PartySettingType` rows. Then flip status draft -> documented -> enforced.

---

### guia-despacho-fiscal-document-extension — _medium_

## guia-despacho-fiscal-document-extension (severity: medium)

**Concept**: `GuiaDespacho` is a 1:1 extension of `FiscalTaxDocument` (shared `fiscalTaxDocumentId` PK) carrying Guía-de-Despacho dispatch semantics. CONFIRMED as a genuinely shared, NEW concept (not among the existing 13) — it has both writers and readers and is distinct from the doc-type-code, reference-code, and status-machine contracts.

### Shared-fact evidence
- **Entity / seed (writer-of-shape)**: `entity/DteEntities.xml:239-259` — `GuiaDespacho` entity + 1:1 `FiscalTaxDocument` relationship + `AnulacionGuiaDespachoType` seed (`AgdtAnuladoPreEnvioSii/PostEnvioSii/RecepcionParcial`). `entity/EntityExtensions.xml:36-45` — `IndTraslado` enum seed (`IndTraslado-1..9`).
- **Row writer**: `store#mchile.dte.GuiaDespacho` invoked from `service/mchile/sii/dte/groovy/generaFactura.groovy:1382` and `service/mchile/sii/dte/groovy/loadDteFromDom.groovy:310` (both set `indTrasladoEnumId`).
- **Readers**: `service/mchile/sii/dte/groovy/generaLibroGuia.groovy:43` (queries the `GuiaDespachoDetails` view-entity), `:65-99` (traslado-by-enumCode and `anulacionEnumId` branches). Invariant enforcement at `service/mchile/sii/dte/groovy/generaFactura.groovy:338-341` (tipoDte 52 requires `indTrasladoEnumId`; `IndTraslado-1/-9` requires `invoiceId`). Screen `screen/MChileAdmin/DTEAdmin/GuiaDespacho/GuiaDespacho.xml:186` reads/sets the traslado indicator.

### Drift detected
1. **`facturaFiscalTaxDocumentId` is declared but NEVER written or read** anywhere in the runtime (`grep -rln facturaFiscalTaxDocumentId runtime/` returns only `entity/DteEntities.xml:243,248`). The candidate's rationale claims `generaFactura` writes this back-reference — that is INACCURATE: `generaFactura.groovy:1382` writes only `indTrasladoEnumId`. The factura↔guía linkage the contract is meant to guarantee is structurally present (entity field + `one-nofk` relationship) but functionally unwired — the "guía that constitutes a sale" never records which factura settled it.
2. **`anulacionEnumId` has no writer**: it is read at `generaLibroGuia.groovy:77-79` (drives the `anulado` enumCode + `numeroGuiasAnuladas` totals in the Libro de Guías) but is set by no service in the runtime (`grep` for writes returns nothing). The anulación branch of the Libro is effectively dead until an anulación path populates it.

### Remediation
- Promote to `documented`, then wire `GuiaDespachoContractTests` (4 invariants above) and add to the `validateContracts` gate.
- Backend follow-up (separate from the contract): either (a) wire the guía-generation / sale path to set `facturaFiscalTaxDocumentId` so the sale-guía→factura back-reference the entity promises actually holds, and add an anulación service that sets `anulacionEnumId`; or (b) if these are intentionally future-state, annotate the entity fields + the `generaLibroGuia.groovy:77` read branch as not-yet-populated so the dead read is explicit. Until wired, scope the enforced invariants to `indTraslado*` + the 1:1 PK extension and leave the `anulacion`/`factura` invariants as `# PROPOSED` rather than enforced.

Severity **medium**: the live `indTraslado` axis is correct and enforced-able today; the unwired `factura`/`anulacion` fields are latent drift (wrong/aspirational data shape) rather than an active data-corruption bug.

---

### fiscal-tax-document-content-type — _medium_

## Gap: `fiscal-tax-document-content-type` (NEW contract — confirmed shared)

**Concept**: `FiscalTaxDocumentContent.fiscalTaxDocumentContentTypeEnumId` (EnumerationType `TaxDocumentContentType`, values `Ftdct-Xml/Pdf/PdfCedible/Envio/RecAck/Misc/CertifCesionHtml/CertifCesionPdf`) is the sole classifier for the artifact blobs (XML, printed PDF, cedible PDF, envio envelope, acuse, cesion certs) attached to a DTE. Seeded at `entity/DteEntities.xml:300-310`.

**Shared (writer AND reader) — verified on disk:**
- Writers: `service/mchile/sii/dte/groovy/generaFactura.groovy:1390,1406,1413` (Ftdct-Xml/Pdf/PdfCedible); `service/mchile/sii/dte/groovy/generaBoleta.groovy:529,546`; `service/mchile/sii/dte/groovy/generaEnvioDte.groovy:149` + `generaEnvioBoleta.groovy:146` (Ftdct-Envio); `service/mchile/sii/dte/DteContentServices.xml:17-68` (canonical `store#DteContent`) + `:158,353`; `service/mchile/sii/dte/DteLoadServices.xml:346,432`; `service/mchile/sii/dte/groovy/loadDteFromDom.groovy:314,318`.
- Readers: `service/mchile/sii/dte/groovy/generaEnvioDte.groovy:40`, `generaEnvioBoleta.groovy:36`, `generaEnvioAceptacionComercial.groovy:57`, `validateDteFromInvoice.groovy:70,128`, `loadDteFromDom.groovy:156`; `DteGenerationServices.xml:1063,1071,1079` (`delete#Dte` deletes by content type); `DteEnvioServices.xml:319`; `DteInfoServices.xml:96`; screens `EmittedDTE.xml:41,63,95,99,153-163`, `EmittedBOLETAS.xml:55,77`, `FindBoletas.xml:70,92`, `FindDTE.xml:161-167`, `FindDTETerceros.xml:72,97,127,131`, `DTEValida/Validador/valida.xml:44,49`.

**Drift evidence:**
- A canonical read (`DteContentServices.get#DteContent`, `DteContentServices.xml:71`) and canonical write (`store#DteContent`, `:17`) BOTH exist, yet most call sites bypass them with hand-rolled `ec.entity.find("mchile.dte.FiscalTaxDocumentContent").condition([... fiscalTaxDocumentContentTypeEnumId:"Ftdct-Xml"])` (`generaEnvioDte.groovy:40`, `generaEnvioBoleta.groovy:36`, `generaEnvioAceptacionComercial.groovy:57`, `validateDteFromInvoice.groovy:70,128`, `loadDteFromDom.groovy:156`) or raw `field-map` lookups in screens (`EmittedDTE.xml:41,63`, `EmittedBOLETAS.xml:55,77`, `FindBoletas.xml:70,92`). The literal `"Ftdct-Xml"` is duplicated across 10+ files — no single source of truth for the taxonomy.
- Inline `create#FiscalTaxDocumentContent` is scattered across at least 4 generation paths (`generaFactura.groovy:1390/1406/1413`, `generaBoleta.groovy:529/546`, `DteContentServices.xml:158/353`, `DteLoadServices.xml:346/432`), each independently building `contentLocation` strings — duplicating the location logic that `store#DteContent:33-56` already centralizes.
- The deprecated `service/mchile/sii/DeprecatedDTEServices/DTECertification.xml` repeats the same `Ftdct-Xml/Pdf/PdfCedible` triplet ~12 times; out of scope but reinforces the duplication.

**Remediation:** Adopt `get#DteContent` as the canonical read across the live (non-deprecated) call sites and route all blob creation through `store#DteContent` (add a thin `create#DteContentForFiscalTaxDocument` wrapper for the inline-generation paths that already have the bytes), so the content-type taxonomy and location-building live in one service. Add `FiscalTaxDocumentContentTypeContractTests` covering enum membership, enum-keyed round-trip, and cedible-only-for-sale-doc-types; then flip status draft→enforced once consumers are migrated.

**Severity: medium** — no data-corruption today (the enum values are consistent), but the duplicated string-keyed lookups are a latent maintenance/typo hazard (a misspelled `Ftdct-*` silently returns null and the DTE's XML/PDF "disappears"), and the existing canonical read/write services are under-used.

---

### ftd-modification-status — _medium_

## ftd-modification-status (severity: medium)

**Status:** CONFIRMED as a genuine shared domain-invariant, NOT a duplicate of the 13 existing contracts.

**Concept:** `mchile.dte.FiscalTaxDocumentAttributes.modificationStatusId` (StatusType `FiscalTaxDocumentModificationStatus`: `FtdmsUnmodified`/`FtdmsModified`/`FtdmsRevoked`) + signed `modificationAmount` — the cumulative effect of referencing NCs/NDs on a referenced DTE.

**Shared-fact evidence (≥1 writer + ≥1 independent reader):**
- **Writer (sole):** `process#ModificationReferencesForDte` — `service/mchile/sii/dte/DteModificationRegistrationServices.xml:90-93` computes `newModificationStatusId`/`newModificationAmount` (lines 73-89) and `entity-update`s the attributes row.
- **Reader (cross-service):** `generate#AnulacionFromDte` guard — `service/mchile/sii/dte/DteGenerationServices.xml:1668-1670` reads `originalDteAttrs.modificationStatusId` to block re-anulación (`FtdmsRevoked`) and direct anulación of modified docs (`FtdmsModified`). Independent of the writer.
- **Seed/fields:** `entity/DteEntities.xml:638-639` (fields, `enable-audit-log="true"`), `:643-645` (relationship to `StatusItem`), `:646-651` (StatusType + 3 StatusItems).
- **Behavior already exercised by** `src/test/groovy/DTE/DteModificationCascadeTests.groovy` (tests 001-005) — but as a cascade/Invoice test, not a contract/invariant gate.

**Drift / gap evidence:**
1. **No canonical read.** The cross-service reader hand-rolls the read of `modificationStatusId` and hard-codes the `Ftdms*` literals (`DteGenerationServices.xml:1669-1670`). Any new NC/ND-eligibility check would re-discover the same literals.
2. **Rationale's screen claim is overstated.** The candidate says the field is "exposed via `FiscalTaxDocumentAndAttributes`/`AndInvoice` views read by screens." The views (`DteEntities.xml:1574-1583`, `:1594-1611`) carry the field only incidentally via `alias-all`, and **grep of `screen/` finds zero reads** of `modificationStatusId`/`modificationAmount`/the `Ftdms*` values or their descriptions (Modificado/Anulado). `FindBoletas.xml:109` and `FindDTETerceros.xml:112` select the view but never surface the field. So there is no screen consumer today — the contract should not assert one.
3. **Not covered by existing contracts.** Distinct from `fiscal-tax-document-issued-status` (FiscalTaxDocument.statusId issuance lifecycle), `dte-sent-auth-status`/`dte-sent-rec-status` (SII/receiver state machines), `invoice-gross-net-mode` (montosBrutos), and `dte-codigo-referencia` (the *referencing* doc's codigoReferenciaEnumId, not the *referenced* doc's cumulative modified state).

**Remediation:**
- Introduce the PROPOSED finder (`get#FiscalTaxDocumentModificationState`) and route the anulación guard (`DteGenerationServices.xml:1668-1670`) through it instead of re-reading the raw attribute + literals.
- Add `FtdModificationStatusContractTests` asserting: status values are defined StatusItems; status⇔aggregate-amount consistency; revoked/modified-is-terminal anulación guard. (Reuse fixtures from `DteModificationCascadeTests`.)
- Do NOT add a screen consumer to the contract unless/until a screen actually surfaces the modified state; record this as the documented scope.

---

### ftd-sii-action-deadline — _medium_

## `ftd-sii-action-deadline` (domain-invariant) — CONFIRMED (verified)

**Invariant.** `FiscalTaxDocumentAttributes.fechaLimiteAccionSii` = `fechaRecepcionSii` truncated to local midnight **+ 9 calendar days**; null recepcion ⇒ null deadline. Maintained by the `FechaLimiteAccionSii` EECA (run-before, set-results, on-create/on-update) → `calculate#FechaLimiteAccionSii`. This is a derived business-deadline invariant not covered by any of the 13 existing contracts (no status/reference/identifier contract touches it).

**Shared-fact proof (≥1 writer AND ≥1 reader, cross-component).**
- **Writer (MoquiChile):** `entity/Dte.eecas.xml:18-23` (EECA `FechaLimiteAccionSii` → `calculate#FechaLimiteAccionSii`); derivation logic in `service/mchile/sii/dte/DteInternalServices.xml:641-676` (midnight + `cal.add(DAY_OF_MONTH, 9)`). Field declared at `entity/DteEntities.xml:612`; exposed via views `FiscalTaxDocumentAndAttributes` (`DteEntities.xml:1574-1583`) and `FiscalTaxDocumentAndInvoice` (`DteEntities.xml:1594-1611`).
- **Readers (moit-dte, different component):** `screen/MoitDte/HistoricDtes.xml:132-217,354-363,482` (deadline bucketing/display), `screen/MoitDte/DteDetail.xml:134-183,406` (display + `ManualDecisionSection` gate), `service/moit/dte/DteProcessingServices.xml:846,895,1472,1701,1791,1822`, `DteProcessingActionsServices.xml:34`, `DteNotificationServices.xml:34`, `screen/EmailTemplate/DteRoutingNotificationEmail.xml:19`, plus `PendingDtes.xml:26` / `DtesInProcess.xml:26`.

**Drift evidence.**
- **+9-day / midnight rule re-derived in readers:** the canonical derivation is `DteInternalServices.xml:662-673`, but consumers hand-roll their own day-bucket math against the persisted value (`HistoricDtes.xml:132-165,227`, `DteProcessingServices.xml:846,1701`), and the "max time before expiration" offset (`fechaLimiteAccionSii - maxMillisecondsBeforeExpiration`) is duplicated in `DteDetail.xml:137` and `HistoricDtes.xml:247`. No shared finder/read encapsulates "is this DTE past/near its SII deadline".
- **Literal seed values can drift from the rule:** ~80 demo rows set the column literally in `moit-dte/resource/demo-templates/AABDemoDteDates.xml` and `moit-dte/data/AACDemoDteData.xml` (e.g. `AACDemoDteData.xml:198,212,...`). These are independent of `fechaRecepcionSii` and are not validated against the +9-day invariant, so a fixture can silently violate it.
- **`statusChangeReason` plain-text coupling:** `DteProcessingServices.xml:1791` formats the deadline into a free-text reason ("Fin de plazo de acción en SII (...)"), a known parsing hazard (see MEMORY: DteProcessing.statusChangeReason).

**Remediation.** Promote via `/contract-author`: (1) keep `calculate#FechaLimiteAccionSii` as the canonical read for "what is the deadline for a recepcion date"; (2) add a thin canonical finder/predicate for "deadline bucket / past-due / near-expiry" so `HistoricDtes.xml`, `DteDetail.xml`, and `DteProcessingServices.xml` stop re-deriving day-windows; (3) author `FtdSiiActionDeadlineContractTests` asserting recepcion-midnight + 9 days, null→null, and EECA maintenance on write; (4) add a seed-consistency check so literal demo `fechaLimiteAccionSii` values match `fechaRecepcionSii + 9d` (or are explicitly flagged as out-of-band fixtures).

---

### ftd-forma-pago-enum — _medium_

## ftd-forma-pago-enum (payment-terms enum <-> SII FmaPago) — CONFIRMED, severity: medium

**Shared fact (>=1 writer AND >=1 reader):**
- Writers: `service/mchile/sii/dte/groovy/generaFactura.groovy:118,121,132` (sets `formaPagoEnumId` from `invoice.invoiceTotal`/`unpaidTotal`) + `:684` (emits `FmaPago(formaPago)` to XML) + `:1378` (persists `dteEv.formaPagoEnumId`); `service/mchile/sii/dte/groovy/loadDteFromDom.groovy:32-35,168,297` (resolves `formaPagoEnumId` from imported `FmaPago` via enumCode lookup, persists it).
- Readers: `service/mchile/sii/dte/groovy/generaLibroCV.groovy:131-132` (`Ftdfp-Gratuita -> indicadorSinCosto='1'`); `service/mchile/sii/dte/DteInfoServices.xml:100` (`esPagadoContado = formaPagoEnumId == 'Ftdfp-Contado'`).
- Seed: `entity/DteEntities.xml:233-235` defines `Ftdfp-Contado`/`Credito`/`Gratuita` with `enumCode` `1`/`2`/`3`; relationship at `:64`.

**Not a duplicate:** distinct enum from doc-type `Ftdt-NN` (fiscal-tax-document-type-sii-code, #10) and from `FtdCodigoReferencia` (dte-codigo-referencia, #2). Payment-terms is its own EnumerationType (`FiscalTaxDocumentFormaPago`).

**Drift evidence:**
1. The enumCode<->FmaPago mapping is implicit and re-derived per call site rather than read through one canonical finder. `loadDteFromDom.groovy:32` does an inline `Enumeration` lookup by `enumCode=(formaPago as String)`, then `:34-35` silently falls back to `Ftdfp-Credito` on a null hit. If the seed enumCode were ever changed, this default would mask the break (a Contado/Gratuita DTE would silently import as Credito) — no test pins enumCode == FmaPago.
2. Write side hard-codes the integer FmaPago and the enumId as two independent literals in three branches (`generaFactura.groovy:117/118`, `120/121`, `131/132`). They happen to agree with the seed enumCode today, but nothing enforces the pairing — a future edit to one branch can desync the XML `FmaPago` from the persisted `formaPagoEnumId`.
3. `Ftdfp-Gratuita -> indicadorSinCosto` (`generaLibroCV.groovy:131`) is the only consumer of the "gratuita" semantic; it depends on enumId, not enumCode, so it would NOT catch an enumCode/FmaPago drift introduced by (1)/(2).

**Remediation:**
- Add `FormaPagoContractTests` Spock class with the three invariants above (enumCode==FmaPago, gratuita-drives-sincosto, generate/import round-trip).
- Introduce a canonical finder (`get#FormaPagoEnumIdFromFmaPago`, marked `# PROPOSED`) that resolves enumId from FmaPago by enumCode and raises on a miss instead of defaulting to `Ftdfp-Credito`; refactor `loadDteFromDom.groovy:32-35` onto it.
- Optionally derive the XML `FmaPago` integer in `generaFactura.groovy` from the chosen `formaPagoEnumId`'s enumCode rather than from a parallel hard-coded literal, eliminating the desync surface in the three branches.

---

### referencia-dte-type-discriminator — _medium_

## referencia-dte-type-discriminator (NEW — confirmed shared, distinct from dte-codigo-referencia)

**Concept.** `mchile.dte.ReferenciaDte.referenciaTypeEnumId` (enumTypeId `ReferenciaDteType`) is a type discriminator selecting which referenced-document FK is populated (`invoiceId` / `fiscalTaxDocumentId` / `shipmentId` / `orderId`+`orderPartSeqId`). Seed at `entity/DteEntities.xml:449-457`; field doc and conditional relationships at `:398-440`. This is orthogonal to `codigoReferenciaEnumId` (anula/corrige), which contract #2 `dte-codigo-referencia` already covers, and to `fiscalTaxDocumentTypeEnumId` (the referenced SII doc-type), which contract #10 already covers. Not a duplicate of any of the 13.

**Shared (writer AND reader).**
- Writers: `service/mchile/sii/dte/DteReferenceServices.xml:57,86,119,146` (four `add#*Reference` services each hardcoding its discriminator), `service/mchile/sii/dte/groovy/loadDteFromDom.groovy:392,399` (import path).
- Readers / dispatchers: `service/mchile/sii/dte/groovy/generaLibroCV.groovy:101`, `service/mchile/sii/dte/DteInfoServices.xml:86`, `DteReferenceServices.xml:159-171` (delete dispatch), and 5 screens `MChileAdmin/DTEAdmin/**/VerReferencias*.xml` (per-type econditions, e.g. `Facturacion/VerReferenciasFact.xml:25`, `NotaDebito/VerRefNotaDebito.xml:22`).

**Drift evidence.**
1. **No canonical read.** Every reader hand-rolls `<econdition field-name="referenciaTypeEnumId" value="RefDteType…"/>`. Five screens duplicate the per-type filter (`VerReferenciasFact.xml:25`, `VerRefNotaDebito.xml:22`, `VerReferencias.xml`, `VerReferenciasShipment.xml`, `VerReferenciasBoleta.xml`); two services duplicate it too. A typo'd literal in any one silently returns the wrong/empty set with no failure.
2. **Misspelled discriminator param silently dropped (latent bug).** `DteGenerationServices.xml:869,912,985,1028` build `referenceMap` with `referenceTypeEnumId:'RefDteTypeInvoice'` (English misspelling) and pass it to `add#InvoiceReference`. That service does NOT declare `referenceTypeEnumId` (nor `referenciaTypeEnumId`) as a parameter (`DteReferenceServices.xml:38-46`) and hardcodes `referenciaTypeEnumId:'RefDteTypeInvoice'` at line 57. The misspelled param is stripped by the wrapper — harmless ONLY because the wrapper hardcodes the same value. This is the documented "wrapper strips params / inner-service default overrides caller intent" landmine; if anyone ever copies this map to a non-Invoice wrapper, the discriminator would silently mismatch the FK.
3. **In-memory-only value risk.** `RefDteTypeFactura` is explicitly "no se almacena en BD" (`DteEntities.xml:452-454`); nothing structurally prevents a future writer from persisting it.

**Remediation.** Add a canonical finder (`DteReferenceServices.get#ReferencesForDocument`, PROPOSED) that takes the owning document id/type and returns the correctly-discriminated rows, and route the 5 screens + 2 services through it. Fix the `referenceTypeEnumId` misspelling at `DteGenerationServices.xml:869/912/985/1028` (or delete the dead param). Add `ReferenciaDteTypeContractTests` asserting discriminator↔FK consistency, the `ReferenciaDteType` enumType membership, and that `RefDteTypeFactura` is never persisted. No code change is load-bearing yet (the typo is currently masked), so severity is medium.

---

### dte-envio-type-enum — _medium_

## dte-envio-type-enum — DteEnvio envelope-type classification + enumCode dispatch invariant

**Status:** CONFIRMED new shared domain-invariant (verified against disk). Distinct from `dte-envio-status` (which governs `DteEnvio.statusId`, an orthogonal column).

**Shared fact (>=1 writer AND >=1 reader): yes.**

Writers (set `envioTypeEnumId` on `create#mchile.dte.DteEnvio`):
- `service/mchile/sii/dte/DteEnvioServices.xml:497-589` — `store#ReceivedEnvio` classifies inbound by content (assigns Ftde-EnvioDte/ResultadoEnvio/EnvioRecibos/RespuestaDte/ResultadoConsumoFolios/PlainDte across lines 504-571, create at :589).
- `service/mchile/sii/dte/groovy/generaEnvioDte.groovy:145` — `Ftde-EnvioDte`
- `service/mchile/sii/dte/groovy/generaEnvioBoleta.groovy:143` — `Ftde-EnvioBoleta`
- `service/mchile/sii/dte/groovy/generaEnvioAceptacionComercial.groovy:60` — `Ftde-EnvioRecibos`
- `service/mchile/sii/dte/groovy/generaRCOF.groovy:81` — `Ftdt-Rcof`
- `service/mchile/sii/dte/groovy/processEnvioDte.groovy:198` — `Ftde-RespuestaDte` (reply envelope)

Readers:
- `service/mchile/sii/dte/DteEnvioProcessingServices.xml:60-62` — the dispatch: `entity-find-one Enumeration[enumId:envio.envioTypeEnumId]` then `service-call name="...process#${envEv.enumCode}"`. The enumCode IS the service noun.
- `service/mchile/sii/dte/DteEnvioProcessingServices.xml:176,182` — `envioTypeEnumId='Ftde-EnvioDte'` econditions.
- `service/mchile/sii/dte/DteCommServices.xml:62,99,134,142,152,490,563` — send-path branching by enumId.
- `screen/MChileAdmin/DTEAdmin/RCOF.xml:96-103` — `enumTypeId=DteEnvioType` filter drop-down.

Seed: `entity/DteEntities.xml:523-531` (DteEnvioType EnumerationType + 8 Enumerations with `enumCode`).

**Drift evidence:**
1. **Dual dispatch styles for the same axis.** Inbound uses a clean data-driven dispatch (`process#${enumCode}`, `DteEnvioProcessingServices.xml:60-62`) but the send/outbound path (`DteCommServices.xml:62-152`) hand-rolls an `if/else-if` chain on `envioTypeEnumId` literals, terminating in `return error "Unsupported envioTypeEnumId ${envio.envioTypeEnumId}"` (:152). Two independent encodings of the same type set → can drift when a type is added.
2. **enumCode/noun correspondence is implicit and untested.** The dispatch silently no-ops (service-not-found via `ignore-error="true"`) if an inbound enumCode has no matching `process#<noun>` service. Verified mapping holds today (EnvioDte, DteSinEnvio, RespuestaDte, EnvioRecibo, ResultadoEnvio, ResultadoConsumoFolios all resolve; EnviaBoleta/RegistroConsumoFolios are send/generate-only by design), but nothing enforces it — a renamed enumCode or service noun breaks routing at runtime with no compile/test signal.
3. **Spanish enumCode spelling traps.** enumCode `EnviaBoleta` (not "EnvioBoleta"), `EnvioRecibo` (singular) vs enumId `Ftde-EnvioRecibos` (plural). Easy to mismatch a future `process#` noun against the enumCode.
4. No existing Spock test references `envioTypeEnumId` or `DteEnvioType` (`grep` over `test/` empty); `src/test/groovy/contracts/` has status contracts but none for the type axis.

**Remediation:** Introduce canonical `get#ValidEnvioTypeList` finder returning the defined DteEnvioType set (+ the inbound enumCode→process#noun map). Add `DteEnvioTypeContractTests` asserting (a) every writer literal is a defined member, (b) every inbound enumCode resolves to a real `process#<enumCode>` service, (c) reader/branch literals stay within the set. Longer term, converge the `DteCommServices` send `if/else-if` chain onto the same data-driven dispatch to retire the duplicate literal list. Note proposed writer service nouns are PROPOSED — the genera* creators are groovy scripts invoked via generic `create#mchile.dte.DteEnvio`, not yet wrapped as resolvable `generate#*` nouns.

---

### dte-envio-internal-id-correlation — _medium_

## dte-envio-internal-id-correlation (NEW, severity: medium)

**Concept**: `DteEnvio.internalId` (`entity/DteEntities.xml:496`, `type="text-medium"`) is the envelope-internal correlation ID that threads a received RespuestaDTE / ResultadoEnvio back to its originating EnvioDTE. It is a **distinct key from `DteEnvio.trackId`** (`DteEntities.xml:507`, covered by `dte-trackid-correlation-key`) and complements the `responseToEnvioId` FK self-relationship (`DteEntities.xml:506,521`).

**Shared fact — confirmed (≥1 writer AND ≥1 reader):**

Writers:
- `service/mchile/sii/dte/groovy/generaEnvioDte.groovy:145` — `internalId:idEnvio` (the SetDTE @ID) for outbound EnvioDTE.
- `service/mchile/sii/dte/groovy/generaEnvioBoleta.groovy:143` — same pattern for boletas.
- `service/mchile/sii/dte/DteEnvioServices.xml:498-591` — `store#ReceivedEnvio` extracts the internal ID per envelope type: SetDTE @ID (513), RESULTADO_ENVIO TRACKID (521), SetRecibos @ID (530), RespuestaDTE Resultado @ID (543), ResultadoConsumoFolios TRACKID (557), Documento @ID (564,576) — then persists on `create#mchile.dte.DteEnvio` (591).
- `service/mchile/sii/dte/groovy/processEnvioDte.groovy:199,278` — sets internalId for the outbound RespuestaDte and re-emits it as `EnvioDTEID(dteEnvioEv.internalId)` (225).

Readers:
- `service/mchile/sii/dte/DteEnvioProcessingServices.xml:175-184` — `process#RespuestaDte` resolves the originating EnvioDte by `entity-find` on `(envioTypeEnumId='Ftde-EnvioDte', internalId == RecepcionEnvio/EnvioDTEID)`.
- `screen/MChileAdmin/DTEAdmin/FindEnvio/FindEnvioResponses.xml:26-35` — lists responses via `OR(responseToEnvioId == envioId, internalId == envio.trackId)`.
- `service/mchile/sii/dte/DteCommServices.xml:136,146` — email subject lines (`Acuse de Recibo Nro. ${envio.internalId}`, `Aceptación Nro. ${envio.internalId}`).
- `screen/MChileAdmin/DTEAdmin/FindEnvio.xml:159` — displays internalId.

**Not a duplicate**: `dte-trackid-correlation-key` (#7) covers the *separate* `trackId` SII sync-id propagated to member FiscalTaxDocuments. internalId is a different field with different provenance (envelope-internal element, not SII-assigned) and a different correlation target (EnvioDTEID round-trip + ResultadoEnvio→trackId bridge).

**Drift evidence (remediation):**
1. **Two parallel correlation mechanisms with no canonical read.** `process#RespuestaDte` correlates by string match `internalId == EnvioDTEID` (`DteEnvioProcessingServices.xml:177,183`), while `processEnvioDte.groovy:199` sets the `responseToEnvioId` FK directly. Each consumer hand-rolls its own econditions. Remediation: introduce a single finder (`get#OriginatingEnvioByInternalId`) and route both `process#RespuestaDte` and the FindEnvioResponses screen through it.
2. **internalId↔trackId conflation hazard.** `FindEnvioResponses.xml:31` deliberately compares `internalId == envio.trackId` (valid only because `Ftde-ResultadoEnvio` stores the SII TRACKID in internalId, `DteEnvioServices.xml:521`). This cross-field equality is undocumented and fragile — any future code that assumes internalId == trackId generally would be wrong for EnvioDTE/RespuestaDTE envelopes. Remediation: document the per-envelope-type semantics in the contract and add the `internalid-distinct-from-trackid` invariant test.
3. **Brittle fallback in `process#RespuestaDte`.** When multiple EnvioDte rows share an internalId, the code falls back to matching on `fileName == nmbEnvio` (`DteEnvioProcessingServices.xml:179-185`), implying internalId is not reliably unique. The contract should state the uniqueness/scoping expectation (internalId unique per issuer/envelope-type) and the finder should encode the fallback once.

**Severity: medium** — correlation currently works but relies on duplicated inline logic and an undocumented internalId/trackId equivalence that is correct only for one envelope subtype; consolidating behind a canonical read prevents a misuse-class regression.

---

### dte-envio-fiscal-document-membership — _medium_

## dte-envio-fiscal-document-membership (severity: medium)

**Concept**: `DteEnvioFiscalTaxDocument` (composite PK `envioId`+`fiscalTaxDocumentId`, `entity/DteEntities.xml:593-598`) is the many-to-many membership association between an envio and the DTEs it carries. The membership SET is the authoritative roster for: enumerating documents to send/verify, and validating which DTEs a RespuestaDTE may acknowledge.

**Confirmed shared (≥1 writer AND ≥1 reader)**:
- Writers (all hand-rolled, no dedicated service): `generaEnvioDte.groovy:150`, `generaEnvioBoleta.groovy:147`, `generaEnvioAceptacionComercial.groovy:139`, `loadDteFromDom.groovy:412,423` (`create#`); `DteEnvioProcessingServices.xml:362,433,505` (`store#`).
- Readers: screen `EnviosAndDtes.xml:10,16,26` (via `DteEnvioAndFiscalTaxDocument` view); `DteCommServices.xml:100,189,875,1039,1605`; `DteEnvioServices.xml:44,131`; `DteEnvioProcessingServices.xml:193-196,357,512`.

**Distinct from existing contracts**: Not covered by `dte-trackid-correlation-key` (#7), which governs the propagation of the trackId VALUE onto member documents. This contract governs the membership ASSOCIATION itself (which documents belong to which envio) — a structural fact that exists before any trackId is assigned (rows are created at envelope-generation time, e.g. `generaEnvioDte.groovy:150`, while trackId is written later on SII upload). Also distinct from `dte-envio-status` (#4, the envio state machine).

**Drift evidence**:
1. **No canonical read.** Every reader hand-rolls the membership query: `ec.entity.find("mchile.dte.DteEnvioFiscalTaxDocument").condition("envioId", …).list().fiscalTaxDocumentId` at `DteCommServices.xml:875`, `enviaSiiEnvioDte.groovy:119`, `enviaSiiEnvioBoleta.groovy:117`; raw `entity-find` at `DteEnvioProcessingServices.xml:193`. No finder service (`get#FiscalTaxDocumentListByEnvio`) exists.
2. **No canonical writer.** All membership creation goes through auto-CRUD `create#`/`store#`/`delete#`; there is no `associate#DteEnvioMember` service to centralize the invariant (existence of both refs, idempotency).
3. **Wildcard partial-key delete.** `loadDteFromDom.groovy:153` calls `delete#mchile.dte.DteEnvioFiscalTaxDocument` with `envioId:"*"`, deleting the document's membership across ALL envios rather than a single envio — a latent multi-envio data-loss risk that a canonical writer would forbid.
4. **Membership-validation is inline.** The "may a RespuestaDTE acknowledge this DTE?" rule lives as an inline `validFiscalTaxDocumentIdList` list-build + `in` check spanning `DteEnvioProcessingServices.xml:193-196` (build) and `:358` (check), with `validFiscalTaxDocumentIdList == null` treated as "allow all" — easy to bypass by passing null.

**Remediation**: Add a `get#FiscalTaxDocumentListByEnvio` finder (returns the member id list) and an `associate#DteEnvioMember` writer (validates both refs exist, idempotent upsert); route the 5 envelope generators + `store#` callers through it; scope the `loadDteFromDom.groovy:153` delete to a concrete `envioId`; and centralize the `validFiscalTaxDocumentIdList` membership check behind the finder. Then add `DteEnvioFiscalDocumentMembershipContractTests` and flip status draft→enforced.


---

### dte-envio-retry-bookkeeping — _medium_

## Gap: dte-envio-retry-bookkeeping (CONFIRMED — new shared domain invariant)

`DteEnvio.attemptCount` / `lastAttempt` (`entity/DteEntities.xml:497-498`: `lastAttempt` date-time nullable, `attemptCount` number-integer not-null default 0) are a shared retry counter written by every send/check/process path and read back by their own backoff filters and failure-escalation thresholds, plus the failed-envio reporter. This is **distinct from `dte-envio-status` [ENFORCED]**: that contract owns the *resulting* status values/state machine; this concept owns the *counter mechanism* that produces those `Ftde-Failed*` transitions. >=1 writer AND >=1 reader confirmed; not a close variant of any of the 13 existing contracts.

### Writers (all increment inline; no canonical writer)
- `service/mchile/sii/dte/DteCommServices.xml:218-219` — `attemptCount = (attemptCount?:0)+1`, `lastAttempt = nowTimestamp` (send#PendingEnvioDteReceiver)
- `service/mchile/sii/dte/DteCommServices.xml:572` and `:589-590` — same idiom in check#EnviosEnviadosSii
- `service/mchile/sii/dte/DteEnvioProcessingServices.xml:67,78,81` — `newAttemptCount = (attemptCount?:0)+1` then `update#mchile.dte.DteEnvio`
- `service/mchile/sii/dte/groovy/enviaSiiEnvioDte.groovy:111,117,131` and `enviaSiiEnvioBoleta.groovy:110,115,128` — same idiom in the SII-send groovy writers

### Readers (hand-rolled backoff/escalation econditions)
- `DteCommServices.xml:46,53` — `lastAttempt <= now - secondsBeforeRetry*1000` (default `3*60*60`), `or-null="true"`; `:209` escalates `attemptCount >= maxFail` → `Ftde-Failed`
- `DteCommServices.xml:546` — `lastAttempt < now - minSecondsBetweenAttempts*1000` (default 1800); `:591` escalates `attemptCount >= maxAttempts` → `Ftde-FailedAtReceiver`
- `DteEnvioProcessingServices.xml:43,53,80` — `minutesBeforeRetry=120`; escalates `newAttemptCount >= maxAttemptThreshold(3)` → `Ftde-ProcessFailed`
- `DteEnvioServices.xml:701-710` — check#FailedDteEnvios reads `attemptCount >= maxAttemptThreshold` and `lastAttempt <= threeDaysAgo` to detect stuck envios

### Drift evidence (why a contract is warranted)
1. **Opposite comparison operator across writers**: escalation guard is `attemptCount >= maxFail` (`DteCommServices.xml:209`) but `attemptCount <= maxFail` in the groovy writers (`enviaSiiEnvioDte.groovy:127`, `enviaSiiEnvioBoleta.groovy:124`) — an off-by-one disagreement on the failure boundary.
2. **Inconsistent, hardcoded backoff windows**: `3h` (DteCommServices:24), `120min` (DteEnvioProcessingServices:43), `1800s` (DteCommServices:532), `3 days` (DteEnvioServices:689) — four magic windows for the same counter.
3. **Escalation target varies by path with no single owner**: `Ftde-Failed` / `Ftde-ProcessFailed` / `Ftde-FailedAtReceiver` chosen inline per branch.
4. **Increment idiom `(attemptCount?:0)+1` duplicated in 6+ locations** with no canonical writer, and lastAttempt+attemptCount are paired by convention only (no guard preventing one without the other).

### Remediation
Introduce a canonical writer (`bump#EnvioAttempt`) that performs the atomic increment + timestamp + threshold-based escalation in one place, and a canonical `find#RetryableEnvios` finder that encapsulates the backoff predicate; route the four call sites through them. Standardize the comparison operator (`>=`) and surface the backoff window / threshold as named parameters rather than per-service magic numbers. Add `DteEnvioRetryBookkeepingContractTests` and wire into `validateContracts`.

---

### sii-reception-estado-codes — _medium_

### sii-reception-estado-codes (NEW domain-invariant) — CONFIRMED

**Shared fact (>=1 writer AND >=1 reader): yes.**
- Writer of the reception verdict: `service/mchile/sii/dte/groovy/loadDteFromDom.groovy:336,347,361` authors `estadoRecepDte` = 2 / 1 / 0 plus `recepDteGlosa` (and the 0/1/2 fallbacks at :82,250,256,261,266,285).
- Readers/translators of SII codes:
  - `service/mchile/sii/dte/DteCommServices.xml:666-718` — document ESTADO (DOK/DNK/FAU/FNA/FAN/EMP/TMD/TMC/MMD/MMC/AND/ANC) -> `Ftd-SentAuth*` (sentAuthStatusId), with the unknown-code guard `return error` at :716-717.
  - `service/mchile/sii/dte/DteCommServices.xml:867-924` — envio ESTADO: in-process set `{PDR,PRD,FOK,CRT,SOK}` (:867), `EPR` -> `Ftde-Processed` (:870-872), `{RSC,RFR,RCT}` -> `Ftde-ProcessRejected*` (:914-918), unknown -> logged "Estado no reconocido" (:938-939).
  - `service/mchile/sii/dte/groovy/processEnvioDte.groovy:181-182` — `estadoRecepDte==2/==1` drive `rejectionCount`/`discrepancyCount`; `:202-203,230` — `estadoGlosaMap` keys `{0,1,2,3,90,91,99}` produce `RecepEnvGlosa`.
  - `service/mchile/sii/dte/DteLoadServices.xml:242-268` — `estadoRecepDte` 0/2/1 -> import counters, with "estadoRecepDte no reconocido" guard at :249,268.

**Not a duplicate of the 13 existing contracts.** Contracts 4 (`dte-envio-status`), 5 (`dte-sent-auth-status`), 6 (`dte-sent-rec-status`) define the *Moqui-side target* state machines. This concept is the upstream *SII wire-code alphabet* and the translation map that feeds those state machines — a distinct shared fact (the source vocabulary + glue), not the target values.

**Drift evidence (why it needs a contract):**
1. The estado->status and estado->glosa maps are inline literals duplicated/scattered with no single source of truth: `DteCommServices.xml` (two separate if/else ladders, :666-718 and :867-924) and `processEnvioDte.groovy` (`estadoGlosaMap` :202-203). `grep` for any `get#SiiEstado*`/`map#SiiEstado*` finder returns nothing — no canonical read exists.
2. Inconsistent unknown-code handling: the document path hard-`return error`s on an unknown ESTADO (:716-717) and the import path `addError`s (DteLoadServices.xml:249,268), but the envio path only `logger.info("Estado no reconocido")` (:938-939) and silently falls through — a divergence that can let an unrecognized envio code pass unflagged.
3. `recepDteGlosa` is truncated inconsistently: `substring(0, 256)` after a `length() > 255` check at loadDteFromDom.groovy:340 vs `length() > 256` at :350 — an off-by-one in the same glosa field, evidence the vocabulary has no shared definition.

**Remediation:** promote the scattered maps to one canonical finder service (`get#SiiEstadoMapping`, marked PROPOSED) returning `{targetStatusId, glosa, isInProcess, isUnknown}`; refactor the three call sites to consume it; standardize unknown-code handling to error in all paths (including the envio path); and add `SiiReceptionEstadoCodesContractTests` to lock the four invariants. Until then, status stays `draft`.

---

### dte-item-type-extensions — _medium_

### dte-item-type-extensions — DTE line-type ItemType extensions (domain-invariant)

**Status:** confirmed NEW shared concept (not among the 13 existing contracts). Distinct from
`invoice-gross-net-mode` and the IVA/exemption concepts: those are document-level/amount facts; this is the
**ItemType enum vocabulary** that composes a DTE detail line.

**Shared (≥1 writer AND ≥1 reader) — verified:**
- Writers (seed/migration reference data):
  - `data/ACADteData.xml:77-80` seeds `ItemDteRoundingAdjust`, `ItemDetailedDescription`, `ItemLiquidacionDocumentDetail`, `ItemVatRetention` (all `enumTypeId="ItemType"`).
  - `data/AABAdministrative.xml:128-179` seeds the `ItemTCChlDte*` family (`enumTypeId="ItemType"`, `parentEnumId="ItemTCChlDte"`, `enumCode` = SII Otros-Impuestos code, e.g. 14,15,17…52).
  - `data/migrate/MoquiChile/V1_2_7-Ftdt46Retention-001.xml` (migration touching `ItemVatRetention`).
- Readers:
  - `service/mchile/sii/dte/DteLoadServices.xml:594` creates `ItemDetailedDescription`; `:656,660,742` create `ItemDteRoundingAdjust`; `:667-670` resolves inbound `impuestoCode` via `parentEnumId='ItemTCChlDte'` + `enumCode` then `:675` creates the line with the resolved `enumId`.
  - `service/mchile/sii/dte/DteGenerationServices.xml:309,323` filter by `ItemVatRetention`; `:1240,1433` exclude `ItemDetailedDescription`; `:1257,1348,1362,1364,1373,1499,1519,1521` branch sub-items by `ItemVatRetention/ItemDetailedDescription/ItemDteRoundingAdjust/ItemLiquidacionDocumentDetail` onto distinct DTE fields.
  - `service/mchile/sii/dte/DteInternalServices.xml:552,556,580,603,615,621,631` create/query `ItemDteRoundingAdjust` for both InvoiceItem and OrderItem.

**Drift evidence (why a contract is warranted):**
- The inbound SII code → enumId mapping is **hand-rolled inline** at `DteLoadServices.xml:667-670` (raw `parentEnumId='ItemTCChlDte'` + `enumCode` econdition), with no shared finder — any future reader must re-derive the same lookup, risking divergence.
- Marker enumIds are **hard-coded as string literals** scattered across three service files (e.g. `'ItemDteRoundingAdjust'`, `'ItemLiquidacionDocumentDetail'`); there is no single canonical definition and no test asserting the seed/migration actually creates them, so a typo or a dropped seed row would surface only as a runtime DTE composition failure.

**Remediation:** introduce `get#DteItemTypeByCode` (finder over `parentEnumId='ItemTCChlDte'` returning the unique `enumId`/`enumCode`) and route `DteLoadServices` through it; add `DteItemTypeExtensionsContractTests` asserting the four marker enums and the full tax family are seeded with non-null unique `enumCode`. Promote draft → enforced once the finder + Spock class land and `validateContracts` passes.

---

### dte-content-storage-base-url — _medium_

## dte-content-storage-base-url (NEW — payload / storage-location config)

**Verdict:** CONFIRMED as a genuinely shared, NEW concept. ≥1 writer (seeded PartySettingType `moit.dte.DocumentStorageBaseUrl` + the `get#DocumentStorageBaseUrl` resolver) and many readers; not covered by any of the 13 existing contracts (all status / identity / folio / tenant-scope concepts — none addresses where artifacts are stored).

**Shared fact:** the base URL (`dbresource://…` / `aws3://{bucket}…`) where a party's DTE artifacts (dte/crc/envio/libro/caf) live, resolved per-party via the finder.

**Drift / evidence:**
- Writer (config definition): `data/ACADteData.xml:65` — `PartySettingType moit.dte.DocumentStorageBaseUrl` (fallback to `MOIT_DTE_BUCKET_LOCATION` env or `dbresource://moit/erp/dte`).
- Canonical read (finder): `service/mchile/sii/dte/DteInternalServices.xml:733` `get#DocumentStorageBaseUrl`.
- **Candidate over-claim corrected:** the MoquiChile BASE `get#DocumentStorageBaseUrl` (`DteInternalServices.xml:767-772`) does NOT read the PartySetting and does NOT walk `PrtOrgRollup` — it returns only `System.getenv('MOIT_DTE_BUCKET_LOCATION') ?: 'dbresource://moit/erp/dte'`. The service `<description>` (lines 738-742) states the PartySetting-hierarchy / tenant-prefix resolution is added by a **downstream override** (moit-utils/moit-dte). The PrtOrgRollup-walking pattern it would mirror is `resolve#InheritedPartySetting` (`DteInternalServices.xml:262-303`). The contract therefore marks that override resolver as the real canonical writer of the resolved value with `# PROPOSED`.
- Readers (≥11, all bypass-risk if they ever inline the env/PartySetting/default): `DteLoadServices.xml:342,428,468`, `DteInternalServices.xml:810` (`get#DteStoragePath`), `:849` (`get#DateBasedStoragePath`), `DteFolioServices.xml:390,774`, `processEnvioDte.groovy:251`, `generaFactura.groovy:51`, `generaBoleta.groovy:34`, `generaLibroGuia.groovy:22`, `generaLibroCV.groovy:22`, `generaRCOF.groovy:17`, `generaEnvioAceptacionComercial.groovy:50`, `DteWarmUpServices.xml:257`.
- **Latent risk:** the default fallback `dbresource://moit/erp/dte` is hard-coded twice (the PartySettingType description string AND the base service action at `DteInternalServices.xml:771`). If one changes without the other, configured and fallback paths silently diverge — exactly the single-source-of-truth violation this contract guards.

**Remediation:**
1. Add `.agent-os/contracts/dte-content-storage-base-url.yml` (draft) + register in the contracts index.
2. Reconcile the `# PROPOSED` canonical writer: confirm the override location for `get#DocumentStorageBaseUrl` (PartySetting + PrtOrgRollup + tenant prefix) and list it as the authoritative resolver before promoting to `enforced`.
3. Author `DteContentStorageBaseUrlContractTests` covering: PartySetting-wins-over-env-over-default resolution, PrtOrgRollup inheritance for a child org, and a structural assertion that content I/O routes through the finder (no inline env/PartySetting/default reads).
4. De-duplicate the `dbresource://moit/erp/dte` default to one source referenced by both the seed description and the base action.

---

### dte-import-owner-selection-setting — _medium_

## dte-import-owner-selection-setting (domain-invariant) — CONFIRMED, with implementation drift

**Shared?** Yes. Writer: seed rows in `data/AAAInstallData.xml:58-59` define `DteLoadUseReceiverAsOwner` / `DteLoadUseIssuerAsOwner` (PartySettingType, default `N`). Reader: `service/mchile/sii/dte/DteEnvioProcessingServices.xml:639,643` (`get#PartySettingValue`) inside `get#PartyIdProcessingDetailForEnvio`, which feeds `organizationPartyIdAsOwnerWhenCreating` consumed by `process#DteSinEnvio` (line 598) on the DTE-import path.

**Not a duplicate.** Distinct from `entity-filter-dte-tenant-scope` (contract #8): the EntityFilters at `AAAInstallData.xml:50-55` filter row *visibility* by issuer/receiver org; this concept *assigns* `ownerPartyId` at import time. None of the other 12 contracts cover import owner-selection.

### Drift / bug evidence (severity: medium)

1. **`DteLoadUseIssuerAsOwner` is seeded but never read.** `grep` across the component finds the setting key only at the two reader sites — both read `DteLoadUseReceiverAsOwner`, never `DteLoadUseIssuerAsOwner` (`data/AAAInstallData.xml:59` is dead seed data).
2. **Issuer branch reads the wrong key.** `DteEnvioProcessingServices.xml:639` reads `partySettingTypeId:'DteLoadUseReceiverAsOwner'` against `partyId:issuerPartyId` and stores `setIssuerOwnerPartyId` (line 640) — almost certainly a copy-paste bug; the issuer branch should read `DteLoadUseIssuerAsOwner`.
3. **`setIssuerOwnerPartyId` is computed but never consumed.** The decision logic at lines 646-653 uses only `setReceiverOwnerPartyId` and `issuerInternalRole`; `setIssuerOwnerPartyId` (line 640) is never referenced again — dead computation. Net effect: the issuer-as-owner flag has no behavioral effect; only the receiver flag (line 643) is live.

### Remediation
- Decide intent: either (a) implement `DteLoadUseIssuerAsOwner` (line 639 should read the issuer key; wire `setIssuerOwnerPartyId` into the lines 646-653 branch), or (b) drop the unused `DteLoadUseIssuerAsOwner` seed row (`AAAInstallData.xml:59`) and the dead lines 638-640.
- Centralize the read behind the canonical finder `get#PartyIdProcessingDetailForEnvio` (already the case) and add the `*ContractTests` Spock class asserting the Y/N value constraint, mutual-exclusivity error, top-ancestor resolution, and the issuer-flag behavior (the test will currently fail, surfacing the bug).

---

### caf-auto-request-config — _medium_

## caf-auto-request-config (domain-invariant) — CONFIRMED, severity: medium

**Concept**: Per-`(partyId, fiscalTaxDocumentTypeEnumId)` automatic CAF (folio) replenishment policy on `mchile.dte.CafAutoRequest` (`minimumThreshold` / `fetchQuantity` / `minimumHoursBetweenFetches` / `lastAutoFetchDate` / `isActive`) plus its `mchile.dte.CafAutoRequestLog` audit trail.

**Shared (≥1 writer AND ≥1 reader) — verified:**
- Writers: `create#/update#/delete#CafAutoRequestConfig` wrap `create/update/delete#mchile.dte.CafAutoRequest` (`service/mchile/sii/dte/DteCafAutoRequestServices.xml:342,361,376`); `process#CafAutoRequest` advances `lastAutoFetchDate` (`...:290-291`) and creates/updates `CafAutoRequestLog` (`...:276-278,303-318`).
- Readers: scanner `run#CafAutoRequest` reads active configs and enforces the policy — `isActive='Y'` scan (`...:133-139`), rate limit vs `lastAutoFetchDate`/`minimumHoursBetweenFetches` (`...:161-171`), threshold trigger `currentAvailable < threshold` (`...:200`). Screen `screen/MChileAdmin/DTEAdmin/CafAutoRequest.xml` lists configs (`:120-122`) and the log (`:21-23`).

**Not a duplicate**: `caf-available-folio-read` is the *computed folio-remaining* read on the `CafDetail` view that this policy *consumes* (via `check#FolioAvailability`); this contract is the replenishment threshold/rate-limit policy + audit log — a distinct fact. No other existing contract covers `CafAutoRequest`/`CafAutoRequestLog`.

**Drift evidence:**
1. No canonical read. Both the scanner (`DteCafAutoRequestServices.xml:133-139`) and the screen (`CafAutoRequest.xml:120-122`) hand-roll `entity-find entity-name="mchile.dte.CafAutoRequest"`. There is no `get#CafAutoRequestConfig` finder or view-entity — readers duplicate field selection / `isActive='Y'` filtering inline.
2. Rate-limit + threshold decision logic lives only inside `run#CafAutoRequest` actions (`:161-171`, `:200`) with no test pinning it; a regression (e.g. flipping `<` to `<=`, or dropping the null-`lastAutoFetchDate` branch) would silently change replenishment behavior.
3. No `*ContractTests` Spock class and no `validateContracts` entry exist for this concept (`.agent-os/contracts/` has no `caf-auto-request-config.yml`).
4. Audit-log integrity is unguarded: `process#CafAutoRequest` is the sole intended `CafAutoRequestLog` writer, but nothing prevents the screen or other code from writing log rows.

**Remediation:**
- Add this `caf-auto-request-config.yml` (status: draft) to `.agent-os/contracts/` and register it in `index.md` / `gap-report.md`.
- Introduce the `# PROPOSED` canonical finder `get#CafAutoRequestConfig` (or a small view-entity) and route the screen form-list + the scanner's active-config selection through it so the `isActive='Y'` predicate has a single home.
- Add `CafAutoRequestConfigContractTests` covering: only-active-configs-scanned, rate-limit window, threshold trigger boundary, and one-log-per-attempt + `lastAutoFetchDate` advance on success; wire into `validateContracts`.

Severity **medium**: real reader/writer duplication and untested money-adjacent (folio supply) decision logic, but contained to one admin feature with no current production-bug evidence.

---

### caf-folio-rollup-owner-rebind — _medium_

## caf-folio-rollup-owner-rebind (NEW — confirmed shared domain invariant)

**Severity: medium**

**Concept**: A CAF registered to an ancestor (tenant) party supplies folios to a PrtOrgRollup descendant sharing its RUT. `get#Folio` rebinds the pre-seeded placeholder `FiscalTaxDocument.issuerPartyId` from the CAF owner to the requesting party at issuance; `delete#Dte` reverses the rebind on revert-to-NotIssued. This is distinct from `caf-available-folio-read` (folio depletion counting via `lastFolioUsed`/`availableFolios`); it concerns *cross-party folio ownership* and *placeholder issuer (re)binding*, which that contract does not cover.

**Shared-fact proof**:
- Writers: `service/mchile/sii/dte/DteFolioServices.xml:204-217` (build `folioOwnerCandidateList` by walking `PrtOrgRollup` ancestors → `cafOwnerPartyId`), `:263-267` (rebind placeholder `issuerPartyId` → requesting party); `service/mchile/sii/dte/DteGenerationServices.xml:1130-1143` (reverse rebind back to CAF owner).
- Readers: `service/mchile/sii/dte/groovy/generaFactura.groovy:1452` and `service/mchile/sii/dte/groovy/generaBoleta.groovy:561` consume the `cafOwnerPartyId` out-param (`cafOwnerForLoad = folioResult?.cafOwnerPartyId ?: issuerPartyId`) to set `organizationPartyIdAsOwnerWhenCreating` for `load#DteFromDom`.

**Drift evidence**:
1. **Asymmetric rebind/revert lookups** — the rebind (DteFolioServices.xml:222-267) selects the placeholder by walking the `PrtOrgRollup` candidate-list and matching `Caf.issuerPartyId`, whereas the revert (DteGenerationServices.xml:1134-1143) re-derives the CAF owner by a *different* query keyed on `[desde,hasta]` range + `rut == dteEv.issuerPartyIdValue`. The two sides resolve "the CAF owner" via independent code paths with no shared canonical read, so they can desynchronize (e.g., overlapping/duplicate CAF ranges, or a RUT shared across more than one ancestor) and silently strand a placeholder under the wrong `issuerPartyId`.
2. **Hand-rolled rollup walk** — the ancestor-chain walk (DteFolioServices.xml:206-217, raw Groovy `while` loop over `PartyRelationship`) is not exposed as a reusable finder; any future caller needing "the CAF owner for a party" must either call `get#Folio` (which has side effects) or re-implement the walk, inviting divergence.
3. **No test pins the invariant** — `src/test/groovy/DTE/DteFolioParentChildScopingTests.groovy` exercises parent/child folio scoping but no `*ContractTests` asserts the rebind→revert round-trip symmetry.

**Remediation**:
- Extract a side-effect-free canonical read (e.g. `get#CafOwnerForParty` PROPOSED) that both `get#Folio` and `delete#Dte` use to resolve `cafOwnerPartyId`, eliminating the two divergent lookups.
- Add `CafFolioRollupOwnerRebindContractTests` covering: rollup-owner resolution, rebind to requester, delete revert to owner, and rebind/revert round-trip symmetry.
- Promote draft → documented → enforced via `validateContracts` once the canonical read exists.

---

### caf-folio-reservation-key — _medium_

### caf-folio-reservation-key (domain-invariant) — CONFIRMED, draft

**Concept**: SII folios are pre-reserved as placeholder `FiscalTaxDocument` rows whose PK is the constructed string `"${tipoDte}-${rutNoDv}-${folio}"`, carrying the issuer identity-tuple (`issuerPartyIdTypeEnumId=PtidNationalTaxId`, `issuerPartyIdValue=rut`, `fiscalTaxDocumentNumber=folio`). This is a distinct structural fact from `caf-available-folio-read` (which reads remaining counts via CafDetail/`lastFolioUsed`) and from `fiscal-tax-document-issued-status` (the statusId lifecycle). Neither existing contract pins the **id-construction key** or the **placeholder-reservation identity-tuple**.

**Shared (>=1 writer AND >=1 reader)** — verified against disk:
- **Writer**: `mchile.sii.dte.DteFolioServices.load#CafInternal` pre-creates one placeholder per folio:
  - `service/mchile/sii/dte/DteFolioServices.xml:116` — `fiscalTaxDocumentId = "$tipoDte-$rutNoDv-$folio".toString()`
  - `service/mchile/sii/dte/DteFolioServices.xml:118-119` — idempotent: `if (existingFtd) continue` (skip-if-id-exists)
  - `service/mchile/sii/dte/DteFolioServices.xml:124-125` — sets `issuerPartyIdTypeEnumId:'PtidNationalTaxId'`, `issuerPartyIdValue:rut`, `fiscalTaxDocumentNumber:folio`
- **Readers / consumers**:
  - `service/mchile/sii/dte/DteFolioServices.xml:239-250` — `get#Folio` consumes the lowest `Ftd-NotIssued` placeholder in the active CAF range
  - `service/mchile/sii/dte/DteFolioServices.xml:330-336` / `:356-362` — `block#Folio` / `unblock#Folio` match by `(issuerPartyId, issuerPartyIdValue, fiscalTaxDocumentTypeEnumId, fiscalTaxDocumentNumber)`
  - `service/mchile/sii/dte/groovy/generaFactura.groovy:1364` — re-finds the row by `(fiscalTaxDocumentTypeEnumId, fiscalTaxDocumentNumber, issuerPartyId)`
  - `service/mchile/sii/dte/DteGenerationServices.xml:1034-1046` — `delete#Dte` reads by `fiscalTaxDocumentId`
- **Structural backing**: unique index `FiscalTaxDocumentIssuerNumber` on `(issuerPartyIdValue, fiscalTaxDocumentTypeEnumId, fiscalTaxDocumentNumber)` at `entity/DteEntities.xml:73-77`.

**Drift evidence**:
- `service/mchile/test/TestCertificateServices.xml:258` — `from="'33-' + rutSinDv + '-' + docNum"` independently reconstructs the id string with a **hard-coded `33`** doc-type prefix instead of deriving it from the type enum. This is a second, divergent copy of the id-construction rule (the writer uses `tipoDte`, the test hardcodes `33`) — exactly the duplication a contract should pin.
- Multiple readers (`block#`/`unblock#Folio`, `generaFactura.groovy`) hand-roll the identity-tuple econditions rather than going through one canonical finder; the id-string format lives only in the writer's inline Groovy with no shared builder.

**Note on cited evidence**: the candidate cited `DteEntities.xml:73-77` — the real file is `entity/DteEntities.xml` (line numbers match exactly); the service citations all verified against disk.

**Remediation**: Introduce a canonical folio-placeholder finder in `DteFolioServices.xml` that (1) builds the `"${enumCode}-${rutNoDv}-${folio}"` id from the type enum (never a hard-coded `33`) and (2) selects by the identity-tuple, then route `block#`/`unblock#Folio`, `generaFactura.groovy`, and test fixtures through it. Add `CafFolioReservationKeyContractTests` asserting the four invariants (id-construction, load idempotency, lowest-NotIssued consumption, identity-tuple uniqueness) and wire `validateContracts`.

---

### caf-crypto-identity-payload — _medium_

## caf-crypto-identity-payload (NEW payload contract) — CONFIRMED

**Concept**: The SII CAF authorization crypto/identity payload — `cafFragment` (verbatim `<CAF>` XML node), `privateKey` (RSASK/DSASK), `keyType` (RSA/DSA), `rut`/`razonSocial` — parsed from the CAF file and threaded into every DTE's TED/timbre at issuance. This is the *signing-key + CAF-fragment* payload, distinct from `caf-available-folio-read` (which governs consumable folio ranges `desde..hasta`/`lastFolioUsed`). Not covered by any of the 13 existing contracts.

**Shared (>=1 writer AND >=1 reader) — verified against disk:**
- **Writer / producer**: `service/mchile/sii/dte/DteFolioServices.xml:67-75` parses `RSASK`/`DSASK` → `privateKey`, `RSAPUBK`/`DSAPUBK` → `publicKey`, sets `keyType` 'RSA'/'DSA'; `:76-83` builds `cafFragment` from `autorizacion.CAF[0]`; `:91-100` reads `RE` → `rutCaf` and cross-checks vs `get#RutForParty`; `:102-105` persists all of it via `create#mchile.dte.Caf`.
- **Entity**: `entity/DteEntities.xml:334-350` — `mchile.dte.Caf` with `cafFragment` (text-long), `keyType` (text-short), `publicKey` (text-long), `privateKey` (text-long, `encrypt="true"`), `rut`, `razonSocial`. `privateKey`/`cafData` are encrypted at rest.
- **Reader / finder**: `service/mchile/sii/dte/DteFolioServices.xml:251-254` sets `cafFragment`/`privateKey`/`keyType`/`rut` from the chosen `cafEntry`; out-params at `:183-191` expose `cafFragment`, `keyType`, `privateKey` (+`folio`, `cafOwnerPartyId`).
- **Consumers**: `generaFactura.groovy:386` calls `get#Folio`; `:646` embeds `folioResult.cafFragment` into `<DD>` via `yieldUnescaped`; `:1292/1305/1318` sign `datosTed` with `MoquiDTEUtils.firmaTimbre(datosTed, folioResult.privateKey)`. Mirror path in `generaBoleta.groovy:162` (call), `:316` (cafFragment into datosTed), `:461` (firmaTimbre with privateKey).

**Drift evidence:**
1. **No canonical-read enforcement / no contract**: the payload is shared implicitly. There is no contract, no `*ContractTests` class, and no `validateContracts` coverage for it.
2. **Candidate over-states the `get#Folio` surface**: the candidate says `get#Folio` *returns* `rut`/`razonSocial`. Verified at `DteFolioServices.xml:183-191` — the public `get#Folio` out-parameters declare only `cafFragment`, `keyType`, `privateKey`, `folio`, `cafOwnerPartyId`. `rut`/`razonSocial` are set into local context at `:254-255` but are NOT exposed as out-parameters, so consumers cannot read them through the canonical finder. This is real drift between the entity payload, the internal helper, and the published service interface.
3. **Test-only fake payloads bypass the contract**: `generaFactura.groovy:371-385` and `generaBoleta.groovy:147-161` hand-build a `folioResult` map (preview/`previsualizacion` branch) with hard-coded `cafFragment`/`privateKey`. Any shape drift in the real payload would not be caught by these literals — a contract test pinning the shape is warranted.

**Remediation:**
- Author `caf-crypto-identity-payload.yml` (draft above), promote to `documented`, then add `CafCryptoIdentityPayloadContractTests` asserting (a) load persists `cafFragment`/`privateKey`/`keyType`/`rut` with correct RSA/DSA branch, (b) `get#Folio` returns the crypto payload for the consumed folio, (c) the TED embeds `cafFragment` and signs with `privateKey`.
- Decide whether `rut`/`razonSocial` should be added as `get#Folio` out-parameters (to make the finder the single canonical read) or formally documented as not part of the published payload; reconcile the candidate description accordingly.
- Wire into `validateContracts` and flip to `enforced` once the canonical read covers all consumers.

**Severity rationale**: medium. The payload is correctly produced and consumed today (issuance works), and `privateKey` is encrypted at rest, so there is no active data-loss/security regression — but it is an unenforced shared crypto payload with a published-interface drift (`rut`/`razonSocial` not exposed) and only literal test coverage, so future shape changes are unguarded.

---

### caf-validity-6month-window — _medium_

## caf-validity-6month-window (CAF 6-month time-validity invariant)

**Status:** draft (new) — **Severity:** medium

**Concept:** A SII CAF (`mchile.dte.Caf`) is usable for exactly 6 months from `fechaAutorizacion`. Beyond that window `get#Folio` must skip and deactivate it. This is a genuinely SHARED fact (≥1 writer `deactivate#Caf`, ≥3 readers) and is NOT covered by `caf-available-folio-read` (which computes the *count* of consumable folios, `desde..hasta`/`lastFolioUsed`). This is the orthogonal *time-based* validity invariant.

### Drift evidence — the same 6-month window is computed FOUR times with THREE incompatible formulas

1. **Canonical-ish:** `DteFolioServices.get#MaximaFechaAutorizacion` — `service/mchile/sii/dte/DteFolioServices.xml:134-150` → `today@00:00 - 6 calendar months + 1 day`. Inverse: `get#FechaMaximaValidez` (`:152-172`) → `fechaAutorizacion + 6 months - 1 day`.
2. **Reader (correct):** `get#Folio` consumes it — `DteFolioServices.xml:220` (call) and `:233` (`cafEntry.fechaAutorizacion.before(maximaFechaAutorizacion)` → `deactivate#Caf` at `:235`).
3. **Drift A (180-day approximation):** `DteCafAutoRequestServices.check#FolioAvailability` — `service/mchile/sii/dte/DteCafAutoRequestServices.xml:31-35` computes `sixMonthsMs = 6*30*24*60*60*1000` (a flat **180 days**, NOT calendar months, and **no +1 day**), used at `:52` and `:60` to set `hasExpiredCafs`. Months ≠ 180 days, so a CAF near the boundary is classified differently here than by `get#Folio`.
4. **Drift B (inline calendar math, no +1 day):** `screen/MChileAdmin/DTEAdmin/FindCAF.xml:24-28` sets `mesesDuracionCaf=6` and computes `maxFechaAutorizacion = today - 6 months` (the list filter floor, **missing the +1 day**), and per-row `fechaExpiracion = fechaAutorizacion + 6 months` (`:80-83`) — again no canonical service call.

Net effect: three different boundary dates for the same invariant, so a CAF authorized near the edge can be "valid for issuance" (`get#Folio`) while shown/counted as expired by the screen or the availability service, or vice-versa.

### Remediation
- Make `get#MaximaFechaAutorizacion` / `get#FechaMaximaValidez` the single source of truth.
- `DteCafAutoRequestServices.check#FolioAvailability`: replace the `6*30*…ms` math (`:31-35`) with a call to `get#MaximaFechaAutorizacion`; compare `fechaAutorizacion.before(maximaFechaAutorizacion)`.
- `FindCAF.xml`: replace the inline `maxFechaAutorizacion` (`:24-28`) with `get#MaximaFechaAutorizacion`, and the per-row `fechaExpiracion` (`:80-83`) with `get#FechaMaximaValidez` so the displayed expiry and the filter floor match issuance behavior.
- Add `CafValidity6MonthWindowContractTests` pinning the boundary (calendar-month + 1 day) and the get#Folio skip-and-deactivate behavior; wire into `validateContracts`. All three invariant tests are currently PROPOSED (no coverage exists).

---

### invoice-status-dte-lifecycle — _medium_

### invoice-status-dte-lifecycle (domain-invariant) — CONFIRMED, severity: medium

**Shared concept (>=1 writer AND >=1 reader):**
- Writers: `generate#DteFromInvoice` applies `invoiceToStatusId` (`service/mchile/sii/dte/DteGenerationServices.xml:243-245`); the gate `get#InvoiceIssuingInfo` computes it (`:625-668`); `delete#Dte` reverts to `InvoiceInProcess`/`InvoiceReceived` (`:1110-1117`); import sets `InvoiceRequiresManualIntervention` (`service/mchile/sii/dte/DteLoadServices.xml:687,757`) and `InvoiceFinalized` (`:412`); `loadDteFromDom.groovy:342` sets `InvoiceCancelled`; `generaEnvioAceptacionComercial.groovy:44` sets `InvoiceApproved`. Seed: `data/ACADteData.xml:82` (`InvoiceRequiresManualIntervention` StatusItem, seq 66).
- Readers: `get#InvoiceIssuingInfo` `validStatusIdList` gate (`:622-677`); billable-selection screens `Facturacion.xml:50-54`, `Boletas/Boletas.xml:61-69`, `LoadDte.xml:36-38`.

**Distinct from existing 13:** This is the `Invoice.statusId` issuance lifecycle, not `invoice-gross-net-mode` (`montosBrutos`), not `fiscal-tax-document-issued-status` (`FiscalTaxDocument.statusId`), not `dte-envio-status`.

**Drift evidence (no canonical read; each consumer hand-rolls a different list):**
- `service/mchile/sii/dte/DteGenerationServices.xml:625` — generation gate sales list = `InvoiceInProcess,InvoiceFinalized,InvoiceSent,InvoiceSent,InvoiceAcked,InvoicePmtRecvd,InvoiceWriteOff` (note the **duplicated `InvoiceSent`** copy-paste defect, repeated at `:631,:637`).
- `screen/MChileAdmin/DTEAdmin/Facturacion/Facturacion.xml:53` — billable list = `InvoiceInProcess,InvoicePmtRecvd,PmntConfirmed,PmntReceived,PmntAuthorized,PmntDelivered` (includes Payment statuses NOT in the gate's list → a row shown as billable can still be rejected by the gate).
- `screen/MChileAdmin/DTEAdmin/Boletas/Boletas.xml:62` — only `InvoiceInProcess` (the broader payment-status set is commented out at `:63-69`), diverging again.
- `screen/MChileAdmin/DTEAdmin/LoadDte.xml:38` — `statusId not-equals InvoiceCancelled` (a fourth, unrelated predicate).
- `delete#Dte` revert set (`:1112`) is maintained separately from the generation gate set, so the two can drift.

**Remediation:** Promote `get#InvoiceIssuingInfo` (or extract a small `get#InvoiceBillableStatusList` finder) as the single canonical read for "which invoice statuses are billable for DTE type X / what status does issuance move to", and have the three selection screens + the delete revert consume it instead of inline `statusId` lists. Fix the duplicated `InvoiceSent` entry. Add `InvoiceStatusDteLifecycleContractTests` covering the five invariants above and wire `validateContracts`.

---

### invoice-item-dte-rounding-reconciliation — _medium_

## invoice-item-dte-rounding-reconciliation (payload) — severity: medium

**Verified SHARED, NEW concept.** CLP DTE detail lines must carry an integer `MontoItem = round(qty*price)`, but the system must also preserve the qty/unit-price exactly as received from the SII so a re-emitted DTE round-trips. This is realized by two `InvoiceItem` extension fields plus an `ItemDteRoundingAdjust` child-item carrying the rounding remainder. It is written on import, written by the rounding EECA on OrderItem create/update, and read back during DTE generation and on the mismatch-triage screen — a genuine writer/reader contract not covered by any of the 13 existing contracts (closest is `invoice-gross-net-mode`, which only toggles whether enforcement runs; it does not define the dte-quantity/amount payload nor the rounding-reconciliation invariant).

### Writers (producers)
- `service/mchile/sii/dte/groovy/parseDte.groovy:211,239,299-300,313` — parses XML detail into `detalleMap` with `dteQuantity`/`dteAmount`.
- `service/mchile/sii/dte/DteLoadServices.xml:642` — `create#InvoiceItem ... dteQuantity:detalle.dteQuantity, dteAmount:detalle.dteAmount`; `:653,656,660,742` — creates `ItemDteRoundingAdjust` lines and `:718` re-sets `item.dteQuantity` when collapsing qty to 1.
- `service/mchile/sii/dte/DteInternalServices.xml:566-583` — `enforce#RoundedTotalOrderItem` (EECA target) sets `dteQuantity`/`dteAmount`, collapses qty to 1, creates `ItemDteRoundingAdjust`.
- `service/mchile/sii/dte/DteInternalServices.xml:587-639` — `enforce#RoundedTotalInvoiceItem` deletes+rebuilds `ItemDteRoundingAdjust` for invoice items.
- `entity/Dte.eecas.xml:5-16` — `MoquiChileEnsureRoundedOrderItem` EECA fires `enforce#RoundedTotalOrderItem` on OrderItem create/update (description: "DO NOT REMOVE: ~50% of round-number totals require decimal unit prices with qty=3").
- `data/ACADteData.xml:77` — seeds the `ItemDteRoundingAdjust` ItemType enum.
- `entity/DteEntities.xml:1643-1650` — `InvoiceItem` extension defining `dteQuantity` / `dteAmount`.

### Readers (consumers)
- `service/mchile/sii/dte/DteGenerationServices.xml:1519-1520` — folds `ItemDteRoundingAdjust` child into `orderItem.ajusteDecimal`; `:1478,1538` — suppresses re-rounding when an adjust line is present.
- `screen/MChileAdmin/DTEAdmin/FindDTETerceros.xml:118` — `dteAmount != invoiceTotal` mismatch filter (over view-entity `FiscalTaxDocumentAndInvoice`); `:311,315` — gate import/reprocess actions on `dteAmount == invoiceTotal` (reconciled-only).

### Drift / risk evidence
1. **Two distinct `dteAmount` semantics, same name.** `InvoiceItem.dteAmount` (item unit price, `DteEntities.xml:1647`) vs the `FiscalTaxDocumentAndInvoice.dteAmount` alias (the DTE header total from `DTEATTR.amount`, `prefix="dte"`, `DteEntities.xml:1605`) consumed by `FindDTETerceros.xml:118`. A reader can easily conflate per-line vs header-level amount. The contract must pin which `dteAmount` each consumer means.
2. **Reconciliation rounding logic is duplicated, not centralized.** `enforce#RoundedTotalOrderItem` (`DteInternalServices.xml:566-583`), `enforce#RoundedTotalInvoiceItem` (`:624-637`), and the inline import fix-up in `create#InvoiceFromDte` (`DteLoadServices.xml:652-758`) each independently re-implement "qty*price doesn't round -> collapse qty / emit ItemDteRoundingAdjust". Three copies drift apart silently; only `create#InvoiceFromDte` persists `dteQuantity`/`dteAmount` on every collapse path.
3. **No canonical read for the per-line reconciliation invariant.** Consumers re-derive `qty*amount == MontoItem` ad hoc; there is no shared finder asserting "sum of lines incl. adjust reconciles to total", so a regression surfaces only as a `FindDTETerceros` mismatch row, not a failing gate.

### Remediation
- Promote to a `documented` then `enforced` contract via `/contract-author`; author `InvoiceItemDteRoundingReconciliationContractTests` covering the three invariants above (collapse preserves dte* values; lines+adjust reconcile to total; ItemType seeded).
- Pin the dual `dteAmount` naming in the contract `schema`/`canonical_read` (item-level `InvoiceItem.dteAmount` vs header-level `FiscalTaxDocumentAndInvoice.dteAmount`).
- Add a Spock invariant that any qty-collapse path (import + both enforce services) sets `dteQuantity`/`dteAmount`, to pin the three duplicated implementations to one observable rule.

**Severity: medium** — no current data-loss, but triplicated rounding logic + name-collision on `dteAmount` is a real drift hazard for round-trip correctness; an enforced contract + tests close it.

---

### fiscal-tax-document-term-extension — _medium_

## fiscal-tax-document-term-extension (NEW — domain-invariant)

**Status:** draft · **Severity:** medium

DTE attribute extensions (exchange rate, export/transport/customs aduana fields) are modeled as
`SettlementTerm` rows joined to an `Invoice` via `InvoiceTerm`, then snapshotted onto a DTE as
`FiscalTaxDocumentTerm` (PK `fiscalTaxDocumentId`+`settlementTermId`). The `TermType` enum hierarchy
supplies the SII field/group keys via `Enumeration.enumCode`. This is a genuine shared structure with
multiple writers and readers, not covered by any of the 13 existing contracts.

### Verified evidence
- **Entity + relationship:** `entity/DteEntities.xml:654-660` — `FiscalTaxDocumentTerm` (composite PK, `one` relationship to `mantle.account.invoice.SettlementTerm` titled `TermType`).
- **Seed (TermType / group / Aduana / clausula / via-transporte hierarchy):** `entity/DteEntities.xml:661-1427` — `FiscalTaxDocumentTermTypeGroup` group enums with group-map `enumCode` (`guiaExportacionMap` :663, `transporteMap` :667, `aduanaMap` :675, `totalesOtraMonedaMap` :709, `condicionesComercialesExportacionMap` :712) and `TermType` leaves whose `enumCode` are the SII keys (`tipoCambio` :711, `codigoTraslado` :664, `patente` :668, …).
- **Writer A (exchange rate):** `service/mchile/InvoiceServices.xml:53` creates `SettlementTerm` with `termTypeEnumId='FtddttomTipoCambio'`; `:57` links it via `InvoiceTerm`.
- **Writer B (snapshot):** `service/mchile/sii/dte/DteGenerationServices.xml:464` creates `FiscalTaxDocumentTerm` per gathered `SettlementTerm`.
- **Reader / transform:** `DteGenerationServices.xml:425-457` reads `InvoiceTerm` → `SettlementTerm`, groups by `FiscalTaxDocumentTermTypeGroup`, sets `ec.context[termGroup.enumCode]` and `settlementGroupMap[termType.enumCode]`.
- **Reader (SII XML emit & import):** `groovy/generaFactura.groovy:217-222,737-740` consumes `totalesOtraMonedaMap.tipoCambio` / `guiaExportacionMap.codigoTraslado`; `groovy/parseDte.groovy:167-174` reconstructs the same maps on inbound import.

### Drift observed
- **No canonical read.** The InvoiceTerm→SettlementTerm→Enumeration grouping loop is inlined in
  `DteGenerationServices.xml:425-457`. The same SII map keys are then re-derived as **string literals**
  in `generaFactura.groovy` (`totalesOtraMonedaMap.tipoCambio`, `codigoTraslado`, …) and in
  `parseDte.groovy`, so the seed `enumCode` and the groovy literals can silently diverge with no gate.
- **Two independent writers** (`InvoiceServices.create#EntireOrderPartInvoice` and the snapshot in
  `generate#DteFromInvoice`) create `SettlementTerm`/`FiscalTaxDocumentTerm` with no shared validation
  that `termTypeEnumId` is a TermType leaf under a `FiscalTaxDocumentTermTypeGroup` parent.

### Remediation
1. Promote draft → enforced: add `FiscalTaxDocumentTermContractTests` asserting (a) every
   `FiscalTaxDocumentTerm` resolves both parents, (b) `termTypeEnumId` is a TermType leaf under a
   `FiscalTaxDocumentTermTypeGroup` parent, (c) the leaf/group `enumCode` set matches the SII keys the
   groovy emitters consume.
2. Extract the inline grouping loop (`DteGenerationServices.xml:425-457`) into the PROPOSED
   `get#DteTermGroupMaps` finder so both the generator and `generaFactura.groovy` consume one source of
   keys instead of string literals.

---

### boleta-net-gross-xml-indicator — _medium_

## boleta-net-gross-xml-indicator (NEW, domain-invariant)

**Status:** draft — confirmed as a genuinely shared fact, distinct from `invoice-gross-net-mode`.

**Concept:** The SII DTE XML net/gross indicator (`Encabezado/IndMntNeto='2'` for net boletas type 39; `IdDoc/MntBruto='1'` for gross facturas/others) is the wire-level encoding of `Invoice.montosBrutos` — the import/export bridge. `invoice-gross-net-mode` already covers the *persisted* flag and its semantic effects (skip tax recalc, NC/ND inheritance); this covers the *XML element* that encodes it.

**Shared (>=1 writer AND >=1 reader) — verified:**
- WRITE (emit): `service/mchile/sii/dte/groovy/generaBoleta.groovy:331-334` — `Integer indicadorMontosNetos = generarXmlMontosNetos ? 2 : null; if (indicadorMontosNetos) IndMntNeto(indicadorMontosNetos)`.
- WRITE (emit): `service/mchile/sii/dte/groovy/generaFactura.groovy:17-19` — `indicadorMontosBrutos = generarXmlMontosBrutos ? 1 : null`; and `:677-678` — `if (indicadorMontosBrutos) MntBruto(indicadorMontosBrutos)`.
- READ (import): `service/mchile/sii/dte/groovy/parseDte.groovy:87-95` — boleta-39: `montosBrutos = !(encabezado.IndMntNeto?.text() == "2")`; else `montosBrutos = encabezado.IdDoc.MntBruto?.text() == "1"`. Feeds `Invoice.montosBrutos` via `DteLoadServices.xml:572` (`invoiceCreateMap.montosBrutos = parsedDteXmlMap.montosBrutos ? 'Y' : 'N'`).

**Drift evidence:**
1. **Duplicated/divergent parse vs emit mapping.** Emit and import each hand-code the `'2'`/`'1'` magic strings and the per-type branch (boleta uses `IndMntNeto`, others use `MntBruto`) independently. No shared accessor; a change on one side (e.g. a new doc type using a different indicator) can silently desync the round-trip. `parseDte.groovy:88` hard-codes `tipoDte == '39'` for the IndMntNeto branch while the emit side keys off `generarXmlMontosNetos` regardless of type — asymmetric branching.
2. **Inline parse, no canonical read.** The import-side decode lives inline in `parseDte.groovy:88-94`; there is no finder/accessor service, so the contract's `canonical_read` is marked `# PROPOSED`.
3. **"Never 0" rule is implicit.** The omit-when-not-applicable behavior (`? n : null` then `if (...)`) is correct in both emitters but enforced only by convention; nothing prevents a future edit from emitting `0`.

**Remediation:** Extract a single shared mapping for the net/gross XML indicator (emit + parse) — e.g. a helper in `cl.moit.dte.MoquiDTEUtils` or a pinned accessor on `DteLoadServices` — so `generaBoleta`/`generaFactura` and `parseDte` reference one source of truth for {element name, value, type-branch}. Add `BoletaNetGrossXmlIndicatorContractTests` asserting the three invariants (emit-net, emit-gross, import-round-trip). Then promote `canonical_read` from `# PROPOSED` to the real accessor and flip status draft -> enforced.

---

### dte-schema-validation-failure-notification — _medium_

## dte-schema-validation-failure-notification (payload) — severity: medium

**Shared concept confirmed.** A NotificationTopic whose title template hard-depends on two payload
keys that are produced far away, with no shared/canonical message builder.

**Drift evidence**
- Writer (shape): `data/ACADteData.xml:116-120` — `NotificationTopic DTE_SCHEMA_VALIDATION_FAILURE`
  with `typeString="danger"`, `emailTemplateId="NOTIFICATION"`, and
  `titleTemplate="DTE Schema Validation Failed: ${invalidDteCount} invalid DTE(s) detected from ${issuerCount} issuer(s)"`.
- Producer (payload): `service/mchile/sii/dte/DteEnvioServices.xml:244-258` — an inline `<script>` builds
  `messageMap = [invalidDteCount: …, issuerCount: issuerSet.size(), invalidDteDetails: …, tipo: …, timestamp: …]`
  and calls `ec.notification().topic("DTE_SCHEMA_VALIDATION_FAILURE").message(messageMap).send()`.
- Trigger state: `DteEnvioServices.xml:186` sets `sentAuthStatusId = Ftd-InvalidSchema` on each failing DTE
  immediately before the notification block.

**Gap / risk**
- The coupling between the seeded `titleTemplate` variables and the hand-rolled `messageMap` keys is
  implicit. If a future producer (or a refactor of this `<script>`) omits `invalidDteCount`/`issuerCount`,
  the notification title silently renders with empty `${…}` placeholders — no error, no test catches it.
- The `messageMap` is built inline in Groovy with no shared builder, so there is exactly one producer today
  but nothing prevents a second, divergent producer.

**Remediation**
1. Record this payload contract (draft) under `MoquiChile/.agent-os/contracts/`.
2. Add `DteSchemaValidationFailureNotificationContractTests` asserting (a) the seeded topic carries the
   expected `typeString`/`emailTemplateId`/`titleTemplate` variables and (b) the produced message map
   supplies non-null `invalidDteCount` and `issuerCount`.
3. (Optional, to promote to `enforced`) extract the inline `messageMap` build into a canonical finder
   `get#SchemaValidationFailureNotificationMessage` so the required keys live in one place.

**Not a duplicate** of the 13 existing contracts: none concern notification payloads. It is adjacent to
`dte-sent-auth-status` only in that `Ftd-InvalidSchema` is the trigger state, but that contract governs the
`FiscalTaxDocument.sentAuthStatusId` state machine, not this notification message shape.

---

### dte-generation-user-preferences — _medium_

### dte-generation-user-preferences (NEW, draft)

**Concept**: Three `UserPreferenceKey`-driven switches govern DTE-generation behavior (hidden-discount line rendering + SII-cert email fetch). The seeded `ALL_USERS` default and the inline `ec.user.getPreference(...)` read are two halves of one shared fact, currently held together only by matching string literals.

**Shared-fact evidence (>=1 writer AND >=1 reader)**
- Writer (seed): `data/ACADteData.xml:56-62` — `Enumeration enumTypeId="UserPreferenceKey"` + `UserGroupPreference userGroupId="ALL_USERS"` for all three keys (`AddDiscountSubitemDescription`='true', `PreferHiddenDiscountInParent`='false', `FetchEmailFromSiiInCert`='false').
- Readers (services): `service/mchile/sii/dte/DteGenerationServices.xml:1344, 1384, 1495, 1553` and `service/mchile/sii/dte/DteCommServices.xml:1678`.

**Drift / risk evidence**
- **No canonical accessor** — every read is a bare `ec.user.getPreference('mchile.dte.…')` string literal across two files (5 sites). A typo in any literal silently yields `null` (treated as "off") with no compile/load error, decoupling behavior from the seeded default.
- **Inconsistent value-domain handling for the same concept**: discount keys are compared `== 'true'` (`DteGenerationServices.xml:1344, 1384, 1495, 1553`), but `FetchEmailFromSiiInCert` is consumed as a raw `type="Boolean"` truthiness (`DteCommServices.xml:1678`, `from="ec.user.getPreference('mchile.dte.FetchEmailFromSiiInCert')"`). The seed value is the string `'false'` — coercing the non-empty string `'false'` to Boolean is truthy, so this read is effectively dead/wrong today (it sits in an `<else>` of an `if condition="true || …"`, so currently unreachable, masking the bug).
- **Add-a-key hazard**: nothing forces a new `mchile.dte.*` generation switch to ship its `ALL_USERS` default in the same change; an unseeded key returns `null` in prod.

**Remediation**
1. Introduce the proposed canonical finder `mchile.sii.dte.DtePreferenceServices.get#DteGenerationPreferences` (single place that names the three keys and normalizes each to a Boolean against the seeded default), and route the 5 read sites through it.
2. Fix the `FetchEmailFromSiiInCert` read to compare `== 'true'` (or have the finder normalize) so the string-`'false'` seed default actually means "off".
3. Add `DteGenerationPreferencesContractTests` covering: all keys seeded as `UserPreferenceKey` + `ALL_USERS` default present; default values match doctrine; no service reads an unseeded `mchile.dte.*` key. Flip status draft→enforced once the finder + tests land.

**Not covered by any existing contract** — the 13 cover CAF folios, reference codes, DTE status flows, RUT identity/check-digit, gross/net mode, doc-type SII codes, and tenant EntityFilters; none address user-preference-driven generation behavior.

---

### party-business-activity-giro — _medium_

### party-business-activity-giro (domain-invariant) — CONFIRMED

**Shared concept.** A party's DTE giro is a fact distinct from RUT identity (national-tax-identifier-lookup) and from PartyDteParams. It is written by services + seed + admin screens and read by the DTE generation path and admin screens — a genuine writer/reader split.

**Writers**
- `service/mchile/GeneralServices.xml:443` — `create#UnknownOrganization` writes `create#mchile.dte.PartyGiro` with `isPrimary='Y'`.
- `data/DataBase.xml:332`, `data/DteCertificationFacturas.xml:28/47/64`, `data/TestDteData.xml:43`, `data/TestEmailProcessingData.xml:115` — seed/test `PartyGiro isPrimary="Y"`.
- `data/ZaaDemoDteDataBase.xml:23/95/151/153` — demo `PartyGiro isPrimary="Primario"`.
- Admin write paths: `screen/MChileAdmin/DTEAdmin/EditDteParty.xml:47/50`, `.../EditDteParty/UpdateGiro.xml:25`, `.../Party/EditThirdParty.xml:21/37`, `.../Party/EditThirdParty/UpdateGiro.xml:25` (generic create/update/delete#PartyGiro).

**Readers**
- Canonical-ish: `service/mchile/sii/dte/DteInternalServices.xml:412` `get#GiroPrimario`.
- `service/mchile/sii/dte/DteGenerationServices.xml:577/587`, `groovy/generaFactura.groovy:66`, `groovy/generaBoleta.groovy:44`, screens `Facturacion.xml:64`, `Boletas.xml:96`, `LoadDte.xml:143`.
- Hand-rolled reads (bypass the finder): `screen/MChileAdmin/DTEAdmin/EditDteParty.xml:467` and `.../Party/EditThirdParty.xml:90` do `entity-find mchile.dte.PartyGiro` directly with no isPrimary semantics.

**Drift (severity: medium)**
1. **isPrimary token disagreement.** `get#GiroPrimario` (DteInternalServices.xml:424) matches `value="Primario"`, but `create#UnknownOrganization` (GeneralServices.xml:443) and most seed/test data write `'Y'`. The reader only finds the auto-created org's primary giro via its untyped fallback branch (DteInternalServices.xml:426-429), not the primary-match branch — so the "primary" flag is effectively ignored for service-created orgs, and any party with multiple PartyGiro rows where none is `'Primario'` resolves non-deterministically (first row).
2. **No canonical read for business activities.** `PartyBusinessActivitiesDetail` (DteEntities.xml:1551) is a plain join with no date-filter; the timed-association window (fromDate/thruDate) is unenforced by any shared finder.
3. **Hand-rolled PartyGiro econditions** in EditDteParty / EditThirdParty bypass `get#GiroPrimario`.

**Remediation**
- Pick one canonical `isPrimary` token (recommend `'Y'`); migrate `'Primario'` demo rows and fix `get#GiroPrimario` field-map to match. Add a `validateContracts`-checked Spock invariant on the token.
- Add a canonical writer service (`upsert#PrimaryPartyGiro`) so admin screens stop calling generic create/update#PartyGiro, and a PROPOSED active-window finder over PartyBusinessActivities.
- Route EditDteParty / EditThirdParty reads through the finder/view.

---

### postal-tax-contact-purpose — _medium_

## Gap: `postal-tax-contact-purpose` (domain-invariant) — CONFIRMED, severity medium

**Concept.** The tributary (tax/billing) address of a DTE party is a PartyContactMech with `contactMechPurposeId = 'PostalTax'`. This purpose is the *only* address the DTE receiver-info path reads, and it is **mandatory** when `requireTaxAddress` applies (every doc type except `Ftdt-39/41/56/61`). It is a contact-mech-purpose convention not covered by any of the 13 existing contracts (distinct from `national-tax-identifier-lookup`, which governs PartyIdentification, and from the FiscalTaxDocument status/type contracts).

**Shared fact — writers AND readers confirmed on disk:**

Writers:
- `service/mchile/GeneralServices.xml:449-450` — `create#UnknownOrganization` → `store#PartyContactInfo` with `postalContactMechPurposeId:'PostalTax'`.
- `service/mchile/sii/dte/groovy/loadDteFromDom.groovy:117-119` — inbound DTE load `findOrCreate#PartyPostalAddress` with `contactMechPurposeId:'PostalTax'` for the receiver.
- Seed/demo: `data/DteCertificationFacturas.xml:32,51,68`, `data/ZaaDemoDteDataBase.xml:64,168,171` (`contactMechPurposeId="PostalTax"`).

Readers:
- `service/mchile/sii/dte/DteGenerationServices.xml:529` — `get#ReceiverInfo` reads the address via `get#PartyContactInfo postalContactMechPurposeId:'PostalTax'`; line `503` sets `requireTaxAddress = !(type in [Ftdt-39,Ftdt-41,Ftdt-56,Ftdt-61])`; lines `557-560` push `"Receptor no tiene dirección postal tributaria activa"` when the PostalTax address is absent and `requireTaxAddress` holds.
- `service/mchile/sii/DeprecatedDTEServices/recibirMercaderia.groovy:267` and `enviarAceptacion.groovy:309` — also read `postalContactMechPurposeId:'PostalTax'`.

**Drift / risk evidence:**
1. **No canonical-read guard.** The convention is enforced only by repeated literal `'PostalTax'` strings scattered across XML + Groovy + seed (10+ sites). There is no view-entity or shared finder; each reader hand-codes the purpose, so a typo or a divergent purpose id would fail silently (empty `direccionReceptor`).
2. **`create#Counterpart` writes a non-conforming address.** `service/mchile/SaleServices.xml:668-674` creates a `PostalAddress` then calls `store#PartyContactInfo` *without* `postalContactMechPurposeId`, so the address lands under the framework default purpose — NOT `PostalTax`. A counterpart created through this path will trip `requireTaxAddress` ("Receptor no tiene dirección postal tributaria activa") at DTE generation. (Note: the original candidate cited this file as a *writer* of PostalTax — that is inaccurate; it is instead a drift site.)
3. **requireTaxAddress doc-type list is a magic literal** at `DteGenerationServices.xml:503`, duplicated nowhere else but easy to drift from the SII type taxonomy.

**Remediation:**
- Promote `get#ReceiverInfo` (or a thin `get#PartyTaxAddress` finder) as the canonical read; route the deprecated-services readers and any future consumer through it instead of inlining `postalContactMechPurposeId:'PostalTax'`.
- Add the `PostalTaxContactPurposeContractTests` Spock class with the three invariants above (doc-type list, read-only-PostalTax, writer-sets-PostalTax).
- Fix or document `create#Counterpart`: either pass `postalContactMechPurposeId:'PostalTax'` when the counterpart will be a DTE receiver, or explicitly note that a tax address must be added separately.

**Severity: medium** — no data-corruption invariant is currently violated, but the missing canonical read plus the `create#Counterpart` purpose gap make silent "no tax address" DTE-generation failures realistic.

---

### bcentral-dataseries-mapping — _low_

## bcentral-dataseries-mapping (payload) — CONFIRMED, severity: low

**Shared concept (>=1 writer, >=1 reader):**
- Writers: `BancoCentralChile.update#SeriesData` creates `DataSeriesValue` (`service/mchile/datacollect/BancoCentralChile.xml:92`); `register#Series` creates/updates `DataSeries` (`BancoCentralChile.xml:176-189`, `originPartyId='CHLBCENTRAL'` at `:54,:164`); dispatched from `DataCollectServices.update#SeriesData` when `series.originPartyId == 'CHLBCENTRAL'` (`service/mchile/datacollect/DataCollectServices.xml:31-33`).
- Readers: `CurrencyServices.get#ExchangerateDataSeriesDetail` maps CLF/CLM/USD → F073.* and looks up `DataSeries` by `(originSeriesId, originPartyId='CHLBCENTRAL')` (`service/mchile/CurrencyServices.xml:249-259`); `fetch#ExchangerateValues` reads `DataSeriesValue` for the range and feeds `set#ExchangerateValue` (`CurrencyServices.xml:193-206`).
- Entities: `DataSeries` / `DataSeriesValue` defined in `entity/DataCollectionEntities.xml:18-87` (seed enums `MChDataSeriesType` / `MChDataSeriesFrequency` at `:38-48`).
- Party seeded: `CHLBCENTRAL` (Banco Central de Chile) in `data/DataBase.xml:268-272`.

**Not a duplicate** of any of the 13 existing MoquiChile contracts (all DTE / RUT / folio / invoice). This is a distinct external-integration data feed, gated by the `mchile.bcentral.ws.username` user preference (`CurrencyServices.xml:188`).

**Drift evidence:**
1. The currency → F073 series-id mapping is a hardcoded Groovy map literal inside `get#ExchangerateDataSeriesDetail` (`CurrencyServices.xml:250`), duplicating the `F072.*` fallback at `:253`. There is a `DataSeriesUom` entity (`DataCollectionEntities.xml:65-78`) intended to relate a series to its UOMs, but it is NOT used for this mapping — so the authoritative currency↔series binding lives in code, not data. A second consumer that needs the same mapping would have to re-hardcode the ids.
2. `DataSeries` rows are runtime-created by the feed and are NOT seeded; only the `CHLBCENTRAL` party + the type/frequency enums are seeded. There is no contract row asserting the expected `(currency → originSeriesId)` triple exists, so a typo in the literal silently degrades to the F072 fallback / "Unsupported exchangerate" error at `:257`.

**Remediation:** Adopt the canonical read `get#ExchangerateDataSeriesDetail` as the single resolver and forbid consumers from re-hardcoding `F073.*`/`F072.*` ids; extract the CLF/CLM/USD→F073 map into data (candidate: `DataSeriesUom` with `conversionFrom`/`conversionTo` rows, which already exist for exactly this purpose) so the mapping becomes a contract row. Add `BcentralDataSeriesMappingContractTests` asserting series resolution, the `CHLBCENTRAL` origin-party constant, and the `(dataSeriesId,date)` keying of observations.

**Severity: low** — single resolver today, isolated behind a user-preference gate, no cross-tenant or compliance exposure; the risk is silent fallback on mapping typos, not data corruption.

---

### product-barcode-identification — _low_

## product-barcode-identification (payload) — VERIFIED, severity: low

**Concept**: A product barcode is a `mantle.product.ProductIdentification` row keyed by `productIdTypeEnumId` in {PidtEan, PidtUpca, PidtCode39} (framework `ProductIdentificationType` enums, defined in mantle-udm) with `idValue` = the scanned code. Zxing scanner format strings are translated to these enum ids, then the barcode is used as the POS scan-to-cart lookup key.

**Genuinely shared (writers AND readers, distinct from the 13 existing contracts):**
- Writers: `add#Barcode` (`service/mchile/ProductServices.xml:117-131`, `entity-create` of `ProductIdentification`); `create#Product` (`:29-32`, delegates via `barcodeIdValue`/`barcodeType`).
- Readers: `get#ProductIdByBarcode` (`:60-78`); `add#OrderItemByBarcode` (`service/mchile/SaleServices.xml:70-85`, scan-to-cart).
- Translation: `translate#ZxingBarcodeType` (`:51-58`).
- Not covered by contracts #1–#13: all of those are RUT/RUN/DTE/CAF/fiscal identifiers; this is the **product** identification domain (a separate `PartyIdentification`-vs-`ProductIdentification` distinction; `national-tax-identifier-lookup` is keyed by `partyIdTypeEnumId`, not `productIdTypeEnumId`).

**Drift evidence (real):**
1. **Inconsistent read semantics between the two consumers.** `get#ProductIdByBarcode` filters by `idValue` AND (when `type` given) the translated `productIdTypeEnumId` (`ProductServices.xml:67-73`), but `add#OrderItemByBarcode` queries by `idValue` ONLY (`SaleServices.xml:76-77`) — it ignores type entirely. If the same `idValue` ever exists under two `productIdTypeEnumId`s, `entity-find-one` returns an arbitrary row, and the two readers can disagree. The barcode read is hand-rolled in two places rather than routed through a single canonical finder.
2. **Namespace/file mismatch worth recording.** The barcode services are *called* under the `tfpos.ProductServices` namespace (`ProductServices.xml:31`, `:68`) but physically live in `service/mchile/ProductServices.xml`. Any contract refs must cite the on-disk `mchile/` path; the candidate's path is correct, but the calling namespace (`tfpos.`) is the one used at call sites.
3. **No type validation on write.** `add#Barcode` accepts any `type` value (default `'PidtEan'`, `:121`) with no guard that it is a `ProductIdentificationType` barcode enum; a caller could persist a non-barcode `productIdTypeEnumId` and still have it treated as a barcode.

**Remediation (low effort):** Promote `get#ProductIdByBarcode` to the single canonical barcode read and have `add#OrderItemByBarcode` call it (passing the Zxing type through `translate#ZxingBarcodeType`) instead of its own `entity-find-one`. Add a `ProductBarcodeContractTests` Spock class covering the three invariants above and wire it into `validateContracts`. Severity is **low**: the duplicated-idValue collision is unlikely in normal POS data (barcodes are practically unique), so this is a consistency/maintainability gap, not a live correctness bug.

## Rejected candidates (4)

_Considered during synthesis but rejected at the verify stage as not genuine data contracts._

- **dte-email-classification-and-reception-purpose** — ## dte-email-classification-and-reception-purpose — REJECTED (not a contract)  **Verdict:** Not confirmed. The candidate bundles two unrelated facts, and neither qualifies as a new shared domain invariant under `data-contracts.md` (a shared…
- **moquichile-admin-screen-authz** — ## Candidate REJECTED: moquichile-admin-screen-authz  **Verdict:** Not a data contract for this component. Not promoted.  ### Evidence (verified against disk) The cited evidence is factually accurate — `data/ScreenSetup.xml` does declare th…
- **dte-scheduled-job-service-bindings** — ## Rejected candidate: dte-scheduled-job-service-bindings  **Verdict: NOT a data contract** (operational scheduler wiring, not a shared semantic concept).  ### What the evidence confirms The seed rows do exist and the bound services/email s…
- **dte-startup-warmup-toggle** — ## dte-startup-warmup-toggle — REJECTED (not a data contract)  **Verdict:** Not confirmed. Genuine, isolated, but fails the data-contract suitability test on two independent grounds; it is best captured as a gap/bug note, not a contract.  #…

## Phased remediation plan

**Phase 1 — high-severity, real drift (author next):**
1. `product-vat-exemption-category` — `TaxServices` hand-rolls the afecto/exento membership+default
   logic instead of calling the canonical `check#Afecto`; risk of tax-line divergence. Route
   `calculate#SalesTaxChileInternal` + `calculate#SalesTaxForInvoice` through `check#Afecto`.
2. `dte-doc-type-business-classification-lists` — business-classification lists of doc types
   re-hand-listed across sites; centralize + test.

**Phase 2 — DTE-adjacent medium concepts** (CAF cluster, envio-type/membership/retry, SII
reception/session/audit, FTD content/modification/deadline, invoice DTE-lifecycle). These extend
the already-enforced DTE contracts and share their test fixtures.

**Phase 3 — non-DTE domains** (currency/exchange-rate + BCentral series, geo comuna/region,
holidays/business-hours, POS/till, payments/GL mapping, giro, postal-tax purpose). Lower coupling
to the DTE flow; author opportunistically when each subsystem is next touched.

**Low:** `bcentral-dataseries-mapping`, `product-barcode-identification` — document only unless a
consumer regresses.

Hand each draft to `/contract-author` to promote `draft → enforced`.

---

# Third-pass incremental discovery (2026-06-22)

A third `/contract-discover` run (workflow: 7 domain-sliced inventory readers + a synthesizer) swept the
whole component **against the 62 already-covered slugs**, with a deliberately HIGH bar for "new". 14 raw
candidates → **6 confirmed new drafts**, 6 facet-of-covered, 1 rejected. Every confirmed concept was
verified against real code (seed rows, service literals, view-entities, FK relationships) before drafting —
not left as an unverified discovery hypothesis. New draft files are in this directory.

## till-ledger-gl-account-id-shape (domain-invariant) — NEW, severity HIGH

**Confirmed drift.** The seeded chart of accounts (`data/GlAccountsAndSettings.xml`) gives every GlAccount a
`CL-`-prefixed PK (`glAccountId="CL-110101000"`, `accountCode="110101000"`). `TillServices` posts ledger
entries with **bare-numeric** GL ids:
- `create#Till` `sourceGlAccountId` default `110101001` → **not seeded** as glAccountId *or* accountCode.
- `close#TillTransaction` `glAccountId:'730300000'` (TillServices.xml:141) → **not seeded at all**.
- `otherGlAccountId:'130101000'` (:151) / default `130304000` (:254) → seeded **only** as `CL-130101000` /
  `CL-130304000` (bare form is just an `accountCode`).

`AcctgTransEntry` has `<relationship type="one" related="mantle.ledger.account.GlAccount">` (mantle-udm
AccountingLedgerEntities.xml:840) → a generated FK. Per gotcha #8 the FK is the integrity backstop, so these
are **latent FK-failure bugs on the till-close path**, not silent mis-posting. The contract's teeth become a
canonical bare-code→`CL-`PK read + a Spock check that every GL id Till references resolves. Also flagged: the
seed's own `PaymentInstrumentGlAccount` rows mix shapes (`CL-110101000` vs bare `111100000`/`251000000`).
The one Till posting that DOES resolve is `open#Till`'s `postToGlAccountId` via
`moit.erp.store.ProductStorePaymentGlAccount` (covered by the enforced moit-utils
`productstore-payment-glaccount-mapping`). → `till-ledger-gl-account-id-shape.yml`.

## holiday-category-taxonomy-id (domain-invariant) — NEW, severity HIGH (real bug)

**Confirmed typo.** Seed (`data/AABAdministrative.xml:87`) defines `HolidayChlReligioso` (Spanish);
`HolidayServices.xml` writes `HolidayChlReligious` (English) at 12 sites (174,185,197,320,327,345,356,471,
482,493,506,508) and stamps it via `create#WorkEffortCategoryAppl` (:83). Readers (`find#HolidaysOnDate`:601;
`BusinessHoursServices` :62,:87,:235 via the `workEffortCategoryId` param) filtering on the seeded
`HolidayChlReligioso` silently match nothing → religious-holiday business-hours classification is broken. The
whole `HolidayChl*` set is hand-listed across dozens of literals with no canonical id set. Fix direction
(align literals to seed vs re-seed the English id + migrate) is a `/contract-author` decision. →
`holiday-category-taxonomy-id.yml`.

## dte-acuse-recep-estado-code (payload) — NEW, severity MED-HIGH

**Confirmed.** The per-DTE reception verdict `estadoRecepDte` (0=ACEPTADO OK, 1=CON DISCREPANCIAS,
2=RECHAZADO) is produced by `loadDteFromDom.groovy` (~9 sites), declared a required out-param of
`load#DteFromDom` (DteLoadServices.xml:44), then the 0/1/2→branch partition is **re-coded** in
DteLoadServices.xml:242-249 (DTE) and :261-268 (SetDTE) plus processEnvioDte.groovy:181-182 (counts) and
:240 (serialized into the `EstadoRecepDTE` response element) — each with an open `no reconocido` else and no
canonical read. This is the explicit follow-up the enforced `sii-reception-estado-codes` deferred ("a
separate verdict-producer contract if needed"): a different axis (per-DTE acuse) and vocabulary (integer) from
the SII wire ESTADO strings. Proposed: a thin `classify#EstadoRecepDte` finder; leave the context-sensitive
producer logic inline. Latent log bug noted (else-branch interpolates the unbound input var, not the output).
→ `dte-acuse-recep-estado-code.yml`.

## dte-cedible-document-type-set (domain-invariant) — NEW, severity MED ⚠ needs product sign-off

**Confirmed disagreement on Ftdt-43.** `generateCedible` (DteContentServices.xml:109) =
`['Ftdt-33','Ftdt-34','Ftdt-46','Ftdt-52']` (NO Ftdt-43); `generaEnvioAceptacionComercial.groovy:17` and
`FindDTETerceros.xml:301,311` = `[...,'Ftdt-43',...]`; `FindDTE.xml:165` encodes it as a negative exclusion
list. Writers of the `Ftdct-PdfCedible` content row: generaFactura.groovy:1413, DteGenerationServices.xml:1145.
⚠ The three lists govern **related-but-distinct** rules (cedible-PDF generation / commercial-acceptance /
acuse buttons); Ftdt-43 (Liquidación-Factura) absent from generateCedible may be a **deliberate product
rule**, not drift (data-contracts.md "intentional subset vs drift"). DRAFT hypothesis — do NOT mechanically
converge; resolve "is Ftdt-43 cedible?" with the product owner at author time. →
`dte-cedible-document-type-set.yml`.

## party-mercadopublico-ocds-identifier (domain-invariant) — NEW, severity MED, **ownership → moit-dte**

**Confirmed duplication.** Two parallel view-entities alias `PtidOcds` PartyIdentification idValue as
`mercadoPublicoId`: MoquiChile `PartyAndIdentification` (MoquiChileEntities.xml:31,36, entity-alias MPIDENT)
and moit-dte (MoitDteEntities.xml:366,379, entity-alias MPID) — able to drift on join optionality/alias.
Bare `PtidOcds` econditions are hand-rolled in moit-dte services (PurchaseOrderServices:17,
DteProcessingServices:2368). **Inverted dependency** (data-contracts.md): the writers
(DteTenantServices.create#PartyIdentification PtidOcds, ChileCompraDiscovery, MigrationServices) + most
readers live in moit-dte, which depends-on MoquiChile → MoquiChile cannot own/enforce it. **Deferred** to
moit-dte for authoring; this draft records the concept + the MoquiChile-side duplicate view to retire. →
`party-mercadopublico-ocds-identifier.yml`.

## shipment-traslado-despacho-sii-indicator (domain-invariant) — NEW, severity MED-LOW

**Confirmed.** `IndTraslado`/`TipoDespacho` enumId↔enumCode map seeded in MoquiChile EntityExtensions.xml:28-46
(IndTraslado-1..9, TpoDespacho-1..3, with SII enumCodes). Cross-component **moit-erp** writers hand-type the
enumIds (WMSServices.xml:179-180,183,374-375; CRMServices.xml:798-799) with no shared constant/finder; the SII
number lives only in the seed enumCode. MoquiChile owns the seed + `generate#GuiaDespacho` + the screens; the
screen path is guarded by `enumDropDown`, so the exposure is the programmatic moit-erp writers. Owner-side
contract with cross-component writers as prose; a moit-erp writer-discipline contract may complement it.
Distinct from `guia-despacho-fiscal-document-extension` (entity membership, not transport codes). →
`shipment-traslado-despacho-sii-indicator.yml`.

## Facet-of-covered (no new file)

Real but subsumed by an existing contract's axis — note in that contract rather than author a new one:

- **finaccount-trans-reason-change-vs-payment** → till-shift totals: `FatrCustomerChange` vs payment reason in
  `get#TillDetail` (SaleServices.xml:195,212,288,304 writers; :731 reader). Co-located, single reader; part of
  the till-shift totals already governed by `till-shift-lifecycle-status`.
- **till-shift-document-status-doctype-dispatch-key** → the `${statusId}-${documentTypeEnumId}` 8-case switch
  is hand-rolled in 3 readers (FinancialTasksServices:57,139; TillServices:206) but both axes are already
  pinned by `till-shift-document-status-type`; the dispatch matrix is implementation duplication, not a new
  written+read fact.
- **caf-active-flag-text-encoding** → `Caf.activo` `'true'` vs empty-string; the "is this CAF usable" read is
  `caf-available-folio-read`.
- **dte-modifier-type-relationship-map** → NC/ND modifier-type set + sign multiplier; the modifying-type axis
  is `referencia-dte-type-discriminator`, the status is `ftd-modification-status`; residual (sign) is
  calculation-local.
- **bcentral-origin-party-sentinel** → `DataSeries.originPartyId='CHLBCENTRAL'`; subsumed by
  `bcentral-dataseries-mapping` + `chile-currency-exchange-rate`.
- **chile-social-security-institution-party-role** → IPS/social-security role-typing + CL_IPS payee; the
  discriminator axis is `counterpart-role-typing`, the payee identity is `national-tax-identifier-lookup`;
  payroll routing is a moit-erp concern.

## Rejected (1)

- **orderpart-active-editable-status-partition** — `get#CurrentSale` (SaleServices.xml:54) and `get#TillDetail`
  (:745) hand-roll two divergent OrderHeader status lists (overlap only `OrderOpen`), but these are standard
  mantle statuses and both readers live in one file: a code-consistency bug, not a cross-boundary shared
  written+read data concept. Record as a code-quality note, not a contract.

## Third-pass remediation ordering

1. **`holiday-category-taxonomy-id`** — real silent bug (religious-holiday classification); cheapest, highest
   certainty. Fix the 12 literals (or re-seed) + single-source the `HolidayChl*` set.
2. **`till-ledger-gl-account-id-shape`** — confirm the till-close branches are reachable; if so it is a live
   FK-failure bug. Author the canonical GL-id read + reconcile the bare seed `PaymentInstrumentGlAccount` rows.
3. **`dte-acuse-recep-estado-code`** — extract `classify#EstadoRecepDte`; route the 3 consumer sites.
4. **`dte-cedible-document-type-set`** — get the Ftdt-43 product decision FIRST, then converge or document the
   intentional subset.
5. **`shipment-traslado-despacho-sii-indicator`** — owner-side read + a moit-erp writer-discipline complement.
6. **`party-mercadopublico-ocds-identifier`** — hand to moit-dte (inverted dependency); retire the duplicate view.

Hand each draft to `/contract-author` to promote `draft → enforced`.
