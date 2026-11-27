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

/* Ticket 108172: create#PendingEnvioDteForReceivers (mchile.sii.dte.DteEnvioServices.xml) keyed its
   per-receiver accumulation lookup by dte.receiverPartyId (an id) while the entry was STORED keyed by
   dte.receiverPartyIdValue (the RUT text) -- the two fields are never equal, so the lookup always missed
   and every pending document for the same (issuer, receiver RUT) pair overwrote the prior accumulated
   list instead of appending to it. Net effect: at most one FiscalTaxDocument per (issuer, receiver RUT)
   pair survived into the generated envio per run.

   This fixture generates TWO real, fully-signed Facturas (via generate#Factura + a real CAF/certificate,
   mirroring DteEnvioSignatureTests) for the SAME issuer and the SAME receiver RUT, marks both eligible
   (Ftd-Issued / Ftd-SentAuthAccepted / Ftd-NotSentRec, non-boleta type), then calls
   create#PendingEnvioDteForReceivers and asserts exactly ONE envio is generated for the issuer and that
   envio's membership contains BOTH documents -- not just the last one iterated. */
class PendingEnvioDteForReceiversGroupingTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(PendingEnvioDteForReceiversGroupingTests.class)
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
    // duration and restored unconditionally in cleanup().
    List<String> suppressedDocIds = []

    def setupSpec() {
        logger.info("=== Starting PendingEnvioDteForReceiversGroupingTests ===")
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.user.setEffectiveTime(new Timestamp(startTime))

        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 95000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 95000, 10)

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
        if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("PendingEnvioDteForReceiversGroupingTests cleanup", null)
        ec.message.clearAll()
    }

    // create#PendingEnvioDteForReceivers has no fiscalTaxDocumentIdList/batchSize scoping parameter and
    // its genera#EnvioDte call has no ignore-error -- any OTHER pending document (e.g. moit-demo seed
    // data) that matches its eligibility query but lacks real XML content aborts the whole run before
    // this test's own documents are even processed. Temporarily flip such documents' sentRecStatusId so
    // they fall outside the query for the duration of this test, tracked for an unconditional restore.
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

    def "001 - two pending DTEs for the same issuer+receiver RUT are grouped into a single envio"() {
        setup:
        // Two real, fully-signed Facturas for the same issuer + same receiver RUT.
        Map factura1 = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
                .parameters([
                        fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                        issuerPartyId: testIssuerPartyId,
                        rutReceptor: testReceiverRut,
                        receiverPartyId: testReceiverPartyId,
                        razonSocialReceptor: "Test Grouping Receiver",
                        giroReceptor: "Giro de Prueba Receptor",
                        contactoReceptor: "Test Contact",
                        direccionReceptor: "Receiver Street 456",
                        comunaReceptor: "Valparaiso",
                        detailList: [[description: "Test Product Factura 1", quantity: 1, amount: 100000],
                                     [itemTypeEnumId: 'ItemVatTax', quantity: 1, amount: 19000]]
                ]).call()
        assert !ec.message.hasError() : "Factura 1 generation errors: ${ec.message.getErrorsString()}"
        createdFiscalTaxDocumentIds.add(factura1.fiscalTaxDocumentId as String)

        // Advance the frozen effective time so the second document's internal @ID (derived from
        // ec.user.nowTimestamp) differs from the first -- both documents end up in the SAME envio
        // XML, and two Documento elements with an identical @ID fail schema validation (cvc-id.2).
        ec.user.setEffectiveTime(new Timestamp(startTime + 1000))

        Map factura2 = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
                .parameters([
                        fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                        issuerPartyId: testIssuerPartyId,
                        rutReceptor: testReceiverRut,
                        receiverPartyId: testReceiverPartyId,
                        razonSocialReceptor: "Test Grouping Receiver",
                        giroReceptor: "Giro de Prueba Receptor",
                        contactoReceptor: "Test Contact",
                        direccionReceptor: "Receiver Street 456",
                        comunaReceptor: "Valparaiso",
                        detailList: [[description: "Test Product Factura 2", quantity: 2, amount: 50000],
                                     [itemTypeEnumId: 'ItemVatTax', quantity: 1, amount: 19000]]
                ]).call()
        assert !ec.message.hasError() : "Factura 2 generation errors: ${ec.message.getErrorsString()}"
        createdFiscalTaxDocumentIds.add(factura2.fiscalTaxDocumentId as String)

        // Mark both as accepted by SII / pending receiver send -- the eligibility
        // create#PendingEnvioDteForReceivers queries for (statusId=Ftd-Issued, sentAuthStatusId=Ftd-SentAuthAccepted,
        // sentRecStatusId=Ftd-NotSentRec, which generate#Factura already leaves as-is).
        boolean beganTx = ec.transaction.begin(null)
        try {
            [factura1, factura2].each { Map factura ->
                EntityValue dte = ec.entity.find("mchile.dte.FiscalTaxDocument")
                        .condition("fiscalTaxDocumentId", factura.fiscalTaxDocumentId).one()
                dte.sentAuthStatusId = 'Ftd-SentAuthAccepted'
                dte.update()
            }
        } finally {
            ec.transaction.commit(beganTx)
        }

        suppressInterferingPendingDocs()

        when: "the receiver-envio job runs"
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.create#PendingEnvioDteForReceivers")
                .parameters([triggerSend: false])
                .call()
        logger.info("create#PendingEnvioDteForReceivers result: ${result}, errors: ${ec.message.getErrorsString()}")

        then: "exactly one envio was generated for this issuer, covering both documents"
        !ec.message.hasError()
        result?.envioCreatedCountByIssuerPartyId?.get(testIssuerPartyId) == 1
        result?.dteSendCountByIssuerPartyId?.get(testIssuerPartyId) == 2
        envioCountForIssuer() == 1

        and: "that single envio's membership contains BOTH fiscal tax documents, not just the last one"
        EntityValue envio = ec.entity.find("mchile.dte.DteEnvio").condition("issuerPartyId", testIssuerPartyId).useCache(false).one()
        (membershipFor(envio.envioId) as Set) == ([factura1.fiscalTaxDocumentId, factura2.fiscalTaxDocumentId] as Set)
    }

    // ==================== Test Data Setup (mirrors DteEnvioSignatureTests) ====================

    private void initializeTestData() {
        ec.artifactExecution.disableAuthz()
        try {
            String testPartyId = "TEST_PEFR_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: testPartyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                    .parameters([partyId: testPartyId, organizationName: "Test Pending Envio Receivers Issuer"]).call()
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
                            partyId: testIssuerPartyId,
                            razonSocialOrganizacion: "Test Pending Envio Receivers Issuer",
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

            String testReceiverPartyIdVal = "TEST_PEFR_RCV_${System.currentTimeMillis()}"
            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: testReceiverPartyIdVal, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                    .parameters([partyId: testReceiverPartyIdVal, organizationName: "Test Pending Envio Receivers Receiver"]).call()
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

            String testProductIdVal = "TEST_PEFR_PROD_${System.currentTimeMillis()}"
            ec.service.sync().name("create#mantle.product.Product")
                    .parameters([productId: testProductIdVal, productName: "Test Pending Envio Receivers Product",
                                 productTypeEnumId: "PtService", description: "Test product for grouping tests"]).call()
            testProductId = testProductIdVal

            TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-33", 1000) // Factura Electronica

            logger.info("Test data initialized: issuer=${testIssuerPartyId}, receiver=${testReceiverPartyId}, rut=${testReceiverRut}")
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    private String createTestPkcs12Certificate() {
        try {
            Map certData = DteCertificateGenerator.generateTestCertificateData([
                    subjectDN: "CN=Test Pending Envio Receivers Issuer,O=Test Pending Envio Receivers Issuer,C=CL",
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
                        subjectDN: "CN=Test Pending Envio Receivers Issuer,O=Test Pending Envio Receivers Issuer,C=CL",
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
            // Collect every envio touched by ANY of this test's documents first -- two documents can
            // share the same envio (that is exactly what this test exercises), so deleting membership
            // rows and the envio itself per-document, interleaved, trips a FK violation on the second
            // document's still-present membership row. Delete all membership rows for all documents,
            // THEN all collected envios, once.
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
            ec.transaction.rollback("Error during cleanup in PendingEnvioDteForReceiversGroupingTests", e)
        } finally {
            ec.artifactExecution.enableAuthz()
            ec.message.clearErrors()
        }
    }
}
