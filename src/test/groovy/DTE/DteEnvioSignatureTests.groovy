package DTE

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

/**
 * Tests for DTE envio XML digital signature verification.
 * Verifies both outer (SetDTE) and inner (Documento) signatures
 * for EnvioBOLETA and EnvioDTE types.
 *
 * Serves as a regression guard for the Java 21 xmlns-stripping fix.
 */
class DteEnvioSignatureTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteEnvioSignatureTests.class)
    @Shared ExecutionContext ec
    @Shared long startTime = System.currentTimeMillis()

    // Test data IDs for cleanup
    @Shared String testIssuerPartyId
    @Shared String testReceiverPartyId
    @Shared String testProductId
    @Shared List createdFiscalTaxDocumentIds = []
    @Shared List<String> createdInvoiceIds = []

    def setupSpec() {
        logger.info("=== Starting DTE Envio Signature Tests ===")

        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.user.setEffectiveTime(new Timestamp(startTime))

        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 90000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.account.invoice.Invoice", 90000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.product.Product", 90000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 90000, 10)

        initializeTestData()
        logger.info("Test data initialization completed")
    }

    def cleanupSpec() {
        logger.info("=== DTE Envio Signature Tests Complete ===")

        cleanupTestData()

        ec.entity.tempResetSequencedIdPrimary("mchile.dte.FiscalTaxDocument")
        ec.entity.tempResetSequencedIdPrimary("mantle.account.invoice.Invoice")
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

    def "001 - EnvioBoleta outer and inner signatures verify correctly"() {
        when:
        // Generate a Boleta (type Ftdt-39)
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
        logger.info("Boleta generation result: fiscalTaxDocumentId=${boletaResult.fiscalTaxDocumentId}, errors=${boletaErrors}")

        // Create envio with skipEnvioCreation to get signed bytes without DB records
        ec.message.clearAll()
        Map envioResult = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.genera#EnvioBoleta")
            .parameters([
                organizationPartyId: testIssuerPartyId,
                documentIdList: [boletaResult.fiscalTaxDocumentId],
                skipEnvioCreation: true
            ]).call()

        String envioErrors = ec.message.getErrorsString()
        logger.info("EnvioBoleta result: signedXmlBytes size=${envioResult.signedXmlBytes?.length}, errors=${envioErrors}")

        // Parse signed XML and verify signatures
        byte[] signedXmlBytes = envioResult.signedXmlBytes
        Document doc = signedXmlBytes ? MoquiDTEUtils.parseDocument(signedXmlBytes) : null

        boolean outerSigOk = false
        boolean innerSigOk = false
        if (doc) {
            outerSigOk = MoquiDTEUtils.verifySignature(doc, "/sii:EnvioBOLETA/sii:SetDTE", "./sii:Caratula/sii:TmstFirmaEnv/text()")
            innerSigOk = MoquiDTEUtils.verifySignature(doc, "/sii:EnvioBOLETA/sii:SetDTE/sii:DTE/sii:Documento", "./sii:TmstFirma/text()")
            logger.info("EnvioBoleta signature verification: outer=${outerSigOk}, inner=${innerSigOk}")
        }

        then:
        boletaResult.fiscalTaxDocumentId != null
        !boletaErrors
        signedXmlBytes != null
        !envioErrors
        outerSigOk
        innerSigOk
    }

    def "002 - EnvioDTE outer and inner signatures verify correctly"() {
        when:
        // Generate a Factura (type Ftdt-33)
        Map facturaResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "76086428-5",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                giroReceptor: "Giro de Prueba Receptor",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                detailList: [[ description: "Test Product Factura", quantity: 1, amount: 100000 ], [ itemTypeEnumId:'ItemVatTax', quantity:1, amount:19000 ]]
            ]).call()

        if (facturaResult.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(facturaResult.fiscalTaxDocumentId)
        }

        String facturaErrors = ec.message.getErrorsString()
        logger.info("Factura generation result: fiscalTaxDocumentId=${facturaResult.fiscalTaxDocumentId}, errors=${facturaErrors}")

        // Create envio with skipEnvioCreation to get signed bytes without DB records
        ec.message.clearAll()
        Map envioResult = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.genera#EnvioDte")
            .parameters([
                organizationPartyId: testIssuerPartyId,
                documentIdList: [facturaResult.fiscalTaxDocumentId],
                skipEnvioCreation: true
            ]).call()

        String envioErrors = ec.message.getErrorsString()
        logger.info("EnvioDTE result: signedXmlBytes size=${envioResult.signedXmlBytes?.length}, errors=${envioErrors}")

        // Parse signed XML and verify signatures
        byte[] signedXmlBytes = envioResult.signedXmlBytes
        Document doc = signedXmlBytes ? MoquiDTEUtils.parseDocument(signedXmlBytes) : null

        boolean outerSigOk = false
        boolean innerSigOk = false
        if (doc) {
            outerSigOk = MoquiDTEUtils.verifySignature(doc, "/sii:EnvioDTE/sii:SetDTE", "./sii:Caratula/sii:TmstFirmaEnv/text()")
            innerSigOk = MoquiDTEUtils.verifySignature(doc, "/sii:EnvioDTE/sii:SetDTE/sii:DTE/sii:Documento", "./sii:TmstFirma/text()")
            logger.info("EnvioDTE signature verification: outer=${outerSigOk}, inner=${innerSigOk}")
        }

        then:
        facturaResult.fiscalTaxDocumentId != null
        !facturaErrors
        signedXmlBytes != null
        !envioErrors
        outerSigOk
        innerSigOk
    }

    // ==================== Test Data Setup ====================

    private void initializeTestData() {
        ec.artifactExecution.disableAuthz()
        try {
            // Create test issuer organization
            String testPartyId = "TEST_ENVIO_SIG_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                .parameters([
                    partyId: testPartyId,
                    partyTypeEnumId: "PtyOrganization",
                    disabled: "N"
                ]).call()

            ec.service.sync().name("create#mantle.party.Organization")
                .parameters([
                    partyId: testPartyId,
                    organizationName: "Test Envio Signature Organization"
                ]).call()

            if (ec.message.hasError()) {
                String errors = ec.message.getErrorsString()
                ec.message.clearErrors()
                throw new Exception("Could not create test party: ${errors}")
            }

            testIssuerPartyId = testPartyId

            ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: testIssuerPartyId, roleTypeId: "OrgInternal"]).call()

            String issuerRut = "55555555-5"
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([
                    partyId: testIssuerPartyId,
                    partyIdTypeEnumId: "PtidNationalTaxId",
                    idValue: issuerRut
                ]).call()

            ec.service.sync().name("create#mchile.dte.PartyDteParams")
                .parameters([
                    partyId: testIssuerPartyId,
                    razonSocialOrganizacion: "Test Envio Signature Organization",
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
                    isPrimary: "Y",
                    description: "Giro de Organizacion Prueba"
                ]).call()

            if (ec.message.hasError()) {
                logger.warn("Clearing errors before receiver creation: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
            }

            // Create receiver organization
            String testReceiverPartyIdVal = "TEST_ENVIO_SIG_RCV_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                .parameters([
                    partyId: testReceiverPartyIdVal,
                    partyTypeEnumId: "PtyOrganization",
                    disabled: "N"
                ]).call()

            ec.service.sync().name("create#mantle.party.Organization")
                .parameters([
                    partyId: testReceiverPartyIdVal,
                    organizationName: "Test Envio Signature Receiver"
                ]).call()

            if (ec.message.hasError()) {
                String errors = ec.message.getErrorsString()
                ec.message.clearErrors()
                throw new Exception("Could not create test receiver party: ${errors}")
            }

            ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: testReceiverPartyIdVal, roleTypeId: "Customer"]).call()

            this.testReceiverPartyId = testReceiverPartyIdVal

            String receiverRut = "76086428-5"
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([
                    partyId: testReceiverPartyId,
                    partyIdTypeEnumId: "PtidNationalTaxId",
                    idValue: receiverRut
                ]).call()

            ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([
                    giroId: testReceiverPartyId + "-GIRO",
                    partyId: testReceiverPartyId,
                    isPrimary: "Y",
                    description: "Giro de Organizacion Receptora Prueba"
                ]).call()

            if (ec.message.hasError()) {
                logger.warn("Clearing errors after receiver giro: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
            }

            // Create PostalAddress for receiver (required for Factura)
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

            // Create test product
            String testProductIdVal = "TEST_ENVIO_SIG_PROD_${System.currentTimeMillis()}"
            ec.service.sync().name("create#mantle.product.Product")
                .parameters([
                    productId: testProductIdVal,
                    productName: "Test Envio Signature Product",
                    productTypeEnumId: "PtService",
                    description: "Test product for envio signature tests"
                ]).call()

            this.testProductId = testProductIdVal

            // Generate certificate and CAFs
            generateTestCertificateAndCaf()

            logger.info("Test data initialized: issuer=${testIssuerPartyId}, receiver=${testReceiverPartyId}, product=${testProductId}")
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    private void generateTestCertificateAndCaf() {
        try {
            Map certResult = ec.service.sync().name("mchile.test.TestCertificateServices.generate#TestCertificate")
                .parameters([
                    partyId: testIssuerPartyId,
                    rut: "55555555-5",
                    organizationName: "Test Envio Signature Organization",
                    validityDays: 365
                ]).call()
            logger.info("Generated fresh test certificate with RUT extension for ${testIssuerPartyId}")

            updatePartyDteParamsWithPKCS12Certificate(certResult)
        } catch (Exception e) {
            logger.warn("Could not generate dynamic certificate: ${e.message}")
        }

        // CAFs via the shared service-based helper — single source of truth.
        TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-33", 1000) // Factura Electrónica
        TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-39", 1000) // Boleta Electrónica
    }

    private void updatePartyDteParamsWithPKCS12Certificate(Map certResult) {
        try {
            Map pkcs12Data = DteCertificateGenerator.generateTestCertificateData([
                subjectDN: "CN=Test Envio Signature Organization,O=Test Envio Signature Organization,C=CL",
                personRut: "12345678-5",
                issuerRut: "96790240-3",
                password: "test123",
                alias: "dte-cert-${testIssuerPartyId}"
            ])

            EntityValue dteParams = ec.entity.find("mchile.dte.PartyDteParams")
                .condition("partyId", testIssuerPartyId)
                .one()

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
                subjectDN: "CN=Test Envio Signature Organization,O=Test Envio Signature Organization,C=CL",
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
            try {
                Map basicCert = DteCertificateGenerator.generateBasicCertificate([
                    subjectDN: "CN=Test Envio Signature Organization,O=Test Envio Signature Organization,C=CL",
                    keySize: 2048,
                    validityDays: 365
                ])
                byte[] pkcs12Data = DteCertificateGenerator.createPKCS12(
                    basicCert.certificate, basicCert.privateKey, "test", "test123"
                )
                return pkcs12Data.encodeBase64().toString()
            } catch (Exception e2) {
                logger.error("Failed to create fallback certificate: ${e2.message}")
                return null
            }
        }
    }

    // ==================== Cleanup ====================

    private void cleanupTestData() {
        ec.transaction.begin(null)
        ec.artifactExecution.disableAuthz()

        try {
            // Reset created fiscal tax documents
            for (String fiscalTaxDocumentId in createdFiscalTaxDocumentIds) {
                ec.entity.find("mchile.dte.FiscalTaxDocumentAttributes")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.FiscalTaxDocumentContent")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.ReferenciaDte")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.GuiaDespacho")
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

            // Delete invoices
            for (String invoiceId in createdInvoiceIds) {
                ec.entity.find("mantle.account.invoice.InvoiceItem")
                    .condition("invoiceId", invoiceId).deleteAll()
            }
            for (String invoiceId in createdInvoiceIds) {
                ec.entity.find("mantle.account.invoice.Invoice")
                    .condition("invoiceId", invoiceId).deleteAll()
            }

            // Clean up parties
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

            // Clean up product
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
            ec.transaction.rollback("Error during cleanup in DteEnvioSignatureTests", e)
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

        // Clean DTE-specific data
        ec.entity.find("mchile.dte.PartyGiro")
            .condition("partyId", partyId).deleteAll()

        // Clean CAFs and related FiscalTaxDocuments
        List cafList = ec.entity.find("mchile.dte.Caf")
            .condition("issuerPartyId", partyId).list()
        for (EntityValue caf : cafList) {
            // Delete FiscalTaxDocuments for this CAF range
            ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("issuerPartyId", partyId)
                .condition("fiscalTaxDocumentTypeEnumId", caf.fiscalTaxDocumentTypeEnumId)
                .deleteAll()
        }
        ec.entity.find("mchile.dte.Caf")
            .condition("issuerPartyId", partyId).deleteAll()

        ec.entity.find("mchile.dte.PartyDteParams")
            .condition("partyId", partyId).deleteAll()

        // Delete party and organization
        ec.entity.find("mantle.party.Organization")
            .condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.Party")
            .condition("partyId", partyId).deleteAll()
    }
}
