# DTE Signature Verification in parseDte.groovy

## Overview

`parseDte.groovy` (`MoquiChile/service/mchile/sii/dte/groovy/parseDte.groovy`) verifies XML digital signatures on incoming DTEs. It handles two cases based on namespace presence:

1. **Namespace present** (`xmlns="http://www.sii.cl/SiiDte"`): Verify with namespace XPaths, fallback strips namespace via string replacement and retries
2. **No namespace**: Verify with plain XPaths, fallback adds namespace and retries

## Namespace Asymmetry: Boletas vs Regular DTEs

Regular DTEs from PortalMipyme arrive **with** the SII namespace, entering the "Namespace is SII" branch. Boletas (types 39/41) arrive **without** namespace, entering the "No namespace" branch.

This happens because Boletas use a different envelope schema (`EnvioBOLETA_v11.xsd`) and PortalMipyme's download endpoint strips the namespace differently for them.

## Fallback Approach: String Replacement

Both fallback paths must re-serialize and re-parse the XML to modify the namespace. The correct approach (matching the "has namespace" branch) is **string replacement on serialized bytes**:

- **Strip namespace**: `.replaceAll(" xmlns=\"http://www.sii.cl/SiiDte\"", "")`
- **Add namespace**: `.replaceFirst("<DTE ", "<DTE xmlns=\"http://www.sii.cl/SiiDte\" ").replaceFirst("<DTE>", "<DTE xmlns=\"http://www.sii.cl/SiiDte\">")`

Adding the namespace to the root `<DTE>` element causes all child elements to inherit it via XML namespace inheritance, matching the original canonical form the signature was computed against.

## Anti-pattern: XmlNamespaceTranslator

Do **not** use `XmlNamespaceTranslator` to add namespace back. It fails with `NOT_FOUND_ERR` because:

1. First `verifySignature` call registers `ID` attributes via `setIdAttributeNS(null, "ID", true)` on the `Documento` element
2. Even after re-parsing to get a clean document, `XmlNamespaceTranslator.translateNamespaces()` renames ALL nodes including attributes — unprefixed attributes should NOT get a namespace in XML, and `renameNode` on certain attribute configurations throws `DOMException: NOT_FOUND_ERR`

## XPath Patterns

| Context | Document Path | Timestamp Path |
|---------|--------------|----------------|
| With namespace | `/sii:DTE/sii:Documento\|/sii:DTE/sii:Liquidacion\|/sii:DTE/sii:Exportaciones` | `/sii:DTE/sii:Documento/sii:TmstFirma\|...` |
| Without namespace | `/DTE/Documento\|/DTE/Liquidacion\|/DTE/Exportaciones` | `/DTE/Documento/TmstFirma\|...` |

Both Boletas and regular DTEs use `<DTE><Documento>` structure (confirmed by `EnvioBOLETA_v11.xsd` `BOLETADefType`). The XPath patterns are identical.

## Gotcha: `Signature.verify()` Throws on a Wrong-Size Key (Doesn't Return `false`)

`java.security.Signature.verify(sig)` does **not** always return `false` for a bad signature: when the
signature length doesn't match the verifying key — e.g. a signature made with a 1024-bit key checked
against a 512-bit key — it **throws** `SignatureException: Bad signature length: got N but was expecting
M`. Any verification helper must therefore wrap `verify()` in `try/catch` and treat the exception as
"not verified", or a mismatched-key document surfaces as an uncaught 500 instead of a clean "firma no
válida".

```groovy
boolean ok = false
try { ok = MoquiDTEUtils.verifyFrma(daBytes, frmaB64, siiCertPem) }
catch (Exception e) { vLog.warn("FRMA verify error: ${e.message}"); ok = false }
```

Discovered adding CAF FRMA verification (ticket 101737): a CAF signed with a different key size threw
rather than returning false. See `moquichile-caf-frma-validation.md`.

## See Also

- `MoquiChile/service/mchile/sii/dte/groovy/parseDte.groovy` — Signature verification logic
- `MoquiChile/src/main/groovy/cl/moit/dte/MoquiDTEUtils.groovy` — `verifySignature()`, `sign()`
- `MoquiChile/src/main/java/cl/moit/dte/XmlNamespaceTranslator.java` — Broken namespace translator (do not use for this purpose)
- `MoquiChile/resource/dte/schemas/EnvioBOLETA_v11.xsd` — Boleta schema (`BOLETADefType`)
- `MoquiChile/resource/dte/schemas/DTE_v10.xsd` — Regular DTE schema (`DTEDefType`)
