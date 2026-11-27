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

/* Ticket 108174: create#PendingEnvioDteForReceivers caps its FiscalTaxDocument query at batchSize
   (default 1000, mirroring its SII sibling create#PendingEnvioDteForSii), oldest first by date (per
   108172's order-by date). This test confirms the cap: given MORE pending-eligible documents than
   batchSize, only the oldest batchSize documents are processed in one call -- the newer ones are
   left for a later run.

   This fixture generates THREE real, fully-signed Facturas (via generate#Factura + a real CAF/
   certificate, mirroring PendingEnvioDteForReceiversGroupingTests/DteEnvioSignatureTests) for the
   same issuer but THREE DIFFERENT receiver RUTs -- so each produces its own envio and membership is
   trivially attributable to a single source document. FiscalTaxDocument.date is then deliberately
   scrambled so it disagrees with creation order, to prove the batch actually honors order-by date
   rather than an incidental insertion-order match. The call (batchSize=2) is asserted to send only
   the two oldest-by-date documents, leaving the newest-by-date one untouched. */
class PendingEnvioDteForReceiversBatchSizeTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(PendingEnvioDteForReceiversBatchSizeTests.class)
    @Shared ExecutionContext ec
    @Shared long startTime = System.currentTimeMillis()

    @Shared String testIssuerPartyId
    @Shared List<String> testReceiverPartyIds = []
    @Shared List<String> testReceiverRuts = []
    @Shared String testProductId
    @Shared List<String> createdFiscalTaxDocumentIds = []

    // ids of pre-existing documents (e.g. moit-demo seed data) that would otherwise ALSO match
    // create#PendingEnvioDteForReceivers' eligibility query and abort the whole run (no ignore-error
    // on its genera#EnvioDte call) before it ever reaches this test's own fixture -- unrelated to the
    // behavior under test, so they are suppressed for the call's duration and restored unconditionally
    // in cleanup(). Mirrors PendingEnvioDteForReceiversGroupingTests.
    List<String> suppressedDocIds = []

    def setupSpec() {
        logger.info("=== Starting PendingEnvioDteForReceiversBatchSizeTests ===")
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
        restoreSuppressedDocs()
        ec.artifactExecution.enableAuthz()
        if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("PendingEnvioDteForReceiversBatchSizeTests cleanup", null)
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

    private List<String> membershipFor(String envioId) {
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.get#FiscalTaxDocumentListByEnvio")
                .parameters([envioId: envioId]).call()
        return (result.fiscalTaxDocumentIdList ?: []) as List<String>
    }

    def "001 - batchSize caps the run to the oldest N eligible documents"() {
        setup:
        // Three real, fully-signed Facturas for the same issuer, each to a DIFFERENT receiver RUT, with
        // strictly increasing effective times so each has a distinct (and orderable) FiscalTaxDocument.date.
        List<Map> facturas = []
        (0..2).each { int idx ->
            ec.user.setEffectiveTime(new Timestamp(startTime + idx * 2000))
            Map factura = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
                    .parameters([
                            fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                            issuerPartyId: testIssuerPartyId,
                            rutReceptor: testReceiverRuts[idx],
                            receiverPartyId: testReceiverPartyIds[idx],
                            razonSocialReceptor: "Test Batch Size Receiver ${idx}",
                            giroReceptor: "Giro de Prueba Receptor",
                            contactoReceptor: "Test Contact",
                            direccionReceptor: "Receiver Street ${idx}",
                            comunaReceptor: "Valparaiso",
                            detailList: [[description: "Test Product Factura ${idx}", quantity: 1, amount: 100000],
                                         [itemTypeEnumId: 'ItemVatTax', quantity: 1, amount: 19000]]
                    ]).call()
            assert !ec.message.hasError() : "Factura ${idx} generation errors: ${ec.message.getErrorsString()}"
            createdFiscalTaxDocumentIds.add(factura.fiscalTaxDocumentId as String)
            facturas.add(factura)
        }
        // Deliberately SCRAMBLE FiscalTaxDocument.date so it disagrees with creation/insertion order --
        // this proves the batchSize cap actually honors the order-by date (108172), not just an
        // incidental insertion-order match. facturas[0] (created first) is made the NEWEST by date;
        // facturas[1] is made the OLDEST; facturas[2] sits in the middle.
        List<Timestamp> scrambledDates = [
                new Timestamp(startTime + 10000), // facturas[0] -> newest by date
                new Timestamp(startTime),          // facturas[1] -> oldest by date
                new Timestamp(startTime + 5000)    // facturas[2] -> middle by date
        ]
        boolean beganTx = ec.transaction.begin(null)
        try {
            facturas.eachWithIndex { Map factura, int idx ->
                EntityValue dte = ec.entity.find("mchile.dte.FiscalTaxDocument")
                        .condition("fiscalTaxDocumentId", factura.fiscalTaxDocumentId).one()
                dte.sentAuthStatusId = 'Ftd-SentAuthAccepted'
                dte.date = scrambledDates[idx]
                dte.update()
            }
        } finally {
            ec.transaction.commit(beganTx)
        }

        suppressInterferingPendingDocs()

        when: "the receiver-envio job runs with batchSize=2 against 3 eligible documents"
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.create#PendingEnvioDteForReceivers")
                .parameters([triggerSend: false, batchSize: 2])
                .call()
        logger.info("create#PendingEnvioDteForReceivers result: ${result}, errors: ${ec.message.getErrorsString()}")

        then: "exactly the two OLDEST-BY-DATE documents were sent, not the newest-by-date one"
        !ec.message.hasError()
        result?.envioCreatedCountByIssuerPartyId?.get(testIssuerPartyId) == 2
        result?.dteSendCountByIssuerPartyId?.get(testIssuerPartyId) == 2
        envioCountForIssuer() == 2

        and: "the sent documents are facturas[1] (oldest) and facturas[2] (middle); facturas[0] (newest by date, though created first) was left for a later run"
        Set<String> sentFiscalTaxDocumentIds = ec.entity.find("mchile.dte.DteEnvio")
                .condition("issuerPartyId", testIssuerPartyId).useCache(false).list()
                .collect { membershipFor(it.envioId as String) }
                .flatten() as Set
        sentFiscalTaxDocumentIds == ([facturas[1].fiscalTaxDocumentId, facturas[2].fiscalTaxDocumentId] as Set)
        !sentFiscalTaxDocumentIds.contains(facturas[0].fiscalTaxDocumentId)

        and: "the newest-by-date document is still untouched (unsent), ready for the next batch"
        EntityValue untouched = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("fiscalTaxDocumentId", facturas[0].fiscalTaxDocumentId).useCache(false).one()
        untouched.sentRecStatusId == 'Ftd-NotSentRec'
    }

    // ==================== Test Data Setup (mirrors PendingEnvioDteForReceiversGroupingTests) ====================

    private void initializeTestData() {
        ec.artifactExecution.disableAuthz()
        try {
            String testPartyId = "TEST_PEBS_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: testPartyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                    .parameters([partyId: testPartyId, organizationName: "Test Pending Envio Batch Size Issuer"]).call()
            if (ec.message.hasError()) {
                String errors = ec.message.getErrorsString()
                ec.message.clearErrors()
                throw new Exception("Could not create test issuer party: ${errors}")
            }
            testIssuerPartyId = testPartyId

            ec.service.sync().name("create#mantle.party.PartyRole")
                    .parameters([partyId: testIssuerPartyId, roleTypeId: "OrgInternal"]).call()

            String issuerRut = "79222333-8"
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                    .parameters([partyId: testIssuerPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: issuerRut]).call()

            ec.service.sync().name("create#mchile.dte.PartyDteParams")
                    .parameters([
                            partyId: testIssuerPartyId,
                            razonSocialOrganizacion: "Test Pending Envio Batch Size Issuer",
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
                    .parameters([giroId: testIssuerPartyId + "-GIRO", partyId: testIssuerPartyId, isPrimary: "Y",
                                 description: "Giro de Organizacion Prueba"]).call()

            if (ec.message.hasError()) {
                logger.warn("Clearing errors before receiver creation: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
            }

            List<String> ruts = ["76111001-2", "76111002-0", "76111003-9"]
            (0..2).each { int idx ->
                String testReceiverPartyIdVal = "TEST_PEBS_RCV${idx}_${System.currentTimeMillis()}"
                ec.service.sync().name("create#mantle.party.Party")
                        .parameters([partyId: testReceiverPartyIdVal, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
                ec.service.sync().name("create#mantle.party.Organization")
                        .parameters([partyId: testReceiverPartyIdVal, organizationName: "Test Pending Envio Batch Size Receiver ${idx}"]).call()
                if (ec.message.hasError()) {
                    String errors = ec.message.getErrorsString()
                    ec.message.clearErrors()
                    throw new Exception("Could not create test receiver party ${idx}: ${errors}")
                }
                testReceiverPartyIds.add(testReceiverPartyIdVal)

                ec.service.sync().name("create#mantle.party.PartyRole")
                        .parameters([partyId: testReceiverPartyIdVal, roleTypeId: "Customer"]).call()

                String rut = ruts[idx]
                testReceiverRuts.add(rut)
                ec.service.sync().name("create#mantle.party.PartyIdentification")
                        .parameters([partyId: testReceiverPartyIdVal, partyIdTypeEnumId: "PtidNationalTaxId", idValue: rut]).call()

                ec.service.sync().name("create#mchile.dte.PartyGiro")
                        .parameters([giroId: testReceiverPartyIdVal + "-GIRO", partyId: testReceiverPartyIdVal, isPrimary: "Y",
                                     description: "Giro de Organizacion Receptora Prueba ${idx}"]).call()

                if (ec.message.hasError()) {
                    logger.warn("Clearing errors after receiver ${idx} giro: ${ec.message.getErrorsString()}")
                    ec.message.clearErrors()
                }

                Map addressResult = ec.service.sync().name("mantle.party.ContactServices.create#PostalAddress")
                        .parameters([contactNumber: "Test Address ${idx}", address1: "Av Test Receiver ${idx}", city: "Santiago",
                                     stateProvinceGeoId: "CHL_13123", postalCode: "8320000", countryGeoId: "CHL"]).call()

                ec.service.sync().name("create#mantle.party.contact.PartyContactMech")
                        .parameters([partyId: testReceiverPartyIdVal, contactMechId: addressResult.contactMechId,
                                     contactMechPurposeId: "PostalTax", fromDate: ec.user.nowTimestamp]).call()

                if (ec.message.hasError()) {
                    logger.warn("Clearing errors after receiver ${idx} address: ${ec.message.getErrorsString()}")
                    ec.message.clearErrors()
                }
            }

            String testProductIdVal = "TEST_PEBS_PROD_${System.currentTimeMillis()}"
            ec.service.sync().name("create#mantle.product.Product")
                    .parameters([productId: testProductIdVal, productName: "Test Pending Envio Batch Size Product",
                                 productTypeEnumId: "PtService", description: "Test product for batch-size tests"]).call()
            testProductId = testProductIdVal

            TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-33", 1000) // Factura Electronica

            logger.info("Test data initialized: issuer=${testIssuerPartyId}, receivers=${testReceiverPartyIds}, ruts=${testReceiverRuts}")
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    private String createTestPkcs12Certificate() {
        try {
            Map certData = DteCertificateGenerator.generateTestCertificateData([
                    subjectDN: "CN=Test Pending Envio Batch Size Issuer,O=Test Pending Envio Batch Size Issuer,C=CL",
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
                        subjectDN: "CN=Test Pending Envio Batch Size Issuer,O=Test Pending Envio Batch Size Issuer,C=CL",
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
            // Collect every envio touched by ANY of this test's documents first (see
            // PendingEnvioDteForReceiversGroupingTests for why: deleting membership rows and the envio
            // itself per-document, interleaved, can trip a FK violation on a later document sharing it).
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
            for (String receiverPartyId : testReceiverPartyIds) {
                try { cleanupPartyDependencies(receiverPartyId) } catch (Exception e) {
                    logger.warn("Could not cleanup receiver party ${receiverPartyId}: ${e.message}")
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
            ec.transaction.rollback("Error during cleanup in PendingEnvioDteForReceiversBatchSizeTests", e)
        } finally {
            ec.artifactExecution.enableAuthz()
            ec.message.clearErrors()
        }
    }
}
