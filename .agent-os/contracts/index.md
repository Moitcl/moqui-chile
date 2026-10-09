# Data Contracts — MoquiChile

Registry of data contracts for the `MoquiChile` component. One line per contract.
See `runtime/component/moqui-agent-os/standards/backend/data-contracts.md` for the doctrine.

Each contract is a YAML file in this directory. Lifecycle: `draft` → `documented` → `enforced`.

- **Author** one to `enforced`: `/contract-author`
- **Discover** the remaining implicit contracts automatically: `/contract-discover`
- **Health scorecard**: `/contract-audit`

## Contracts

### Feature-authored contracts (`/contract-author`)

Contracts authored alongside a feature (not from a discovery pass).

| Slug | Kind | Status | Description |
|------|------|--------|-------------|
| `dte-sii-event-eligibility` | domain-invariant | documented | Whether a received DTE may take an SII aceptación/reclamo event (doc-type 33/34/43 · not contado/gratuito · within 8-day plazo · not already actioned) and the receiver-response status it produces. Canonical read: `get#DteSiiEventEligibility`. Related: `dte-cedible-eligibility` (commercial-acceptance side, `is#AcceptanceEligibleDteType`) and `dte-sent-rec-status` (`get#TieneReclamos`). Downstream: moit-dte `DteProcessing` must route through the canonical read. `documented` until MoquiChile's `validateContracts` gate is wired + the Spock test is green. |
| `dte-payment-terms-resolution` | domain-invariant | **ENFORCED** | ✅ The 4 SII IdDoc payment fields on a factura (MedioPago; FmaPago=`formaPagoEnumId`; TermPagoGlosa/Dias/Cdg; FchVenc) are resolved by ONE canonical read `resolve#DtePaymentTerms` with precedence per-doc override > actual payment data > guarded issuer/receiver default > fallback. Load-bearing GUARD: a 0-day/"contado" term never auto-promotes to `Ftdfp-Contado` (Contado ⇒ paid ⇒ non-cedible). Complies with `ftd-forma-pago-enum` + `payment-instrument-chile-enum`. Ticket 103576. 5 invariants green. |

### Seed contracts (`/contract-bootstrap`)

The three MoquiChile-owned concepts that `/contract-discover` first surfaced in `moit-dte`
(relocated here because MoquiChile owns the field, writers, and EECA).

| Slug | Kind | Status | Description |
|------|------|--------|-------------|
| `rut-check-digit-validity` | domain-invariant | **ENFORCED** | ✅ Every RUT/RUN PartyIdentification has a valid check digit; the `check#Rut` EECA (run-before on PartyIdentification create/update) rejects an invalid DV via `verify#Rut`. 2 invariant tests (rejects-invalid-dv with EECA active + all seeded RUT/RUN verify clean). |
| `national-tax-identifier-lookup` | domain-invariant | **ENFORCED** | RUT/RUN lookups use a fixed `partyIdTypeEnumId` set per use-case; read through `mchile.party.PartyAndIdentification`. |
| `invoice-gross-net-mode` | domain-invariant | **ENFORCED** | ✅ `Invoice.montosBrutos` is the single source of truth for gross/net mode; NC/ND inherit the referenced invoice's mode. New canonical read `get#InvoiceGrossNetMode` (persisted flag + legacy type fallback); the inline NC/ND-inheritance consumer routed through it. 2 invariant tests (end-to-end NC inheritance + read; gross-mode preserves IVA / no tax recalc). |

### Discovered contracts (`/contract-discover`)

Retrofit pass over the component: 201 findings → 11 concepts. Priority-ordered. Full per-concept
drift evidence + the phased remediation plan are in [`gap-report.md`](gap-report.md).

| Slug | Kind | Pri | Description |
|------|------|-----|-------------|
| `fiscal-tax-document-issued-status` | domain-invariant | 92 | `Ftd-Issued` is the single send/validate/RCOF/libro gate; hand-rolled in ~10 services + 1 screen with no canonical read. |
| `fiscal-tax-document-type-sii-code` | payload | 90 | `FiscalTaxDocumentType.enumCode` ↔ SII numeric code via `get#SiiCode`/`get#MoquiCode`; type-membership lists drift across readers (`Ftdt-112`). |
| `dte-sent-auth-status` | domain-invariant | 88 | "Accepted by SII" = `sentAuthStatusId IN [Ftd-SentAuthAccepted, …WithDiscrepancies]`; duplicated across NC/ND gen + screens that disagree on "emitted". |
| `dte-envio-status` | domain-invariant | **ENFORCED** | ✅ `Ftde-Procesed` typo fixed → `Ftde-Processed`; 2 adjacent RCOF-block bugs fixed; reframed as pure invariant (the "single terminal bucket" premise was false — readers legitimately differ); `get#ValidEnvioStatusList` canonical read + 2 invariant tests. |
| `dte-sent-rec-status` | domain-invariant | **ENFORCED** | ✅ `Ftd-SentRecFailed` statusCode `2→1` (collision fixed) + migration; `get#TieneReclamos` canonical finder de-triplicates the reject predicate; 3 invariant tests green. |
| `party-dte-certificate-delegation` | domain-invariant | **ENFORCED** | ✅ "DTE-generator party" = `(certData AND passCert) OR useCertificateFromPartyId`; canonical read `get#DteGeneratorParties`; 6 invariant tests (predicate + delegated/own cert + third-party-flag resolution via `load#DteConfig` + org scoping). Consumers migrated off the divergent inline predicate. |
| `entity-filter-dte-tenant-scope` | domain-invariant | 72 | Sibling tenant filters disagree on keys (FiscalTaxDocument: party-id only; DteEnvio: + rut strings); intentional but undocumented. |
| `dte-trackid-correlation-key` | domain-invariant | 70 | `DteEnvio`↔`FiscalTaxDocument` correlated by a hand-coded `trackId` condition, not a declared relationship → fields can desync. |
| `dte-codigo-referencia` | payload | 68 | `CodRef` numeric ↔ enumId mapping; `enumTypeId` referenced two ways (`FtdCodigoReferencia` vs `FiscalTaxDocumentCodigoReferencia`); no test pins it. |
| `caf-available-folio-read` | domain-invariant | 66 | `availableFolios` is canonical in `CafDetail` view, but the screen re-joins folio ranges separately; `Caf.fiscalTaxDocumentTypeEnumId` is `text-short` not `id`. |
| `dte-email-processing-status-seed` | domain-invariant | 64 | Two seed files define divergent `StatusItem` sets for the same `statusTypeId`; services advance through states absent from the production seed. |
| `rut-party-id-type-encoding` | domain-invariant | 62 | *Subsumed by `national-tax-identifier-lookup`* (same `partyIdTypeEnumId` concept, encoded 4 ways). No separate file; tracked in `gap-report.md`. |

