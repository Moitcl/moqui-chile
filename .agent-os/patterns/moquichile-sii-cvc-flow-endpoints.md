# SII CVC Multi-Step Flows: the Last-Numbered Step Is Often Not the Mutating One

## Overview

Several MoquiChile services drive SII's CVC (`cvc_cgi/dte/*`) web UI by replaying its HTML form chain
over `SiiAuthenticator`/`RestClient` — `request#NewCaf`, `reobtain#Caf`, `list#IssuedCafs`,
`list#AnularFolioCafs`/`anular#Folios` (`service/mchile/sii/dte/DteFolioServices.xml`). These flows are
named by SII as a numbered sequence (`of_solicita_folios_dcto` → `of_confirma_folio` → `of_genera_folio`,
`rf_reobtencion2_folios` → `rf_reobtencion3_folios`, `af_anular1` → `af_anular2` → `af_anular3`), which
invites the assumption that the **last-numbered step is the one that actually mutates SII's state**.

## The Gotcha

For the `af_anular` (anulación de folios) flow, that assumption is wrong: `af_anular3` only **renders a
review/edit form** (prefilled `FOLIO_INI_A`/`FOLIO_FIN_A`/`MOTIVO`) — it is not itself a mutating
endpoint. The page's own `anular()` JavaScript retargets that form's `action` to a **4th, differently-
named URL, `/cvc_cgi/dte/af_anular`** (after a `confirm()` warning), and *that* is the real irreversible
submit. Posting the review form back to `af_anular3` instead of `af_anular` would not reproduce SII's
actual anulación.

This was only caught by a live, read-only discovery probe that dumped and read the real `af_anular3`
page's HTML rather than assuming the naming pattern from the sibling `of_*`/`rf_*` flows generalizes.

## Rule

**Before implementing a new SII CVC-scraping flow (or extending an existing one), fetch and read the
actual terminal page's HTML/JS to find the literal form `action` the final submit targets — never infer
it from the numbered step names.** A numbered sequence like `stepN` does not guarantee the mutating
request is `stepN`'s own endpoint; it may be a differently-named URL that `stepN`'s page JS points at
after a client-side confirmation. Confirm this live (or from a saved HTML dump) for every new flow,
even one that looks structurally identical to an existing one.

## Related

- `service/mchile/sii/dte/DteFolioServices.xml` — `anular#Folios` (:1202+), the real `af_anular` submit;
  `list#AnularFolioCafs` (:1118+), the `af_anular1`/`af_anular2` discovery-only steps.
- `runtime/component/MoquiChile/.agent-os/specs/2026-11-03-1400-anulacion-folios-caf/shape.md` §
  "Discovery Findings" — the full field-name/endpoint map discovered live.
- [[moquichile-sii-platform-architecture]] — capacity/endpoint routing for SII's SOAP side (a related but
  distinct concern: this note is about the CVC *scraping* flows, not the SOAP envelope endpoints).
