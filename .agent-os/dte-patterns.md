# DTE Generation Patterns

This document captures patterns and gotchas specific to Chilean DTE (Documento Tributario Electrónico) generation in the MoquiChile component.

## MntTotal Calculation Modes

DTE generation supports two XML output modes, each with different MntTotal calculation logic:

### Net XML Mode (`generarXmlMontosNetos=true` / `generarXmlMontosBrutos=false`)

In net XML mode, MontoItems contain **net** (pre-tax) amounts:

```
MntTotal = MntNeto + IVA
```

Where:
- `MntNeto` = Sum of individually rounded net MontoItems (`totalNetoRounded`)
- `IVA` = round(MntNeto × 0.19)

**Critical**: Use `totalNetoRounded` (sum of rounded items), NOT `totalNeto` (sum of unrounded amounts).

### Gross XML Mode (`generarXmlMontosNetos=false` / `generarXmlMontosBrutos=true`)

In gross XML mode, MontoItems contain **gross** (tax-included) amounts:

```
MntTotal = Sum of gross MontoItems
```

Then derive MntNeto and IVA **backwards**:
1. Start with `candidateNet = MntTotal / 1.19`
2. Search ±10 pesos to find exact solution where `candidateNet + round(candidateNet × 0.19) = MntTotal`
3. If no exact solution exists, use closest approximation and log warning

**Why this approach**: The SII requires MntNeto + IVA = MntTotal. Due to item-level rounding, this equality may not naturally hold, so we adjust MntNeto/IVA to satisfy it.

---

## Net-to-Gross Price Conversion

When input prices are net (`preciosIncluyenIva=false`) but output is gross XML:

```groovy
// CORRECT: Round intermediate result to avoid floating-point precision issues
priceItem = (netPrice * IVA_FACTOR).setScale(6, RoundingMode.HALF_UP)
totalItem = (quantity * priceItem).setScale(0, RoundingMode.HALF_UP)

// WRONG: Direct multiplication causes precision loss
// 836.134453 × 1.19 = 994.999999... instead of 995.000000
priceItem = netPrice * IVA_FACTOR  // May produce 994.999999...
```

The 6-decimal precision ensures proper rounding when the result is close to a whole number.

---

## Half-Peso Unit Price Handling (ajusteDecimal)

When unit prices result in non-integer line totals (e.g., qty=3 × 16806.5 = 50419.5), the EECA `enforce#RoundedTotalOrderItem` creates an `ItemDteRoundingAdjust` sub-item with `ajusteDecimal` to make the total round correctly.

### How It Works

1. **EECA triggers** on OrderItem create/update when `(quantity × unitAmount) % 1 != 0`
2. **Creates sub-item** with `itemTypeEnumId="ItemDteRoundingAdjust"` and `ajusteDecimal` field
3. **Net total becomes rounded**: 50419.5 + 0.5 = 50420

### Gross Mode: Always Skip ajusteDecimal + Post-hoc Adjustment

In `prepareDetails()`, gross mode **always skips** `ajusteDecimal`. The natural gross rounding `round(qty × grossPrice, 0)` produces the correct MontoItem in most cases. Any ±1 peso discrepancy is corrected by a **post-hoc adjustment** in `generaFactura.groovy`.

```groovy
// prepareDetails() gross mode: always skip ajusteDecimal
priceItem = (priceItem * (1+vatTaxRate)).setScale(6, RoundingMode.HALF_UP)
totalItem = ((quantity ?: 1) * priceItem).setScale(0, RoundingMode.HALF_UP)
```

**Why skip ajusteDecimal in gross mode?** Two sources of `ItemDteRoundingAdjust` exist, and neither benefits from gross scaling:

| Source | ajusteDecimal Purpose | Gross Scaling Effect |
|--------|----------------------|---------------------|
| **EECA** (orders) | Rounds non-integer net total (50419.5 → 50420) | ×1.19 may push gross MontoItem ±1 from correct value |
| **DTE import** (Boletas) | Bridges net+IVA to MntTotal gap | ×1.19 corrupts the natural gross rounding |

**Post-hoc adjustment** (`generaFactura.groovy`, before totalInvoice calculation): compares sum of gross MontoItems against `invoice.invoiceTotal`. If off by ±N pesos (N = item count), adjusts the **largest MontoItem**:

```groovy
if (generarXmlMontosBrutos && invoice) {
    BigDecimal expectedTotal = invoice.invoiceTotal.setScale(0, RoundingMode.HALF_UP)
    BigDecimal computedGross = (totalBrutoRounded?:0) + (totalExento?:0) - ...
    BigDecimal diff = expectedTotal - computedGross.setScale(0, RoundingMode.HALF_UP)
    if (diff != 0 && diff.abs() <= detalleList.size()) {
        // Adjust largest MontoItem to match invoice total
        largestDetalle.montoItem += diff
        totalBrutoRounded += diff
    }
}
```

**Example — EECA order with half-peso price:**
- Net: qty=3 × 16806.5, ajusteDecimal=0.5, invoiceTotal=60000
- Gross without ajuste: round(3 × 19999.735) = 59999
- Post-hoc: diff = 60000 - 59999 = 1 → adjust largest MontoItem +1 → 60000 ✓

**Example — Boleta import round-trip:**
- Original Boleta: PrcItem=1701, QtyItem=4, MontoItem=6804
- Import: netPrice=1429.41176, ajusteDecimal=0.52, invoiceTotal=10112
- Gross without ajuste: round(4 × 1700.999994) = 6804 → total=10112
- Post-hoc: diff = 0 → no adjustment needed ✓

### Invoice-Side Rounding: enforce#RoundedTotalInvoiceItem

Unlike orders (which use an EECA), invoices get rounding adjustments **during DTE generation** via `enforce#RoundedTotalInvoiceItem`. This service is called in `generate#DteFromInvoice` **before** `get#InvoiceDisplayInfo` so that `invoice.invoiceTotal` includes the adjustments.

