package DTE

import cl.moit.dte.MoquiDTEUtils
import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.sql.Timestamp

/**
 * Ticket 101737 — CAF registration validations.
 *
 * Covers the two SII-mandated checks added to load#CafInternal:
 *   1. the SII FRMA signature over DA (verified with the SII public key selected by IDK), and
 *   2. the embedded key pair round-trip (sign with RSASK, verify with the SII-certified public key).
 *
 * Plus the operational safety valve: enforcement mode (enforce|warn|off) and the data-driven SII key
 * store keyed by IDK.
 *
 * The happy path is exercised with a self-consistent synthetic CAF signed by a TEST "SII" key seeded
 * under IDK 9999 (created here, never shipped). A separate provenance guard proves the REAL seeded
 * production key (IDK 300) verifies a genuine SII signature taken from the DTE corpus — this fails the
 * build if the seeded certificate is ever wrong.
 */
class CafFrmaValidationTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(CafFrmaValidationTests.class)
    @Shared ExecutionContext ec
    @Shared long startTime = System.currentTimeMillis()

    // 60600606-3: mod-11 DV — 6·2+0·3+6·4+0·5+0·6+6·7+0·2+6·3 = 96; 96 mod 11 = 8; DV = 11-8 = 3 ✓
    @Shared String issuerRut = "60600606-3"
    @Shared String issuerPartyId

    @Shared KeyPair siiKeyPair          // the pretend-SII signing key (public seeded as IDK 9999)
    @Shared String testIdk = "9999"

    static final String CORPUS_DTE = "component://MoquiChile/src/test/resources/dte-corpus/warmup-dte-33.xml"

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.user.setEffectiveTime(new Timestamp(startTime))
        ec.artifactExecution.disableAuthz()
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 94000, 10)

        // Test "SII" key: sign CAFs with its private key, seed its public key as an active SiiPublicKey.
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA"); kpg.initialize(1024)
        siiKeyPair = kpg.generateKeyPair()
        String siiPubPem = "-----BEGIN PUBLIC KEY-----\n" +
                Base64.mimeEncoder.encodeToString(siiKeyPair.public.encoded) +
                "\n-----END PUBLIC KEY-----"
        ec.service.sync().name("create#mchile.dte.SiiPublicKey")
                .parameters([idk: testIdk, active: "Y", environment: "test",
                             description: "TEST SII key (ticket 101737 tests)", publicKey: siiPubPem]).call()

        // Minimal issuer org with a national-tax-id (RUT) so get#RutForParty resolves.
        issuerPartyId = "TEST_CAFFRMA_${startTime}".toString()
        ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: issuerPartyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
        ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: issuerPartyId, organizationName: "Test CAF FRMA Org"]).call()
        ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: issuerPartyId, roleTypeId: "OrgInternal"]).call()
        ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: issuerPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: issuerRut]).call()
        if (ec.message.hasError()) {
            String e = ec.message.errorsString; ec.message.clearErrors()
            throw new IllegalStateException("setup failed: ${e}")
        }
    }

    def cleanupSpec() {
        ec.entity.find("mchile.dte.SiiPublicKey").condition("idk", testIdk).disableAuthz().deleteAll()
        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")
        ec.destroy()
    }

    // No shared ambient transaction: each load#CafInternal manages its own tx (commit on success,
    // rollback on the intentional error-path check-errors), so an expected error never poisons a
    // shared tx / cleanup commit.
    def setup() { ec.message.clearAll(); ec.artifactExecution.disableAuthz() }
    def cleanup() { ec.artifactExecution.enableAuthz() }

    // ---- helpers --------------------------------------------------------------------------------

    /** Build a synthetic CAF authorization file, signing DA with the test SII key. */
    private byte[] buildSignedCaf(int desde, int hasta, String idk = testIdk,
                                  boolean tamperAfterSign = false, boolean mismatchKeyPair = false,
                                  boolean prettyPrintDa = false) {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA"); kpg.initialize(1024)
        KeyPair taxpayer = kpg.generateKeyPair()
        RSAPublicKey rsapk = (RSAPublicKey) (mismatchKeyPair ? kpg.generateKeyPair().public : taxpayer.public)
        String modB64 = Base64.encoder.encodeToString(rsapk.modulus.toByteArray())
        String expB64 = Base64.encoder.encodeToString(rsapk.publicExponent.toByteArray())
        String privPem = "-----BEGIN PRIVATE KEY-----\n" +
                Base64.mimeEncoder.encodeToString(taxpayer.private.encoded) + "\n-----END PRIVATE KEY-----\n"
        String pubPem = "-----BEGIN PUBLIC KEY-----\n" +
                Base64.mimeEncoder.encodeToString(taxpayer.public.encoded) + "\n-----END PUBLIC KEY-----\n"

        // DA exactly as it will appear in the file (sign these bytes).
        String da = "<DA><RE>${issuerRut}</RE><RS>Test CAF FRMA Org</RS><TD>33</TD>" +
                "<RNG><D>${desde}</D><H>${hasta}</H></RNG><FA>2026-08-28</FA>" +
                "<RSAPK><M>${modB64}</M><E>${expB64}</E></RSAPK><IDK>${idk}</IDK></DA>"
        Signature s = Signature.getInstance("SHA1withRSA"); s.initSign(siiKeyPair.private)
        s.update(da.getBytes("ISO-8859-1"))
        String frma = Base64.encoder.encodeToString(s.sign())

        // Tamper the DA *after* signing → the stored DA no longer matches the signature (RS is not a
        // validated field, so it changes nothing else). Reproduces an adulterated/corrupt CAF.
        String daOut = tamperAfterSign ? da.replace("<RS>Test CAF FRMA Org</RS>", "<RS>Adulterado</RS>") : da
        // The SII portal (of_genera_archivo) delivers DA pretty-printed: whitespace between tags that was
        // never signed. Reproduce it by inserting inter-tag newlines *after* signing (base64/text untouched).
        if (prettyPrintDa) daOut = daOut.replace("><", ">\n  <")
        String xml = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>\n<AUTORIZACION><CAF version=\"1.0\">" +
                daOut + "<FRMA algoritmo=\"SHA1withRSA\">${frma}</FRMA></CAF>" +
                "<RSASK>${privPem}</RSASK><RSAPUBK>${pubPem}</RSAPUBK></AUTORIZACION>"
        return xml.getBytes("ISO-8859-1")
    }

    private Map loadCaf(byte[] bytes) {
        Map r = ec.service.sync().name("mchile.sii.dte.DteFolioServices.load#CafInternal")
                .parameters([contentByteArray: bytes, filename: "test.xml", partyId: issuerPartyId, activateCaf: false])
                .call()
        return r
    }

    private void setEnforcement(String mode) {
        ec.service.sync().name("store#mantle.party.PartySetting")
                .parameters([partyId: issuerPartyId, partySettingTypeId: "moit.dte.CafFrmaEnforcement", settingValue: mode]).call()
    }
    private void clearEnforcement() {
        // Wrap in a transaction: deleting a PartySetting fires the MantleParty DataDocument DataFeed
        // check, which must enlist in an active tx. The suite runs with no ambient tx (setEnforcement
        // goes through the store# service, which opens its own), so this raw deleteAll needs one too.
        boolean began = ec.transaction.begin(null)
        try {
            ec.entity.find("mantle.party.PartySetting").condition("partyId", issuerPartyId)
                    .condition("partySettingTypeId", "moit.dte.CafFrmaEnforcement").disableAuthz().deleteAll()
        } finally {
            if (began) ec.transaction.commit()
        }
    }

    // ---- provenance guard (real SII key) --------------------------------------------------------

    def "seeded production SII key (IDK 300) verifies a genuine SII signature from the corpus"() {
        given: "the real IDK-300 SII key as seeded, and a real CAF's DA + FRMA from the DTE corpus"
        EntityValue key300 = ec.entity.find("mchile.dte.SiiPublicKey").condition("idk", "300").disableAuthz().one()
        String xml = ec.resource.getLocationText(CORPUS_DTE, false)
        def daM = (xml =~ /(?s)<DA>.*?<\/DA>/); daM.find()
        def frmaM = (xml =~ /(?s)<FRMA[^>]*>(.*?)<\/FRMA>/); frmaM.find()

        expect: "the seeded production certificate verifies the genuine FRMA (build provenance guard)"
        key300 != null
        MoquiDTEUtils.verifyFrma(daM.group(0).getBytes("ISO-8859-1"), frmaM.group(1), key300.publicKey as String)
    }

    def "verifyFrma rejects a tampered DA"() {
        given: "a real corpus DA/FRMA with one DA byte flipped"
        EntityValue key300 = ec.entity.find("mchile.dte.SiiPublicKey").condition("idk", "300").disableAuthz().one()
        String xml = ec.resource.getLocationText(CORPUS_DTE, false)
        def daM = (xml =~ /(?s)<DA>.*?<\/DA>/); daM.find()
        def frmaM = (xml =~ /(?s)<FRMA[^>]*>(.*?)<\/FRMA>/); frmaM.find()
        byte[] da = daM.group(0).getBytes("ISO-8859-1"); da[20] = (byte) (da[20] ^ 0x01)

        expect:
        !MoquiDTEUtils.verifyFrma(da, frmaM.group(1), key300.publicKey as String)
    }

    def "verifyKeyPair accepts a matched pair and rejects a mismatched one"() {
        given:
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA"); kpg.initialize(1024)
        KeyPair kp = kpg.generateKeyPair(); RSAPublicKey pub = (RSAPublicKey) kp.public
        String privPem = "-----BEGIN PRIVATE KEY-----\n" + Base64.mimeEncoder.encodeToString(kp.private.encoded) + "\n-----END PRIVATE KEY-----"
        RSAPublicKey other = (RSAPublicKey) kpg.generateKeyPair().public

        expect: "matched → true, mismatched → false"
        MoquiDTEUtils.verifyKeyPair(privPem, pub.modulus.toByteArray(), pub.publicExponent.toByteArray())
        !MoquiDTEUtils.verifyKeyPair(privPem, other.modulus.toByteArray(), other.publicExponent.toByteArray())
    }

    // ---- load#CafInternal enforcement ------------------------------------------------------------

    def "enforce: a validly SII-signed CAF registers and is marked verified"() {
        when:
        Map r = loadCaf(buildSignedCaf(1, 10))

        then: "no error; Caf persisted with frmaVerified=Y"
        !ec.message.hasError()
        r.cafId != null
        EntityValue caf = ec.entity.find("mchile.dte.Caf").condition("cafId", r.cafId).disableAuthz().one()
        caf.frmaVerified == "Y"
        caf.frmaVerifyStatus == "verified"
    }

    def "enforce: a pretty-printed CAF (SII portal download) still verifies"() {
        when: "a validly-signed CAF whose DA carries inter-tag whitespace, as the SII portal delivers it"
        Map r = loadCaf(buildSignedCaf(400, 410, testIdk, false, false, true))

        then: "the whitespace-tolerant retry verifies it; registered as verified"
        !ec.message.hasError()
        r.cafId != null
        EntityValue caf = ec.entity.find("mchile.dte.Caf").condition("cafId", r.cafId).disableAuthz().one()
        caf.frmaVerified == "Y"
        caf.frmaVerifyStatus == "verified"
    }

    def "enforce: a tampered pretty-printed CAF is still rejected"() {
        when: "the DA is both pretty-printed and adulterated — stripping whitespace must not rescue it"
        Map r = loadCaf(buildSignedCaf(450, 460, testIdk, true, false, true))

        then:
        ec.message.hasError()
        ec.message.errorsString.toLowerCase().contains("firma")
        r.cafId == null
    }

    def "enforce: a tampered CAF is rejected (no Caf row)"() {
        when:
        Map r = loadCaf(buildSignedCaf(100, 110, testIdk, true, false))

        then:
        ec.message.hasError()
        ec.message.errorsString.toLowerCase().contains("firma")
        r.cafId == null
    }

    def "enforce: an unknown IDK is rejected with an actionable message"() {
        when: "a CAF signed but declaring an IDK with no registered key"
        Map r = loadCaf(buildSignedCaf(200, 210, "8888"))

        then:
        ec.message.hasError()
        ec.message.errorsString.contains("8888")
        r.cafId == null
    }

    def "enforce: a key-pair mismatch is rejected"() {
        when: "FRMA is valid but RSAPK does not match RSASK"
        Map r = loadCaf(buildSignedCaf(300, 310, testIdk, false, true))

        then:
        ec.message.hasError()
        ec.message.errorsString.toLowerCase().contains("par de llaves")
        r.cafId == null
    }

    def "warn: an invalid CAF still registers but is marked not-verified"() {
        given:
        setEnforcement("warn")

        when:
        Map r = loadCaf(buildSignedCaf(2000, 2010, testIdk, true, false))

        then: "registered despite the invalid signature, flagged N"
        !ec.message.hasError()
        r.cafId != null
        EntityValue caf = ec.entity.find("mchile.dte.Caf").condition("cafId", r.cafId).disableAuthz().one()
        caf.frmaVerified == "N"
        caf.frmaVerifyStatus == "invalid-signature"

        cleanup:
        clearEnforcement()
    }

    def "off: validation is skipped entirely"() {
        given:
        setEnforcement("off")

        when:
        Map r = loadCaf(buildSignedCaf(3000, 3010, testIdk, true, false))

        then:
        !ec.message.hasError()
        r.cafId != null
        EntityValue caf = ec.entity.find("mchile.dte.Caf").condition("cafId", r.cafId).disableAuthz().one()
        caf.frmaVerifyStatus == "not-verified"

        cleanup:
        clearEnforcement()
    }
}
