# Guía de Despacho: per-line peso/volumen has no dedicated SII tag — use QtyRef/UnmdRef

## The surprise

The SII DTE XML schema has **no dedicated tag** for a line item's weight or volume on a Guía de
Despacho (tipo 52). A grep for "peso"/"volum" across `MoquiChile/resource/dte/schemas/*.xsd` returns
nothing (see the `document-discovery`-captured grep/ISO-8859-1 gotcha in `framework-guide.md` if that
grep itself returns suspiciously empty — force `-a`/`LC_ALL=C` first).

## The actual mechanism

Confirmed by reading the official SII "Formato Documentos Tributarios Electrónicos" spec
(`formato_dte_202602.pdf`, § B — Detalle de Productos o Servicios, campos 12-14) directly — the
spec's own words, not an inference:

> **Campo 12, `<QtyRef>` (Cantidad de referencia)**: "... En Guías de Despacho ... es obligatoria si
> el campo Cantidad no está en la unidad Kgs brutos."
> **Campo 13, `<UnmdRef>` (Unidad de referencia)**: "... En Guías de Despacho con Indicador de tipo
> de Traslado 8 o 9, es obligatoria si el campo Cantidad no está en la unidad Kgs brutos.
> Adicionalmente en dicho caso se debe utilizar tabla de unidades de Aduanas."

So when a guía's main `QtyItem`/`UnmdItem` (the item's own quantity/unit — e.g. "10 cajas") isn't
already expressed in Kgs brutos, the SII-mandated way to carry the physical weight or volume per
line is the **reference quantity pair** `QtyRef`/`UnmdRef`, NOT a new/custom tag. This is already
read by `generaFactura.groovy` from `detalle.cantidadUnidadReferencia`/`detalle.unidadMedidaReferencia`
(no code change needed there to consume it — only the caller needs to populate those detalle-map
keys).

**Where the detalle-map keys come from (since ticket #107731).** `MoquiDTEUtils.prepareDetails` fills
`cantidadUnidadReferencia`/`unidadMedidaReferencia` for **any** `detailType` whenever the incoming detail
entry has `pesoVolumen != null` — not only for `ShipmentItem`. The unit is resolved in this order:
`resolveSiiUomAbbrev(detailEntry.pesoVolumenUomId)` (the «Nuevo Traslado» / ShipmentItem path), else the
caller-supplied `detailEntry.unidadMedidaReferencia` (an SII code such as `Kgs`, `MCUB`), truncated to the
XSD's 4 characters; with neither, `UnmdRef` is simply omitted. This is what lets the Emisión REST API
(`emitir/dte` v1.1.3/v1.1.4, `detailList[].pesoVolumen` + `unidadPesoVolumen` → moit-erp maps the code into
`unidadMedidaReferencia`) emit the same `QtyRef`/`UnmdRef` pair as a guía created from a shipment.
`resolveSiiUomAbbrev` is public for that reason: it is the single uomId → SII-code table, reused by callers
that accept a Moqui uomId (`WT_kg`) as a convenience.

## Related: PesoBruto/PesoNeto are NOT the general mechanism

`PesoBruto`/`PesoNeto` (campos 90/92, under `Encabezado/Transporte/Aduana`) are **document-level
totals** (sum across all items), and per the spec are "obligatorio sólo para Indicador tipo traslado
= 8 y 9" — export-only. Don't reach for them for the general domestic-guía per-line weight/volume
case; `QtyRef`/`UnmdRef` is the correct mechanism for that (see ticket #107535).

## Also confirmed this way: the four Res. Ex. N° 154 Transporte fields

While verifying the above, also confirmed (same PDF, § A — Encabezado, campos 67 + the
`FchSalida`/`HraSalida`/`FchLlegada` block) that Resolución Exenta SII N° 154 added exactly four new
fields to `Encabezado/Transporte`, all `minOccurs="0"` in the XSD:
- `PatenteCarro` — **separate tag from `Patente`** (vehicle plate vs. carro/remolque plate — easy to
  conflate into one field; the schema treats them as two).
- `FchSalida` (`AAAA-MM-DD`), `HraSalida` (`HH:MI:SS`), `FchLlegada` (`AAAA-MM-DD`).

`MoquiChile/resource/dte/schemas/DTE_v10.xsd` already has all of these (lines ~694, 712, 1072, 1082,
1093 as of 2026-10) — no schema file update was needed for ticket #107535, only wiring the groovy
generation code to emit them.