**Why not an EECA?** Invoice items are created in many contexts (non-DTE invoices, foreign currency, etc.). Rounding adjustments are only needed for CLP invoices destined for DTE generation.

**Critical: enforce is SKIPPED for gross mode DTEs.** The gross conversion handles rounding naturally via `round(qty × grossPrice)`, and any residual ±1 peso error is corrected by the post-hoc adjustment.

### Issue Date (`fechaEmisión` / FchEmis) derivation and override

The DTE issue date is **not** a free parameter of `generate#DteFromInvoice` — it is derived from the
source invoice. `get#InvoiceIssuingInfo` sets `fechaEmision = invoice.invoiceDate` (out-map into
`context`), and that `context.fechaEmision` is what flows into `generate#FacturaInternal` /
`generate#Boleta` as the XML `FchEmis`. So by default **DTE date = invoice date**.

To let a caller override the issue date (e.g. NC de devolución "sobrescribir la fecha", ticket 101724),
`generate#DteFromInvoice` accepts an optional **`fechaEmisionOverride`** (Timestamp). When set, it must
be applied **right after `get#InvoiceIssuingInfo`** by (a) `set field="fechaEmision"` from the override
(so the value threaded downstream is the override) and (b) persisting it back with
`update#…Invoice invoiceDate:override` **before `get#InvoiceDisplayInfo` re-reads the invoice** — same
ordering gotcha as `enforce#RoundedTotalInvoiceItem` above. This keeps the DTE `FchEmis` and the invoice
date equal, matching the empty/prefilled NC flows (`create#CreditMemoFromExistingDte`, which threads its
`fechaEmision` param straight to `invoiceDate`).

**Naming convention:** per-document optional overrides on `generate#DteFromInvoice` use an `*Override`
suffix — `fechaVencimientoOverride`, `medioPagoOverride`, `formaPagoEnumIdOverride`, and
`fechaEmisionOverride`. All are optional and absent = derive-from-invoice; existing callers are
unaffected.

### Tax Recalculation Must Be Skipped for Gross-Mode NC/ND

In `generate#DteFromInvoice`, `calculate#SalesTaxForInvoice` is called for Credit/Debit Memos to compute IVA. **This must be skipped when `useGrossMode=true`.**

**Why?** For gross-mode imports (Boletas), the `ItemDteRoundingAdjust` modifies the net amount. Recalculating IVA from the adjusted net produces a different value than the original DTE's IVA:
- Original Boleta: MntNeto=3176, IVA=603, MntTotal=3780
- Import adjustment: 0.53 → adjusted net sum ≈ 3177
- Recalculated IVA: round(3177 × 0.19) = 604 (wrong, should be 603)
- This causes invoice total to become 3781 instead of 3780

```xml
<if condition="skipSalesTaxCalculation || useGrossMode"><then>
    <log message="Skipping Tax calculation for invoice ${invoiceId}${useGrossMode ? ' (gross mode)' : ''}"/>
</then><else>
    <service-call name="mchile.TaxServices.calculate#SalesTaxForInvoice" in-map="[invoiceId:invoiceId]"/>
</else></if>
```

**Flow (net mode — Facturas, Notas de Crédito referencing Facturas):**
```
generate#DteFromInvoice
  → enforce#RoundedTotalInvoiceItem    ← creates adjustments
  → get#InvoiceDisplayInfo             ← invoiceTotal now includes adjustments
  → calculate#SalesTaxForInvoice       ← recalculates IVA (net mode only)
  → get#InvoiceItemsForDte             ← picks up ItemDteRoundingAdjust subitems → sets ajusteDecimal
  → prepareDetails()                   ← includes ajusteDecimal → totalNeto == totalNetoRounded
  → generaFactura.groovy               ← validation passes
```

**Flow (gross mode — Boletas, NCs referencing Boletas):**
```
generate#DteFromInvoice
  → [skip enforce]                     ← no new adjustments created
  → get#InvoiceDisplayInfo             ← invoiceTotal includes import adjustments + original IVA
  → [skip tax recalculation]           ← preserves original DTE's IVA
  → get#InvoiceItemsForDte             ← import adjustments may exist as ajusteDecimal
  → prepareDetails()                   ← skips ajusteDecimal in gross, round(qty×gross) is natural
  → generaFactura.groovy               ← post-hoc adjustment if needed, backward derivation of MntNeto/IVA
```

**Note**: Existing `ItemDteRoundingAdjust` items from Boleta imports are NOT deleted. They remain on the invoice but are ignored by `prepareDetails()` in gross mode. The post-hoc adjustment in `generaFactura.groovy` ensures the correct total regardless.

**Idempotent**: `enforce#RoundedTotalInvoiceItem` deletes all existing `ItemDteRoundingAdjust` items before creating new ones (net mode only), safe for DTE generation retries.

### The IVA-Mismatch Guard and the "Verbatim / No-Normalize" Contract

The generator **always derives IVA from the details** (`calculatedIva = round(totalNetoRounded × vatTaxRate)`); a caller/detail-supplied `totalIva` is only used to **validate**, never to override. In `generaFactura.groovy` the finalization block rejects an over-stated IVA:

```groovy
} else if (!skipIvaMismatchCalculation && (totalIva - calculatedIva) > 0) {
    ec.message.addError("Error en Iva, recibido de detalles: ${totalIva}, calculado: ${calculatedIva}")
}
```

Note the guard fires **only when `totalIva > calculatedIva`** (over-, not under-statement), and only when `skipIvaMismatchCalculation` is false. (Type 43 / liquidación is a special case just above it: the net-derived value always wins and drift only warns; exports 110/111/112 and full-retention 46/61/56 skip the default-to-`calculatedIva` entirely.)

**Two flags together = the "verbatim / literal" (no-normalize) mode.** They are independent and address different stages, so a true "trust my totals" emission needs **both**:

