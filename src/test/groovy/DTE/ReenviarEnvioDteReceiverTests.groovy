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

/* Ticket 108191: reenviar#EnvioDteReceiver (mchile.sii.dte.DteEnvioServices.xml) lets a Factura's XML be
   re-sent (or sent for the first time, regardless of prior sentRecStatusId) to its receptor from the
   Facturas listing, with an optional per-send destination-address override that never writes back to the
   receptor Party's registered casilla (EmailDteXmlRec).

   Covers: success without an override (uses the registered casilla, destinationEmailAddressOverride stays
   null); success with an override (the field persists the override and the actual send -- exercised via
   send#PendingEnvioDteReceiver directly, since systemIsProduction is false in tests so the on-commit
   registration never fires -- uses it); failure when neither a registered casilla nor an override exists;
   and failure when the document has not yet been confirmed by the SII. */
class ReenviarEnvioDteReceiverTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(ReenviarEnvioDteReceiverTests.class)
    @Shared ExecutionContext ec
    @Shared long startTime = System.currentTimeMillis()

    @Shared String testIssuerPartyId
    @Shared String testReceiverPartyId
    @Shared String testReceiverRut
    @Shared String testProductId
    @Shared List<String> createdFiscalTaxDocumentIds = []

    def setupSpec() {
        logger.info("=== Starting ReenviarEnvioDteReceiverTests ===")
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.user.setEffectiveTime(new Timestamp(startTime))

        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 96000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 96000, 10)

        initializeTestData()
        logger.info("Test data initialization completed")
    }

    def cleanupSpec() {
        cleanupTestData()

        ec.entity.tempResetSequencedIdPrimary("mchile.dte.FiscalTaxDocument")
        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")

        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
        if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("ReenviarEnvioDteReceiverTests cleanup", null)
        ec.message.clearAll()
    }

    private Map generateAcceptedFactura(String suffix) {
        Map factura = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
                .parameters([
                        fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                        issuerPartyId              : testIssuerPartyId,
                        rutReceptor                : testReceiverRut,
                        receiverPartyId            : testReceiverPartyId,
                        razonSocialReceptor        : "Test Reenvio Receiver",
                        giroReceptor               : "Giro de Prueba Receptor",
                        contactoReceptor           : "Test Contact",
                        direccionReceptor          : "Receiver Street 456",
                        comunaReceptor             : "Valparaiso",
                        detailList                 : [[description: "Test Product Reenvio ${suffix}", quantity: 1, amount: 100000],
                                                       [itemTypeEnumId: 'ItemVatTax', quantity: 1, amount: 19000]]
                ]).call()
        assert !ec.message.hasError(): "Factura generation errors: ${ec.message.getErrorsString()}"
        createdFiscalTaxDocumentIds.add(factura.fiscalTaxDocumentId as String)
        // advance the frozen effective time so each document's internal @ID differs from the previous one
        ec.user.setEffectiveTime(new Timestamp(ec.user.nowTimestamp.time + 1000))

        boolean beganTx = ec.transaction.begin(null)
        try {
            EntityValue dte = ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("fiscalTaxDocumentId", factura.fiscalTaxDocumentId).one()
            dte.sentAuthStatusId = 'Ftd-SentAuthAccepted'
            dte.update()
        } finally {
            ec.transaction.commit(beganTx)
        }
        return factura
    }

    private void seedRegisteredCasilla(String emailAddress) {
        boolean beganTx = ec.transaction.begin(null)
        try {
            ec.entity.find("mantle.party.contact.PartyContactMech")
                    .condition("partyId", testReceiverPartyId).condition("contactMechPurposeId", "EmailDteXmlRec")
                    .deleteAll()
            Map addrResult = ec.service.sync().name("mantle.party.ContactServices.create#EmailAddress")
                    .parameters([emailAddress: emailAddress, partyId: testReceiverPartyId, contactMechPurposeId: 'EmailDteXmlRec',
                                 fromDate: ec.user.nowTimestamp, verifyCodeDate: ec.user.nowTimestamp]).call()
            assert !ec.message.hasError(): "Could not seed registered casilla: ${ec.message.getErrorsString()}"
        } finally {
            ec.transaction.commit(beganTx)
        }
    }

    def "001 - reenviar#EnvioDteReceiver without an override uses the registered casilla and leaves the field null"() {
        given: "an SII-accepted factura and a registered casilla for the receiver"
        seedRegisteredCasilla("registered@example.com")
        Map factura = generateAcceptedFactura("001")
        ec.message.clearAll()

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.reenviar#EnvioDteReceiver")
                .parameters([fiscalTaxDocumentId: factura.fiscalTaxDocumentId]).call()

        then: "no error, the registered casilla is the resolved destination"
        !ec.message.hasError()
        result.envioId != null
        result.destinationEmailAddress == "registered@example.com"

        and: "the override field on the created envio stays null"
        EntityValue envio = ec.entity.find("mchile.dte.DteEnvio").condition("envioId", result.envioId).one()
        envio.destinationEmailAddressOverride == null

        and: "send#PendingEnvioDteReceiver (invoked directly since systemIsProduction is false in tests) sends to the registered casilla"
        Map sendResult = ec.service.sync().name("mchile.sii.dte.DteCommServices.send#PendingEnvioDteReceiver")
                .parameters([envioId: result.envioId]).call()
        !ec.message.hasError()
        EntityValue sentEnvio = ec.entity.find("mchile.dte.DteEnvio").condition("envioId", result.envioId).one()
        sentEnvio.statusId == 'Ftde-Sent'
        EntityValue emailMessage = ec.entity.find("moqui.basic.email.EmailMessage")
                .condition("emailMessageId", sentEnvio.emailMessageId).one()
        emailMessage.toAddresses == "registered@example.com"
    }

    def "002 - reenviar#EnvioDteReceiver with an override persists and sends to it instead of the registered casilla"() {
        given: "an SII-accepted factura and a DIFFERENT registered casilla for the receiver"
        seedRegisteredCasilla("registered@example.com")
        Map factura = generateAcceptedFactura("002")
        ec.message.clearAll()

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.reenviar#EnvioDteReceiver")
                .parameters([fiscalTaxDocumentId: factura.fiscalTaxDocumentId, overrideEmailAddress: " override@example.com , other@example.com "]).call()

        then: "no error, the (normalized) override is the resolved destination"
        !ec.message.hasError()
        result.envioId != null
        result.destinationEmailAddress == "override@example.com,other@example.com"

        and: "the override field on the created envio persists the normalized override"
        EntityValue envio = ec.entity.find("mchile.dte.DteEnvio").condition("envioId", result.envioId).one()
        envio.destinationEmailAddressOverride == "override@example.com,other@example.com"

        and: "send#PendingEnvioDteReceiver sends to the override, not the registered casilla, even on a retry with no override param"
        Map sendResult = ec.service.sync().name("mchile.sii.dte.DteCommServices.send#PendingEnvioDteReceiver")
                .parameters([envioId: result.envioId]).call()
        !ec.message.hasError()
        EntityValue sentEnvio = ec.entity.find("mchile.dte.DteEnvio").condition("envioId", result.envioId).one()
        sentEnvio.statusId == 'Ftde-Sent'
        EntityValue emailMessage = ec.entity.find("moqui.basic.email.EmailMessage")
                .condition("emailMessageId", sentEnvio.emailMessageId).one()
        emailMessage.toAddresses == "override@example.com,other@example.com"
    }

    def "003 - reenviar#EnvioDteReceiver fails and creates no envio when there is no registered casilla and no override"() {
        given: "an SII-accepted factura whose receiver has no registered casilla and resolves to a reserved SII test RUT (short-circuits any real SII call)"
        boolean beganTx = ec.transaction.begin(null)
        try {
            ec.entity.find("mantle.party.contact.PartyContactMech")
                    .condition("partyId", testReceiverPartyId).condition("contactMechPurposeId", "EmailDteXmlRec").deleteAll()
            EntityValue rutId = ec.entity.find("mantle.party.PartyIdentification")
                    .condition("partyId", testReceiverPartyId).condition("partyIdTypeEnumId", "PtidNationalTaxId").one()
            rutId.idValue = "11111111-1"
            rutId.update()
            testReceiverRut = "11111111-1"
        } finally {
            ec.transaction.commit(beganTx)
        }
        Map factura = generateAcceptedFactura("003")
        long envioCountBefore = ec.entity.find("mchile.dte.DteEnvio").condition("issuerPartyId", testIssuerPartyId).useCache(false).count()
        ec.message.clearAll()

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.reenviar#EnvioDteReceiver")
                .parameters([fiscalTaxDocumentId: factura.fiscalTaxDocumentId]).call()

        then: "an error is reported with the exact AC message"
        ec.message.hasError()
        ec.message.getErrorsString().contains("El receptor no tiene casilla de recepción de DTE registrada")

        and: "no DteEnvio row was created for this attempt"
        ec.entity.find("mchile.dte.DteEnvio").condition("issuerPartyId", testIssuerPartyId).useCache(false).count() == envioCountBefore
    }

    def "004 - reenviar#EnvioDteReceiver fails when the document has not yet been confirmed by the SII"() {
        given: "a factura that was generated but never marked as accepted by the SII"
        seedRegisteredCasilla("registered@example.com")
        Map factura = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
                .parameters([
                        fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                        issuerPartyId              : testIssuerPartyId,
                        rutReceptor                : testReceiverRut,
                        receiverPartyId            : testReceiverPartyId,
                        razonSocialReceptor        : "Test Reenvio Receiver",
                        giroReceptor               : "Giro de Prueba Receptor",
                        contactoReceptor           : "Test Contact",
                        direccionReceptor          : "Receiver Street 456",
                        comunaReceptor             : "Valparaiso",
                        detailList                 : [[description: "Test Product Reenvio 004", quantity: 1, amount: 100000],
                                                       [itemTypeEnumId: 'ItemVatTax', quantity: 1, amount: 19000]]
                ]).call()
        assert !ec.message.hasError(): "Factura generation errors: ${ec.message.getErrorsString()}"
        createdFiscalTaxDocumentIds.add(factura.fiscalTaxDocumentId as String)
        ec.user.setEffectiveTime(new Timestamp(ec.user.nowTimestamp.time + 1000))
        long envioCountBefore = ec.entity.find("mchile.dte.DteEnvio").condition("issuerPartyId", testIssuerPartyId).useCache(false).count()
        ec.message.clearAll()

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.reenviar#EnvioDteReceiver")
                .parameters([fiscalTaxDocumentId: factura.fiscalTaxDocumentId]).call()

        then: "an error is reported and no envio is created (no SII/casilla lookup should have been attempted)"
        ec.message.hasError()
        ec.entity.find("mchile.dte.DteEnvio").condition("issuerPartyId", testIssuerPartyId).useCache(false).count() == envioCountBefore
    }

    // ==================== Test Data Setup (mirrors PendingEnvioDteForReceiversGroupingTests) ====================

    private void initializeTestData() {
        ec.artifactExecution.disableAuthz()
        try {
            String testPartyId = "TEST_RXR_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: testPartyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                    .parameters([partyId: testPartyId, organizationName: "Test Reenvio Issuer"]).call()
            if (ec.message.hasError()) {
                String errors = ec.message.getErrorsString()
                ec.message.clearErrors()
                throw new Exception("Could not create test issuer party: ${errors}")
            }
            testIssuerPartyId = testPartyId

            ec.service.sync().name("create#mantle.party.PartyRole")
                    .parameters([partyId: testIssuerPartyId, roleTypeId: "OrgInternal"]).call()

            String issuerRut = "78111222-4"
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                    .parameters([partyId: testIssuerPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: issuerRut]).call()

            ec.service.sync().name("create#mchile.dte.PartyDteParams")
                    .parameters([
                            partyId                : testIssuerPartyId,
                            razonSocialOrganizacion: "Test Reenvio Issuer",
                            direccionOrigen        : "Av. Test 123",
                            comunaOrigen           : "Santiago",
                            ciudadOrigen           : "Santiago",
                            numeroResolucionSii    : "999",
                            fechaResolucionSii     : "2024-01-01",
                            oficinaSII             : "SANTIAGO CENTRO",
                            codigosActividadEconomica: "999999",
                            certData               : createTestPkcs12Certificate(),
                            passCert               : "test123"
                    ]).call()

            ec.service.sync().name("create#mchile.dte.PartyGiro")
                    .parameters([giroId: testIssuerPartyId + "-GIRO", partyId: testIssuerPartyId, isPrimary: "Y",
                                 description: "Giro de Organizacion Prueba"]).call()

            if (ec.message.hasError()) {
                logger.warn("Clearing errors before receiver creation: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
            }

            String testReceiverPartyIdVal = "TEST_RXR_RCV_${System.currentTimeMillis()}"
            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: testReceiverPartyIdVal, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                    .parameters([partyId: testReceiverPartyIdVal, organizationName: "Test Reenvio Receiver"]).call()
            if (ec.message.hasError()) {
                String errors = ec.message.getErrorsString()
                ec.message.clearErrors()
                throw new Exception("Could not create test receiver party: ${errors}")
            }
            testReceiverPartyId = testReceiverPartyIdVal

            ec.service.sync().name("create#mantle.party.PartyRole")
                    .parameters([partyId: testReceiverPartyId, roleTypeId: "Customer"]).call()

            testReceiverRut = "76086428-5"
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                    .parameters([partyId: testReceiverPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: testReceiverRut]).call()

            ec.service.sync().name("create#mchile.dte.PartyGiro")
                    .parameters([giroId: testReceiverPartyId + "-GIRO", partyId: testReceiverPartyId, isPrimary: "Y",
                                 description: "Giro de Organizacion Receptora Prueba"]).call()

            if (ec.message.hasError()) {
                logger.warn("Clearing errors after receiver giro: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
            }

            Map addressResult = ec.service.sync().name("mantle.party.ContactServices.create#PostalAddress")
                    .parameters([contactNumber: "Test Address 456", address1: "Av Test Receiver 456", city: "Santiago",
                                 stateProvinceGeoId: "CHL_13123", postalCode: "8320000", countryGeoId: "CHL"]).call()

            ec.service.sync().name("create#mantle.party.contact.PartyContactMech")
                    .parameters([partyId: testReceiverPartyId, contactMechId: addressResult.contactMechId,
                                 contactMechPurposeId: "PostalTax", fromDate: ec.user.nowTimestamp]).call()

            if (ec.message.hasError()) {
                logger.warn("Clearing errors after address: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
            }

            String testProductIdVal = "TEST_RXR_PROD_${System.currentTimeMillis()}"
            ec.service.sync().name("create#mantle.product.Product")
                    .parameters([productId: testProductIdVal, productName: "Test Reenvio Product",
                                 productTypeEnumId: "PtService", description: "Test product for reenvio tests"]).call()
            testProductId = testProductIdVal

            TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-33", 2000) // Factura Electronica

            logger.info("Test data initialized: issuer=${testIssuerPartyId}, receiver=${testReceiverPartyId}, rut=${testReceiverRut}")
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    private String createTestPkcs12Certificate() {
        try {
            Map certData = DteCertificateGenerator.generateTestCertificateData([
                    subjectDN  : "CN=Test Reenvio Issuer,O=Test Reenvio Issuer,C=CL",
                    personRut  : "12345678-5",
                    issuerRut  : "96790240-3",
                    keySize    : 2048,
                    validityDays: 365,
                    password   : "test123",
                    alias      : "test"
            ])
            return certData.certData
        } catch (Exception e) {
            logger.warn("Failed to create test PKCS12 certificate: ${e.message}")
            try {
                Map basicCert = DteCertificateGenerator.generateBasicCertificate([
                        subjectDN: "CN=Test Reenvio Issuer,O=Test Reenvio Issuer,C=CL",
                        keySize  : 2048, validityDays: 365
                ])
                byte[] pkcs12Data = DteCertificateGenerator.createPKCS12(
                        basicCert.certificate, basicCert.privateKey, "test", "test123")
                return pkcs12Data.encodeBase64().toString()
            } catch (Exception e2) {
                logger.error("Failed to create fallback certificate: ${e2.message}")
                return null
            }
        }
    }

    private void cleanupPartyDependencies(String partyId) {
        ec.entity.find("mantle.party.contact.PartyContactMech").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.PartyIdentification").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.PartyRole").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.PartyRelationship").condition("fromPartyId", partyId).deleteAll()
        ec.entity.find("mantle.party.PartyRelationship").condition("toPartyId", partyId).deleteAll()
        ec.entity.find("mchile.dte.PartyGiro").condition("partyId", partyId).deleteAll()

        List<EntityValue> cafList = ec.entity.find("mchile.dte.Caf").condition("issuerPartyId", partyId).list()
        for (EntityValue caf : cafList) {
            ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("issuerPartyId", partyId)
                    .condition("fiscalTaxDocumentTypeEnumId", caf.fiscalTaxDocumentTypeEnumId)
                    .deleteAll()
        }
        ec.entity.find("mchile.dte.Caf").condition("issuerPartyId", partyId).deleteAll()
        ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.Organization").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.Party").condition("partyId", partyId).deleteAll()
    }

    private void cleanupTestData() {
        ec.transaction.begin(null)
        ec.artifactExecution.disableAuthz()
        try {
            Set<String> allEnvioIds = [] as Set
            for (String fiscalTaxDocumentId in createdFiscalTaxDocumentIds) {
                List<EntityValue> envioList = ec.entity.find("mchile.dte.DteEnvioFiscalTaxDocument")
                        .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).list()
                allEnvioIds.addAll(envioList*.envioId as List<String>)
                ec.entity.find("mchile.dte.DteEnvioFiscalTaxDocument").condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
            }
            if (allEnvioIds) {
                ec.entity.find("moqui.basic.email.EmailMessage")
                        .condition("emailMessageId", "in", ec.entity.find("mchile.dte.DteEnvio").condition("envioId", "in", allEnvioIds as List)
                                .list()*.emailMessageId.findAll { it != null })
                        .deleteAll()
                ec.entity.find("mchile.dte.DteEnvio").condition("envioId", "in", allEnvioIds as List).deleteAll()
            }

            for (String fiscalTaxDocumentId in createdFiscalTaxDocumentIds) {
                ec.entity.find("mchile.dte.FiscalTaxDocumentAttributes").condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.FiscalTaxDocumentContent").condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.ReferenciaDte").condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.FiscalTaxDocumentTerm").condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()

                EntityValue ftd = ec.entity.find("mchile.dte.FiscalTaxDocument").condition("fiscalTaxDocumentId", fiscalTaxDocumentId).one()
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
                try { ec.entity.find("mantle.product.Product").condition("productId", testProductId).deleteAll() } catch (Exception e) {
                    logger.warn("Could not delete test product: ${e.message}")
                }
            }

            ec.transaction.commit()
        } catch (Exception e) {
            logger.error("Error during test data cleanup: ${e.message}", e)
            ec.transaction.rollback("Error during cleanup in ReenviarEnvioDteReceiverTests", e)
        } finally {
            ec.artifactExecution.enableAuthz()
            ec.message.clearErrors()
        }
    }
}
