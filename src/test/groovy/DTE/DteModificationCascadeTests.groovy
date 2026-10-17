package DTE

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

/**
 * Tests for DTE Modification Cascade Logic
 *
 * Validates that when a ND (Nota de Débito) cancels a NC (Nota de Crédito),
 * the original DTE's modificationAmount and modificationStatusId are properly updated.
 *
 * Test Chain: Original Invoice (Ftdt-33) -> NC (Ftdt-61) -> ND (Ftdt-56)
 *
 * Also covers reference-folio matching when the modifying document's FolioRef carries leading zeros
 * (e.g. '0001006' -> factura 1006): the ReferenciaDteNormalizeFolio EECA canonicalizes the stored folio so
 * process#ModificationReferencesForDte still associates the modifier to the original invoice (ticket 103490).
 *
 * Following Moqui test patterns with proper isolation and cleanup.
 */
class DteModificationCascadeTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteModificationCascadeTests.class)
    @Shared ExecutionContext ec
    @Shared long startTime = System.currentTimeMillis()
    @Shared int testCount = 0

    // Test data IDs for cleanup
    @Shared String testIssuerPartyId
    @Shared String testReceiverPartyId
    @Shared String testReceiverRut  // Unique RUT for receiver party
    @Shared List<String> createdFiscalTaxDocumentIds = []

    def setupSpec() {
        logger.info("=== Starting DTE Modification Cascade Tests ===")

        // Initialize framework
        ec = Moqui.getExecutionContext()

        // Login with standard john.doe test user from framework
        // When running in isolation, the user might not exist yet - handle gracefully
        try {
            ec.user.loginUser("john.doe", "moqui")
            logger.info("Running tests with test user: john.doe")
        } catch (Exception e) {
            logger.warn("Could not login as john.doe, running without user context: ${e.message}")
            ec.message.clearErrors()
        }
        ec.user.setEffectiveTime(new Timestamp(startTime))

        // Set up test sequence IDs to avoid conflicts (using unique range for modification tests)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 90000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 90000, 10)

        // Initialize test data
        initializeTestData()
        logger.info("Test data initialization completed")
    }

    def cleanupSpec() {
        long totalTime = System.currentTimeMillis() - startTime
        logger.info("=== DTE Modification Cascade Tests Complete ===")
        logger.info("Ran ${testCount} tests in ${totalTime/1000}s")

        // Clean up test data
        cleanupTestData()

        // Reset sequence IDs
        ec.entity.tempResetSequencedIdPrimary("mchile.dte.FiscalTaxDocument")
        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")

        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()  // Clear any errors from previous tests
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)  // Begin new transaction for each test
        testCount++
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
        ec.transaction.commit()
    }

    private void initializeTestData() {
        ec.artifactExecution.disableAuthz()
        // Clear any errors from login failure before proceeding
        ec.message.clearErrors()
        try {
            // Create test issuer organization
            logger.info("Creating test issuer organization")
            String testPartyId = "TEST_MOD_PARTY_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                .parameters([
                    partyId: testPartyId,
                    partyTypeEnumId: "PtyOrganization",
                    disabled: "N"
                ]).disableAuthz().call()

            ec.service.sync().name("create#mantle.party.Organization")
                .parameters([
                    partyId: testPartyId,
                    organizationName: "Test Modification Organization"
                ]).disableAuthz().call()

            if (ec.message.hasError()) {
                logger.error("Service errors during party creation: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
                throw new Exception("Could not create test party")
            }

            testIssuerPartyId = testPartyId

            // Add RUT identification
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([
                    partyId: testIssuerPartyId,
                    partyIdTypeEnumId: "PtidNationalTaxId",
                    idValue: "76514104-4"
                ]).disableAuthz().call()

            logger.info("Created test issuer: ${testIssuerPartyId}")

            // Create test receiver organization
            String receiverPartyId = "TEST_MOD_RECV_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                .parameters([
                    partyId: receiverPartyId,
                    partyTypeEnumId: "PtyOrganization",
                    disabled: "N"
                ]).disableAuthz().call()

            ec.service.sync().name("create#mantle.party.Organization")
                .parameters([
                    partyId: receiverPartyId,
                    organizationName: "Test Receiver Organization"
                ]).disableAuthz().call()

            testReceiverPartyId = receiverPartyId

            // Add RUT identification for receiver - use a valid test RUT
            // Using a known valid test RUT that doesn't conflict with existing data
            testReceiverRut = "66666666-6"  // Valid test RUT with correct check digit
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([
                    partyId: testReceiverPartyId,
                    partyIdTypeEnumId: "PtidNationalTaxId",
                    idValue: testReceiverRut
                ]).disableAuthz().call()

            logger.info("Created test receiver: ${testReceiverPartyId}")

        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    private void cleanupTestData() {
        ec.artifactExecution.disableAuthz()
        try {
            // Clean up fiscal tax documents
            createdFiscalTaxDocumentIds.each { fiscalTaxDocumentId ->
                try {
                    // Delete references first
                    def references = ec.entity.find("mchile.dte.ReferenciaDte")
                        .condition("fiscalTaxDocumentId", fiscalTaxDocumentId)
                        .list()
                    references.each { ref ->
                        ec.service.sync().name("delete#mchile.dte.ReferenciaDte")
                            .parameters([referenciaId: ref.referenciaId])
                            .call()
                    }

                    // Delete attributes
                    def attributes = ec.entity.find("mchile.dte.FiscalTaxDocumentAttributes")
                        .condition("fiscalTaxDocumentId", fiscalTaxDocumentId)
                        .one()
                    if (attributes) {
                        ec.service.sync().name("delete#mchile.dte.FiscalTaxDocumentAttributes")
                            .parameters([fiscalTaxDocumentId: fiscalTaxDocumentId])
                            .call()
                    }

                    // Delete document
                    ec.service.sync().name("delete#mchile.dte.FiscalTaxDocument")
                        .parameters([fiscalTaxDocumentId: fiscalTaxDocumentId])
                        .call()
                } catch (Exception e) {
                    logger.warn("Cleanup warning for DTE ${fiscalTaxDocumentId}: ${e.message}")
                }
            }

            // Clean up parties
            [testIssuerPartyId, testReceiverPartyId].each { partyId ->
                if (partyId) {
                    try {
                        // Delete party identifications
                        def partyIds = ec.entity.find("mantle.party.PartyIdentification")
                            .condition("partyId", partyId)
                            .list()
                        partyIds.each { pid ->
                            ec.service.sync().name("delete#mantle.party.PartyIdentification")
                                .parameters([
                                    partyId: pid.partyId,
                                    partyIdTypeEnumId: pid.partyIdTypeEnumId,
                                    idValue: pid.idValue
                                ])
                                .call()
                        }

                        // Delete organization and party
                        ec.service.sync().name("delete#mantle.party.Organization")
                            .parameters([partyId: partyId])
                            .call()
                        ec.service.sync().name("delete#mantle.party.Party")
                            .parameters([partyId: partyId])
                            .call()
                    } catch (Exception e) {
                        logger.warn("Cleanup warning for party ${partyId}: ${e.message}")
                    }
                }
            }
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    /**
     * Helper method to create a test DTE with attributes
     * @param params Map containing:
     *   - fiscalTaxDocumentTypeEnumId (required)
     *   - fiscalTaxDocumentNumber (required)
     *   - amount (required)
     *   - issuerPartyIdValue (defaults to test issuer)
     *   - receiverPartyIdValue (defaults to test receiver)
     * @return fiscalTaxDocumentId
     */
    private String createTestDte(Map params) {
        def issuerRut = params.issuerPartyIdValue ?: "76514104-4"
        def receiverRut = params.receiverPartyIdValue ?: testReceiverRut  // Use unique test receiver RUT
        def dteType = params.fiscalTaxDocumentTypeEnumId
        def folio = params.fiscalTaxDocumentNumber
        def amount = params.amount

        // Create FiscalTaxDocument - include all required fields
        def dteResult = ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
            .parameters([
                issuerPartyId: testIssuerPartyId,
                issuerPartyIdValue: issuerRut,
                issuerPartyIdTypeEnumId: "PtidNationalTaxId",
                fiscalTaxDocumentTypeEnumId: dteType,
                fiscalTaxDocumentNumber: folio,
                receiverPartyId: testReceiverPartyId,
                receiverPartyIdValue: receiverRut,
                receiverPartyIdTypeEnumId: "PtidNationalTaxId",
                statusId: "Ftd-Issued",
                date: new Timestamp(System.currentTimeMillis())
            ]).disableAuthz().call()

        if (ec.message.hasError()) {
            logger.error("Error creating DTE: ${ec.message.getErrorsString()}")
            ec.message.clearErrors()
            throw new RuntimeException("Failed to create DTE: ${dteType} folio ${folio}")
        }

        String fiscalTaxDocumentId = dteResult?.fiscalTaxDocumentId
        if (!fiscalTaxDocumentId) {
            throw new RuntimeException("DTE creation returned null ID for ${dteType} folio ${folio}")
        }
        createdFiscalTaxDocumentIds.add(fiscalTaxDocumentId)

        // Create FiscalTaxDocumentAttributes
        ec.service.sync().name("create#mchile.dte.FiscalTaxDocumentAttributes")
            .parameters([
                fiscalTaxDocumentId: fiscalTaxDocumentId,
                amount: amount,
                modificationStatusId: "FtdmsUnmodified",
                modificationAmount: 0.0
            ]).disableAuthz().call()

        logger.info("Created test DTE: ${dteType} folio ${folio}, ID: ${fiscalTaxDocumentId}, amount: ${amount}")
        return fiscalTaxDocumentId
    }

    /**
     * Helper method to create a DTE reference
     * @param fromDteId The DTE that references another
     * @param toDteId The referenced DTE ID (used for lookup)
     * @param toTypeEnumId The type of the referenced DTE
     * @param toFolio The folio of the referenced DTE
     */
    private void createDteReference(String fromDteId, String toDteId, String toTypeEnumId, Integer toFolio) {
        // Get the issuer RUT from the source DTE
        def fromDte = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", fromDteId)
            .one()

        ec.service.sync().name("create#mchile.dte.ReferenciaDte")
            .parameters([
                fiscalTaxDocumentId: fromDteId,
                referenciaTypeEnumId: "RefDteTypeFiscalTaxDocument",
                fiscalTaxDocumentTypeEnumId: toTypeEnumId,
                rutEmisorFolio: fromDte.issuerPartyIdValue,
                folio: toFolio.toString(),
                codigoReferenciaEnumId: "MCHRefDteCodeCorrigeMonto"
            ]).disableAuthz().call()

        logger.info("Created reference from DTE ${fromDteId} to ${toTypeEnumId} folio ${toFolio}")
    }

    /**
     * Helper to create a DTE reference with a raw (verbatim) folio string, e.g. one carrying leading
     * zeros as delivered in a third party's FolioRef. Returns the created referenciaId so the caller
     * can assert on how the folio was persisted (the ReferenciaDteNormalizeFolio EECA canonicalizes it).
     */
    private String createDteReferenceRawFolio(String fromDteId, String toTypeEnumId, String rawFolio) {
        def fromDte = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", fromDteId)
            .one()

        def result = ec.service.sync().name("create#mchile.dte.ReferenciaDte")
            .parameters([
                fiscalTaxDocumentId: fromDteId,
                referenciaTypeEnumId: "RefDteTypeFiscalTaxDocument",
                fiscalTaxDocumentTypeEnumId: toTypeEnumId,
                rutEmisorFolio: fromDte.issuerPartyIdValue,
                folio: rawFolio,
                codigoReferenciaEnumId: "MCHRefDteCodeAnula"
            ]).disableAuthz().call()

        logger.info("Created reference from DTE ${fromDteId} to ${toTypeEnumId} raw folio '${rawFolio}'")
        return result.referenciaId
    }

    /**
     * Helper method to call the modification processing service
     */
    private void callProcessModificationReferences(String fiscalTaxDocumentId) {
        ec.service.sync().name("mchile.sii.dte.DteModificationRegistrationServices.process#ModificationReferencesForDte")
            .parameters([fiscalTaxDocumentId: fiscalTaxDocumentId])
            .call()
    }

    /**
     * Mirrors loadDteFromDom.groovy's received-DTE entry point (checkPositiveModifiedTotal=false),
     * the ONLY real caller for a document a municipality RECEIVES (e.g. an incoming NC/ND).
     */
    private void callCheckDteModificationReferencesReceived(String fiscalTaxDocumentId) {
        ec.service.sync().name("mchile.sii.dte.DteModificationRegistrationServices.check#DteModificationReferences")
            .parameters([fiscalTaxDocumentId: fiscalTaxDocumentId, checkPositiveModifiedTotal: false])
            .call()
    }

    /**
     * Creates a ReferenciaDte row with an explicit codigoReferenciaEnumId (CodRef), so a test can
     * distinguish an anula (CodRef 1) from a corrige-texto (CodRef 2) reference, instead of the
     * fixed "MCHRefDteCodeCorrigeMonto" baked into createDteReference().
     */
    private void createDteReferenceWithCode(String fromDteId, String toTypeEnumId, Integer toFolio, String codigoReferenciaEnumId) {
        def fromDte = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", fromDteId)
            .one()

        ec.service.sync().name("create#mchile.dte.ReferenciaDte")
            .parameters([
                fiscalTaxDocumentId: fromDteId,
                referenciaTypeEnumId: "RefDteTypeFiscalTaxDocument",
                fiscalTaxDocumentTypeEnumId: toTypeEnumId,
                rutEmisorFolio: fromDte.issuerPartyIdValue,
                folio: toFolio.toString(),
                codigoReferenciaEnumId: codigoReferenciaEnumId
            ]).disableAuthz().call()
    }

    /**
     * Helper method to get DTE attributes
     */
    private EntityValue getDteAttributes(String fiscalTaxDocumentId) {
        return ec.entity.find("mchile.dte.FiscalTaxDocumentAttributes")
            .condition("fiscalTaxDocumentId", fiscalTaxDocumentId)
            .one()
    }

    def "001 - ND cancelling NC should cascade update to original Invoice"() {
        given: "original Invoice with amount 100000"
        String invoiceDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-33",
            fiscalTaxDocumentNumber: 1001,
            amount: 100000.0
        ])

        and: "NC referencing Invoice with amount 100000 (full cancellation)"
        String ncDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-61",
            fiscalTaxDocumentNumber: 2001,
            amount: 100000.0
        ])
        createDteReference(ncDteId, invoiceDteId, "Ftdt-33", 1001)

        when: "processing NC modification references"
        callProcessModificationReferences(ncDteId)

        then: "Invoice should be FtdmsRevoked with modificationAmount -100000"
        def invoiceAttrs = getDteAttributes(invoiceDteId)
        invoiceAttrs.modificationStatusId == "FtdmsRevoked"
        invoiceAttrs.modificationAmount == -100000.0

        when: "ND is created referencing NC with amount 100000 (cancels the NC)"
        String ndDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-56",
            fiscalTaxDocumentNumber: 3001,
            amount: 100000.0
        ])
        createDteReference(ndDteId, ncDteId, "Ftdt-61", 2001)
        callProcessModificationReferences(ndDteId)

        then: "NC should become FtdmsRevoked"
        def ncAttrs = getDteAttributes(ncDteId)
        ncAttrs.modificationStatusId == "FtdmsRevoked"

        and: "Invoice modificationStatusId should change back to FtdmsUnmodified (NC was cancelled)"
        def updatedInvoiceAttrs = getDteAttributes(invoiceDteId)
        updatedInvoiceAttrs.modificationStatusId == "FtdmsUnmodified"
        updatedInvoiceAttrs.modificationAmount == null  // null when unmodified

        cleanup:
        logger.info("Test 001 completed: Invoice ${invoiceDteId}, NC ${ncDteId}, ND ${ndDteId}")
    }

    def "002 - ND partially cancelling NC should cascade update to original Invoice"() {
        given: "original Invoice with amount 100000"
        String invoiceDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-33",
            fiscalTaxDocumentNumber: 1002,
            amount: 100000.0
        ])

        and: "NC referencing Invoice with amount 50000 (partial modification)"
        String ncDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-61",
            fiscalTaxDocumentNumber: 2002,
            amount: 50000.0
        ])
        createDteReference(ncDteId, invoiceDteId, "Ftdt-33", 1002)

        when: "processing NC modification references"
        callProcessModificationReferences(ncDteId)

        then: "Invoice should be FtdmsModified with modificationAmount -50000"
        def invoiceAttrs = getDteAttributes(invoiceDteId)
        invoiceAttrs.modificationStatusId == "FtdmsModified"
        invoiceAttrs.modificationAmount == -50000.0

        when: "ND is created referencing NC with amount 50000 (cancels the NC)"
        String ndDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-56",
            fiscalTaxDocumentNumber: 3002,
            amount: 50000.0
        ])
        createDteReference(ndDteId, ncDteId, "Ftdt-61", 2002)
        callProcessModificationReferences(ndDteId)

        then: "NC should become FtdmsRevoked"
        def ncAttrs = getDteAttributes(ncDteId)
        ncAttrs.modificationStatusId == "FtdmsRevoked"

        and: "Invoice modificationAmount should be null (NC was cancelled, now unmodified)"
        def updatedInvoiceAttrs = getDteAttributes(invoiceDteId)
        updatedInvoiceAttrs.modificationStatusId == "FtdmsUnmodified"
        updatedInvoiceAttrs.modificationAmount == null

        cleanup:
        logger.info("Test 002 completed: Invoice ${invoiceDteId}, NC ${ncDteId}, ND ${ndDteId}")
    }

    def "003 - Multiple NCs with one cancelled should correctly calculate modification"() {
        given: "original Invoice with amount 100000"
        String invoiceDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-33",
            fiscalTaxDocumentNumber: 1003,
            amount: 100000.0
        ])

        and: "NC1 referencing Invoice with amount 30000"
        String nc1DteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-61",
            fiscalTaxDocumentNumber: 2003,
            amount: 30000.0
        ])
        createDteReference(nc1DteId, invoiceDteId, "Ftdt-33", 1003)
        callProcessModificationReferences(nc1DteId)

        and: "NC2 referencing Invoice with amount 20000"
        String nc2DteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-61",
            fiscalTaxDocumentNumber: 2004,
            amount: 20000.0
        ])
        createDteReference(nc2DteId, invoiceDteId, "Ftdt-33", 1003)
        callProcessModificationReferences(nc2DteId)

        when: "checking Invoice after both NCs"
        def invoiceAttrs = getDteAttributes(invoiceDteId)

        then: "Invoice should be FtdmsModified with modificationAmount -50000 (sum of both NCs)"
        invoiceAttrs.modificationStatusId == "FtdmsModified"
        invoiceAttrs.modificationAmount == -50000.0

        when: "ND is created referencing NC1 with amount 30000 (cancels NC1)"
        String ndDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-56",
            fiscalTaxDocumentNumber: 3003,
            amount: 30000.0
        ])
        createDteReference(ndDteId, nc1DteId, "Ftdt-61", 2003)
        callProcessModificationReferences(ndDteId)

        then: "NC1 should become FtdmsRevoked"
        def nc1Attrs = getDteAttributes(nc1DteId)
        nc1Attrs.modificationStatusId == "FtdmsRevoked"

        and: "Invoice modificationAmount should become -20000 (only NC2 counts)"
        def updatedInvoiceAttrs = getDteAttributes(invoiceDteId)
        updatedInvoiceAttrs.modificationStatusId == "FtdmsModified"
        updatedInvoiceAttrs.modificationAmount == -20000.0

        and: "NC2 should still be active (not revoked)"
        def nc2Attrs = getDteAttributes(nc2DteId)
        nc2Attrs.modificationStatusId == "FtdmsUnmodified"

        cleanup:
        logger.info("Test 003 completed: Invoice ${invoiceDteId}, NC1 ${nc1DteId}, NC2 ${nc2DteId}, ND ${ndDteId}")
    }

    def "004 - ND partially cancelling NC should leave partial modification on original Invoice"() {
        given: "original Invoice with amount 100000"
        String invoiceDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-33",
            fiscalTaxDocumentNumber: 1004,
            amount: 100000.0
        ])

        and: "NC referencing Invoice with amount 60000"
        String ncDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-61",
            fiscalTaxDocumentNumber: 2005,
            amount: 60000.0
        ])
        createDteReference(ncDteId, invoiceDteId, "Ftdt-33", 1004)
        callProcessModificationReferences(ncDteId)

        when: "Invoice attributes after NC"
        def invoiceAttrs = getDteAttributes(invoiceDteId)

        then: "Invoice should be FtdmsModified with modificationAmount -60000"
        invoiceAttrs.modificationStatusId == "FtdmsModified"
        invoiceAttrs.modificationAmount == -60000.0

        when: "ND is created referencing NC with amount 40000 (partially cancels NC)"
        String ndDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-56",
            fiscalTaxDocumentNumber: 3004,
            amount: 40000.0
        ])
        createDteReference(ndDteId, ncDteId, "Ftdt-61", 2005)
        callProcessModificationReferences(ndDteId)

        then: "NC should be FtdmsModified (partially cancelled)"
        def ncAttrs = getDteAttributes(ncDteId)
        ncAttrs.modificationStatusId == "FtdmsModified"
        ncAttrs.modificationAmount == -40000.0

        and: "Invoice modificationAmount should be -20000 (60000 NC - 40000 ND = 20000 remaining NC effect)"
        def updatedInvoiceAttrs = getDteAttributes(invoiceDteId)
        updatedInvoiceAttrs.modificationStatusId == "FtdmsModified"
        updatedInvoiceAttrs.modificationAmount == -20000.0

        cleanup:
        logger.info("Test 004 completed: Invoice ${invoiceDteId}, NC ${ncDteId}, ND ${ndDteId}")
    }

    def "005 - Cascade chain: Invoice -> NC -> ND -> NC2 (ND gets cancelled)"() {
        given: "original Invoice with amount 100000"
        String invoiceDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-33",
            fiscalTaxDocumentNumber: 1005,
            amount: 100000.0
        ])

        and: "NC referencing Invoice with amount 80000"
        String nc1DteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-61",
            fiscalTaxDocumentNumber: 2006,
            amount: 80000.0
        ])
        createDteReference(nc1DteId, invoiceDteId, "Ftdt-33", 1005)
        callProcessModificationReferences(nc1DteId)

        and: "ND referencing NC with amount 80000 (cancels the NC)"
        String ndDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-56",
            fiscalTaxDocumentNumber: 3005,
            amount: 80000.0
        ])
        createDteReference(ndDteId, nc1DteId, "Ftdt-61", 2006)
        callProcessModificationReferences(ndDteId)

        when: "checking Invoice and NC after ND"
        def invoiceAttrs = getDteAttributes(invoiceDteId)
        def nc1Attrs = getDteAttributes(nc1DteId)

        then: "Invoice should be FtdmsUnmodified (NC was cancelled by ND)"
        invoiceAttrs.modificationStatusId == "FtdmsUnmodified"
        invoiceAttrs.modificationAmount == null

        and: "NC should be FtdmsRevoked"
        nc1Attrs.modificationStatusId == "FtdmsRevoked"

        when: "NC2 is created referencing ND with amount 80000 (cancels the ND)"
        String nc2DteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-61",
            fiscalTaxDocumentNumber: 2007,
            amount: 80000.0
        ])
        createDteReference(nc2DteId, ndDteId, "Ftdt-56", 3005)
        callProcessModificationReferences(nc2DteId)

        then: "ND should become FtdmsRevoked"
        def ndAttrs = getDteAttributes(ndDteId)
        ndAttrs.modificationStatusId == "FtdmsRevoked"

        and: "NC1 should become Unmodified (ND that cancelled it is now void, so NC1's effect is restored)"
        def finalNc1Attrs = getDteAttributes(nc1DteId)
        finalNc1Attrs.modificationStatusId == "FtdmsUnmodified"

        and: "Invoice should now be Modified by NC1 (NC1's credit is restored since ND is cancelled)"
        def finalInvoiceAttrs = getDteAttributes(invoiceDteId)
        finalInvoiceAttrs.modificationStatusId == "FtdmsModified"
        finalInvoiceAttrs.modificationAmount == -80000.0

        cleanup:
        logger.info("Test 005 completed: Invoice ${invoiceDteId}, NC1 ${nc1DteId}, ND ${ndDteId}, NC2 ${nc2DteId}")
    }

    def "006 - NC whose FolioRef carries leading zeros still fully revokes the referenced Invoice"() {
        given: "original Invoice folio 1006 with amount 100000"
        String invoiceDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-33",
            fiscalTaxDocumentNumber: 1006,
            amount: 100000.0
        ])

        and: "NC folio 2008 amount 100000 referencing the Invoice with a zero-padded FolioRef '0001006'"
        String ncDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-61",
            fiscalTaxDocumentNumber: 2008,
            amount: 100000.0
        ])
        String refId = createDteReferenceRawFolio(ncDteId, "Ftdt-33", "0001006")

        expect: "the ReferenciaDteNormalizeFolio EECA canonicalized the stored folio (leading zeros stripped)"
        def storedRef = ec.entity.find("mchile.dte.ReferenciaDte").condition("referenciaId", refId).one()
        storedRef.folio == "1006"

        when: "processing NC modification references"
        callProcessModificationReferences(ncDteId)

        then: "Invoice is FtdmsRevoked with modificationAmount -100000 despite the original leading zeros"
        def invoiceAttrs = getDteAttributes(invoiceDteId)
        invoiceAttrs.modificationStatusId == "FtdmsRevoked"
        invoiceAttrs.modificationAmount == -100000.0

        cleanup:
        logger.info("Test 006 completed: Invoice ${invoiceDteId}, NC ${ncDteId}")
    }

    def "007 - NC whose FolioRef carries leading zeros applies a partial modification"() {
        given: "original Invoice folio 1007 with amount 100000"
        String invoiceDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-33",
            fiscalTaxDocumentNumber: 1007,
            amount: 100000.0
        ])

        and: "NC folio 2009 amount 40000 referencing the Invoice with FolioRef '00001007'"
        String ncDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-61",
            fiscalTaxDocumentNumber: 2009,
            amount: 40000.0
        ])
        createDteReferenceRawFolio(ncDteId, "Ftdt-33", "00001007")

        when: "processing NC modification references"
        callProcessModificationReferences(ncDteId)

        then: "Invoice is FtdmsModified with modificationAmount -40000"
        def invoiceAttrs = getDteAttributes(invoiceDteId)
        invoiceAttrs.modificationStatusId == "FtdmsModified"
        invoiceAttrs.modificationAmount == -40000.0

        cleanup:
        logger.info("Test 007 completed: Invoice ${invoiceDteId}, NC ${ncDteId}")
    }

    def "008 - reference folio normalization strips leading zeros only for numeric folios"() {
        expect: "numeric folios are canonicalized; alphanumeric and null folios are preserved"
        ec.service.sync().name("mchile.sii.dte.DteReferenceServices.normalize#ReferenciaFolio")
            .parameters([folio: input]).disableAuthz().call().folio == expected

        where:
        input        || expected
        "00681297"   || "681297"
        "681297"     || "681297"
        " 0042 "     || "42"
        "0"          || "0"
        "000"        || "0"
        "OC-0012"    || "OC-0012"
        null         || null
    }

    def "009 - on-update EECA canonicalizes folio without a read-only-reload error"() {
        given: "a reference created with a clean folio"
        String ncDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-61",
            fiscalTaxDocumentNumber: 2011,
            amount: 1000.0
        ])
        String refId = createDteReferenceRawFolio(ncDteId, "Ftdt-33", "5000")

        when: "the reference is UPDATEd with a leading-zero folio (fires the run-before on-update EECA)"
        ec.service.sync().name("update#mchile.dte.ReferenciaDte")
            .parameters([referenciaId: refId, folio: "0005000"]).disableAuthz().call()

        then: "no read-only EntityException, and the folio is canonicalized on the update path too"
        !ec.message.hasError()
        ec.entity.find("mchile.dte.ReferenciaDte").condition("referenciaId", refId).one().folio == "5000"

        cleanup:
        logger.info("Test 009 completed: ref ${refId}")
    }

    def "010 - updating a non-folio field on a reference is unaffected by the on-update EECA"() {
        given: "a reference (mirrors DteGenerationServices update#ReferenciaDte on an existing row)"
        String ncDteId = createTestDte([
            fiscalTaxDocumentTypeEnumId: "Ftdt-61",
            fiscalTaxDocumentNumber: 2012,
            amount: 1000.0
        ])
        String refId = createDteReferenceRawFolio(ncDteId, "Ftdt-33", "6000")

        when: "a non-folio field is updated"
        ec.service.sync().name("update#mchile.dte.ReferenciaDte")
            .parameters([referenciaId: refId, razonReferencia: "updated reason"]).disableAuthz().call()

        then: "the update succeeds and folio is preserved (no read-only-reload failure)"
        !ec.message.hasError()
        def r = ec.entity.find("mchile.dte.ReferenciaDte").condition("referenciaId", refId).one()
        r.razonReferencia == "updated reason"
        r.folio == "6000"

        cleanup:
        logger.info("Test 010 completed: ref ${refId}")
    }

    /**
     * Same-day anula (CodRef 1) + corrige-texto (CodRef 2) NCs via the received-DTE entry point,
     * anula processed first. The corrige-texto NC's FiscalTaxDocument and ReferenciaDte row are
     * created only AFTER the anula check call, so the first recompute genuinely sees only the
     * anula reference (matching sequential same-day arrival).
     */
    def "011 - same-day anula + corrige-texto NCs stay Revoked, anula processed first"() {
        given: "Invoice folio 5001 amount 100000, anula NC folio 6001 (full amount)"
        String invoiceDteId = createTestDte([fiscalTaxDocumentTypeEnumId: "Ftdt-33", fiscalTaxDocumentNumber: 5001, amount: 100000.0])
        String ncAnulaId = createTestDte([fiscalTaxDocumentTypeEnumId: "Ftdt-61", fiscalTaxDocumentNumber: 6001, amount: 100000.0])
        createDteReferenceWithCode(ncAnulaId, "Ftdt-33", 5001, "MCHRefDteCodeAnula")

        when: "anula is received/processed first"
        callCheckDteModificationReferencesReceived(ncAnulaId)
        def afterAnula = getDteAttributes(invoiceDteId)

        then:
        afterAnula.modificationStatusId == "FtdmsRevoked"

        when: "corrige-texto NC folio 6002 (zero amount) arrives and is processed"
        String ncCorrigeTextoId = createTestDte([fiscalTaxDocumentTypeEnumId: "Ftdt-61", fiscalTaxDocumentNumber: 6002, amount: 0.0])
        createDteReferenceWithCode(ncCorrigeTextoId, "Ftdt-33", 5001, "MCHRefDteCodeCorrigeTexto")
        callCheckDteModificationReferencesReceived(ncCorrigeTextoId)
        def afterBoth = getDteAttributes(invoiceDteId)

        then:
        afterBoth.modificationStatusId == "FtdmsRevoked"

        cleanup:
        logger.info("Test 011 completed: Invoice ${invoiceDteId}")
    }

    /**
     * Same pair as test 011, corrige-texto processed first. The anula NC's FiscalTaxDocument and
     * ReferenciaDte row are created only AFTER the corrige-texto check call, so the first recompute
     * genuinely sees only the corrige-texto reference (matching sequential same-day arrival).
     */
    def "012 - same-day anula + corrige-texto NCs stay Revoked, corrige-texto processed first"() {
        given: "Invoice folio 5002 amount 100000, corrige-texto NC folio 6003 (zero amount)"
        String invoiceDteId = createTestDte([fiscalTaxDocumentTypeEnumId: "Ftdt-33", fiscalTaxDocumentNumber: 5002, amount: 100000.0])
        String ncCorrigeTextoId = createTestDte([fiscalTaxDocumentTypeEnumId: "Ftdt-61", fiscalTaxDocumentNumber: 6003, amount: 0.0])
        createDteReferenceWithCode(ncCorrigeTextoId, "Ftdt-33", 5002, "MCHRefDteCodeCorrigeTexto")

        when: "corrige-texto is received/processed first"
        callCheckDteModificationReferencesReceived(ncCorrigeTextoId)
        def afterCorrigeTexto = getDteAttributes(invoiceDteId)

        then: "a zero-amount corrige-texto alone leaves the invoice Unmodified"
        afterCorrigeTexto.modificationStatusId in ["FtdmsUnmodified", null]

        when: "anula NC folio 6004 (full amount) arrives and is processed"
        String ncAnulaId = createTestDte([fiscalTaxDocumentTypeEnumId: "Ftdt-61", fiscalTaxDocumentNumber: 6004, amount: 100000.0])
        createDteReferenceWithCode(ncAnulaId, "Ftdt-33", 5002, "MCHRefDteCodeAnula")
        callCheckDteModificationReferencesReceived(ncAnulaId)
        def afterBoth = getDteAttributes(invoiceDteId)

        then:
        afterBoth.modificationStatusId == "FtdmsRevoked"

        cleanup:
        logger.info("Test 012 completed: Invoice ${invoiceDteId}")
    }

    /**
     * process#ModificationReferencesForDte only counts a reference whose declared target type
     * matches the referenced DTE's actual type.
     */
    def "013 - a reference row whose declared target type differs from the invoice's type must not contribute"() {
        given: "Invoice folio 5003 amount 100000, revoked by a full-amount anula NC"
        String invoiceDteId = createTestDte([fiscalTaxDocumentTypeEnumId: "Ftdt-33", fiscalTaxDocumentNumber: 5003, amount: 100000.0])
        String ncAnulaId = createTestDte([fiscalTaxDocumentTypeEnumId: "Ftdt-61", fiscalTaxDocumentNumber: 6005, amount: 100000.0])
        createDteReferenceWithCode(ncAnulaId, "Ftdt-33", 5003, "MCHRefDteCodeAnula")
        callProcessModificationReferences(ncAnulaId)

        expect:
        getDteAttributes(invoiceDteId).modificationStatusId == "FtdmsRevoked"

        when: "an unrelated ND (same issuer) carries a reference row with the same folio '5003' but a different declared target type (Ftdt-39)"
        String ndPhantomId = createTestDte([fiscalTaxDocumentTypeEnumId: "Ftdt-56", fiscalTaxDocumentNumber: 7001, amount: 50000.0])
        createDteReferenceWithCode(ndPhantomId, "Ftdt-39", 5003, "MCHRefDteCodeCorrigeMonto")
        callProcessModificationReferences(invoiceDteId)

        then:
        def invoiceAttrs = getDteAttributes(invoiceDteId)
        invoiceAttrs.modificationStatusId == "FtdmsRevoked"

        cleanup:
        logger.info("Test 013 completed: Invoice ${invoiceDteId}, phantom ND ${ndPhantomId}")
    }

    /**
     * Ticket 107022 characterization: reproduces production fiscalTaxDocumentId 756890's real sequence
     * (confirmed via EntityAuditLog on a restored production copy, 2026-10-08). NOT a type-mismatch case -
     * every ReferenciaDte row here declares the correct target type.
     *
     * Chain: Invoice (Ftdt-33) <- NC corrige-texto (Ftdt-61, amount 0) and NC anula (Ftdt-61, full amount)
     * <- ND (Ftdt-56) that itself anulates the anula-NC.
     *
     * Current code (signed-amount aggregation) correctly, by its own design, un-does the anula-NC's
     * effect on the invoice once the anula-NC is itself revoked: the invoice ends Unmodified, not
     * Revoked. This is the open product question flagged in ticket 107022 (should an active
     * codigoReferencia=1 anula always win, regardless of what later happens to the anulling document
     * itself?) - NOT a bug in this aggregation code. Do not "fix" this assertion without an explicit
     * product decision; see .agent-os/contracts/ftd-modification-status.yml.
     */
    def "014 - anula-NC later anulated by an ND reverts the invoice to Unmodified (ticket 107022 real sequence)"() {
        given: "Invoice folio 5004 amount 100000, corrige-texto NC folio 6006 (zero amount)"
        String invoiceDteId = createTestDte([fiscalTaxDocumentTypeEnumId: "Ftdt-33", fiscalTaxDocumentNumber: 5004, amount: 100000.0])
        String ncCorrigeTextoId = createTestDte([fiscalTaxDocumentTypeEnumId: "Ftdt-61", fiscalTaxDocumentNumber: 6006, amount: 0.0])
        createDteReferenceWithCode(ncCorrigeTextoId, "Ftdt-33", 5004, "MCHRefDteCodeCorrigeTexto")
        callCheckDteModificationReferencesReceived(ncCorrigeTextoId)

        and: "anula NC folio 6007 (full amount) is received and revokes the invoice"
        String ncAnulaId = createTestDte([fiscalTaxDocumentTypeEnumId: "Ftdt-61", fiscalTaxDocumentNumber: 6007, amount: 100000.0])
        createDteReferenceWithCode(ncAnulaId, "Ftdt-33", 5004, "MCHRefDteCodeAnula")
        callCheckDteModificationReferencesReceived(ncAnulaId)

        expect: "the invoice is Revoked after the anula NC is received"
        getDteAttributes(invoiceDteId).modificationStatusId == "FtdmsRevoked"

        when: "an ND folio 8 (Ftdt-56) is received declaring it anulates the anula-NC itself (folio 6007, type Ftdt-61)"
        String ndAnulandoNcId = createTestDte([fiscalTaxDocumentTypeEnumId: "Ftdt-56", fiscalTaxDocumentNumber: 8, amount: 100000.0])
        createDteReferenceWithCode(ndAnulandoNcId, "Ftdt-61", 6007, "MCHRefDteCodeAnula")
        callCheckDteModificationReferencesReceived(ndAnulandoNcId)

        then: "the anula NC is itself Revoked"
        getDteAttributes(ncAnulaId).modificationStatusId == "FtdmsRevoked"

        and: "the cascade reverts the invoice to Unmodified (current design: see contract note above)"
        getDteAttributes(invoiceDteId).modificationStatusId == "FtdmsUnmodified"

        cleanup:
        logger.info("Test 014 completed: Invoice ${invoiceDteId}")
    }

    /**
     * Ticket 107022 - regression for a second, distinct bug found while investigating 756890:
     * check#DteModificationReferences added fiscalTaxDocumentId to visitedList (line 158, pre-fix)
     * BEFORE calling process#ModificationReferencesForDte's self-check (in-map="context", which shares
     * the same visitedList by reference) - so that self-check call's own
     * "if (fiscalTaxDocumentId in visitedList) return" guard always fired immediately, making the
     * self-check a permanent no-op. A document's own modificationStatusId was therefore NEVER computed
     * from its PRE-EXISTING referencers at the moment it is received/checked - only a later cascade
     * reaching back to it (triggered by some OTHER document) could ever set it.
     *
     * Reproduces the order where this mattered: the modifying ND arrives and is checked BEFORE the NC
     * it anulates even exists, so no cascade reaches the NC yet (referencedDte not found). Only when the
     * NC is later received and its OWN self-check finally runs can it discover the already-existing ND
     * that anulates it. Pre-fix, the NC would stay stuck at its initial FtdmsUnmodified forever.
     */
    def "015 - a document's self-check must compute its own modificationStatus from pre-existing referencers (visitedList no-op regression)"() {
        given: "an ND folio 9001 (full amount) is received FIRST, declaring it anulates NC folio 8001 (which doesn't exist yet)"
        String ndId = createTestDte([fiscalTaxDocumentTypeEnumId: "Ftdt-56", fiscalTaxDocumentNumber: 9001, amount: 100000.0])
        createDteReferenceWithCode(ndId, "Ftdt-61", 8001, "MCHRefDteCodeAnula")
        callCheckDteModificationReferencesReceived(ndId)

        when: "the NC folio 8001 (full amount) is created afterward and received/checked"
        String ncId = createTestDte([fiscalTaxDocumentTypeEnumId: "Ftdt-61", fiscalTaxDocumentNumber: 8001, amount: 100000.0])
        callCheckDteModificationReferencesReceived(ncId)

        then: "the NC's self-check discovers the pre-existing ND and correctly marks itself Revoked"
        getDteAttributes(ncId).modificationStatusId == "FtdmsRevoked"

        cleanup:
        logger.info("Test 015 completed: NC ${ncId}, ND ${ndId}")
    }
}