### Re-discovered contracts (2026-06-17 full-component sweep)

A second `/contract-discover` pass swept the **whole** component (not just the DTE core): 179 findings
→ 51 candidates (deduped vs the 13 above) → **47 confirmed new drafts** (4 rejected). Full per-concept
drift evidence + the phased remediation plan are in [`gap-report.md`](gap-report.md). High-severity:

| Slug | Kind | Sev | Description |
|------|------|-----|-------------|
| `product-vat-exemption-category` | domain-invariant | high | afecto/exento decided by `ClVatTaxAfecto`/`ClVatTaxExento` ProductCategoryMember + `moit.dte.ProductDefaultIsExento` default; canonical `check#Afecto` exists but `TaxServices` hand-rolls it (drift). |
| `dte-doc-type-business-classification-lists` | domain-invariant | high | business-classification lists of SII doc types re-hand-listed across sites with no canonical read. |

The remaining **43 medium + 2 low** span CAF, envio type/membership/retry, SII reception/session/audit,
FTD content/modification/deadline, invoice DTE-lifecycle, currency/exchange-rate + BCentral series, geo
comuna/region, holidays/business-hours, POS/till, payments/GL, giro, postal-tax. See `gap-report.md`
for the catalogue + Phase 2/3 ordering.

### Re-discovered contracts (2026-06-22 incremental sweep — third pass)

A third `/contract-discover` pass (workflow fan-out: 7 domain-sliced readers + synthesizer) swept the
whole component against the **62 already-covered slugs**, surfacing only genuinely new shared concepts:
14 raw candidates → **6 confirmed new drafts** (each verified against real code), 6 facet-of-covered, 1
rejected. Per-concept evidence is in [`gap-report.md`](gap-report.md) (§ Third-pass).

| Slug | Kind | Sev | Description |
|------|------|-----|-------------|
| `till-ledger-gl-account-id-shape` | — | **RELOCATED → moit-erp** | Relocated 2026-09-14 (ticket 103902 C1a POS decouple) to `moit-erp/.agent-os/contracts/till-ledger-gl-account-id-shape.yml` together with the POS Till services it governs (`moit.erp.pos.TillServices`). The GlAccount seed shape (`data/GlAccountsAndSettings.xml`) stays in MoquiChile and is recorded as a prose seed-writer on the moit-erp contract. |
| `holiday-category-taxonomy-id` | domain-invariant | **ENFORCED** | ✅ **Real typo fixed:** 12 `HolidayChlReligious`→`HolidayChlReligioso` literals in HolidayServices.xml (no FK → silent orphans); + logic migration `migrate#HolidayReligiousCategoryId` re-keys existing orphan WorkEffortCategoryAppl rows. Canonical read `find#HolidaysOnDate`. 2 invariant tests (written-categories-are-seeded + religious-holidays-classified-and-findable end-to-end). |
| `dte-acuse-recep-estado-code` | payload | **ENFORCED** | ✅ Per-DTE reception verdict `estadoRecepDte` (0/1/2) single-sourced via new pure finder `classify#EstadoRecepDte`; both DteLoadServices if/else chains + processEnvioDte counts routed through it; `${estadoRecepDte}`→`${outMap.estadoRecepDte}` log bug fixed. 2 invariant tests (every-verdict-maps-to-one-bucket + producer-verdict-set-is-closed). |
| `dte-cedible-eligibility` | domain-invariant | **ENFORCED** | ✅ Reframed from `dte-cedible-document-type-set` (flat set) to **type + forma-pago + reference**: cedible = {Ftdt-33,34,43,46} **crédito** OR Ftdt-52 **with a Factura reference**. New finders `is#CedibleDte` + `is#AcceptanceEligibleDteType`; routed generateCedible + acceptance + 2 screens. **Behavior change** (contado no longer cedible; Ftdt-43 added; standalone guías excluded). 3 invariant tests. |
| `party-mercadopublico-ocds-identifier` | — | **RELOCATED → moit-dte** | Discovery premise (two drifting duplicate views) **disproved**: moit-dte's view is `AreaDetail` (a distinct org-rollup view, not a copy) — consistent-by-construction with MoquiChile's `PartyAndIdentification`. Reframed to a **writer-discipline** contract and authored + enforced in **moit-dte** (`moit-dte/.agent-os/contracts/party-mercadopublico-ocds-identifier.yml`). MoquiChile's view is its consistency target (consumer). Draft removed from here. |
| `shipment-traslado-despacho-sii-indicator` | domain-invariant | **ENFORCED** | ✅ Guía-de-Despacho `IndTraslado`/`TipoDespacho` enumId↔SII-enumCode map; canonical read is the EXISTING generic `get#SiiCode` (IndTraslado/TipoDespacho slice). Routed the one hand-rolled bypass (`generaLibroGuia.groovy`); `generaFactura` already routed. 2 invariant tests (written-indicators-are-seeded-enums incl. cross-component moit-erp writer set + guia-emits-seeded-enumcode). |

**Facet-of-covered (no new file — note in the named contract):** `finaccount-trans-reason-change-vs-payment`
(till-shift totals), `till-shift-document-status-doctype-dispatch-key` (till-shift-document-status-type),
`caf-active-flag-text-encoding` (caf-available-folio-read), `dte-modifier-type-relationship-map`
(referencia-dte-type-discriminator), `bcentral-origin-party-sentinel` (bcentral-dataseries-mapping),
`chile-social-security-institution-party-role` (counterpart-role-typing / national-tax-identifier-lookup).
**Rejected:** `orderpart-active-editable-status-partition` (single-file code-consistency bug over standard
mantle statuses, not a shared written+read fact).

## Status

