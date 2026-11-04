# Res. Ex. SII N° 154 was superseded by Res. Ex. SII N° 144 (2026) — same effective date

## The surprise

Ticket #107535 implemented Resolución Exenta SII N° 154 (2025, postponed to 2026-11-01 by Resolución
N° 52). Real QA on `usach-dte-qa.moit.cl` (round 5, 2026-11-04) surfaced that **SII published
Resolución Exenta N° 144 (2026-10-23) which definitively repeals N° 154, effective the exact same
date** (2026-11-01). Confirmed via SII's own announcement
(`sii.cl/noticias/2026/231026noti03sss.htm`) and independent legal/ERP sources (LibreDTE, Portal
Portuario). Any future work referencing "Res. 154" should be understood as Res. 144 — 154 never
actually took effect on its own.

## What this resolves: the "origen vs. Casa Matriz" open question

Res. 144's own wording requires showing **"el origen y destino efectivo"** of the goods — the
*effective* origin, not necessarily the issuer's registered sucursal/casa-matriz. This matters because
`Emisor/DirOrigen`/`CmnaOrigen` (see the schema structure below) sit immediately after `Sucursal`/
`CdgSIISucur` inside `Emisor`, which textually reads as "address of the emitting branch" — and that's
exactly what caused round 4's "el origen se imprime como Casa Matriz" QA rejection on #107535.

Res. 144's "origen efectivo" framing resolves this in favor of what #107535 already built: writing the
"Nuevo Traslado" dialog's entered origin address into `Emisor/DirOrigen`/`CmnaOrigen` is the right SII
tag — there is still no other field for it anywhere in `Encabezado/Transporte` (confirmed by reading
that complex type end-to-end: `Patente`, `PatenteCarro`, `RUTTrans`, `Chofer`, `DirDest`/`CmnaDest`/
`CiudadDest`, `Aduana`). **What's still open is the PDF label**: `plantilla_pagina.xsl`'s `Emisor`
block prints that address under "Casa Matriz", which was accurate under the old branch-address
reading but is misleading under Res. 144's "origen efectivo" framing — relabeling it (e.g. "Origen")
is a presentation fix, not a data-model question, and not yet done as of #107535's round 5.

## What this does NOT resolve: 3 new traslado types + a RUT sentinel have no schema yet

Res. 144 names, in prose, requirements our **current, official SII schema cannot carry**:

1. Three additional `IndTraslado` values beyond what exists today — commonly referred to as codes
   **10** ("Traslado Tercerizado"), **11** ("Traslado Prolongado", con venta) and **12** ("Traslado
   Prolongado", sin venta).
2. A **"Sin Dato"** sentinel for `Transporte/Chofer/RUTChofer` (unknown-driver case).

Confirmed directly against our vendored schema (`DTE_v10.xsd`, "Fecha Actualizacion: 06/02/2026" —
the current SII 2026-02 bundle, adopted in commit `415b4917`):

```
IndTraslado: xs:enumeration values 1,2,3,4,5,6,7,8,9,N,T   -- 10/11/12 do not exist
RUTType:     pattern="[0-9]+-([0-9]|K)", minLength=3        -- "Sin Dato" fails this pattern outright
```

So submitting either would fail SII's own XSD validation, not just our internal logic. Multiple
independent sources (not just one) confirm **SII has not yet published** the updated XSD/anexo for
these — Res. 144 names the new traslado types by description, but the machine-readable schema update
to carry them was not public as of 2026-11-04.

**Action for any future ticket in this area**: don't build support for codes 10-12 or RUTChofer "Sin
Dato" until SII publishes the updated schema/anexo — there is nothing valid to target yet. Watch for a
newer `DTE_v10.xsd` (a `Fecha Actualizacion` later than 06/02/2026) and re-check `IndTraslado`/
`RUTType` before attempting it.

## Related

- [[moquichile-dte-detalle-peso-volumen]] — the `QtyRef`/`UnmdRef` per-line weight/volume mechanism,
  also from #107535's investigation, independent of the 154→144 supersession above.
- Ticket #107535 dev comments (2026-11-04) carry the full QA trail that surfaced this.
