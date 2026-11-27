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

/* Ticket 108173: create#PendingEnvioDteForReceivers selects candidate issuer parties via
   DteInfoServices.get#DteGeneratorParties (PartyDteParams-based: "can generate" == "can sign"), the
   same selection its SII sibling create#PendingEnvioDteForSii uses.

   This fixture creates an issuer party with PartyDteParams (certificate) configured but deliberately
   WITHOUT an OrgInternal PartyRole, generates a real signed Factura for it, marks it eligible
   (Ftd-Issued / Ftd-SentAuthAccepted / Ftd-NotSentRec), then calls
   create#PendingEnvioDteForReceivers and asserts an envio is generated for that issuer. The sibling
   PendingEnvioDteForReceiversGroupingTests fixture (issuer WITH OrgInternal + PartyDteParams) is the
   regression check that OrgInternal-having parties still work. */
class PendingEnvioDteForReceiversDteConfigScopingTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(PendingEnvioDteForReceiversDteConfigScopingTests.class)
    @Shared ExecutionContext ec
    @Shared long startTime = System.currentTimeMillis()

    @Shared String testIssuerPartyId
    @Shared String testReceiverPartyId
    @Shared String testReceiverRut
    @Shared String testProductId
    @Shared List<String> createdFiscalTaxDocumentIds = []

    // fiscalTaxDocumentId -> original sentRecStatusId, for pre-existing documents (e.g. moit-demo seed
    // data) that would otherwise ALSO match create#PendingEnvioDteForReceivers' eligibility query and
    // abort the whole run (no ignore-error on its genera#EnvioDte call) before it ever reaches this
    // test's own fixture -- unrelated to the bug under test, so they are suppressed for the call's
    // duration and restored unconditionally in cleanup(). Mirrors PendingEnvioDteForReceiversGroupingTests.
    List<String> suppressedDocIds = []

    def setupSpec() {
        logger.info("=== Starting PendingEnvioDteForReceiversDteConfigScopingTests ===")
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.user.setEffectiveTime(new Timestamp(startTime))

        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 95500, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 95500, 10)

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
        restoreSuppressedDocs()
        ec.artifactExecution.enableAuthz()
        if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("PendingEnvioDteForReceiversDteConfigScopingTests cleanup", null)
        ec.message.clearAll()
    }

    private void suppressInterferingPendingDocs() {
        boolean beganTx = ec.transaction.begin(null)
        try {
            List<EntityValue> interfering = ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("statusId", "Ftd-Issued")
                    .condition("sentAuthStatusId", "Ftd-SentAuthAccepted")
                    .condition("sentRecStatusId", "Ftd-NotSentRec")
                    .condition("fiscalTaxDocumentTypeEnumId", "not-in", ["Ftdt-41", "Ftdt-39"])
                    .condition("fiscalTaxDocumentId", "not-in", createdFiscalTaxDocumentIds)
                    .useCache(false).disableAuthz().list()
            for (EntityValue ftd : interfering) {
                suppressedDocIds.add(ftd.fiscalTaxDocumentId as String)
                ec.service.sync().name("update#mchile.dte.FiscalTaxDocument")
                        .parameters([fiscalTaxDocumentId: ftd.fiscalTaxDocumentId, sentRecStatusId: 'Ftd-SentRec']).call()
            }
            if (interfering) logger.info("Suppressed ${interfering.size()} pre-existing interfering pending document(s): ${suppressedDocIds}")
        } finally {
            ec.transaction.commit(beganTx)
        }
    }

    private void restoreSuppressedDocs() {
        if (!suppressedDocIds) return
        boolean beganTx = ec.transaction.begin(null)
        try {
            for (String id : suppressedDocIds) {
                try {
                    ec.service.sync().name("update#mchile.dte.FiscalTaxDocument")
                            .parameters([fiscalTaxDocumentId: id, sentRecStatusId: 'Ftd-NotSentRec']).call()
                } catch (Throwable t) {
                    logger.warn("Could not restore suppressed document ${id}: ${t.message}")
                }
            }
        } finally {
            ec.transaction.commit(beganTx)
            suppressedDocIds = []
        }
    }

    private long envioCountForIssuer() {
        return ec.entity.find("mchile.dte.DteEnvio").condition("issuerPartyId", testIssuerPartyId).useCache(false).count()
    }

    def "001 - issuer with PartyDteParams config but no OrgInternal role is picked up by create#PendingEnvioDteForReceivers"() {
        setup:
        Map factura = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
                .parameters([
                        fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                        issuerPartyId: testIssuerPartyId,
                        rutReceptor: testReceiverRut,
                        receiverPartyId: testReceiverPartyId,
                        razonSocialReceptor: "Test DteConfig Scoping Receiver",
                        giroReceptor: "Giro de Prueba Receptor",
                        contactoReceptor: "Test Contact",
                        direccionReceptor: "Receiver Street 789",
                        comunaReceptor: "Valparaiso",
                        detailList: [[description: "Test Product Factura", quantity: 1, amount: 100000],
                                     [itemTypeEnumId: 'ItemVatTax', quantity: 1, amount: 19000]]
                ]).call()
        assert !ec.message.hasError() : "Factura generation errors: ${ec.message.getErrorsString()}"
        createdFiscalTaxDocumentIds.add(factura.fiscalTaxDocumentId as String)

        // Mark as accepted by SII / pending receiver send -- the eligibility
        // create#PendingEnvioDteForReceivers queries for (statusId=Ftd-Issued, sentAuthStatusId=Ftd-SentAuthAccepted,
        // sentRecStatusId=Ftd-NotSentRec, which generate#Factura already leaves as-is).
        boolean beganTx = ec.transaction.begin(null)
        try {
            EntityValue dte = ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("fiscalTaxDocumentId", factura.fiscalTaxDocumentId).one()
            dte.sentAuthStatusId = 'Ftd-SentAuthAccepted'
            dte.update()
        } finally {
            ec.transaction.commit(beganTx)
        }

        suppressInterferingPendingDocs()

        // Confirm the fixture issuer genuinely has no OrgInternal role, so this test exercises the
        // DTE-config-based selection path (checked here, right before the call under test, so any
        // ECA-granted role during generation above would still be caught).
        assert !ec.entity.find("mantle.party.PartyRole")
                .condition("partyId", testIssuerPartyId).condition("roleTypeId", "OrgInternal")
                .useCache(false).one() : "Fixture issuer unexpectedly has an OrgInternal role"

        when: "the receiver-envio job runs"
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.create#PendingEnvioDteForReceivers")
                .parameters([triggerSend: false])
                .call()
        logger.info("create#PendingEnvioDteForReceivers result: ${result}, errors: ${ec.message.getErrorsString()}")

        then: "an envio was generated for the DTE-config-only issuer, not silently skipped"
        !ec.message.hasError()
        result?.envioCreatedCountByIssuerPartyId?.get(testIssuerPartyId) == 1
        result?.dteSendCountByIssuerPartyId?.get(testIssuerPartyId) == 1
        envioCountForIssuer() == 1
    }

    // ==================== Test Data Setup (mirrors PendingEnvioDteForReceiversGroupingTests, minus OrgInternal) ====================

    private void initializeTestData() {
        ec.artifactExecution.disableAuthz()
        try {
            String testPartyId = "TEST_PEFRDC_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: testPartyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                    .parameters([partyId: testPartyId, organizationName: "Test PEFR DteConfig Issuer"]).call()
            if (ec.message.hasError()) {
                String errors = ec.message.getErrorsString()
                ec.message.clearErrors()
                throw new Exception("Could not create test issuer party: ${errors}")
            }
            testIssuerPartyId = testPartyId

            // Deliberately NO create#mantle.party.PartyRole roleTypeId=OrgInternal here -- this is the
            // whole point of the fixture (DTE config without OrgInternal).

            String issuerRut = "77222333-1"
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                    .parameters([partyId: testIssuerPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: issuerRut]).call()

            ec.service.sync().name("create#mchile.dte.PartyDteParams")
                    .parameters([
                            partyId: testIssuerPartyId,
                            razonSocialOrganizacion: "Test PEFR DteConfig Issuer",
                            direccionOrigen: "Av. Test 456",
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
                    .parameters([giroId: testIssuerPartyId + "-GIRO", partyId: testIssuerPartyId, isPrimary: "Y",
                                 description: "Giro de Organizacion Prueba DteConfig"]).call()

            if (ec.message.hasError()) {
                logger.warn("Clearing errors before receiver creation: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
            }

            String testReceiverPartyIdVal = "TEST_PEFRDC_RCV_${System.currentTimeMillis()}"
            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: testReceiverPartyIdVal, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                    .parameters([partyId: testReceiverPartyIdVal, organizationName: "Test PEFR DteConfig Receiver"]).call()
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
                                 description: "Giro de Organizacion Receptora Prueba DteConfig"]).call()

            if (ec.message.hasError()) {
                logger.warn("Clearing errors after receiver giro: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
            }

            Map addressResult = ec.service.sync().name("mantle.party.ContactServices.create#PostalAddress")
                    .parameters([contactNumber: "Test Address 789", address1: "Av Test Receiver 789", city: "Santiago",
                                 stateProvinceGeoId: "CHL_13123", postalCode: "8320000", countryGeoId: "CHL"]).call()

            ec.service.sync().name("create#mantle.party.contact.PartyContactMech")
                    .parameters([partyId: testReceiverPartyId, contactMechId: addressResult.contactMechId,
                                 contactMechPurposeId: "PostalTax", fromDate: ec.user.nowTimestamp]).call()

            if (ec.message.hasError()) {
                logger.warn("Clearing errors after address: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
            }

            String testProductIdVal = "TEST_PEFRDC_PROD_${System.currentTimeMillis()}"
            ec.service.sync().name("create#mantle.product.Product")
                    .parameters([productId: testProductIdVal, productName: "Test PEFR DteConfig Product",
                                 productTypeEnumId: "PtService", description: "Test product for DTE-config scoping tests"]).call()
            testProductId = testProductIdVal

            TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-33", 1000) // Factura Electronica

            logger.info("Test data initialized: issuer=${testIssuerPartyId} (no OrgInternal), receiver=${testReceiverPartyId}, rut=${testReceiverRut}")
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    private String createTestPkcs12Certificate() {
        try {
            Map certData = DteCertificateGenerator.generateTestCertificateData([
                    subjectDN: "CN=Test PEFR DteConfig Issuer,O=Test PEFR DteConfig Issuer,C=CL",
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
                        subjectDN: "CN=Test PEFR DteConfig Issuer,O=Test PEFR DteConfig Issuer,C=CL",
                        keySize: 2048, validityDays: 365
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
            if (allEnvioIds) ec.entity.find("mchile.dte.DteEnvio").condition("envioId", "in", allEnvioIds as List).deleteAll()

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
            ec.transaction.rollback("Error during cleanup in PendingEnvioDteForReceiversDteConfigScopingTests", e)
        } finally {
            ec.artifactExecution.enableAuthz()
            ec.message.clearErrors()
        }
    }
}