53 contracts are `enforced` (`dte-sent-rec-status`, `dte-envio-status`, `product-vat-exemption-category`,
`party-dte-certificate-delegation`, `dte-envio-fiscal-document-membership`,
`dte-envio-internal-id-correlation`, `dte-envio-retry-bookkeeping`, `fiscal-tax-document-issued-status`,
`dte-doc-type-business-classification-lists`, `fiscal-tax-document-type-sii-code`, `dte-sent-auth-status`,
`dte-codigo-referencia`, `dte-trackid-correlation-key`, `caf-available-folio-read`,
`entity-filter-dte-tenant-scope`, `caf-folio-reservation-key`, `national-tax-identifier-lookup`,
`rut-check-digit-validity`, `invoice-gross-net-mode`, `caf-validity-6month-window`,
`caf-crypto-identity-payload`, `caf-folio-rollup-owner-rebind`, `caf-auto-request-config`,
`sii-production-environment-flag`, `sii-reception-estado-codes`, `sii-access-log-audit`,
`dte-item-type-extensions`, `ftd-forma-pago-enum`, `dte-email-processing-status-seed`,
`dte-generation-user-preferences`, `dte-schema-validation-failure-notification`,
`guia-despacho-fiscal-document-extension`, `ftd-sii-action-deadline`,
`party-business-activity-giro`, `org-internal-role-issuer-discriminator`,
`invoice-status-dte-lifecycle`, `ftd-modification-status`, `fiscal-tax-document-content-type`,
`dte-content-storage-base-url`, `dte-import-owner-selection-setting`, `dte-envio-type-enum`,
`referencia-dte-type-discriminator`, `chile-vat-rate-iva-line`, `payment-instrument-chile-enum`,
`invoice-item-dte-rounding-reconciliation`, `chile-currency-exchange-rate`, `bcentral-dataseries-mapping`,
`chile-special-currency-period-semantics`, `chile-comuna-region-geo-resolution`,
`chile-holiday-workeffort`, `boleta-net-gross-xml-indicator`, `fiscal-tax-document-term-extension`,
`postal-tax-contact-purpose`, `sii-sentinel-rut`);
the other 1 is `status: draft` — `sii-token-session-credential`, intentionally kept draft (not unit-enforceable;
needs live SII SOAP + cert — see its header). (productstore-payment-glaccount-mapping was relocated to moit-utils 2026-06-22.)
(Relocated to moit-erp 2026-09-14 — ticket 103902 C1a POS decouple — with the POS services they govern:
`counterpart-role-typing`, `product-barcode-identification`, `till-shift-lifecycle-status`,
`till-shift-document-status-type`, `till-ledger-gl-account-id-shape`.)
The `validateContracts` gate only resolves references for `enforced` contracts, so drafts pass the gate
(verified clean across all 59). Many drafts propose a *new* canonical finder marked `# PROPOSED` —
`/contract-author` creates it when promoting (writes the Spock test, flips the status).

Three envío contracts promoted 2026-06-19 (canonical reads added in `DteEnvioServices.xml`; 7 Spock
invariants green; `validateContracts` clean):
- `dte-envio-fiscal-document-membership` — ✅ `get#FiscalTaxDocumentListByEnvio` canonical roster read;
  pair-uniqueness is PK-structural; 3 invariants (refs-exist, duplicate-pair-rejected, finder-roster).
  Confirmed the `loadDteFromDom.groovy:153` `envioId="*"` delete is the standard partial-PK cascade
  idiom, not a bug.
- `dte-envio-internal-id-correlation` — ✅ `get#OriginatingEnvioByInternalId` (matches internalId, never
  trackId); 2 invariants (origin-resolution, internalId/trackId distinctness). Removed dead
  `idRecepcionDte` undefined-var ref at `processEnvioDte.groovy:199`.
- `dte-envio-retry-bookkeeping` — ✅ `get#FailureEnvioStatusList` failure-family read; 2 invariants
  (failure-targets-defined, escalation-operator-consistent). Unified the escalation operator to `>=`
  (`enviaSiiEnvioDte`/`Boleta.groovy` `<=`→`<`); standard documented in
  `moqui-agent-os/standards/backend/integration-patterns.md` § "Escalation Boundary".

Four FiscalTaxDocument contracts promoted 2026-06-19 (canonical reads added; 12 Spock invariants green;
`validateContracts` clean; all reframed to truly-invariant + drift documented as findings, no behavior
changes):
- `fiscal-tax-document-issued-status` — ✅ `get#IssuedFiscalTaxDocumentStatusGroups` (ISSUED gate vs
  LIBRO pair); 3 invariants (groups-defined, writer-statuses-defined + Default transitions valid,
  libro-set canonical). No drift found.
- `dte-doc-type-business-classification-lists` — ✅ `get#DteTypeClassification` (electronic/paper/
  referenced queried from `parentEnumId` + boleta sublist); 3 invariants (every-type-has-parent,
  classification-matches-seed, boleta canonical). The 24 scattered overlapping business sub-lists +
  the Ftdt-112 / PvtBoleta / NotaDebito.xml:36 drift are documented findings (scoped follow-up).
- `fiscal-tax-document-type-sii-code` — ✅ canonical read is the existing `get#SiiCode`/`get#MoquiCode`;
  3 invariants (code↔id roundtrip over numeric types, boleta canonical, emittable types are valid
  DTE types). Ftdt-112 FindDTE/EmittedDTE drift documented.
- `dte-sent-auth-status` — ✅ `get#SiiAcceptedStatusList` (NC/ND accepted-pair gate); 3 invariants
  (accepted-set canonical+defined, written statuses defined, SII ESTADO targets defined). Predicate
  drift across libro/envio readers documented as legitimately-different questions; corrected the draft
  (FiscalTaxDocumentSentAuth StatusFlowTransitions DO exist).

Four cross-cutting DTE contracts promoted 2026-06-19 (3 new finders + the existing CafDetail view;
8 Spock invariants green; `validateContracts` clean; no behavior changes):
- `dte-codigo-referencia` — ✅ `get#CodigoReferenciaForCodRef`; 3 invariants (enumCode 1/2/3, single
  enumType FtdCodigoReferencia, CodRef→enumId roundtrip). Confirmed the alleged
  `FiscalTaxDocumentCodigoReferencia` variant exists nowhere.
- `dte-trackid-correlation-key` — ✅ `get#FiscalTaxDocumentListByTrackId`; 2 invariants (marcarEnviados#
  Documentos propagates trackId + Ftd-SentAuthUnverified to all members; reconcile finds exactly the
  trackId members).
