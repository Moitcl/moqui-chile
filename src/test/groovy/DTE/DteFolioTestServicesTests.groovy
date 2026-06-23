package DTE

import cl.moit.dte.MoquiDTEUtils
import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.RSAPublicKeySpec

/**
 * Tests for mchile.sii.dte.DteFolioTestServices.generate#TestCaf.
 *
 * Regression coverage for a bug where the synthesized PEM private key
 * was written with a PKCS#1 header ("-----BEGIN RSA PRIVATE KEY-----")
 * but the body actually held PKCS#8 bytes (Java's default Key.getEncoded()
 * format). KeyHelper.parseKey dispatched on the header, re-wrapped
 * already-PKCS#8 bytes in another PKCS#8 envelope, and timbre signing
 * threw InvalidKeySpecException, leaving generated CAFs unusable for
 * issuing DTEs.
 */
class DteFolioTestServicesTests extends Specification {

    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteFolioTestServicesTests.class)
    @Shared ExecutionContext ec

    // Unique valid RUT (DV computed by mod-11 algorithm), chosen to avoid
    // collisions with other test classes' 66666666-6 / 77777777-7 / 81000005-8.
    // 60606060: weighted sum = 6*(3+5+7+3) = 108; 108 mod 11 = 9; DV = 11-9 = 2.
    @Shared String testIssuerPartyId = "TEST_CAFGEN_ISSUER_${System.currentTimeMillis()}"
    @Shared String testRut = "60606060-2"
    @Shared String testFtdtEnum = "Ftdt-33"

    @Shared String generatedCafId

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 60100, 100)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.Caf", 60200, 100)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 60300, 200)

        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
        try {
            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: testIssuerPartyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.PartyRole")
                    .parameters([partyId: testIssuerPartyId, roleTypeId: "OrgInternal"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                    .parameters([partyId: testIssuerPartyId, organizationName: "Test CAF Generation Org"]).call()
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                    .parameters([partyId: testIssuerPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: testRut]).call()
            if (ec.message.hasError()) {
                String err = ec.message.errorsString
                ec.message.clearErrors()
                ec.transaction.rollback("setup failed", null)
                throw new IllegalStateException("Test setup failed: ${err}")
            }
            ec.transaction.commit()
        } catch (Throwable t) {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("setup exception", t)
            throw t
        }
    }

    def cleanupSpec() {
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
        try {
            ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("issuerPartyId", testIssuerPartyId).deleteAll()
            ec.entity.find("mchile.dte.Caf")
                    .condition("issuerPartyId", testIssuerPartyId).deleteAll()
            ec.entity.find("mantle.party.PartyIdentification")
                    .condition("partyId", testIssuerPartyId).deleteAll()
            ec.entity.find("mantle.party.PartyRole")
                    .condition("partyId", testIssuerPartyId).deleteAll()
            ec.entity.find("mantle.party.Organization")
                    .condition("partyId", testIssuerPartyId).deleteAll()
            ec.entity.find("mantle.party.Party")
                    .condition("partyId", testIssuerPartyId).deleteAll()
            ec.transaction.commit()
        } catch (Throwable t) {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("cleanup exception", t)
        }
        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")
        ec.entity.tempResetSequencedIdPrimary("mchile.dte.Caf")
        ec.entity.tempResetSequencedIdPrimary("mchile.dte.FiscalTaxDocument")
        ec.message.clearAll()
        ec.user.logoutUser()
    }

    def "generate#TestCaf produces a CAF whose private key signs a timbre"() {
        when: "we generate a synthetic CAF for the test issuer"
        Map result = ec.service.sync()
                .name("mchile.sii.dte.DteFolioTestServices.generate#TestCaf")
                .parameters([
                        partyId: testIssuerPartyId,
                        fiscalTaxDocumentTypeEnumId: testFtdtEnum,
                        folioAmount: 10,
                        desde: 1,
                        activateCaf: true
                ]).call()

        then: "the service succeeds and returns a cafId"
        !ec.message.hasError()
        result?.cafId != null
        (generatedCafId = result.cafId) != null

        when: "we re-read the stored CAF row"
        EntityValue caf = ec.entity.find("mchile.dte.Caf")
                .condition("cafId", generatedCafId).disableAuthz().one()

        then: "the row carries a PKCS#8 private key and matching RSA public key"
        caf != null
        (caf.privateKey as String)?.contains("-----BEGIN PRIVATE KEY-----")
        (caf.publicKey as String)?.contains("-----BEGIN PUBLIC KEY-----")
        caf.keyType == "RSA"

        when: "we sign a sample TED payload with the CAF's private key"
        String sampleTed = "<DD><RE>${testRut}</RE><TD>33</TD><F>1</F></DD>".toString()
        String firmaB64 = MoquiDTEUtils.firmaTimbre(sampleTed, caf.privateKey as String)

        then: "signing succeeds (this is where the bug surfaced as InvalidKeySpecException)"
        firmaB64 != null
        firmaB64.length() > 0

        and: "the signature verifies against the RSAPK modulus/exponent stored in the CAF XML"
        def autorizacion = new groovy.xml.XmlParser(false, false).parseText(caf.cafData as String)
        BigInteger modulus = new BigInteger(1, Base64.mimeDecoder.decode(autorizacion.CAF.DA.RSAPK.M.text() as String))
        BigInteger exponent = new BigInteger(1, Base64.mimeDecoder.decode(autorizacion.CAF.DA.RSAPK.E.text() as String))
        PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(modulus, exponent))
        Signature verifier = Signature.getInstance("SHA1withRSA")
        verifier.initVerify(pub)
        verifier.update(sampleTed.getBytes("ISO-8859-1"))
        verifier.verify(Base64.mimeDecoder.decode(firmaB64))
    }

    def "FiscalTaxDocument placeholders are reserved for the CAF range"() {
        expect:
        long count = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("issuerPartyId", testIssuerPartyId)
                .condition("fiscalTaxDocumentTypeEnumId", testFtdtEnum)
                .disableAuthz().count()
        count == 10L
    }
}