| Flag | Consumed at | Effect |
|------|-------------|--------|
| `skipSalesTaxCalculation` | `generate#DteFromInvoice` (`DteGenerationServices.xml`) | Skip `calculate#SalesTaxForInvoice` — do NOT regenerate the IVA `InvoiceItem` line from the net; keep the invoice's existing tax rows |
| `skipIvaMismatchCalculation` | `generaFactura.groovy` finalization | Skip the over-IVA rejection above — emit the stored IVA even if it differs from `neto × tasa` |

`skipSalesTaxCalculation` also short-circuits implicitly under `useGrossMode && hasExistingVat` or `hasExistingRetention` (see the gross-mode section above) — the explicit flag is the manual override.

**Who sets them today:**
- **UI** — `CreditMemoDetail.xml` (and the ND twin) offer paired buttons: *"Crear Nota de Crédito"* (normalize, no flags) vs *"Crear Nota de Crédito (literal)"* (`createCreditNoteVerbatim`, both flags). Same pairing for the draft-PDF download. "literal" is the ES localization of "Verbatim" (`l10n-moit-erp.xml`).
- **Programmatic** — `cancel#Dte` hardcodes both flags when generating the annulment NC/ND (the memo's lines are copied verbatim from the original document via `copyItemsFromReference`, so they must not be re-normalized).

**When to use:** verbatim mode is for documents whose totals are authoritative and must be emitted to the peso — items copied verbatim from a referenced document, hand-adjusted rounding, or totals computed by an external system. Default (normalize) for everything else. See also the SII's own tolerance for content-level IVA mismatches in `moit-erp/.agent-os/modules/dte-sii-module.md` — the SII accepts them, but this generator still rejects an over-IVA unless the flag is set. The REST **API Emisión does not expose either flag** (only the UI and `cancel#Dte` do); exposing a controlled `montosLiterales` parameter is proposed in ticket 103562.

### NC/ND Gross Mode Inheritance via Invoice.montosBrutos

When generating a Nota de Crédito or Nota de Débito, the document must use the same gross/net mode as the referenced DTE. This is tracked by the `Invoice.montosBrutos` field (text-indicator: `"Y"` = gross, `"N"` = net).

**Setting the field:**
- **DTE generation** (`generate#DteFromInvoice`): Sets `montosBrutos` before any item processing
- **DTE import** (`create#InvoiceFromDte`): Sets from `parsedDteXmlMap.montosBrutos` (detected from XML `MntBruto`/`IndMntNeto`)

**Reading the field (NC/ND generation):**
```
generate#DteFromInvoice (for NC)
  → Find referenced DTE via ReferenciaDte
  → Look up referenced FiscalTaxDocument → its invoiceId → Invoice
  → Check refInvoice.montosBrutos:
      "Y" → gross mode (generarXmlMontosBrutos=true, skip enforce)
      "N" → net mode (enforce normally)
      null → fallback: check DTE type (Ftdt-39/41 → gross, others → net)
```

**Backward compatibility**: The `null` fallback handles existing data where `montosBrutos` wasn't yet populated.

### Critical: Defer unitAmount Rounding in get#OrderItemsForDte

The `get#OrderItemsForDte` service must NOT round `unitAmount` before sub-items are processed:

```xml
<!-- CORRECT: Skip rounding when ajusteDecimal exists (EECA handles it) -->
<if condition="orderItem.ajusteDecimal"><then>
    <set field="orderItem.unitAmount" from="orderItem.unitAmount*exchangeRate"/>
</then><else>
    <set field="orderItem.unitAmount" from="(orderItem.unitAmount*exchangeRate).setScale(0, RoundingMode.HALF_UP)"/>
</else></if>

<!-- WRONG: Rounding before sub-item processing breaks EECA calculation -->
<set field="orderItem.unitAmount" from="(orderItem.unitAmount*exchangeRate).setScale(0, RoundingMode.HALF_UP)"/>
<!-- 16806.5 → 16807, but ajusteDecimal was calculated for 16806.5 -->
```

---

## DTE Generation Paths

DTE generation can follow different paths depending on the source. Each path uses different services for item retrieval:

### Path 1: Draft Order (Direct)

Used by: `draft#Boleta`, `draft#Factura` (from OrderPart directly)

```
OrderPart → get#OrderItemsForDte → prepareDetails() → DTE XML
```

### Path 2: CRM Generate (Invoice-Based)

Used by: CRM `generate#DTE` workflow

```
OrderPart → create#EntireOrderPartInvoice → Invoice
         → generate#DteFromInvoice → get#InvoiceItemsForDte → prepareDetails() → DTE XML
```

### IVA Prerequisite for InvoiceSales

`generate#DteFromInvoice` validates that the calculated DTE total (net + IVA) matches `invoice.invoiceTotal`. **Only CreditMemo/DebitMemo** invoices get automatic tax calculation (via `calculate#SalesTaxForInvoice`, lines 286-292). For InvoiceSales, IVA **must already be on the invoice** before calling `generate#DteFromInvoice`.

In the CRM path, the order→invoice conversion handles tax. When creating invoices manually (e.g., in tests), call `calculate#SalesTaxForInvoice` after creating items:

```groovy
// Create invoice items (net amounts)
ec.service.sync().name("create#mantle.account.invoice.InvoiceItem")
    .parameters([invoiceId: invoiceId, itemTypeEnumId: "ItemSales",
        description: "Item", quantity: 2, amount: 5000]).call()

// REQUIRED: Add IVA before DTE generation
ec.service.sync().name("mchile.TaxServices.calculate#SalesTaxForInvoice")
    .parameters([invoiceId: invoiceId]).call()

// Now invoiceTotal = 10000 (net) + 1900 (IVA) = 11900 → matches DTE total
ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice")
    .parameters([invoiceId: invoiceId, fiscalTaxDocumentTypeEnumId: "Ftdt-39", sendToSii: false]).call()
```

**Symptom if missing**: "No coinciden valores totales de Boleta/DTE, calculado: $X, en invoice Y: $Z" where X > Z (calculated includes IVA, invoice doesn't).

### Critical: Fixes Must Cover Both Paths

When fixing item processing logic:

| Issue Location | Affects Path 1 | Affects Path 2 |
|----------------|----------------|----------------|
| `get#OrderItemsForDte` | ✓ Yes | ✗ No |
| `get#InvoiceItemsForDte` | ✗ No | ✓ Yes |
| `prepareDetails()` | ✓ Yes | ✓ Yes |

**Gotcha**: A fix to `get#OrderItemsForDte` does NOT fix the CRM path. The Invoice-based path uses `get#InvoiceItemsForDte` which retrieves items from InvoiceItem, not OrderItem.

---

## totalNeto vs totalNetoRounded

The `prepareDetails()` function returns both values:

| Variable | Description | Use Case |
|----------|-------------|----------|
| `totalNeto` | Sum of **unrounded** net amounts | Mathematical precision, IVA validation |
| `totalNetoRounded` | Sum of **individually rounded** MontoItems | XML MntNeto value, MntTotal calculation |

**Critical Rule**: For `MntTotal` calculation in net XML mode, always use `totalNetoRounded`:

```groovy
// CORRECT
totalInvoice = (totalNetoRounded?:0) + (totalIva?:0) + (totalExento?:0)

// WRONG - causes 1-3 peso discrepancies
totalInvoice = (totalNeto?:0) + (totalIva?:0) + (totalExento?:0)
```

---

## Input/Output Mode Matrix

Understanding all combinations is essential for correct expected value calculation:

| Input Mode | Output Mode | PrcItem Contains | MontoItem Formula | MntTotal Formula |
|------------|-------------|------------------|-------------------|------------------|
| Gross (`preciosIncluyenIva=true`) | Gross XML | Gross price | `round(qty × grossPrice)` | Sum of MontoItems |
| Net (`preciosIncluyenIva=false`) | Gross XML | Gross price (converted) | `round(qty × netPrice × 1.19)` | Sum of MontoItems |
| Gross (`preciosIncluyenIva=true`) | Net XML | Net price (converted) | `round(qty × grossPrice / 1.19)` | MntNeto + IVA |
| Net (`preciosIncluyenIva=false`) | Net XML | Net price | `round(qty × netPrice)` | MntNeto + IVA |

---

## Common Pitfalls

### 1. Using Wrong Total Variable

```groovy
// Symptom: 1-3 peso discrepancies between bruto and neto input modes
// Cause: Using totalNeto instead of totalNetoRounded for MntTotal
```

### 2. Missing Intermediate Rounding

```groovy
// Symptom: PrcItem shows 994.999999 instead of 995.000000
// Cause: Not rounding after net-to-gross conversion
// Fix: .setScale(6, RoundingMode.HALF_UP) after multiplication
```

### 3. Assuming MntTotal = MntNeto + IVA Always

```groovy
// Symptom: Test assertions fail in gross XML mode
// Cause: In gross mode, MntTotal is sum of MontoItems, NOT MntNeto + IVA
// The equality is enforced by adjusting MntNeto/IVA backwards
```

### 4. Losing ajusteDecimal in GROSS Mode Conversion

```groovy
// Symptom: Boleta MntTotal is 1 peso short (e.g., 59999 instead of 60000)
// Cause: prepareDetails() recalculates totalItem without ajusteDecimal
// Fix: Include ajusteDecimal scaled to gross in totalItem calculation
```

### 5. Rounding unitAmount Before Sub-Item Processing

```groovy
// Symptom: Factura total wrong when using half-peso unit prices
// Cause: get#OrderItemsForDte rounds unitAmount before capturing ajusteDecimal
// Fix: Defer rounding until after sub-items processed, skip if ajusteDecimal exists
```

### 6. Fixing Only One Generation Path

```groovy
// Symptom: Fix works for Factura (draft path) but not Boleta (CRM path)
// Cause: CRM path uses get#InvoiceItemsForDte, not get#OrderItemsForDte
// Fix: Apply fixes to both services, or fix in prepareDetails() which is shared
```

### 7. Assuming the Caller Sent Items (empty `detalleList`)

```groovy
// Symptom: POST /emisiondte/v1.1.3/emitir/boleta returns opaque HTTP 400
//          "Index 0 out of bounds for length 0"
// Cause:  the TED/timbre reads the first item's name — generaBoleta.groovy:302 /
//         generaFactura.groovy ~807 do detalleList.get(0).nombreItem with no
//         empty-list guard. An empty detalleList crashes there.
// Real trigger (QA): client sent the item array under "detalleList" (Spanish) but
//         the API param is "detailList" (English). Moqui silently DROPS the
//         mis-named key -> detailList arrives empty -> internal detalleList empty.
// Fix (ticket 103523): guard !detalleList BEFORE requesting the folio in BOTH
//         generaBoleta.groovy and generaFactura.groovy, with a clear addError
//         ("debe incluir al menos un ítem de detalle"); factura's pre-existing
//         guard was moved earlier so a zero-item request no longer burns a folio.
//         Optional add-on: validate detailList non-empty at the REST boundary
//         (IssuingRestApiServices V1_1_2/V1_1_3) for an even earlier message.
```

Neutral doctrine: `moqui-agent-os/standards/backend/service-parameters.md` § "Validate Caller-Supplied
Collections at the API Boundary" and `error-handling.md` § "Never Let a Raw Runtime Exception Reach the
Caller".

---

## Testing Recommendations

When testing DTE generation with different input/output modes:

1. **Test all 4 combinations** of input type × output type
2. **Calculate expected values correctly** for each combination (see matrix above)
3. **Verify equivalence**: Gross and net input with same logical amounts should produce identical XML values
4. **Check PrcItem precision**: Ensure no floating-point artifacts like `.999999` or `.000001`

### Test Data Requirements for `generate#DteFromInvoice`

The invoice→DTE path (`generate#DteFromInvoice`) resolves party information via `get#ReceiverInfo` and `get#InvoiceIssuingInfo`, which require more party setup than the direct API path (`generate#Boleta`/`generate#Factura`). Missing any of these causes cascading errors:

| Requirement | Needed By | Error If Missing |
|-------------|-----------|-----------------|
| `mantle.party.Organization` record | `get#ReceiverInfo` (line 539) | "No se encuentra organización receptora" |
| PostalTax `PostalAddress` (receiver) | `get#ReceiverInfo` for Ftdt-33/34/52/43/46 | "Receptor no tiene dirección postal tributaria activa" |
| `mchile.dte.PartyGiro` (receiver) | `get#ReceiverInfo` → `get#GiroPrimario` for Ftdt-33 | "Giro es requerido y no se encuentra!" |
| `ItemVatTax` on invoice | Total validation in generaBoleta/generaFactura | "No coinciden valores totales" |
| `mantle.party.PartyIdentification` (receiver) | `get#ReceiverInfo` RUT lookup | "No hay RUT definido para receptor" |

**Minimum test setup for `generate#DteFromInvoice`:**
```groovy
// Party + Organization (BOTH required)
ec.service.sync().name("create#mantle.party.Party")
    .parameters([partyId: id, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
ec.service.sync().name("create#mantle.party.Organization")
    .parameters([partyId: id, organizationName: "Test Org"]).call()

// RUT, PartyGiro, PostalTax address (for receiver)
ec.service.sync().name("create#mantle.party.PartyIdentification")
    .parameters([partyId: id, partyIdTypeEnumId: "PtidNationalTaxId", idValue: "88888888-8"]).call()
ec.service.sync().name("create#mchile.dte.PartyGiro")
    .parameters([giroId: "${id}-GIRO", partyId: id, isPrimary: "Y", description: "Giro"]).call()
ec.service.sync().name("mantle.party.ContactServices.create#PostalAddress")
    .parameters([partyId: id, contactMechPurposeId: "PostalTax",
        address1: "Test 123", city: "Santiago", stateProvinceGeoId: "CHL_13123",
        countryGeoId: "CHL", postalCode: "8320000"]).call()

// IVA on invoice (after creating items)
ec.service.sync().name("mchile.TaxServices.calculate#SalesTaxForInvoice")
    .parameters([invoiceId: invoiceId]).call()
```

See `runtime/component/agent-os/.claude/skills/moqui-testing/references/testing_patterns.md` for test patterns specific to DTE expected value calculation.

---

## Party Resolution in DTE Processing

### `get#PartyIdByRut` Parameter Semantics

The `get#PartyIdByRut` service (`mchile.GeneralServices`) has two role-related parameters with **distinct purposes**:

| Parameter | Purpose | Example |
|-----------|---------|---------|
| `roleTypeId` | **Filter** lookup results to parties with this role | `roleTypeId:'OrgInternal'` — only match internal orgs |
| `createRoleTypeId` | **Assign** this role when creating a new party (default: `Vendor`) | `createRoleTypeId:'Supplier'` — new party gets Supplier role |

**Common mistake**: Passing `roleTypeId:'Customer'` when you mean `createRoleTypeId:'Customer'`. The former filters the lookup (excluding parties without a Customer role), the latter sets the role on newly created parties.

### EnvioDte Receiver Lookup

In `get#PartyIdProcessingDetailForEnvio`, the receiver of an incoming EnvioDte must be an internal organization. The lookup uses `roleTypeId:'OrgInternal'` to disambiguate when multiple parties share the same RUT (e.g., a tenant's party vs. a ChileCompra-owned copy):

```xml
<service-call name="mchile.GeneralServices.get#PartyIdByRut"
    in-map="[idValue:envio.rutReceptor, roleTypeId:'OrgInternal', ...]"/>
```

The issuer lookup does **not** filter by role (external parties can have various roles).

### DTE Loading (`loadDteFromDom.groovy`)

When loading individual DTEs, issuer/receiver disambiguation uses `organizationPartyIdAsOwnerWhenCreating` (owner-based filtering) rather than role filtering, because the receiver isn't always OrgInternal:

```groovy
// Issuer: use createRoleTypeId (not roleTypeId) for the create path
partyIdByRutMap = [idValue:rutEmisor, createRoleTypeId:'Supplier', ...]

// Receiver: use createRoleTypeId (not roleTypeId) for the create path
receiverPartyId = ec.service.sync().name("mchile.GeneralServices.get#PartyIdByRut")
    .parameters([idValue:rutReceptor, createRoleTypeId:'Customer', ...]).call().partyId
```

### EnvioDte Issuer (Send) Resolution — use `issuerPartyId`, not a RUT lookup

When **sending** an envío (`enviaSiiEnvioDte.groovy`), resolve the emisor party from the stored
`DteEnvio.issuerPartyId` (set by `generaEnvioDte` at creation), **not** by re-deriving it from the
RUT. A `PartyIdentification` lookup by `PtidNationalTaxId` with `.list().first` is fragile: when two
parties share the RUT (e.g. an external-integration party without `PartyDteParams` alongside the
config-bearing org), it can resolve the wrong one — yielding `Organización <id> no tiene datos para
DTE` and a `rutOrganizacion = null` mismatch (`Rut Emisor del envío ... no coincide ...`).

```groovy
partyIdEmisor = envio.issuerPartyId ?: /* legacy fallback */ ec.entity.find("mantle.party.PartyIdentification")
    .condition([partyIdTypeEnumId:'PtidNationalTaxId', idValue:rutEmisorEnvio]).list().first?.partyId
```

`envio.issuerPartyId`'s config is exactly what stamped the envelope's `RutEmisor`, so loading
`DteConfig` from it guarantees `rutOrganizacion` matches. (Ticket 103298.)

## Envío Document Order — the SII Processes a SetDTE in DOCUMENT Order

The SII processes the documents inside an EnvioDTE **in the order they appear in the SetDTE** (document
order), referenced-first — **not** ascending document-type order. Proof: a Nota de Débito (type 56)
referencing a Nota de Crédito (type 61, a *higher* type) in the same envío is accepted when the NC is
emitted before it, with the forward-reference HOLD disabled — only referenced-first *document* order
explains that. For the certification **Revisión del Set**, the SII additionally reconstructs a modified
original's state by walking the documents **in delivery order**; the *Instructivo del Set de Pruebas*
requires them "en el mismo orden en que le fueron entregados" (caso order).

**Two silent order-loss traps in `generaEnvioDte.groovy`** (both fixed on ticket 103481):

1. `dteEvList = ec.entity.find(...).condition("id","in",documentIdList).list()` returns **DB/PK order**,
   discarding the caller's `documentIdList` order (see framework-guide "An `IN`-Condition `.list()`
   Does NOT Preserve the Input List's Order"). Re-impose it: `documentIdList.collect { id -> byId[id] }`.
2. A referenced-first **topological re-sort** then regrouped facturas ahead of notes. It is kept as a
   safety net but is a **no-op on caso-order input** (caso order is already referenced-first), so feed it
   caso order and it leaves the sequence untouched.

The certification send (`moit-erp` `force#SendPendingDtes`) must therefore bundle a set's DTEs in strict
**caso order** (`numeroAtencion`, then `seqNum` from `Invoice.referenceNumber`), and the whole set ships
in ONE envío (HOLD disabled) so every reference is already present.

**Where it bit:** two `modifica-monto` notes (a NC *and* a ND) modifying **different items of the same
two-line factura exenta** both drew *"El Documento Original No Está Correctamente Modificado"* — the only
scenario across all sets where two notes modify a *subset* of the same multi-line original, the case that
needs strict delivery order to reconstruct. The note **content** (amounts, single detail line, exenta
form, CdgItem) was correct the whole time; it was purely an envelope-ordering defect. **Rule:** for
"No Correctamente Modificado" on a multi-line original that is only partially modified, check the envío
delivery order **first** — do not chase note-content theories.

## Diagnosing Envío Schema Failures (`Ftd-InvalidSchema`)

A DTE at `sentAuthStatusId = Ftd-InvalidSchema` ("DTE con error de schema — No puede enviarse")
failed the system's **pre-send** schema validation (`DteEnvioServices.validate#IndividualDtesInBatch`),
so it was never uploaded to SII.

**Diagnosis order:**
1. **Read `FiscalTaxDocument.validationError`** first — it holds the exact validator message
   (e.g. `cvc-datatype-valid.1.2.1: '03-08-2006' no es un valor válido para 'date'`).
2. **If the individual DTE validates against `DTE_v10.xsd` but the envío fails**, the fault is in the
   **EnvioDTE Carátula (envelope)**, not the document. Envelope-only fields (`generaEnvioDte.groovy`):
   `RutEmisor`, `RutEnvia`, `RutReceptor`, `FchResol`, `NroResol`, `TmstFirmaEnv`, `SubTotDTE` — the
   already-signed DTE does **not** contain them.
3. **`<FchResol>`** is emitted verbatim from `PartyDteParams.fechaResolucionSii` (free-text field) and
   must be ISO `AAAA-MM-DD` per `EnvioDTE_v10.xsd`; a Chilean `dd-MM-yyyy` value breaks **every** envío
   of that emisor. `DteInternalServices.normalize#SiiDate` now validates on save and normalizes at the
   emission load (`load#DteConfig`). (Ticket 103301.)

**Re-sending after the cause is fixed:** the envío queue (`create#PendingEnvioDteForSii`) only picks
`statusId = Ftd-Issued AND sentAuthStatusId = Ftd-NotSentAuth`; `Ftd-InvalidSchema` rows are skipped.
To re-send, reset `sentAuthStatusId → Ftd-NotSentAuth` (clear `validationError` / `validationErrorDate`)
and re-trigger `create#PendingEnvioDteForSii` (scope with `fiscalTaxDocumentIdList`). Because `FchResol`
lives only in the **regenerated** Carátula, the signed DTEs are untouched — **no new folios are
consumed**. (Support 103296.)

## Payment Fields — Condición de Pago (Medio de Pago vs Forma de Pago)

The printed **"Cond. pago" / "Vencimiento"** on a factura are the render of **four independent SII
`Encabezado/IdDoc` fields on two orthogonal axes** — do not conflate them:

- **Medio de pago** — `MedioPago` (`EF` Efectivo, `CH` Cheque, `CF` Cheque a Fecha, `LT` Letra,
  **`PE` = "Pago a Cta. Corriente"**, `TC` Tarjeta Crédito, `TD` Tarjeta Débito, `OT` Otro). This is
  the field that prints "Pago a Cta. Corriente".
- **Condición de venta** — `FmaPago` (1 Contado / 2 Crédito / 3 Sin costo) + `TermPagoGlosa` +
  `FchVenc`, driven by the customer's `SettlementTerm`.

All four resolve through one canonical read **`resolve#DtePaymentTerms`** (contract
`dte-payment-terms-resolution`): precedence **per-document override > actual payment data > guarded
issuer/receiver default > `Ftdfp-Credito`**. Three things to know:

1. **Contado ⇒ non-cedible — the 0-day guard is load-bearing.** `FmaPago=1` (`Ftdfp-Contado`) asserts the
   amount is **already paid**, so `is#CedibleDte` (`DteContentServices.xml`) treats the DTE as **not
   cedible** (no future cobro). A 0-day / "al contado" `SettlementTerm` means *exigible de inmediato*,
   NOT *pagado* — so a term/default must **never** auto-promote to Contado; only a real
   `PaymentApplication` (or an explicit per-document override) may. The resolver enforces this
   (`resolutionSource: default-contado-guarded-to-credito`).
2. **`regenerate#Pdf` renders from the frozen stored `Ftdct-Xml`, not by re-resolving.** Resolved values
   are baked into the XML at emission; regenerating the PDF re-renders that XML. Persist any per-DTE
   resolved value (e.g. `FiscalTaxDocumentAttributes.medioPago`) at **emission** if you need it for audit,
   and never wire a re-resolve into regen.
3. **Issuer defaults on `PartyDteParams` need an explicit `<set>` in `load#DteConfig`.** Declaring a new
   field only via `<auto-parameters>` out-param does **not** populate it (comes back null); each field is
   set explicitly (`DteInternalServices.xml`). The resolver reads issuer defaults via
   `resolve#EffectivePartyDteParams` (child-overrides-parent) instead. Caller-supplied params survive the
   `putAll(load#DteConfig)` merge via the save-then-restore pattern at `generaFactura.groovy:47-55`.

(Ticket 103576.)

## Certificate delegation (`useCertificateFromPartyId`) shadows PrtOrgRollup inheritance

`resolve#EffectivePartyDteParams` builds a party's *effective* `PartyDteParams` by overlaying its own
non-null fields onto the nearest `PrtOrgRollup` ancestor's — so a sub-unit with no own `certData`
**inherits** the ancestor's certificate. But `load#DteConfig` reads `useCertificateFromPartyId` as a
**single-hop redirect** that runs *before* falling back to the effective `certData`:

- If the (effective) `useCertificateFromPartyId` is set → it loads `certData`/`passCert` **only** from
  that one referenced party, ignoring any inherited `certData`.
- Only when it is unset does it use the effective (own-or-inherited) `certData`.

Consequence: **a child's own `useCertificateFromPartyId` shadows the certificate it would otherwise
inherit.** Hardcoding a cert source (e.g. `"MOIT"`) on a sub-unit that should inherit from the tenant
root breaks emission on any environment where that referenced party holds no usable `certData` for the
tenant — exactly the `delegation-target-exists` invariant of the `party-dte-certificate-delegation`
contract (the target must hold a certificate). It surfaces in `generaBoleta`/`generaFactura` as a
Groovy NPE `Cannot invoke method checkValidity() on null object` (the KeyStore block is skipped when
`certData` is null, leaving `certificate` null).

**Rule:** for a sub-unit that should sign under an ancestor's certificate, leave its `certData`,
`passCert` and `useCertificateFromPartyId` **unset** and let inheritance resolve the cert — do not
hardcode a redirect on the child. Set `useCertificateFromPartyId` only for genuine cross-party
delegation to a party that actually holds a cert (gated by `allowCertificateUseByThirdParties`).

**Gotcha — local masks it:** if the redirect target (e.g. `MOIT`) is seeded with a demo cert in a
dev-only data file (`moit-dte/data/Updates-local.xml`), every redirect resolves locally, so the bug
only appears on QA/prod where that party has no cert — the generic "live state ≠ seed data" trap
applied to certificates. Verify cert config on the target environment, not from seed files.
`generaBoleta`/`generaFactura` now guard `certificate == null` with an explicit issuer-named error
instead of the NPE.

(Ticket 103581.)

## Inheriting sub-units are DTE generators; envíos are capped at 500 documents

**Generator enumeration must match signing.** `get#DteGeneratorParties` (canonical read of the
`party-dte-certificate-delegation` contract) returns a party when its OWN `PartyDteParams` row holds
`certData`+`passCert` or `useCertificateFromPartyId`, **or** — third branch — when the row holds neither but
`resolve#EffectivePartyDteParams` (the resolver `load#DteConfig` signs with) yields a certificate or delegation
from a `PrtOrgRollup` ancestor. Without that branch an inheriting sub-unit (the rule of the previous section:
leave its cert fields unset) signs and issues fine but is **never enumerated**, so
`create#PendingEnvioDteForSii` / `create#PendingEnvioDteForReceivers` never pick up its documents and the
pending/failed-envío monitors never report them (Vitacura Farmacia, ticket 104153).

- Only parties with their own `PartyDteParams` row are candidates — descendants without a row never qualify.
- `includeInheritedCertificate` (default `true`): pass `false` where only the RUT owner may act — the FindCAF
  issuer dropdown (a CAF belongs to the RUT owner, see the CAF-owner rollup contracts).
- `distinctRutOnly=true` never adds inheriting parties: received-DTE per-RUT fetch/remediation keeps its
  own-config scope.

**Envío size limits.** The SII accepts at most **500 boletas per EnvioBOLETA** ("Descripción del formato de
Boletas Electrónicas", §2 "Tamaño de envío de información al SII"). `create#PendingEnvioDteForSii`:

| Parameter | Default | Meaning |
|---|---|---|
| `maxDocumentsPerEnvio` | 500 | Each issuer's pending list is `collate`d into chunks; one `genera#EnvioBoleta`/`genera#EnvioDte` per chunk |
| `batchSize` | 1000 | FTDs selected per tipo (dte/boleta) per run, ordered `date, fiscalTaxDocumentNumber` (oldest first) |

A backlog drains across successive `sii_dte_CreateEnvioDteSii` runs (cron every 3 h) — or run the job manually.
`genera#EnvioDte`/`genera#EnvioBoleta` declare `transaction-timeout="600"` (per-document S3 read + sign + XSD).
`batchSize` must keep its default: a null `limit` is an unbounded query (agent-os
`standards/backend/batch-processing.md` § "A Parameter That Feeds `limit` MUST Have a Default").

(Ticket 104153.)

## Related Files

### Envío / Send
- `service/mchile/sii/dte/groovy/generaEnvioDte.groovy` - EnvioDTE/Caratula generation (sets `DteEnvio.issuerPartyId`, `rutEmisor`)
- `service/mchile/sii/dte/groovy/enviaSiiEnvioDte.groovy` - Envío send + SII upload (issuer resolution)
- `service/mchile/sii/dte/DteEnvioServices.xml` - Envío queue (`create#PendingEnvioDteForSii`) + batch/individual schema validation → `Ftd-InvalidSchema`
- `service/mchile/sii/dte/DteInternalServices.xml` - `load#DteConfig` (emission context), `normalize#SiiDate`, `update#PartyDteParameters`

### Core Generation
- `service/mchile/sii/dte/groovy/generaBoleta.groovy` - Boleta (type 39/41) generation
- `service/mchile/sii/dte/groovy/generaFactura.groovy` - Factura (type 33/34) generation
- `src/main/groovy/cl/moit/dte/MoquiDTEUtils.groovy` - `prepareDetails()` utility function

### Item Retrieval Services
- `service/mchile/sii/dte/DteGenerationServices.xml` - Contains `get#OrderItemsForDte` and `get#InvoiceItemsForDte`

### Rounding Adjustment
- `entity/Dte.eecas.xml` - EECA `enforce#RoundedTotalOrderItem` for half-peso handling (orders)
- `service/mchile/sii/dte/DteInternalServices.xml` - Contains `enforce#RoundedTotalOrderItem` (orders, EECA-triggered) and `enforce#RoundedTotalInvoiceItem` (invoices, called during DTE generation)

### Tests
- `src/test/groovy/DTE/DteNetBrutoEquivalenceTests.groovy` - Net/Bruto equivalence tests
- `src/test/groovy/DTE/DteGenerationRoundingTests.groovy` - Rounding edge case tests

## PDF Representation: Non-Facturable Amounts and Total a Pagar (ticket 103496)

The DTE PDF templates (`resource/dte/templates/plantilla_pagina.xsl` carta,
`plantilla_continuo.xsl` rollo) render the SII "no facturable" period fields that
`generaFactura.groovy` already emits into the XML:

- **`MontoNF`** = Σ(items with `IndExe=2`) − Σ(items with `IndExe=6`) (SII formato_dte §125).
- **`MontoPeriodo`** = `MntTotal` + `MontoNF`; **`VlrPagar`** = amount actually charged (Total a Pagar).
- `IndExe` values: absent/`1` = facturable (afecto/exento); `2` = no facturable (positive);
  `6` = no facturable negative. Items 2|6 do NOT enter `MntNeto`/`MntExe`/`MntTotal`.

Rendering rules (both templates):

- **Totals box (right column / totals table)** — always, gated on presence: appends
  `Monto No Facturable` (if a value), `Saldo Anterior` (if ≠0) and a bold **`Total a Pagar`**
  (`VlrPagar`). Independent of cedible, so the amount owed is on every copy.
- **"Detalle No Facturable" box** — itemizes the `IndExe=2|6` lines (sign-aware, `IndExe=6`
  shown negative) with a `Monto No Facturable` subtotal. Shown when `cedible='false'`, or when
  `cedible='true'` **and** the per-emisor `noFacturableWithCedible='Y'` flag (then stacked above
  the ACUSE DE RECIBO box). When it shows, those lines are pulled out of the main item table;
  when it is suppressed they stay in the main table — no line ever disappears.
- Config flow: `PartyDteParams.noFacturableWithCedible` (`text-indicator` default `N`) →
  `load#DteConfig` puts it in `transformParameters` → XSL param `$noFacturableWithCedible`
  (same path as `$cedible`). Editable in the EditDteParty "Configuración Emisor DTE" form.
  Field is auto-DDL (`default="N"` + `?: 'N'` read) → no migration for the column itself.

### Centralized document-type names (`docTypeName`)

Both templates define a single `docTypeName` (code → formal SII name) named template plus
`toUpperEs` (Spanish-aware uppercase via `translate`), replacing what used to be ~4 duplicated
`TipoDTE`/`TpoDocRef` `<xsl:choose>` maps per file (dc:title, header, references, overflow page).
Add or correct a document-type name in ONE place per template. This fixed references rendering
"Tipo 41" instead of "Boleta Exenta Electrónica" (the references map was missing 41/43/46/110-112).
The literals **mirror the `FiscalTaxDocumentType` enum descriptions in `DteEntities.xml` verbatim**
(single source of truth). The XSL can't query the DB at FOP-render time, so a type rename is a
THREE-place change kept in sync: (1) the enum description in `DteEntities.xml`, (2) both templates'
`docTypeName`, and (3) a `type="migration-data"` conform under `data/migrate/MoquiChile/` for
already-provisioned DBs. Ticket 103496 did exactly this for `Ftdt-32` → "Factura de Ventas y Servicios
Exentos" and the `Ftdt-809` typo "Air Will Bill" → "Air Way Bill" (migration
`V1_5_13-DteDocTypeEnumConform-001`). The enum is not 1:1 with SII's verbose official names — the
accepted short forms `34 "Factura Exenta Electrónica"` / `41 "Boleta Exenta Electrónica"` are kept
deliberately (SII: "…no Afecta o Exenta…").

### In-app help + validation

- In-app help lives in **moit-utils** (MoquiChile has no doc pipeline):
  `docs/shared/how-to/dte-no-facturables-cedible.adoc` → `docsHelp` →
  `document/shared/how-to/dte-no-facturables-cedible.md`, wired to EditDteParty via a
  `ScreenDocument` seed in `moit-utils/data/AAZSharedScreenDocumentData.xml` (+ migration).
- XSL logic is quick-validated standalone with `xsltproc` (params `cedible`,
  `noFacturableWithCedible`, `paperWidthMm`) against a sample DTE XML; full FOP render via the
  `DtePdfMultiPageSpec` harness / `dte-corpus` in the shared tree.
- `runtime/component/moit-erp/src/test/groovy/DTE/CrmDteGenerationTests.groovy` - CRM path half-peso tests