- `caf-available-folio-read` — ✅ canonical read is the `CafDetail` view; 2 invariants (availableFolios
  formula, Caf text-short type field holds a valid FiscalTaxDocumentType id). Folio-consumption semantics
  (get#Folio needs a crypto-bearing CAF) documented as a finding, not unit-enforced.
- `entity-filter-dte-tenant-scope` — ✅ 1 structural invariant (EntityFilter `filterMap` keys: FTD
  issuer/receiver; DteEnvio + rutEmisor/rutReceptor); `get#DteTenantFilterContext` local wrapper.
  Behavioral visibility is NOT enforced — the shared test user is ADMIN, which bypasses EntityFilters;
  enforcing the HIDDEN half needs a non-admin filtered test user (documented follow-up).

`caf-folio-reservation-key` promoted 2026-06-19 — ✅ `get#FolioPlaceholder` canonical read (identity-tuple
lookup + constructed `${enumCode}-${rutNoDv}-${folio}` id); 3 invariants (id matches constructed key,
get#Folio consumes the lowest Ftd-NotIssued in the active range, identity-tuple unique via the
FiscalTaxDocumentIssuerNumber index). load#CafInternal idempotency is a documented finding (crypto-coupled).
Discovered: get#Folio enforces a 6-month `fechaAutorizacion` cutoff (the `caf-validity-6month-window` draft).

`sii-access-log-audit` promoted 2026-06-20 — ✅ new canonical finder `get#SiiAccessStatusByPurpose`
(`SiiAccessServices.xml`) centralizes the per-(party, purpose) `SiiartSuccess` success/failure partition
the `SiiAccess.xml` reporting screen previously hand-rolled across 4 inline queries; the screen is routed
through it. 4 invariants green (enum taxonomy seeded; success-vs-failure-subtree partition; rows immutable —
`EntityValue.update()` rejects create-only field mutation; finder matches the inline partition incl. the
never-succeeded `ignore-if-empty` all-failures count). Confirmed the `SiiAccessPurpose/AuthenticationType/
Result` enums ARE seeded — inline in the entity `<seed-data>` block (`DteEntities.xml:1502-1527`), not a
`data/` file, which is why a `data/` grep showed nothing.

**Loop L1 — DTE seed/enum cluster (4 light contracts) promoted 2026-06-20** — ✅ 4 new canonical
finders, 11 invariants green, `validateContracts` clean. Batched authoring (one suite run + commit):
- `dte-item-type-extensions` — `get#DteItemTypeByCode` (inbound SII "Otros Impuestos" code → ItemType
  enumId, single-sources the DteLoadServices resolver); 3 seed invariants (markers seeded, tax-family has
  enumCode, code→enumId unique). Marker-literal branches across generation left inline (finding).
- `ftd-forma-pago-enum` — `get#FormaPagoEnumIdFromFmaPago` (FmaPago code ↔ enumId; routed loadDteFromDom,
  keeping its Ftdfp-Credito fallback); 3 invariants (enumCode mapping, Gratuita-is-unique-code-3,
  finder-level round-trip). Silent-default removal deferred (finding).
- `dte-email-processing-status-seed` — `get#DteEmailProcessingStatusList`; routed the FindEmail filter
  dropdown; 2 invariants (status set consistent across the 2 seed files + writer statuses seeded).
- `dte-generation-user-preferences` — `get#DteGenerationPreferences` accessor (single Boolean coercion
  point); unified a value-domain inconsistency (DteCommServices read `FetchEmailFromSiiInCert` via raw
  `type="Boolean"` while 4 others use `== 'true'`) — NOTE this was a style inconsistency, not a behavioral
  bug: Moqui's `type="Boolean"` converter maps the string `'false'`→`false` correctly (only `'true'`/`'y'`
  are true; see framework-guide.md), so both forms agreed for the seeded values; routing single-sources the
  coercion. 3 invariants (keys+ALL_USERS defaults, default values, no-unseeded-read). The 4
  DteGenerationServices reads left inline (finding).
- Caught a regression during the batch: marking the two new finders' inputs `required="true"` turned an
  absent FmaPago/impuestoCode (common on the generate→import round-trip) into a service-validation error
  that broke DteGenerationTests "017 — ROUNDING". Fixed by making the finder inputs optional (empty →
  null → caller fallback), restoring behavior-preservation.

**Loop L2 — DTE test-only/read-only cluster (3 light contracts) promoted 2026-06-20** — ✅ test-only, NO
code changes (every canonical read already existed and resolved). 9 invariants green, `validateContracts`
clean:
- `dte-schema-validation-failure-notification` — `kind: payload` (the gate does NOT resolve a canonical
  read for payload contracts, so no builder service was needed). 2 tests: the seeded NotificationTopic
  shape, and a template→keys guard (every `${var}` in the topic titleTemplate is a declared payload field +
  both required keys referenced) — catches the blank-`${}`-placeholder failure mode from the seed alone.
- `guia-despacho-fiscal-document-extension` — canonical read is the existing `GuiaDespachoDetails` view
  (fixed the YAML to the UNQUALIFIED name the gate requires). 4 tests: IndTraslado / AnulacionGuiaDespachoType
  enum domains + sale-guía→invoice + 1:1-with-FTD as loaded-row invariants. The runtime sale-guía guard is
  inline in generaFactura (finding — needs generation fixtures to unit-test).
- `ftd-sii-action-deadline` — canonical read is the existing `calculate#FechaLimiteAccionSii`; all 8
  consumers (in moit-dte) are read-only, no routing. 3 tests: midnight+9-days, null→null, and the EECA
  maintains the attribute on write (creates a minimal FiscalTaxDocument + attributes, asserts the
  run-before EECA stamped the deadline).

**Loop M1a — Party cluster (2 of 3; counterpart deferred) promoted 2026-06-20** — ✅ 2 real bug fixes +
1 new finder; 6 invariants green; `validateContracts` clean. First loop with code changes on critical
DTE paths — full suite re-verified each fix:
- `party-business-activity-giro` — FIXED the `PartyGiro.isPrimary` token bug: reader `get#GiroPrimario`
  searched `'Primario'` but `create#UnknownOrganization` + 2 test services + 5 seed rows wrote `'Y'`, so
  those parties were never matched as primary (arbitrary fallback). Migrated all service/data writers+seeds
  to `'Primario'` and made the no-primary fallback deterministic (`order-by giroId`). 3 invariants
  (writer-equivalence token + canonical-read; deterministic resolution; business-activity date-window).
  Legacy `'Y'`/`'true'` tokens persist in sibling test fixtures + a demo writer (finding); the token
  invariant is enforced as writer-equivalence, not an all-rows scan.
