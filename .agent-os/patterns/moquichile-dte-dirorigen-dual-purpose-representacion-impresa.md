# `DirOrigen` is dual-purpose by SII's own design — the printed representation must not assume one meaning

## The surprise

`Encabezado/Emisor/DirOrigen`/`CmnaOrigen` is written by this codebase in two very different
circumstances: as the issuer's own registered/sucursal address (every normal factura/boleta), and — since
ticket #107535 — as a Guía de Despacho's actual shipment origin (`ShipmentRouteSegment.originPostalContactMechId`,
see `DteGenerationServices.xml generate#GuiaDespacho`, which explicitly documents overriding the issuer's
default address with the shipment's own). The PDF letterhead used to print `"Casa Matriz: " + DirOrigen`
unconditionally, which was wrong for the second case — the letterhead showed the shipment's QA/test
pickup address instead of the university's real registered address.

## The primary source, quoted exactly

Confirmed directly against the official SII spec — **"Formato Documentos Tributarios Electrónicos
2026-02 Versión 2.5"** (`https://www.sii.cl/factura_electronica/factura_mercado/formato_dte_202602.pdf`,
campo 44), extracted locally with `pdftotext -layout` after `WebFetch` failed to read this PDF's text (see
`development-guide.md` § "`WebFetch` can silently fail to extract text from a legitimate PDF"):

> **Dirección Origen `<DirOrigen>`**: *"Datos correspondientes a Dirección **desde donde se despachan
> bienes** o de la sucursal que emite el documento **si no hay despacho de bienes**."*

So the field is **dual-purpose by design, not by accident or misuse**:
- **No dispatch of goods** (regular factura/boleta, no `Transporte`) → issuer's sucursal/casa-matriz address.
- **Dispatch of goods** (Guía de Despacho with `Transporte` data) → the actual physical origin of the
  shipped goods.

The same table also flags `DirOrigen`/`CmnaOrigen` (campos 44/45) with obligatoriedad column `I` ("Debe
estar impreso") across `FACT`, `FACT EXENT`, `GUIA` and several other document-type columns — i.e. SII
requires this value to appear in the printed representation, it just doesn't mandate a fixed caption for it.

This also resolved a real regulatory question for #107535: Resolución Exenta SII N° 144 (2026, supersedes
N° 154 — see [[moquichile-dte-res154-superseded-by-res144]]) requires "el origen y destino **efectivo**"
of the goods, which is exactly what `DirOrigen` already means for a document with `Transporte` — no new
field, no schema change needed, just the correct printed caption.

## The fix (carta/página-completa format only — see gap below)

`plantilla_pagina.xsl`:
- `Emisor` template: the "Casa Matriz: " line is now wrapped in `<xsl:if test="not(../siidte:Transporte | ../Transporte)">` — suppressed entirely (not re-labeled) whenever the document has `Transporte` data, unchanged otherwise.
- `TransporteSection`: gained "Dirección Origen"/"Comuna Origen" rows (reading `Encabezado/Emisor/DirOrigen`/`CmnaOrigen` — Transporte itself still has no origin field of its own, confirmed exhaustively against the XSD) in the "ruta" column, next to the existing Destino rows.

Verified structurally via `xsltproc` against synthetic with/without-`Transporte` samples (no local FOP to
confirm actual rendered pixels) — see ticket #107535 commit `95cfe6ee`.

## `plantilla_continuo.xsl` (rollo format): same fix applied, with one roll-specific gotcha

The roll/ticket-printer template got the same fix (commit `c24f5a9e`): the "Casa Matriz" line suppressed
when `Transporte` is present, and "Dirección Origen"/"Comuna Origen" added to the condensed
one-field-per-line Transporte list. Structurally simpler than carta — no 2-column layout to coordinate,
so "Hora de Inicio" was just renamed to "Fecha/Hora de Inicio" for label consistency with no layout
change (this format has no wrap problem to solve for that field).

**Roll-specific gotcha this format has that carta doesn't**: `plantilla_continuo.xsl` computes its
physical page height *dynamically* from a per-field line count (`$transporteLinesContainer`, feeding
`$estimatedHeightMm`), unlike carta's fixed page size. Adding rendered fields without also adding them to
this count under-sizes the roll and **clips the printed receipt** — not just a cosmetic miss. The fix adds
two `<linea>1</linea>` entries gated on `$transporte and ($emisor/.../DirOrigen | ...)` — gated on
**both** conditions, not just the field's presence, because `Emisor/DirOrigen` is populated on nearly
every DTE regardless of `Transporte` (it's the issuer's own address in the non-dispatch case); gating on
the field alone would have padded every ordinary boleta/factura's roll length by 8mm for no reason.
Verified by comparing `xsltproc`-rendered `page-height` before/after on synthetic samples: a Transporte
document moved exactly 184mm→192mm (+8mm = 2 new fields × 4mm/line), a non-Transporte document stayed at
137mm (unchanged).

## Related

- [[moquichile-dte-res154-superseded-by-res144]] — the regulatory background (Res. 154 → Res. 144) that
  motivated checking this field's precise definition.
- [[moquichile-dte-detalle-peso-volumen]] — a sibling case of the same investigation method (reading the
  official spec's own field glosas instead of inferring from QA reports).
