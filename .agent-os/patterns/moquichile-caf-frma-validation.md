# CAF FRMA (SII signature) Validation at Registration

Verifying that a CAF (Código de Autorización de Folios) is genuinely issued by the SII, at registration
in `DteFolioServices.load#CafInternal`. Two checks (ticket 101737):

1. **SII signature** — the CAF's `<FRMA>` (`Firma Digital RSA del SII sobre DA`, `SHA1withRSA`) verified
   with the SII public key selected by the CAF's `<IDK>`.
2. **Key pair** — sign a nonce with the CAF's private key (`RSASK`), verify with the SII-certified
   public key (DA `RSAPK` M/E). Only for RSA keys.

## Where to get the SII public key (the historical blocker)

`<IDK>` in `<DA>` = "Identificador de Llave" = the **serial number of a self-signed SII certificate**.
Two keys exist: **`100` = certificación (maullín)**, **`300` = producción (palena)**. The SII does NOT
publish these as a clean download (the normative instructivo requires the check but hosts no key; the
one official pointer, NIC Chile 2003, is dead and omits it). The genuine 512-bit RSA certs circulate in
every Chilean DTE library (LibreDTE `resources/certificates/{100,300}.cer`) and are trusted
**cryptographically** — a build/provenance test verifies a real corpus CAF against the seeded key.

The keys are stored as **data** in `mchile.dte.SiiPublicKey` (PK `idk`, `publicKey` = X.509 cert as
single-line base64 DER), so a new SII key is registered by adding a row — no redeploy. See the operator
runbook `MoquiChile/docs/operations/caf-validation-override.adoc`.

## Non-obvious rules

- **Verify the EXACT `<DA>…</DA>` bytes** from the original CAF (ISO-8859-1), extracted by substring —
  **never re-serialize** the parsed XML (the re-serialized `cafFragment` won't match; canonicalization is
  no-whitespace, entities escaped, Latin-1).
- **Ignore the certificate's validity dates.** The SII CAF-signing certs are X.509-**expired** (2004)
  but the key is still in active signing use — use only the RSA public key. `KeyHelper.parsePublicKey`
  reads a cert via `CertificateFactory` and returns its `getPublicKey()`, dates irrelevant.
- **Demo and test CAFs are SYNTHETIC** (placeholder FRMA — `generate#TestCaf`, `DTE/DEMO/CAF-*.xml`);
  they do **not** verify. Only real production/certification CAFs from the SII verify. The Spock
  provenance guard uses the real corpus CAF `src/test/resources/dte-corpus/warmup-dte-33.xml` (IDK 300).
- **`Signature.verify()` throws on a wrong-size-key signature** — wrap in try/catch (see
  `moquichile-dte-signature-verification.md`).

## Enforcement + skip (safety valve)

Enforcement is a runtime setting `moit.dte.CafFrmaEnforcement` (`enforce | warn | off`, default
`enforce`) read via `moitutils.PartyServices.get#PartyOrParentSetting` (per-emisor + parent rollup +
type default). Flip live to override without a redeploy. The outcome is recorded on the `Caf` row
(`frmaVerified`, `frmaVerifyStatus`) regardless of mode.

Synthetic-CAF callers pass `skipFrmaValidation=true` to `load#CafInternal` (default false; the real
`load#Caf` upload path never sets it). This is the generic "enforce-by-default boundary + internal skip"
pattern — see `standards/backend/error-handling.md` § "Enforce-by-Default Boundary Validation".

## See Also

- `MoquiChile/service/mchile/sii/dte/DteFolioServices.xml` — `load#CafInternal` validation block
- `MoquiChile/src/main/java/cl/moit/dte/KeyHelper.java` — `parsePublicKey`, `buildRsaPublicKey`
- `MoquiChile/src/main/groovy/cl/moit/dte/MoquiDTEUtils.groovy` — `verifyFrma`, `verifyKeyPair`
- `MoquiChile/src/test/groovy/DTE/CafFrmaValidationTests.groovy` — tests incl. the provenance guard
- `MoquiChile/docs/operations/caf-validation-override.adoc` — operator runbook (override procedure)
- `moquichile-dte-signature-verification.md` — related DTE signature gotchas