- `org-internal-role-issuer-discriminator` — NEW `mchile.PartyServices.get#IsPartyOrgInternal` (partyId →
  isOrgInternal); routed the 4 safe service/groovy consumers (loadDteFromDom issuer+receiver,
  DteEnvioProcessing, delete#Dte branch) behavior-preservingly; FIXED a `roleId`→`roleTypeId` typo in
  DteCommServices (inert dead lookup). The 3 DTE-detail screens + the envio list-builder stay inline
  (findings). 3 invariants (finder classification, finder↔direct-query agreement, EngItems group seeding).
**Loop M1b — `counterpart-role-typing` promoted 2026-06-20** — ✅ test-only (the canonical reads/writers
already existed). 3 invariants green; `validateContracts` clean. Counterparts are role-typed by
`mantle.party.PartyRole.roleTypeId` (Customer vs Supplier/Vendor): `counterpartHasMatchingRole`
(create#Counterpart stamps the matching PartyRole), `typeDrivesOrderPartSide` (change#Counterpart sets
customerPartyId vs vendorPartyId by type, tested with a minimal Order+OrderPart fixture), `listFiltersByRole`
(reframed to the ENTITY-level roleTypeId partition — `get#CounterpartList`'s OpenSearch `roles.roleTypeId:`
filter is not unit-testable without Elasticsearch). Findings: create#UnknownOrganization declares a
`roleTypeId` param but stamps no counterpart role (not a canonical writer); 'Vendor' is a documented seller
alias of 'Supplier'.

**Loop M2 — invoice/FTD status cluster (3 contracts) promoted 2026-06-20** — ✅ 1 new finder + 1 consumer
routed; 14 invariants green (5+6+3); `validateContracts` clean. The shared judgment across all three:
enforce the real canonical read/write + data invariants via Spock, and DOCUMENT the divergent
consumers/writers as findings rather than mechanically re-routing them (the routing would be a large,
behaviorally-risky refactor out of proportion to a draft→enforced loop).
- `invoice-status-dte-lifecycle` — canonical read is the existing `get#InvoiceIssuingInfo`
  (DteGenerationServices.xml:634-730): computes `invoiceToStatusId` per DTE-type group + the
  `validStatusIdList` gate. 5 invariants: sales InProcess→Finalized, purchase Received→Approved, invalid
  source rejected, `delete#Dte` reverts an OrgInternal-issued InvoiceFinalized→InvoiceInProcess (built via
  a direct minimal FiscalTaxDocument fixture, NOT the CAF/generation path — avoids the cafId collision with
  sibling classes), and `InvoiceRequiresManualIntervention` seeded. Corrected the draft: dropped the false
  `InvoiceFinalized@412` writer claim; the two groovy-script writers (loadDteFromDom→InvoiceCancelled,
  generaEnvioAceptacionComercial→InvoiceApproved) and the 3 divergent selection screens (Facturacion even
  filters on payment statuses) are findings, not routed.
- `ftd-modification-status` — NEW `get#FiscalTaxDocumentModificationState` finder (DteInfoServices.xml:154-175;
  in fiscalTaxDocumentId → modificationStatusId/modificationAmount/isModified/isRevoked); routed the
  `cancel#Dte` anulación guard through it (was reading the raw attribute). 3 invariants: Ftdms* StatusItems
  defined, status matches the aggregate amount (driven via the canonical writer
  `process#ModificationReferencesForDte` → finder read-back), and revoked/modified DTE cannot be anulled
  (real end-to-end `cancel#Dte` rejection). The guard is in `cancel#Dte`, NOT a non-existent
  `generate#AnulacionFromDte` (draft correction). Cascade-amount behavior remains covered by
  DteModificationCascadeTests (not duplicated).
- `fiscal-tax-document-content-type` — canonical read `get#DteContent` + canonical writer `store#DteContent`
  (both existing). DROPPED the proposed `create#DteContentForFiscalTaxDocument` wrapper — `store#DteContent`
  already IS the wrapper. 3 invariants: every FiscalTaxDocumentContent enumId ∈ TaxDocumentContentType (+ the
  8 enum values seeded), a Ftdct-Xml blob round-trips through store/get and is located BY ENUM not extension
  (proven by storing a second blob under Ftdct-Misc, via the `dbresource://` scheme so it rolls back
  in-tx), and a written row carries exactly the requested enum. The ~13 direct create sites + ~9 hand-rolled
  reads (drift) and the cedible-only-for-sale rule (lives in generation groovy) are findings.

**Loop M3 — DTE config/content/dispatch cluster (4 contracts) promoted 2026-06-21** — ✅ 2 new finders;
12 invariants green (2+3+4+3); `validateContracts` clean; suite green first try (M2 lessons applied — unique
sequence bases, plain @Unroll names, valid mod-11 RUTs). Surfaced one real import-path BUG (documented as a
finding, not fixed in-loop).
- `dte-content-storage-base-url` (payload) — enforces only the MoquiChile-testable surface: the BASE
  get#DocumentStorageBaseUrl env-or-default resolver (DteInternalServices.xml:796) + the seeded
  moit.dte.DocumentStorageBaseUrl PartySettingType. The real per-party/PrtOrgRollup/tenant resolution is the
  moit-utils OVERRIDE (not loaded in this suite) — inherits-up-PrtOrgRollup + content-io-routing are
  cross-component/source-scan findings. 2 invariants.
- `dte-import-owner-selection-setting` — canonical read get#PartyIdProcessingDetailForEnvio. 3 invariants:
  DteLoadUse*AsOwner Y/N seed, issuer+receiver owner mutual-exclusivity hard-error, owner walks PrtOrgRollup to
  the tenant top-ancestor. **BUG finding:** DteLoadUseIssuerAsOwner is seeded but NEVER read (the finder reads
  DteLoadUseReceiverAsOwner on BOTH parties, :641/:645) — the issuer flag does nothing; fix is a focused
  import-path change, documented rather than enforced. No canonical_writers (seed + framework value-write).
- `dte-envio-type-enum` — NEW get#ValidEnvioTypeList finder (DteEnvioServices.xml:615-636). 3 invariants:
  every writer/reader envioTypeEnumId literal is a defined DteEnvioType member, and every INBOUND enumCode
  resolves to a process#<enumCode> service (send-only EnviaBoleta + generate-only RegistroConsumoFolios
  excluded by design) via ec.service.isServiceDefined. Writers named honestly (store#ReceivedEnvio +
  genera#/generate# envelope creators).
- `referencia-dte-type-discriminator` — NEW get#ReferencesForDocument finder (DteReferenceServices.xml:176-191).
  3 invariants: persisted referenciaTypeEnumId ∈ ReferenciaDteType (not the in-memory-only RefDteTypeFactura),
  populated FK matches the discriminator, and each add#*Reference writer sets the matching discriminator.
  Corrected the draft's writer name (add#NotaDebitoReference, not add#FiscalTaxDocReference). Findings: the dead
  RefDteTypeReturn / `returnId` screen filters were deleted 2026-06-22 (Returns→NC flow confirmed defunct — see
  resolved B2); ReferenciaDte.fiscalTaxDocumentId is overloaded (owner key + FiscalTaxDocument target FK);
  loadDteFromDom groovy writer documented (not noun-resolvable).

**Loop M4 — Payment/GL/tax cluster (3 of 4 promoted; 1 deferred) 2026-06-21** — ✅ 1 finder extracted;
15 invariants green (3+10+2); `validateContracts` clean.
- `chile-vat-rate-iva-line` — canonical read get#VatTaxRate (==0.19). 3 invariants: rate is 0.19;
  calculate#SalesTaxForInvoice writes an ItemVatTax/CL_SII line; recompute yields exactly one VAT line (prior
  ItemSalesTax/ItemVatTax deleted first). The "no hard-coded *0.19" half is a source-scan finding. Fixture is
  light — calculate#SalesTaxForInvoice needs only two bare parties + an afecto ItemSales line (no cert/CAF).
