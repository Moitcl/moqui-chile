package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification
import mchile.test.DteCertificateGenerator

import java.sql.Timestamp

import cl.moit.dte.MoquiDTEUtils
import org.w3c.dom.Document

import DTE.TestCafHelper

/**
 * ─────────────────────────────────────────────────────────────────────────────
 * Data contract enforcement: caf-crypto-identity-payload (kind: payload)
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * The SII CAF authorization crypto/identity payload — cafFragment (verbatim
 * <CAF>…</CAF> node), privateKey (RSASK/DSASK), keyType (RSA/DSA) and rut (RE,
 * emisor RUT) — flows through three stages:
 *
 *   1. PRODUCER  mchile.sii.dte.DteFolioServices.load#CafInternal
 *        parses the CAF XML (RSASK/RSAPUBK/DSASK/RE), builds the cafFragment and
 *        persists the payload onto the mchile.dte.Caf row.
 *   2. CANONICAL READ  mchile.sii.dte.DteFolioServices.get#Folio
 *        re-emits cafFragment/keyType/privateKey from the consumed active Caf row
 *        as out-params (so consumers never hand-roll a Caf entity-find).
 *   3. CONSUMERS  generaFactura.groovy / generaBoleta.groovy
 *        embed folioResult.cafFragment into the <DD> TED node and sign datosTed
 *        with folioResult.privateKey via MoquiDTEUtils.firmaTimbre → <FRMT>.
 *
 * This class proves one invariant per stage (method names match the contract's
 * `test:` references):
 *
 *   payloadParsedAndStoredOnLoad  → caf-payload-parsed-on-load
 *   getFolioReturnsCryptoPayload  → caf-payload-returned-by-getfolio
 *   payloadEmbeddedInTimbre       → caf-payload-embedded-in-ted
 *
 * Fixture discipline (setupSpec/cleanupSpec/setup/cleanup, issuer setup, login
 * "john.doe"/"moqui", CAF creation via TestCafHelper.ensureTestCaf) is copied
 * from DTE/DteEnvioSignatureTests — the canonical model for stage-3. Note that
 * TestCafHelper.ensureTestCaf → generate#TestCaf synthesizes a CAF XML with a
 * real RSA keypair and feeds it THROUGH load#CafInternal, so every CAF created
 * here has actually been parsed+stored by the producer (keyType RSA path: RSASK
 * present), giving these assertions real coverage of the producer.
 *
 * This class uses a UNIQUE issuer RUT (77777777-7, valid mod-11 DV) distinct from
 * DteEnvioSignatureTests' 55555555-5, to avoid FiscalTaxDocument ID collisions
 * (FTD IDs are scoped by RUT: TIPO-RUT-FOLIO).
 */
class CafCryptoIdentityPayloadContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(CafCryptoIdentityPayloadContractTests.class)
    @Shared ExecutionContext ec
    @Shared long startTime = System.currentTimeMillis()

    // Unique issuer RUT for this class — 77777777-7: mod-11 DV check
    //   digits 7,7,7,7,7,7,7,7 · weights 2,3,4,5,6,7,2,3 (right→left)
    //   sum = 14+21+28+35+42+49+14+21 = 224; 224 mod 11 = 4; DV = 11-4 = 7 ✓
    @Shared String issuerRut = "77777777-7"
    @Shared String issuerRutNoDv = "77777777"

    @Shared String testIssuerPartyId
    @Shared String testReceiverPartyId
    @Shared String testProductId
    @Shared List<String> createdFiscalTaxDocumentIds = []

    def setupSpec() {
        logger.info("=== Starting CAF Crypto/Identity Payload Contract Tests ===")

        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.user.setEffectiveTime(new Timestamp(startTime))

        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 92000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.product.Product", 92000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 92000, 10)

        initializeTestData()
        logger.info("Test data initialization completed: issuer=${testIssuerPartyId}")
    }

    def cleanupSpec() {
        logger.info("=== CAF Crypto/Identity Payload Contract Tests Complete ===")

        cleanupTestData()

        ec.entity.tempResetSequencedIdPrimary("mchile.dte.FiscalTaxDocument")
        ec.entity.tempResetSequencedIdPrimary("mantle.product.Product")
        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")

        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
        ec.transaction.commit()
    }

    // ==================== Test Cases ====================

    /**
     * INVARIANT caf-payload-parsed-on-load:
     * load#CafInternal persists cafFragment, privateKey, keyType and rut onto the
     * Caf row; keyType is 'RSA' when RSASK is present.
     *
     * ensureTestCaf → generate#TestCaf synthesizes a CAF XML with a real RSA
     * keypair and runs it THROUGH load#CafInternal, so re-reading the resulting
     * Caf row exercises the producer's parse+store path (RSA path: RSASK present).
     */
    def "payloadParsedAndStoredOnLoad"() {
        when: "a CAF is created via the helper (generate#TestCaf -> load#CafInternal)"
        String cafId = TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-33", 20)

        and: "the resulting Caf row is re-read"
        EntityValue caf = ec.entity.find("mchile.dte.Caf")
                .condition("cafId", cafId)
                .disableAuthz().one()

        then: "load#CafInternal persisted the full crypto/identity payload"
        cafId != null
        caf != null
        // cafFragment: verbatim <CAF> node parsed/serialized by the producer
        caf.cafFragment != null
        (caf.cafFragment as String).length() > 0
        (caf.cafFragment as String).contains("<CAF")
        // privateKey: RSASK extracted from the CAF XML
        caf.privateKey != null
        (caf.privateKey as String).length() > 0
        // keyType: RSA because RSASK is present (synthetic CAF uses an RSA keypair)
        caf.keyType == 'RSA'
        // rut: emisor RUT (RE), cross-checked vs get#RutForParty at load time
        caf.rut == issuerRut
    }

    /**
     * INVARIANT caf-payload-returned-by-getfolio:
     * get#Folio returns the consumed folio's cafFragment, keyType and privateKey
     * from the same active Caf row — proving consumers do not need to hand-roll a
     * separate Caf lookup for the crypto payload.
     */
    def "getFolioReturnsCryptoPayload"() {
        given: "an active CAF (with NotIssued folio placeholders) for the issuer"
        String cafId = TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-33", 20)
        EntityValue caf = ec.entity.find("mchile.dte.Caf")
                .condition("cafId", cafId)
                .disableAuthz().one()

        when: "a folio is obtained via the canonical read"
        Map result = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#Folio")
                .parameters([
                        fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                        partyId: testIssuerPartyId
                ]).call()

        then: "get#Folio re-emits the payload from the same active Caf row"
        !ec.message.hasError()
        result.folio != null
        // cafFragment / keyType / privateKey come straight off the consumed CAF
        result.cafFragment != null
        result.keyType != null
        result.privateKey != null
        result.cafFragment == caf.cafFragment
        result.keyType == caf.keyType
        result.privateKey == caf.privateKey
    }

    /**
     * INVARIANT caf-payload-embedded-in-ted:
     * generaBoleta embeds folioResult.cafFragment into the <DD> TED node and signs
     * datosTed with folioResult.privateKey via MoquiDTEUtils.firmaTimbre → <FRMT>.
     *
     * We generate a real Boleta (Ftdt-39) using the full issuer fixture and obtain
     * the signed DTE XML the SAME way DteEnvioSignatureTests does: genera#EnvioBoleta
     * with skipEnvioCreation:true → signedXmlBytes → String. We then assert the TED
     * carries both the CAF fragment (cafFragment → <DD>) and the timbre signature
     * (privateKey → <FRMT algoritmo="SHA1withRSA">). Substring checks are normalized
     * for whitespace because the embedding does .replaceAll('>\\s*<','><').trim().
     */
    def "payloadEmbeddedInTimbre"() {
        given: "the CAF fragment that get#Folio would emit for this issuer/type"
        TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-39", 20)
        Map folioResult = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#Folio")
                .parameters([
                        fiscalTaxDocumentTypeEnumId: "Ftdt-39",
                        partyId: testIssuerPartyId
                ]).call()
        ec.message.clearAll()
        String cafFragment = folioResult.cafFragment as String
        // normalized as the TED embedding does, so substring checks line up
        String cafFragmentNorm = cafFragment.replaceAll('>\\s*<', '><').trim()

        when: "a Boleta is generated (consumer generaBoleta.groovy builds the TED)"
        Map boletaResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
                .parameters([
                        fiscalTaxDocumentTypeEnumId: "Ftdt-39",
                        issuerPartyId: testIssuerPartyId,
                        rutReceptor: "76086428-5",
                        receiverPartyId: testReceiverPartyId,
                        razonSocialReceptor: "Test DTE Receiver Organization",
                        contactoReceptor: "Test Contact",
                        direccionReceptor: "Receiver Street 456",
                        comunaReceptor: "Valparaiso",
                        detailList: [[ description: "Test Product Boleta", quantity: 1, amount: 10000 ]]
                ]).call()

        if (boletaResult.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(boletaResult.fiscalTaxDocumentId)
        }
        String boletaErrors = ec.message.getErrorsString()
        logger.info("Boleta generation: fiscalTaxDocumentId=${boletaResult.fiscalTaxDocumentId}, errors=${boletaErrors}")

        and: "the signed DTE XML is obtained (same path as DteEnvioSignatureTests)"
        ec.message.clearAll()
        Map envioResult = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.genera#EnvioBoleta")
                .parameters([
                        organizationPartyId: testIssuerPartyId,
                        documentIdList: [boletaResult.fiscalTaxDocumentId],
                        skipEnvioCreation: true
                ]).call()
        String envioErrors = ec.message.getErrorsString()
        byte[] signedXmlBytes = envioResult.signedXmlBytes
        String signedXml = signedXmlBytes ? new String(signedXmlBytes, "ISO-8859-1") : null
        String signedXmlNorm = signedXml ? signedXml.replaceAll('>\\s*<', '><').trim() : null

        then: "no errors and the signed XML was produced"
        boletaResult.fiscalTaxDocumentId != null
        !boletaErrors
        signedXmlBytes != null
        !envioErrors

        and: "the TED carries the CAF fragment (cafFragment -> <DD>)"
        // <TED> block with an embedded <CAF ...> node inside the <DD>
        signedXmlNorm.contains("<TED")
        signedXmlNorm.contains("<CAF")
        // a recognizable substring of the actual Caf.cafFragment appears verbatim:
        // the issuer RUT carried inside the CAF's <RE> element
        signedXmlNorm.contains("<RE>${issuerRut}</RE>")
        // and the opening of the parsed CAF fragment is embedded as-is
        cafFragmentNorm.length() > 0
        signedXmlNorm.contains(cafFragmentNorm.substring(0, Math.min(40, cafFragmentNorm.length())))

        and: "the timbre signature is present (privateKey -> firmaTimbre -> <FRMT>)"
        signedXmlNorm.contains('<FRMT')
        signedXmlNorm.contains('algoritmo="SHA1withRSA"')
        // <FRMT ...>…</FRMT> non-empty signature content
        (signedXmlNorm =~ /<FRMT[^>]*>[^<]+<\/FRMT>/).find()
    }

    // ==================== Test Data Setup ====================

    private void initializeTestData() {
        ec.artifactExecution.disableAuthz()
        try {
            // ---- Issuer organization (full DTE fixture, modeled on DteEnvioSignatureTests) ----
            String testPartyId = "TEST_CAFPAYLOAD_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: testPartyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                    .parameters([partyId: testPartyId, organizationName: "Test CAF Payload Organization"]).call()

            if (ec.message.hasError()) {
                String errors = ec.message.getErrorsString()
                ec.message.clearErrors()
                throw new Exception("Could not create test issuer party: ${errors}")
            }
            testIssuerPartyId = testPartyId

            ec.service.sync().name("create#mantle.party.PartyRole")
                    .parameters([partyId: testIssuerPartyId, roleTypeId: "OrgInternal"]).call()

            ec.service.sync().name("create#mantle.party.PartyIdentification")
                    .parameters([
                            partyId: testIssuerPartyId,
                            partyIdTypeEnumId: "PtidNationalTaxId",
                            idValue: issuerRut
                    ]).call()

            ec.service.sync().name("create#mchile.dte.PartyDteParams")
                    .parameters([
                            partyId: testIssuerPartyId,
                            razonSocialOrganizacion: "Test CAF Payload Organization",
                            direccionOrigen: "Av. Test 123",
                            comunaOrigen: "Santiago",
                            ciudadOrigen: "Santiago",
                            numeroResolucionSii: "999",
                            fechaResolucionSii: "2024-01-01",
                            oficinaSII: "SANTIAGO CENTRO",
                            codigosActividadEconomica: "999999",
                            certData: createTestPkcs12Certificate(),
                            passCert: "test123"
                    ]).call()

            ec.service.sync().name("create#mchile.dte.PartyGiro")
                    .parameters([
                            giroId: testIssuerPartyId + "-GIRO",
                            partyId: testIssuerPartyId,
                            isPrimary: "Primario",
                            description: "Giro de Organizacion Prueba"
                    ]).call()

            if (ec.message.hasError()) {
                logger.warn("Clearing errors before receiver creation: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
            }

            // ---- Receiver organization (needed for generate#Boleta in method 3) ----
            String testReceiverPartyIdVal = "TEST_CAFPAYLOAD_RCV_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: testReceiverPartyIdVal, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                    .parameters([partyId: testReceiverPartyIdVal, organizationName: "Test CAF Payload Receiver"]).call()

            if (ec.message.hasError()) {
                String errors = ec.message.getErrorsString()
                ec.message.clearErrors()
                throw new Exception("Could not create test receiver party: ${errors}")
            }

            ec.service.sync().name("create#mantle.party.PartyRole")
                    .parameters([partyId: testReceiverPartyIdVal, roleTypeId: "Customer"]).call()
            this.testReceiverPartyId = testReceiverPartyIdVal

            ec.service.sync().name("create#mantle.party.PartyIdentification")
                    .parameters([
                            partyId: testReceiverPartyId,
                            partyIdTypeEnumId: "PtidNationalTaxId",
                            idValue: "76086428-5"
                    ]).call()

            ec.service.sync().name("create#mchile.dte.PartyGiro")
                    .parameters([
                            giroId: testReceiverPartyId + "-GIRO",
                            partyId: testReceiverPartyId,
                            isPrimary: "Primario",
                            description: "Giro de Organizacion Receptora Prueba"
                    ]).call()

            if (ec.message.hasError()) {
                logger.warn("Clearing errors after receiver giro: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
            }

            Map addressResult = ec.service.sync().name("mantle.party.ContactServices.create#PostalAddress")
                    .parameters([
                            contactNumber: "Test Address 456",
                            address1: "Av Test Receiver 456",
                            city: "Santiago",
                            stateProvinceGeoId: "CHL_13123",
                            postalCode: "8320000",
                            countryGeoId: "CHL"
                    ]).call()

            ec.service.sync().name("create#mantle.party.contact.PartyContactMech")
                    .parameters([
                            partyId: testReceiverPartyId,
                            contactMechId: addressResult.contactMechId,
                            contactMechPurposeId: "PostalTax",
                            fromDate: ec.user.nowTimestamp
                    ]).call()

            if (ec.message.hasError()) {
                logger.warn("Clearing errors after address: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
            }

            // ---- Test product ----
            String testProductIdVal = "TEST_CAFPAYLOAD_PROD_${System.currentTimeMillis()}"
            ec.service.sync().name("create#mantle.product.Product")
                    .parameters([
                            productId: testProductIdVal,
                            productName: "Test CAF Payload Product",
                            productTypeEnumId: "PtService",
                            description: "Test product for CAF payload contract tests"
                    ]).call()
            this.testProductId = testProductIdVal

            // ---- Certificate (RUT extension) for the issuer ----
            generateTestCertificate()

            logger.info("Test data initialized: issuer=${testIssuerPartyId}, receiver=${testReceiverPartyId}")
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    private void generateTestCertificate() {
        try {
            Map certResult = ec.service.sync().name("mchile.test.TestCertificateServices.generate#TestCertificate")
                    .parameters([
                            partyId: testIssuerPartyId,
                            rut: issuerRut,
                            organizationName: "Test CAF Payload Organization",
                            validityDays: 365
                    ]).call()
            logger.info("Generated fresh test certificate with RUT extension for ${testIssuerPartyId}")
            updatePartyDteParamsWithPKCS12Certificate(certResult)
        } catch (Exception e) {
            logger.warn("Could not generate dynamic certificate: ${e.message}")
        }
    }

    private void updatePartyDteParamsWithPKCS12Certificate(Map certResult) {
        try {
            Map pkcs12Data = DteCertificateGenerator.generateTestCertificateData([
                    subjectDN: "CN=Test CAF Payload Organization,O=Test CAF Payload Organization,C=CL",
                    personRut: "12345678-5",
                    issuerRut: "96790240-3",
                    password: "test123",
                    alias: "dte-cert-${testIssuerPartyId}"
            ])
            EntityValue dteParams = ec.entity.find("mchile.dte.PartyDteParams")
                    .condition("partyId", testIssuerPartyId).one()
            if (dteParams) {
                dteParams.certData = pkcs12Data.certData
                dteParams.passCert = pkcs12Data.passCert
                dteParams.update()
                logger.info("Updated PartyDteParams with PKCS12 certificate")
            }
        } catch (Exception e) {
            logger.warn("Could not update PartyDteParams with PKCS12 certificate: ${e.message}")
        }
    }

    private String createTestPkcs12Certificate() {
        try {
            Map certData = DteCertificateGenerator.generateTestCertificateData([
                    subjectDN: "CN=Test CAF Payload Organization,O=Test CAF Payload Organization,C=CL",
                    personRut: "12345678-5",
                    issuerRut: "96790240-3",
                    keySize: 2048,
                    validityDays: 365,
                    password: "test123",
                    alias: "test"
            ])
            return certData.certData
        } catch (Exception e) {
            logger.warn("Failed to create test PKCS12 certificate: ${e.message}")
            return null
        }
    }

    // ==================== Cleanup ====================

    private void cleanupTestData() {
        ec.transaction.begin(null)
        ec.artifactExecution.disableAuthz()
        try {
            for (String fiscalTaxDocumentId in createdFiscalTaxDocumentIds) {
                ec.entity.find("mchile.dte.FiscalTaxDocumentAttributes")
                        .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.FiscalTaxDocumentContent")
                        .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.ReferenciaDte")
                        .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.FiscalTaxDocumentEmailMessage")
                        .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.DteEnvioFiscalTaxDocument")
                        .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.FiscalTaxDocumentTerm")
                        .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()

                EntityValue ftd = ec.entity.find("mchile.dte.FiscalTaxDocument")
                        .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).one()
                if (ftd) {
                    ftd.statusId = 'Ftd-NotIssued'
                    ftd.sentAuthStatusId = 'Ftd-NotSentAuth'
                    ftd.sentRecStatusId = 'Ftd-NotSentRec'
                    ftd.date = null
                    ftd.update()
                }
            }

            if (testIssuerPartyId) {
                try { cleanupPartyDependencies(testIssuerPartyId) } catch (Exception e) {
                    logger.warn("Could not cleanup issuer party: ${e.message}")
                }
            }
            if (testReceiverPartyId) {
                try { cleanupPartyDependencies(testReceiverPartyId) } catch (Exception e) {
                    logger.warn("Could not cleanup receiver party: ${e.message}")
                }
            }
            if (testProductId) {
                try {
                    ec.entity.find("mantle.product.Product")
                            .condition("productId", testProductId).deleteAll()
                } catch (Exception e) {
                    logger.warn("Could not delete test product: ${e.message}")
                }
            }

            ec.transaction.commit()
        } catch (Exception e) {
            logger.error("Error during test data cleanup: ${e.message}", e)
            ec.transaction.rollback("Error during cleanup in CafCryptoIdentityPayloadContractTests", e)
        } finally {
            ec.artifactExecution.enableAuthz()
            ec.message.clearErrors()
        }
    }

    private void cleanupPartyDependencies(String partyId) {
        ec.entity.find("mantle.party.contact.PartyContactMech")
                .condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.PartyIdentification")
                .condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.PartyRole")
                .condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.PartyRelationship")
                .condition("fromPartyId", partyId).deleteAll()
        ec.entity.find("mantle.party.PartyRelationship")
                .condition("toPartyId", partyId).deleteAll()

        ec.entity.find("mchile.dte.PartyGiro")
                .condition("partyId", partyId).deleteAll()

        List cafList = ec.entity.find("mchile.dte.Caf")
                .condition("issuerPartyId", partyId).list()
        for (EntityValue caf : cafList) {
            ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("issuerPartyId", partyId)
                    .condition("fiscalTaxDocumentTypeEnumId", caf.fiscalTaxDocumentTypeEnumId)
                    .deleteAll()
        }
        ec.entity.find("mchile.dte.Caf")
                .condition("issuerPartyId", partyId).deleteAll()

        ec.entity.find("mchile.dte.PartyDteParams")
                .condition("partyId", partyId).deleteAll()

        ec.entity.find("mantle.party.Organization")
                .condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.Party")
                .condition("partyId", partyId).deleteAll()
    }
}
