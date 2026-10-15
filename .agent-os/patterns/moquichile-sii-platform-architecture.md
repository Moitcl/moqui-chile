# SII Platform Architecture: Boleta vs. Factura/DTE Are Separate Systems

Boleta Electrónica and Factura/DTE are **not** one SII channel distinguished by a document-type
parameter — they are genuinely separate SII platforms, each with its own protocol, host pair, and
submission mechanics. Confirmed from SII's own documentation (the official OpenAPI 3 spec served at
`https://www4c.sii.cl/bolcoreinternetui/api/openapi.yaml`) during ticket 106957 (Boleta certification),
after the two platforms' host literals were initially mistaken for an internal inconsistency.

## The split

| | Factura/DTE (+ Libros, RCOF/RVD) | Boleta |
|---|---|---|
| Protocol | Legacy SOAP + `cgi_dte` multipart upload | REST/JSON (`recursos/v1/boleta.electronica.*`) |
| Cert host | `maullin.sii.cl` | `apicert.sii.cl` (general) |
| Prod host | `palena.sii.cl` | `api.sii.cl` (general) |
| Code entry points | `DteCommServices.xml` SOAP calls, `enviaSiiLibro.groovy` | `getTokenBoleta.groovy`, `enviaSiiEnvioBoleta.groovy` |

**`pangal.sii.cl` (cert) / `rahue.sii.cl` (prod) are not a third, inconsistent pair** — they are SII's
own documented, dedicated, capacity-only servers for exactly one endpoint, `POST
/boleta.electronica.envio`. From the spec's own description: *"Los sitios rahue.sii.cl y api.sii.cl,
son plataformas dedicadas a la recepción de Boleta Electrónica en Producción. El sitio de palena.sii.cl
es la plataforma dedicada para la recepción de DTE y RVD en Producción."* — i.e. RVD/RCOF for
**boletas** still travels over the **factura/DTE** channel (`palena`/`maullin`), not the boleta REST
API, because SII's RVD schema is unchanged from the legacy RCOF and the newer boleta REST surface never
added a submission endpoint for it.

## What this means for new SII integration work

- Don't assume a document-type parameter is enough to route a call generically across both platforms —
  boleta and factura/DTE submission code genuinely cannot share a transport layer, only the underlying
  document-generation primitives (e.g. the RCOF/RVD document builder itself is document-type-agnostic
  and reusable).
- When SII's real-time envelope endpoint (`boleta.electronica.envio`) is involved, route to
  `pangal`/`rahue`; everything else boleta-side (token/semilla, status, consulta) goes to
  `apicert.sii.cl`/`api.sii.cl`.
- Before adding or debugging any SII host literal, check SII's live OpenAPI spec rather than inferring
  intent from the code alone — a two-host split that looks like a bug may be SII's own documented
  architecture.