- `payment-instrument-chile-enum` — EXTRACTED a pure finder get#PaymentMethodInfoForInstrument
  (paymentInstrumentEnumId -> medioPago/formaPago) out of the invoice-keyed get#PaymentMethodInfo, which now
  delegates to it (behavior byte-for-byte preserved). 2 invariants: the 3 DTE extension Pi* enums seeded; every
  POS instrument maps to its expected SII pair (EF/1, TC/2, CH/1, CF/2, LT/2, PE/1) with an OT/3 fallback.
  Findings: PiDebitCard is unmapped (OT/3 fallback — correct code is a domain decision, not guessed); the POS
  check-instrument BankAccountCheck behavior + the date-check/letra POS gap are integration concerns; corrected
  the writer noun (getTransactionResult#Webpay).
- `invoice-item-dte-rounding-reconciliation` (payload) — 2 invariants: ItemDteRoundingAdjust ItemType seeded;
  enforce#RoundedTotalInvoiceItem reconciles a CLP invoice's item lines to the per-line rounded integer via the
  ItemDteRoundingAdjust child (driven directly with a CLP invoice + one off-by-rounding ItemSales line — needs
  two bare parties for create#Invoice). Finding/gap: dteQuantity/dteAmount are preserved only on the
  parseDte->create#InvoiceFromDte import path; the enforce services don't persist them and OrderItem isn't even
  extended with those fields.
- **RELOCATED `productstore-payment-glaccount-mapping` -> moit-utils (2026-06-22).** The entity + view live in
  moit-utils (which depends-on MoquiChile — inverted ownership), so per the cross-ownership doctrine the contract
  now lives at moit-utils/.agent-os/contracts/productstore-payment-glaccount-mapping.yml (enforced; payload). The
  wrong mchile./tfpos. package prefixes (15 refs across SaleServices/TillServices + 3 Orders screens) were
  corrected to moitutils. as a shipped fix. The MoquiChile draft was removed. Enforced invariant: open#Till
  requires a PiCash mapping; FK validity is DB-enforced; voucher/cash-change behavioral invariants are findings.

**Loop M5 — Currency chain (3 contracts) promoted 2026-06-22** — ✅ no extractions (both finders already
existed); 13 invariants green (4+5+4); `validateContracts` clean. Surfaced two period-math inconsistencies
(documented findings, not fixed in-loop).
- `chile-currency-exchange-rate` (payload) — entity mchile.currency.Exchangerate (MoquiChile). 4 invariants:
  factor not-null; get#ExchangerateValues rejects non-CLP target; set#ExchangerateValue stores MchXrtDefault;
  LOCAL set->get round-trip (the remote fetch#ExchangerateValuesFromMoit HTTP leg is an integration-boundary
  finding). Cross-component consumer CrcDetail.xml referenced via component:// so the gate resolves it.
- `bcentral-dataseries-mapping` (payload) — canonical read get#ExchangerateDataSeriesDetail (existing) maps
  CLF/CLM/USD -> F073.* under CHLBCENTRAL. 3 invariants: series resolves for the 3 currencies (tests create the
  DataSeries fixture — F073.* rows are SOAP-created at runtime, not seeded), CHLBCENTRAL party seeded,
  DataSeriesValue keyed by (dataSeriesId, date). The F073 mapping is a code literal pinned at the finder
  boundary; the SOAP producers are an integration boundary.
- `chile-special-currency-period-semantics` — canonical read get#ExchangeratePeriodDates (existing). 4
  invariants: CLM monthly window (writer); CLF day-10 anchor (asserted on the FINDER); CLA = CLM*12 (derived,
  never stored — uses a current date since get#ExchangeRate rejects far-future dates); finder==writer window
  for CLM (day<=9, where they incidentally coincide). **Finding (corrected 2026-06-22):** the writer
  (set#ExchangerateValue, per-observation validity window: CLF/UF daily, CLM monthly) and the finder
  (get#ExchangeratePeriodDates, iterator period boundaries: month-stepped, 10th-anchored) are INTENTIONALLY
  distinct roles — the finder is used only by the rate-range iterator, never the writer/get#ExchangeRate. An
  earlier "route the writer through the finder" recommendation was withdrawn (it would corrupt the daily-UF
  and manual-entry windows). No code change — see the contract findings.

**Loop M6 — Geo/holiday cluster (2 contracts) promoted 2026-06-22** — ✅ fixed a 3-defect dead-code finder +
extracted 1 finder (routed 3 consumers); 8 invariants green (4+4); `validateContracts` clean.
- `chile-comuna-region-geo-resolution` — canonical read find#Comuna (existing). 4 invariants: comuna resolves
  via the GEOT_MUNICIPALITY/GAT_REGIONS/CHL triplet; region resolves (find#Region); alt-name 'coyhaique'->
  'Coihaique' normalizes to the same geoId; comuna geoId forward/reverse round-trip. **Fixed find#Region's
  THREE defects** (it was dead code, 0 callers): undefined-var NPE (nombresAlternativosComunas ->
  nombresAlternativosRegiones), missing geoId out-parameter, and wrong assoc type (GAT_REGIONS -> the
  region-level GAT_ADMIN_REGIONS — regions associate to CHL via GAT_ADMIN_REGIONS, comunas via GAT_REGIONS).
  Findings: the alt-name map is not yet a single shared source (find#Comuna + find#Region hold separate maps);
  pre-existing bareword bugs in two find#Comuna map entries ('santiago oeste'/'valparaiso') — tests avoid them.
- `chile-holiday-workeffort` — EXTRACTED find#HolidaysOnDate (the canonical read) from the inline holiday
  lookups in BusinessHoursServices.xml (is#BusinessTime x2 + get#BusinessMinutesBetween had TWO divergent
  OR-builders, makeCondition vs .disjunction(), confirmed equivalent and routed through the finder). 4
  invariants: holiday WorkEffort canonical shape (CHL_<year>_<enumId>, WepHoliday/WetEvent, allDayStart);
  enumId is a HolidaysChile member; create#YearHolidays idempotent; find#HolidaysOnDate resolves by date.
  (2026 yields ~17 holiday rows — some HolidaysChile members are conditional/year-specific.)

## OPEN BACKLOG — resolve before moving to the next workstream (as of 2026-06-22)

This is the authoritative remaining-work list for MoquiChile data contracts. It has two parts: (1) the 8
contracts still at `status: draft` to drive to `enforced`, and (2) the deferred follow-up remediations on
already-`enforced` contracts (each is also recorded in its own contract's `findings:`). Two items are BLOCKED
on a product/domain decision and cannot proceed until answered.

### RESOLVED — both unblocked by a domain decision on 2026-06-22
- **B1 · PiDebitCard → SII medioPago = TD/1** (`payment-instrument-chile-enum`): DONE. PiDebitCard now maps to
  (medioPago=TD, formaPago=1 — débito is contado) in `get#PaymentMethodInfoForInstrument`; asserted in
  `everyInstrumentMapsToFormaPago`. OT/3 fallback now applies only to a genuinely unmapped instrument.
- **B2 · RefDteTypeReturn Returns→NotaCredito flow = DEAD, deleted** (`referencia-dte-type-discriminator`): DONE.
  The Returns→NC reference flow was confirmed defunct and the dead branches were deleted (not restored):
  removed NotaCredito/VerReferencias.xml (whole screen) + the orphaned `verReferencias`/`verRefNotaDebito`
  transitions + the broken `codRef` lookup in DetalleFacturaNotaCredito.xml. NC/ND generation + the live
  fiscalTaxDocumentId-keyed reference views are intact; `RefDteTypeReturn` now has zero references.

### Part 1 — COMPLETE (the 1 remaining draft is a deliberate defer)
- **DEFERRED (kept draft):** `sii-token-session-credential` — NOT unit-enforceable (token minting needs live SII
  SOAP + cert; cookie format inline-duplicated; no test seam). Cover via integration/e2e if needed. See its header.
- **DONE — SII sentinel (enforced 2026-06-22):** ~~`sii-sentinel-rut`~~ (new `get#SiiSentinel` finder anchors
  `60803000-K`→CL_SII to seed + reserved-RUT predicate; case-insensitive K; routing/issuer/import invariants
  asserted via the finder's predicates — the ~22 hard-coded literal sites are an un-routed-consumer drift finding).
- **DONE — Till cluster (enforced 2026-06-22):** ~~`till-shift-lifecycle-status`~~ (check#TillOpen gate +
  open/stop/close#Till guards; es-localized guard messages; close#Till deep-ledger positive path asserted at the
  guard level), ~~`till-shift-document-status-type`~~ (get#TillClosingInfo 8-cell composite; unknown pair is
  FK-blocked so exhaustiveness tested positively; FinancialTasksServices switch triplication is a drift finding).
- **DONE (enforced 2026-06-22):** ~~`boleta-net-gross-xml-indicator`~~ (test-only; emit/parse IndMntNeto path
  mismatch flagged as latent finding), ~~`fiscal-tax-document-term-extension`~~ (new FiscalTaxDocumentTermDetail
  view-entity as canonical read; grouping loop left inline by design), ~~`postal-tax-contact-purpose`~~
  (get#ReceiverInfo canonical read; create#Counterpart non-PostalTax gap is a finding),
  ~~`product-barcode-identification`~~ (fixed dead `tfpos.`→`mchile.` prefix bug in ProductServices.xml +
  seeded PidtCode39; add#OrderItemByBarcode hand-roll is a finding).

### Part 2 — follow-up remediations on enforced contracts
Consumer-routing / drift cleanup (route hand-rolled reads through the canonical read — each carries some
critical-path behavior risk, hence deferred):
- **F1 · invoice-status-dte-lifecycle — ✅ DONE 2026-06-22.** Extracted `get#BillableInvoiceStatusList`
  (canonical sales/purchase issuable-status lists, single definition). Routed the issuance gate
  `get#InvoiceIssuingInfo` through it (killed 7 duplicated inline `validStatusIdList` copies + a stray
  duplicate `InvoiceSent`). Routed `LoadDte.xml` through it (`statusId in list`, was `not-equals
  InvoiceCancelled` — equivalent: the query is InvoiceSales-only and the 6 sales statuses are the complete
  non-cancelled outgoing set). Found + removed a REAL defect: Facturacion's 4 `Pmnt*` econditions were DEAD
  (statusTypeId=Payment never matches an Invoice row); cleaned Boletas' dead commented block too. Facturacion
  (InProcess,PmtRecvd) and Boletas (InProcess) kept as intentional product SUBSETS — not expanded to the full
  issuable list (a product decision, not a refactor). New invariants `billable-status-list-canonical` +
  `billable-list-matches-gate-and-excludes-cancelled`.
- **F2 · fiscal-tax-document-content-type — 🟡 PARTIAL 2026-06-22.** Routed the 6 low-risk SCREEN download
  transitions (EmittedDTE / EmittedBOLETAS / FindBoletas, pdf+xml) through `get#DteContent` (behavior-preserving;
  eliminates the screen read-drift). STILL DEFERRED (the Large/risky core): the ~13 direct
  `create#FiscalTaxDocumentContent` writers (they pass a pre-built `contentLocation`; `store#DteContent` *builds*
  the location enum→extension, so routing them is genuine blob-storage-relocation risk — needs per-site location
  equivalence proof + integration tests) and the 6 envio-assembly / import groovy+XML reads
  (generaEnvioDte/Boleta/AceptacionComercial, loadDteFromDom, DteEnvioServices, DteInfoServices — critical-path risk).
- **F3 · dte-doc-type-business-classification-lists — ✅ DONE (closed as bounded) 2026-06-22.** A full consumer
  sweep showed the "converge ~24 lists" goal is mostly a NON-GOAL: every list except boleta is irreducibly
  OVERLAPPING (Ftdt-56 ∈ nota∩referenced, Ftdt-39/41 ∈ boleta∩detail-only, Ftdt-110/111/112 ∈ export∩nota∩ref-validity,
  Ftdt-45/46 ∈ compra∩venta, Ftdt-50/52 ∈ guia∩cedible-excl), and several are not membership sets at all
  (reference-validity MAPS, the cedible regulatory rule, libro report unions) — extending the finder would create
  ambiguity. Enforced scope (parent classification + boleta) is the correct boundary. Routed the one clean win
  (EmittedBOLETAS screen boleta filter → classification.boleta); the 4 hot-path boleta checks stay inline by
  design (SII-complete + invariant-pinned + finder-query cost — documented exception in the contract).
- **F4 · dte-item-type-extensions — ✅ DONE 2026-06-22.** Verified the contract core is ALREADY complete:
  the canonical inbound resolver `get#DteItemTypeByCode` (DteInternalServices.xml:394) single-sources the
  SII enumCode→enumId mapping and `DteLoadServices.xml:667` routes through it; 3 invariants green. Fixed the
  contract's stale `PROPOSED` canonical_read marker (the finder exists). The "route DTE-generation consumers
  through a marker-set finder" follow-up is a documented **NON-GOAL**: the marker enumIds appear only as
  specific-enumId branches (each routes to a different DTE field), specific-marker writers, and heterogeneous
  exclusion lists — there is no uniform membership test to consolidate, so a set finder has no clean call site
  and would change behavior or add pointless indirection. Closed as not-worth-doing.
- **F5 · org-internal-role — ✅ DONE 2026-06-22.** Routed the 3 DTE-detail screens (DetalleBoleta/DetalleFactura/
  DetalleFacturaNotaDebito) through `get#IsPartyOrgInternal` (consolidated duplicate checks) + removed dead
  `DteCommServices.xml:154-155` lookups. DEFERRED: the `DteEnvioServices.xml:26` LIST-builder (per-party finder
  can't serve a bulk query — needs a new `get#OrgInternalPartyList`).
- **F6 — ✅ A & C DONE 2026-06-22; B deferred.** A) routed 4 `getPreference('mchile.dte.*')` reads in
  get#InvoiceItemsForDte/get#OrderItemsForDte → `get#DteGenerationPreferences`. C) routed `verifica#EnvioEnSii`
  RSC/RFR/RCT status map → `get#SiiEstadoMapping`. DEFERRED B (caf-available-folio-read): the CafDetail screen
  only *displays* folios; no real hand-rolled compute to route — needs a UI refactor, not a routing change.

Cross-component (other repos):
- **F7 · national-tax-identifier-lookup — 🔍 AUDITED + HARDENED 2026-06-22 (adversarially verified + full-path
  traced).** The type-id-set invariant HOLDS at every cross-component reader (no wrong/order-dependent set), so
  mechanical view-routing is low-value. Tenant-scoping trace: the DTE-issuing API receiver (BOTH V1.1.2 and
  V1.1.3) is resolved by the shared, OWNER-SCOPED, duplicate-safe `get#PartyIdByRut` in the import path
  (`generaFactura`→`load#DteFromDom`→`loadDteFromDom:107`), and `loadDteFromDom:180-189` RECONCILES any pre-set
  receiver (mismatch→error→rollback) → **no silent cross-tenant bind** (an earlier note here overstated this as a
  confirmed bug — corrected). 4 of 5 flagged sites refuted; the 5th (V1.1.3 unscoped `limit=1` pre-lookup) is
  fully backstopped but could cause a SPURIOUS mismatch failure under cross-tenant RUT duplication → **HARDENED**:
  scoped that pre-lookup to the issuer org tree (robustness, not security). Cosmetic view-routing of the rest: not worth doing.

Test-coverage / infrastructure:
- **F8 · entity-filter-dte-tenant-scope** — enforce the HIDDEN behavioral half (needs a non-admin
  MANTLE_USER_ORG test user; test-data addition). Medium.
- **F9 · guia-despacho — ✅ DONE 2026-06-22.** Extracted the inline `tipoDte=='52'` traslado guard from
  generaFactura.groovy into `validate#GuiaDespachoTraslado` (DteInternalServices.xml: indTraslado required +
  sale traslado IndTraslado-1/-9 requires invoiceId); routed the script through it (behavior-preserving);
  new data-driven invariant `sale-guia-guard-service-enforced` (5 cases, suite green incl. guía generation).
- **F10 · dte-schema-validation-failure-notification — ✅ DONE 2026-06-22.** Extracted the canonical builder
  `get#SchemaValidationFailureNotificationMessage` (REQUIRES invalidDteCount+issuerCount → a producer omitting a
  title key now fails at the service boundary, not as a blank `${}` title); routed the inline producer through it;
  new invariant `builder-requires-title-keys` (3/3 green, full suite clean). The end-to-end schema-failure-branch
  fixture remains covered by the envio suite.

Low-priority polish:
- **F11 · party-business-activity-giro — ✅ DONE (part a) 2026-06-22.** Cleaned 7 legacy `isPrimary='Y'`→`'Primario'`
  in 4 test fixtures (get#GiroPrimario tolerates legacy via fallback, so behavior-preserving). DEFERRED: part (b)
  smart-constructor (`upsert#PrimaryPartyGiro`, PROPOSED) + 9 more `'Y'` giro tokens in other DTE test files
  (DteGenerationTests, DteEnvioSignatureTests, BoletaNetGross, InvoiceStatusDteLifecycle) — a follow-up sweep.
- **F12 · counterpart-role-typing — ✅ DONE 2026-06-22.** REAL gap fixed: `create#UnknownOrganization` now stamps
  PartyRole[roleTypeId] when supplied (idempotent guard — it is find-or-create, so a re-imported party may already
  carry the role). New invariant `unknown-org-stamps-role` + test `unknownOrgStampsSuppliedRole`; contract finding
  flipped to RESOLVED; create#UnknownOrganization added as a canonical writer.

> **Remaining Part 2:** F2 (PARTIAL — screen reads routed; blob writers + envio reads deferred),
> F8 (test-infra — non-admin MANTLE_USER_ORG hidden-half). See above. (F1, F3, F4, F5, F6-A/C, F7-audited+hardened, F9, F10, F11-a, F12 done.)
> **TEST-HYGIENE FINDING — RESOLVED 2026-06-23.** ~7 DTE test classes shared the reserved RUT `88888888-8`
> and committed their fixtures, so suite runs were FLAKY under reordering (a check#Rut "Duplicated Rut
> 88888888-8" collision left a transaction rollback-only and cascaded into the next class — seen
> intermittently in DteGenerationRoundingTests / InvoiceGrossNetMode). FIX: assigned each class a distinct
> valid RUT (DVs computed via the mod-11 algorithm, K-free): only `DteGenerationRoundingTests` keeps
> `88888888-8`; `DteGenerationTests`→`81000001-5`, `DteNetBrutoEquivalenceTests`→`81000002-3`,
> `DteHalfPesoIntegrationTests`→`81000003-1`, `DteFolioTestServicesTests`→`81000005-8`,
> `InvoiceGrossNetModeContractTests`→`81000006-6`, `PostalTaxContactPurposeContractTests`→`81000007-4`.
> No two classes now commit the same RUT; verified by two consecutive clean full-suite runs (525 tests,
> 0 failures, stable ~1m20s, no rollback-only hang).

> Cross-component note: the currency `period-semantics` writer/finder distinction and the
> `productstore-payment-glaccount-mapping` relocation are DONE (2026-06-22); the latter now lives in
> moit-utils (one enforced invariant there; its own voucher/cash-change behavioral follow-ups tracked in the
> moit-utils contract). The moit-utils suite's new `open#Till` test must be confirmed green in CI.
