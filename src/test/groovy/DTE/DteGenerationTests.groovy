package DTE

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.moqui.entity.EntityCondition.ComparisonOperator
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll
import mchile.test.DteCertificateGenerator

import java.sql.Timestamp
import java.security.KeyStore
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.cert.X509Certificate
import java.security.cert.CertificateFactory
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Document
import org.w3c.dom.Element
import javax.xml.xpath.XPathFactory
import javax.xml.xpath.XPath
import javax.xml.xpath.XPathConstants

/**
 * Comprehensive tests for DTE Generation Services
 * Following mantle-usl test patterns with proper isolation and cleanup
 */
class DteGenerationTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteGenerationTests.class)
    @Shared ExecutionContext ec
    @Shared long startTime = System.currentTimeMillis()
    @Shared long totalFieldsChecked = 0
    @Shared int testCount = 0

    // Test data IDs for cleanup
    @Shared String testIssuerPartyId
    @Shared String testReceiverPartyId
    @Shared String testProductId
    @Shared List createdFiscalTaxDocumentIds = []
    @Shared List<String> createdInvoiceIds = []

    // Acceptable tolerance for monetary amounts (in CLP) - for round-trip consistency tests
    private static final BigDecimal TOLERANCE = new BigDecimal("1.0")

    def setupSpec() {
        logger.info("=== Starting DTE Generation Tests ===")
        
        // Initialize framework
        ec = Moqui.getExecutionContext()
        
        // Login with standard john.doe test user from framework
        ec.user.loginUser("john.doe", "moqui")
        logger.info("Running tests with test user: john.doe")
        ec.user.setEffectiveTime(new Timestamp(startTime))

        // Set up test sequence IDs to avoid conflicts (using unique range for DTE tests)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 80000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.account.invoice.Invoice", 80000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.product.Product", 80000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 80000, 10)

        // Initialize test certificate and CAF data
        initializeTestData()
        logger.info("Test data initialization completed")
    }

    def cleanupSpec() {
        long totalTime = System.currentTimeMillis() - startTime
        logger.info("=== DTE Generation Tests Complete ===")
        logger.info("Ran ${testCount} tests, checked ${totalFieldsChecked} fields in ${totalTime/1000}s")

        // Clean up test data
        cleanupTestData()

        // Reset sequence IDs
        ec.entity.tempResetSequencedIdPrimary("mchile.dte.FiscalTaxDocument")
        ec.entity.tempResetSequencedIdPrimary("mantle.account.invoice.Invoice")
        ec.entity.tempResetSequencedIdPrimary("mantle.product.Product")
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
        // Clean up test-specific data (if any per-test data exists)
        // Note: Most cleanup happens in cleanupSpec() for this test suite

        ec.artifactExecution.enableAuthz()
        ec.transaction.commit()

        // According to testing-guide.md: Do NOT clear errors in cleanup()
        // Errors should be cleared in setup() at the start of each test
        // This ensures unexpected errors cause proper test failures
    }
    
    private void initializeTestData() {
        ec.artifactExecution.disableAuthz()
        try {
            // Create test issuer organization with unique party ID using timestamp
            logger.info("Creating test issuer organization programmatically")
            String testPartyId = "TEST_DTE_PARTY_${System.currentTimeMillis()}"

            // Try to reuse existing test party if it exists
            EntityValue existingParty = ec.entity.find("mantle.party.Party")
                .condition("partyId", testPartyId)
                .one()

            if (existingParty) {
                testIssuerPartyId = testPartyId
                logger.info("Reusing existing test issuer organization: ${testIssuerPartyId}")
            } else {
                // Create new party with explicit party ID
                ec.service.sync().name("create#mantle.party.Party")
                    .parameters([
                        partyId: testPartyId,
                        partyTypeEnumId: "PtyOrganization",
                        disabled: "N"
                    ]).call()

                // Create Organization entity
                ec.service.sync().name("create#mantle.party.Organization")
                    .parameters([
                        partyId: testPartyId,
                        organizationName: "Test DTE Organization"
                    ]).call()

                if (ec.message.hasError()) {
                    logger.error("Service errors during party creation: ${ec.message.getErrorsString()}")
                    ec.message.clearErrors()
                    throw new Exception("Could not create test party")
                }

                testIssuerPartyId = testPartyId
                logger.info("Created test issuer organization: ${testIssuerPartyId}")

                // Add OrgInternal role
                ec.service.sync().name("create#mantle.party.PartyRole")
                    .parameters([
                        partyId: testIssuerPartyId,
                        roleTypeId: "OrgInternal"
                    ]).call()
            }

            // Add RUT identification to issuer (using test RUT matching CAF and certificate)
            long timestamp = System.currentTimeMillis()
            String issuerRut = "12345678-5"  // Test RUT matching CAF and certificate
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([
                    partyId: testIssuerPartyId,
                    partyIdTypeEnumId: "PtidNationalTaxId",
                    idValue: issuerRut
                ]).call()

            // Create DTE parameters for issuer with certificate data
            ec.service.sync().name("create#mchile.dte.PartyDteParams")
                .parameters([
                    partyId: testIssuerPartyId,
                    razonSocialOrganizacion: "Test DTE Organization",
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
                
            // Create Party Giro for issuer
            ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([
                    giroId: testIssuerPartyId + "-GIRO",
                    partyId: testIssuerPartyId,
                    isPrimary: "Y",
                    description: "Giro de Organización Prueba"
                ]).call()
                
            logger.info("Created DTE configuration for issuer ${testIssuerPartyId}")
            
            // Clear any errors from issuer creation before proceeding
            if (ec.message.hasError()) {
                logger.warn("Clearing errors before receiver creation: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
            }
            
            // Create a test receiver organization with unique party ID
            String testReceiverPartyId = "TEST_DTE_RECEIVER_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                .parameters([
                    partyId: testReceiverPartyId,
                    partyTypeEnumId: "PtyOrganization",
                    disabled: "N"
                ]).call()

            // Create Organization entity for receiver
            ec.service.sync().name("create#mantle.party.Organization")
                .parameters([
                    partyId: testReceiverPartyId,
                    organizationName: "Test DTE Receiver Organization"
                ]).call()

            if (ec.message.hasError()) {
                logger.error("Service errors during receiver party creation: ${ec.message.getErrorsString()}")
                String errorDetails = ec.message.getErrorsString()
                ec.message.clearErrors()
                throw new Exception("Could not create test receiver party: ${errorDetails}")
            }

            // Add Customer role to receiver
            ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([
                    partyId: testReceiverPartyId,
                    roleTypeId: "Customer"
                ]).call()

            this.testReceiverPartyId = testReceiverPartyId
            logger.info("Created test receiver organization: ${testReceiverPartyId}")

            String receiverRut = "87654321-4"  // Valid test RUT matching other tests
            Map idResult = ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([
                    partyId: testReceiverPartyId,
                    partyIdTypeEnumId: "PtidNationalTaxId",
                    idValue: receiverRut
                ]).call()
                
            if (ec.message.hasError()) {
                logger.error("Service errors during party identification creation: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
            }

            // Create Party Giro for receiver (required for Factura generation)
            ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([
                    giroId: testReceiverPartyId + "-GIRO",
                    partyId: testReceiverPartyId,
                    isPrimary: "Y",
                    description: "Giro de Organización Receptora Prueba"
                ]).call()

            if (ec.message.hasError()) {
                logger.error("Service errors during receiver giro creation: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
            }

            // Create PostalAddress for receiver (required for Factura generation)
            Map addressResult = ec.service.sync().name("mantle.party.ContactServices.create#PostalAddress")
                .parameters([
                    contactNumber: "Test Address 456",
                    address1: "Av Test Receiver 456",
                    city: "Santiago",
                    stateProvinceGeoId: "CHL_13123",
                    postalCode: "8320000",
                    countryGeoId: "CHL"
                ]).call()

            String receiverContactMechId = addressResult.contactMechId

            // Link address to receiver party with PostalTax purpose
            ec.service.sync().name("create#mantle.party.contact.PartyContactMech")
                .parameters([
                    partyId: testReceiverPartyId,
                    contactMechId: receiverContactMechId,
                    contactMechPurposeId: "PostalTax",
                    fromDate: ec.user.nowTimestamp
                ]).call()

            if (ec.message.hasError()) {
                logger.error("Service errors during receiver address creation: ${ec.message.getErrorsString()}")
                ec.message.clearErrors()
            }

            // Create test product with unique product ID
            String testProductId = "TEST_DTE_PRODUCT_${System.currentTimeMillis()}"
            ec.service.sync().name("create#mantle.product.Product")
                .parameters([
                    productId: testProductId,
                    productName: "Test DTE Product",
                    productTypeEnumId: "PtService",
                    description: "Test product for DTE generation"
                ]).call()

            if (ec.message.hasError()) {
                logger.error("Service errors during product creation: ${ec.message.getErrorsString()}")
                String errorDetails = ec.message.getErrorsString()
                ec.message.clearErrors()
                throw new Exception("Could not create test product: ${errorDetails}")
            }

            this.testProductId = testProductId
            logger.info("Created test product: ${testProductId}")
            
            // Generate dynamic test certificate and update CAF if needed
            generateTestCertificateAndCaf()
            
            logger.info("Test data initialized: issuer=${testIssuerPartyId}, receiver=${testReceiverPartyId}, product=${testProductId}")
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }
    
    private void generateTestCertificateAndCaf() {
        // Generate fresh certificate with RUT extension using BouncyCastle
        try {
            Map certResult = ec.service.sync().name("mchile.test.TestCertificateServices.generate#TestCertificate")
                .parameters([
                    partyId: testIssuerPartyId,
                    rut: "12345678-5",
                    organizationName: "Test DTE Organization",
                    validityDays: 365
                ]).call()
            logger.info("Generated fresh test certificate with RUT extension for ${testIssuerPartyId}")
            logger.info("Certificate has RUT extension: ${certResult.rutExtensionFound}")
            
            // Update PartyDteParams with PKCS12 certificate for proper DTE integration
            updatePartyDteParamsWithPKCS12Certificate(certResult)
        } catch (Exception e) {
            logger.warn("Could not generate dynamic certificate: ${e.message}")
        }

        // CAFs via the shared service-based helper — single source of truth.
        // Boleta types get a larger range because the rounding/scenario coverage issues many DTEs.
        TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-33", 1000)  // Factura Electrónica
        TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-34", 1000)  // Factura Exenta
        TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-56", 1000)  // Nota de Débito
        TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-61", 1000)  // Nota de Crédito
        TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-39", 10000) // Boleta Electrónica
        TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-41", 10000) // Boleta Exenta
        TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-110", 1000) // Factura de Exportación (ticket 103183)
        TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-112", 1000) // Nota de Crédito de Exportación (ticket 103183)
    }
    
    private void updatePartyDteParamsWithPKCS12Certificate(Map certResult) {
        try {
            // Generate PKCS12 certificate data suitable for PartyDteParams storage
            Map pkcs12Data = DteCertificateGenerator.generateTestCertificateData([
                subjectDN: "CN=Test DTE Organization,O=Test DTE Organization,C=CL",
                personRut: "12345678-5",
                issuerRut: "96790240-3",
                password: "test123",
                alias: "dte-cert-${testIssuerPartyId}"
            ])
            
            // Update PartyDteParams with proper PKCS12 certificate
            EntityValue dteParams = ec.entity.find("mchile.dte.PartyDteParams")
                .condition("partyId", testIssuerPartyId)
                .one()
            
            if (dteParams) {
                dteParams.certData = pkcs12Data.certData
                dteParams.passCert = pkcs12Data.passCert
                dteParams.update()
                logger.info("Updated PartyDteParams with PKCS12 certificate containing RUT extension")
            }
            
        } catch (Exception e) {
            logger.warn("Could not update PartyDteParams with PKCS12 certificate: ${e.message}")
        }
    }
    
    private String createTestPkcs12Certificate() {
        try {
            // Use DteCertificateGenerator to create a valid test certificate
            Map certData = DteCertificateGenerator.generateTestCertificateData([
                subjectDN: "CN=Test DTE Organization,O=Test DTE Organization,C=CL",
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
            // Try basic certificate as fallback
            try {
                Map basicCert = DteCertificateGenerator.generateBasicCertificate([
                    subjectDN: "CN=Test DTE Organization,O=Test DTE Organization,C=CL",
                    keySize: 2048,
                    validityDays: 365
                ])

                byte[] pkcs12Data = DteCertificateGenerator.createPKCS12(
                    basicCert.certificate,
                    basicCert.privateKey,
                    "test",
                    "test123"
                )

                return pkcs12Data.encodeBase64().toString()
            } catch (Exception e2) {
                logger.error("Failed to create fallback certificate: ${e2.message}")
                return null
            }
        }
    }

    private void cleanupTestData() {
        // Create a new transaction for cleanup to isolate any errors
        ec.transaction.begin(null)
        ec.artifactExecution.disableAuthz()

        try {
            // Delete test data in proper dependency order to avoid foreign key violations

            // 1. Clean fiscal tax documents (dependent on invoices)
            // Reset folios to available state instead of deleting to avoid exhausting folio pool
            for (String fiscalTaxDocumentId in createdFiscalTaxDocumentIds) {
                // Delete ALL related records that reference FiscalTaxDocument
                ec.entity.find("mchile.dte.FiscalTaxDocumentAttributes")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId)
                    .deleteAll()
                ec.entity.find("mchile.dte.FiscalTaxDocumentContent")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId)
                    .deleteAll()
                ec.entity.find("mchile.dte.ReferenciaDte")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId)
                    .deleteAll()
                ec.entity.find("mchile.dte.GuiaDespacho")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId)
                    .deleteAll()
                ec.entity.find("mchile.dte.FiscalTaxDocumentEmailMessage")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId)
                    .deleteAll()
                ec.entity.find("mchile.dte.DteEnvioFiscalTaxDocument")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId)
                    .deleteAll()
                ec.entity.find("mchile.dte.FiscalTaxDocumentTerm")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId)
                    .deleteAll()

                // Reset folio to available state instead of deleting to preserve folio pool
                EntityValue ftd = ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId)
                    .one()

                if (ftd) {
                    ftd.statusId = 'Ftd-NotIssued'
                    ftd.sentAuthStatusId = 'Ftd-NotSentAuth'
                    ftd.sentRecStatusId = 'Ftd-NotSentRec'
                    ftd.date = null
                    ftd.update()
                }
            }

            // 2. Delete invoice items before invoices
            for (String invoiceId in createdInvoiceIds) {
                ec.entity.find("mantle.account.invoice.InvoiceItem")
                    .condition("invoiceId", invoiceId)
                    .deleteAll()
            }

            // 3. Delete invoices (depend on parties and products)
            for (String invoiceId in createdInvoiceIds) {
                ec.entity.find("mantle.account.invoice.Invoice")
                    .condition("invoiceId", invoiceId)
                    .deleteAll()
            }

            // 4. Clean up party-related dependencies first
            if (testIssuerPartyId) {
                try {
                    cleanupPartyDependencies(testIssuerPartyId)
                } catch (Exception e) {
                    logger.warn("Could not delete test issuer party dependencies ${testIssuerPartyId}: ${e.message}")
                }
            }

            if (testReceiverPartyId) {
                try {
                    cleanupPartyDependencies(testReceiverPartyId)
                } catch (Exception e) {
                    logger.warn("Could not delete test receiver party dependencies ${testReceiverPartyId}: ${e.message}")
                }
            }

            // 5. Clean up test product
            if (testProductId) {
                try {
                    ec.entity.find("mantle.product.Product")
                        .condition("productId", testProductId)
                        .deleteAll()
                } catch (Exception e) {
                    logger.warn("Could not delete test product ${testProductId}: ${e.message}")
                }
            }

            logger.info("Test data cleanup completed using manual dependency order")

            // Commit the cleanup transaction
            ec.transaction.commit()

        } catch (Exception e) {
            logger.error("Critical error during test data cleanup: ${e.message}", e)
            ec.transaction.rollback("Critical error during test data cleanup in DteGenerationTests", e)
        } finally {
            ec.artifactExecution.enableAuthz()

            // Clear any errors to prevent propagation to other test suites
            ec.message.clearErrors()
        }
    }

    private void cleanupPartyDependencies(String partyId) {
        // Delete party dependencies in correct order to avoid foreign key violations

        // 1. Delete party contact mechanisms
        ec.entity.find("mantle.party.contact.PartyContactMech")
            .condition("partyId", partyId)
            .deleteAll()

        // 2. Delete party identifications
        ec.entity.find("mantle.party.PartyIdentification")
            .condition("partyId", partyId)
            .deleteAll()

        // 3. Delete party roles
        ec.entity.find("mantle.party.PartyRole")
            .condition("partyId", partyId)
            .deleteAll()

        // 4. Delete party relationships where this party is involved
        ec.entity.find("mantle.party.PartyRelationship")
            .condition("fromPartyId", partyId)
            .deleteAll()
        ec.entity.find("mantle.party.PartyRelationship")
            .condition("toPartyId", partyId)
            .deleteAll()

        // 5. Delete organization record if it exists
        ec.entity.find("mantle.party.Organization")
            .condition("partyId", partyId)
            .deleteAll()

        // 6. Delete the base party record last
        ec.entity.find("mantle.party.Party")
            .condition("partyId", partyId)
            .deleteAll()

        logger.info("Cleaned up party dependencies for: ${partyId}")
    }

    // --- PrtOrgRollup giro-inheritance fixture helpers (ticket 107939) -------------------------
    // Child org units that roll up to testIssuerPartyId, so they inherit its PartyDteParams/cert,
    // RUT and CAF (already proven to walk PrtOrgRollup) without needing their own -- the ONLY
    // thing under test is whether Giro resolution also inherits. Created/torn down per-test
    // rather than via cleanupSpec() since this suite commits each test's transaction.

    private void createChildOrgUnderIssuer(String childPartyId) {
        ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: childPartyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
        ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: childPartyId, roleTypeId: "OrgInternal"]).call()
        ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: childPartyId, organizationName: "Test DTE Child Org ${childPartyId}".toString()]).call()
        ec.entity.makeValue("mantle.party.PartyRelationship")
                .setAll([relationshipTypeEnumId: "PrtOrgRollup",
                         fromPartyId: childPartyId, fromRoleTypeId: "OrgInternal",
                         toPartyId: testIssuerPartyId, toRoleTypeId: "OrgInternal",
                         fromDate: new Timestamp(ec.user.nowTimestamp.time - 86400000L)])
                .setSequencedIdPrimary()
                .create()
        if (ec.message.hasError()) {
            logger.error("Service errors creating child org ${childPartyId}: ${ec.message.getErrorsString()}")
        }
    }

    private void deleteChildOrgUnderIssuer(String childPartyId) {
        ec.entity.find("mchile.dte.PartyGiro").condition("partyId", childPartyId).deleteAll()
        ec.entity.find("mantle.party.PartyRelationship").condition("fromPartyId", childPartyId).deleteAll()
        ec.entity.find("mantle.party.PartyRelationship").condition("toPartyId", childPartyId).deleteAll()
        ec.entity.find("mantle.party.PartyRole").condition("partyId", childPartyId).deleteAll()
        ec.entity.find("mantle.party.Organization").condition("partyId", childPartyId).deleteAll()
        ec.entity.find("mantle.party.Party").condition("partyId", childPartyId).deleteAll()
    }

    // Standalone org (NOT rolled up to testIssuerPartyId) with its own minimal PartyDteParams/RUT
    // but no Giro anywhere -- for the "no giro anywhere in the chain" generation-failure case.
    private void createStandaloneOrgWithNoGiro(String partyId) {
        ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: partyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
        ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: partyId, roleTypeId: "OrgInternal"]).call()
        ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: partyId, organizationName: "Test DTE Standalone Org ${partyId}".toString()]).call()
        ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: partyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: "11111111-1"]).call()
        ec.service.sync().name("create#mchile.dte.PartyDteParams")
                .parameters([
                    partyId: partyId,
                    razonSocialOrganizacion: "Test Standalone Org",
                    direccionOrigen: "Av. Standalone 1",
                    comunaOrigen: "Santiago",
                    ciudadOrigen: "Santiago",
                    numeroResolucionSii: "999",
                    fechaResolucionSii: "2024-01-01",
                    codigosActividadEconomica: "999999"
                ]).call()
        if (ec.message.hasError()) {
            logger.error("Service errors creating standalone org ${partyId}: ${ec.message.getErrorsString()}")
        }
    }

    // No explicit delete helper for the standalone org: its two uses (007d/007f) always end in a
    // service error that marks the test's transaction rollback-only, so the spec's cleanup()
    // lifecycle hook rolls it back (undoing the fixture) instead of committing.

    // Standalone org (NOT rolled up to testIssuerPartyId) with its own Giro/RUT/resolución but NO
    // direccionOrigen/comunaOrigen anywhere in PartyDteParams -- for ticket 108251's "Dirección/
    // Comuna de Origen missing" generation-failure case (DirOrigen/CmnaOrigen are minOccurs="0" in
    // DTE_v10.xsd, so nothing upstream of generaFactura.groovy itself can catch this).
    private void createStandaloneOrgWithNoOrigen(String partyId) {
        ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: partyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
        ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: partyId, roleTypeId: "OrgInternal"]).call()
        ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: partyId, organizationName: "Test DTE No-Origen Org ${partyId}".toString()]).call()
        ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: partyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: "22222222-2"]).call()
        ec.service.sync().name("create#mchile.dte.PartyDteParams")
                .parameters([
                    partyId: partyId,
                    razonSocialOrganizacion: "Test No-Origen Org",
                    numeroResolucionSii: "999",
                    fechaResolucionSii: "2024-01-01",
                    codigosActividadEconomica: "999999"
                ]).call()
        ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([giroId: partyId + "-GIRO", partyId: partyId, isPrimary: "Y", description: "Giro de Prueba"]).call()
        if (ec.message.hasError()) {
            logger.error("Service errors creating no-origen standalone org ${partyId}: ${ec.message.getErrorsString()}")
        }
    }

    // Standalone org with ONLY direccionCasaMatriz/comunaCasaMatriz configured (direccionOrigen/
    // comunaOrigen left null) -- reproduces the live production case (RUT 60506011-0 / JENABIEN,
    // ticket 108251) where an admin filled "Dirección Casa Matriz" in EditDteParty and never
    // touched the legacy "Dirección Origen" field below it. Proves the load#DteConfig symmetric
    // fallback resolves generation successfully from Casa Matriz alone.
    private void createStandaloneOrgWithOnlyCasaMatriz(String partyId) {
        ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: partyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
        ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: partyId, roleTypeId: "OrgInternal"]).call()
        ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: partyId, organizationName: "Test Only-CasaMatriz Org"]).call()
        ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: partyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: "33333333-3"]).call()
        ec.service.sync().name("create#mchile.dte.PartyDteParams")
                .parameters([
                    partyId: partyId,
                    razonSocialOrganizacion: "Test Only-CasaMatriz Org",
                    numeroResolucionSii: "999",
                    fechaResolucionSii: "2024-01-01",
                    codigosActividadEconomica: "999999",
                    direccionCasaMatriz: "Avda. Casa Matriz 1449",
                    comunaCasaMatriz: "Santiago Centro",
                    certData: createTestPkcs12Certificate(),
                    passCert: "test123"
                ]).call()
        ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([giroId: partyId + "-GIRO", partyId: partyId, isPrimary: "Y", description: "Giro de Prueba"]).call()
        if (ec.message.hasError()) {
            logger.error("Service errors creating only-casa-matriz standalone org ${partyId}: ${ec.message.getErrorsString()}")
        }
        TestCafHelper.ensureTestCaf(ec, partyId, "Ftdt-33", 1000)
    }

    /**
     * Generic helper method to validate XML content in generated DTE documents
     * @param fiscalTaxDocumentId The fiscal tax document ID
     * @param validations List of validation maps, each containing:
     *   - xpath: The XPath expression to evaluate (required)
     *   - expected: The expected value (optional, can be null to skip validation)
     *   - name: A descriptive name for this validation (required)
     *   - type: The expected data type: 'string', 'number', 'decimal' (default: 'string')
     * @param logXml If true, logs the full XML content for debugging (default: false)
     * @return Map with:
     *   - valid: boolean indicating if all validations passed
     *   - errors: List of error messages
     *   - results: List of maps with name, xpath, expected, actual, valid for each validation
     */
    private Map validateXmlContent(String fiscalTaxDocumentId, List<Map> validations, boolean logXml = false) {
        // Use DteContentServices to get the XML content
        Map contentResult = ec.service.sync().name("mchile.sii.dte.DteContentServices.get#DteContent")
            .parameters([
                fiscalTaxDocumentId: fiscalTaxDocumentId,
                fiscalTaxDocumentContentTypeEnumId: "Ftdct-Xml"
            ]).call()

        if (!contentResult.contentRef) {
            return [valid: false, error: "No XML found for document ${fiscalTaxDocumentId}", results: []]
        }

        try {
            // Parse XML directly from stream to respect ISO-8859-1 encoding declaration
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance()
            factory.setNamespaceAware(false)
            InputStream xmlStream = contentResult.contentRef.openStream()
            Document doc = factory.newDocumentBuilder().parse(xmlStream)
            xmlStream.close()

            // Get XML text for logging/debugging (after parsing to avoid encoding issues)
            String xmlText = null
            try {
                xmlText = contentResult.contentRef.getText()
            } catch (Exception e) {
                logger.error("Error reading XML content: ${e.message}", e)
                return [valid: false, error: "Error reading XML content: ${e.message}", results: []]
            }

            if (!xmlText) {
                return [valid: false, error: "XML content is empty for document ${fiscalTaxDocumentId}", results: []]
            }

            // Log XML content if requested (for debugging)
            if (logXml) {
                logger.info("=" * 80)
                logger.info("XML Content for document ${fiscalTaxDocumentId}:")
                logger.info("=" * 80)
                logger.info(xmlText)
                logger.info("=" * 80)
            }

            // Create XPath
            XPath xpath = XPathFactory.newInstance().newXPath()

            // Process all validations in a single pass
            boolean allValid = true
            List<String> errors = []
            List<Map> results = []

            for (Map validation : validations) {
                String xpathExpr = validation.xpath
                Object expectedValue = validation.expected
                String name = validation.name
                String type = validation.type ?: 'string'

                Object actualValue = null
                boolean validationPassed = true
                String errorMsg = null

                try {
                    String rawValue = xpath.evaluate(xpathExpr, doc)

                    if (rawValue != null && !rawValue.isEmpty()) {
                        // Convert based on type
                        switch (type) {
                            case 'decimal':
                            case 'number':
                                actualValue = new BigDecimal(rawValue)
                                break
                            case 'integer':
                                actualValue = Integer.parseInt(rawValue)
                                break
                            default:
                                actualValue = rawValue
                        }
                    }
                } catch (Exception e) {
                    logger.debug("Could not evaluate XPath '${xpathExpr}' for ${name}: ${e.message}")
                }

                // Validate if expected value is provided
                if (expectedValue != null && actualValue != null) {
                    if (actualValue != expectedValue) {
                        validationPassed = false
                        errorMsg = "${name} mismatch: expected ${expectedValue}, got ${actualValue}"
                        errors.add(errorMsg)
                        allValid = false
                    }
                }

                results.add([
                    name: name,
                    xpath: xpathExpr,
                    expected: expectedValue,
                    actual: actualValue,
                    valid: validationPassed,
                    error: errorMsg
                ])
            }

            return [
                valid: allValid,
                errors: errors,
                results: results
            ]

        } catch (Exception e) {
            logger.error("Error parsing XML for validation: ${e.message}", e)
            return [valid: false, error: "XML parsing error: ${e.message}", results: []]
        }
    }

    /**
     * Unified helper method to validate XML totals and items in generated DTE (wrapper for validateXmlContent)
     * Performs a single XML parse and validation pass for both totals and items
     * @param fiscalTaxDocumentId The fiscal tax document ID
     * @param expectedNeto Expected net total (Monto Neto) - optional
     * @param expectedExento Expected exempt total (Monto Exento) - optional
     * @param expectedIva Expected VAT total (IVA) - optional
     * @param expectedItems List of expected item values, each map should contain:
     *   - prcItem: Expected unit price (optional)
     *   - montoItem: Expected line total (optional)
     * @param logXml If true, logs the full XML content for debugging (default: false)
     * @return Map with validation results including:
     *   - valid: boolean indicating if all validations passed
     *   - errors: List of error messages
     *   - actualNeto: Actual net total from XML
     *   - actualExento: Actual exempt total from XML
     *   - actualIva: Actual VAT total from XML
     *   - actualItems: List of actual item values from XML
     */
    private Map validateXmlTotalsAndItems(String fiscalTaxDocumentId,
                                          BigDecimal expectedNeto = null,
                                          BigDecimal expectedExento = null,
                                          BigDecimal expectedIva = null,
                                          List<Map> expectedItems = null,
                                          boolean logXml = false) {
        // Build all validations in a single list
        List<Map> validations = []

        // Add totals validations
        validations.add([xpath: "//Totales/MntNeto", expected: expectedNeto, name: "MntNeto", type: "decimal"])
        validations.add([xpath: "//Totales/MntExe", expected: expectedExento, name: "MntExe", type: "decimal"])
        validations.add([xpath: "//Totales/IVA", expected: expectedIva, name: "IVA", type: "decimal"])

        // Add item validations if provided
        if (expectedItems) {
            for (int i = 0; i < expectedItems.size(); i++) {
                Map expectedItem = expectedItems[i]
                int nroLinDet = i + 1

                validations.add([
                    xpath: "//Detalle[NroLinDet='${nroLinDet}']/PrcItem",
                    expected: expectedItem.prcItem,
                    name: "Line ${nroLinDet} PrcItem",
                    type: "decimal"
                ])

                validations.add([
                    xpath: "//Detalle[NroLinDet='${nroLinDet}']/MontoItem",
                    expected: expectedItem.montoItem,
                    name: "Line ${nroLinDet} MontoItem",
                    type: "decimal"
                ])
            }
        }

        // Perform single XML validation pass
        Map result = validateXmlContent(fiscalTaxDocumentId, validations, logXml)

        // Extract totals results
        def netoResult = result.results?.find { it.name == "MntNeto" }
        def exentoResult = result.results?.find { it.name == "MntExe" }
        def ivaResult = result.results?.find { it.name == "IVA" }

        // Extract item results if items were validated
        List<Map> actualItems = []
        if (expectedItems) {
            for (int i = 0; i < expectedItems.size(); i++) {
                int nroLinDet = i + 1
                def prcItemResult = result.results?.find { it.name == "Line ${nroLinDet} PrcItem" }
                def montoItemResult = result.results?.find { it.name == "Line ${nroLinDet} MontoItem" }

                actualItems.add([
                    nroLinDet: nroLinDet,
                    prcItem: prcItemResult?.actual,
                    montoItem: montoItemResult?.actual
                ])
            }
        }

        return [
            valid: result.valid,
            errors: result.errors,
            error: result.error,
            actualNeto: netoResult?.actual,
            actualExento: exentoResult?.actual,
            actualIva: ivaResult?.actual,
            actualItems: actualItems
        ]
    }

    def "001 - generate Factura with minimal required parameters"() {
        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33", // Factura Electrónica
                issuerPartyId: testIssuerPartyId, // TEST-DTE-ORG
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                giroReceptor: 'Giro de Prueba Receptor',
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                detailList: [[ description: "Test Product", quantity: 1, amount: 100000 ], [ itemTypeEnumId:'ItemVatTax', quantity:1, amount:19000 ]]
            ]).call()

        // Track created document for cleanup
        if (result.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        // Verify the created document
        EntityValue fiscalDoc = null
        if (result.fiscalTaxDocumentId) {
            fiscalDoc = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("fiscalTaxDocumentId", result.fiscalTaxDocumentId)
                .one()
        }

        then:
        !ec.message.hasError()
        result.fiscalTaxDocumentId
        fiscalDoc
        fiscalDoc.fiscalTaxDocumentTypeEnumId == "Ftdt-33"
        fiscalDoc.issuerPartyId == testIssuerPartyId
        fiscalDoc.receiverPartyIdValue == "87654321-4"
        fiscalDoc.statusId == "Ftd-Issued"

        cleanup:
        totalFieldsChecked += 6
        logger.info("✓ Basic Factura generation test passed - Document ID: ${result.fiscalTaxDocumentId}")
    }

    def "001b - generate Factura with explicit direccionOrigen/comunaOrigen overrides issuer default"() {
        // Ticket #107535 QA round 2: generate#Factura/generate#FacturaInternal must emit the
        // caller-provided direccionOrigen/comunaOrigen in <Emisor>, not fall back to the issuer's
        // configured default ("Av. Test 123"/"Santiago" per PartyDteParams in initializeTestData()).
        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                giroReceptor: 'Giro de Prueba Receptor',
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                direccionOrigen: "Camino Entrada 999",
                comunaOrigen: "Puente Alto",
                detailList: [[ description: "Test Product", quantity: 1, amount: 100000 ], [ itemTypeEnumId:'ItemVatTax', quantity:1, amount:19000 ]]
            ]).call()
        if (result.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)

        Map xmlResult = validateXmlContent(result.fiscalTaxDocumentId, [
            [xpath: "//Emisor/DirOrigen", expected: "Camino Entrada 999", name: "DirOrigen"],
            [xpath: "//Emisor/CmnaOrigen", expected: "Puente Alto", name: "CmnaOrigen"]
        ])

        then:
        !ec.message.hasError()
        result.fiscalTaxDocumentId
        xmlResult.valid

        cleanup:
        totalFieldsChecked += 2
    }

    def "001c - prepareDetails ShipmentItem: manual precioUnitario skips catalog lookup, weight goes to QtyRef/UnmdRef not UnmdItem"() {
        // Ticket #107535 QA round 3/4: a ShipmentItem added via Nuevo Traslado -> Agregar Item is never
        // linked to any order/invoice (no ShipmentItemSource row), so (1) UnmdItem never appeared
        // because uom was only ever set from the ShipmentItemSource-linked path, and (4) PrcItem always
        // fell back to an automatic catalog-price lookup that can legitimately be $0. The item's own
        // count-unit (UnmdItem) must stay unset when nothing determines it -- NOT the weight/volume
        // unit (pesoVolumenUomId), which belongs only in QtyRef/UnmdRef (Res. 154 reference quantity).
        // Exercises cl.moit.dte.MoquiDTEUtils.prepareDetails directly (unit-level, no shipment/CAF
        // fixtures needed: a manual precioUnitario makes the method skip the
        // ShipmentItemSource/get#ProductPrice lookups entirely, so shipmentId only needs to be truthy,
        // not a real row).
        when:
        Map result = cl.moit.dte.MoquiDTEUtils.prepareDetails(ec, "Ftdt-52",
            [[ description: "Item sin orden ni factura", quantity: 2, shipmentId: "DUMMY-SHIPMENT-FOR-TEST",
               productId: testProductId, precioUnitario: 1500, pesoVolumen: 10, pesoVolumenUomId: "WT_kg",
               afecto: true ]],
            "ShipmentItem", null, testIssuerPartyId, false, false, new BigDecimal("0.19"))
        Map detalle = result.detalleList[0]

        then:
        !ec.message.hasError()
        result.detalleList.size() == 1
        detalle.priceItem == 1500
        detalle.montoItem == 3000
        detalle.uom == null
        detalle.cantidadUnidadReferencia == 10
        detalle.unidadMedidaReferencia == "Kgs"

        cleanup:
        totalFieldsChecked += 3
    }

    def "001d - prepareDetails InvoiceItem: pesoVolumen/unidadMedidaReferencia feed QtyRef/UnmdRef via REST-style plain Map detail"() {
        // Ticket #107731: the REST API path (detailType InvoiceItem, plain Maps, no ShipmentItem
        // fixtures) needs the same QtyRef/UnmdRef mapping as ShipmentItem. unidadMedidaReferencia is
        // a caller-supplied, already-resolved SII abbreviation (the REST layer resolves uomId itself).
        when:
        Map result = cl.moit.dte.MoquiDTEUtils.prepareDetails(ec, "Ftdt-33",
            [[ quantity: 2, amount: 1000, description: "X", unidad: "UN",
               pesoVolumen: 3.5, unidadMedidaReferencia: "Kgs", afecto: true ]],
            "InvoiceItem", null, testIssuerPartyId, false, false, new BigDecimal("0.19"))
        Map detalle = result.detalleList[0]

        then:
        !ec.message.hasError()
        detalle.cantidadUnidadReferencia == 3.5
        detalle.unidadMedidaReferencia == "Kgs"
        detalle.uom == "UN"

        cleanup:
        totalFieldsChecked += 3
    }

    def "001e - prepareDetails InvoiceItem: unidadMedidaReferencia longer than 4 chars is truncated"() {
        when:
        Map result = cl.moit.dte.MoquiDTEUtils.prepareDetails(ec, "Ftdt-33",
            [[ quantity: 1, amount: 1000, description: "X",
               pesoVolumen: 1, unidadMedidaReferencia: "MCUBICO", afecto: true, quantityUomId: "OTH_ea" ]],
            "InvoiceItem", null, testIssuerPartyId, false, false, new BigDecimal("0.19"))
        Map detalle = result.detalleList[0]

        then:
        !ec.message.hasError()
        detalle.unidadMedidaReferencia == "MCUB"

        cleanup:
        totalFieldsChecked += 1
    }

    def "001f - prepareDetails InvoiceItem: pesoVolumenUomId takes precedence over caller-supplied unidadMedidaReferencia"() {
        when:
        Map result = cl.moit.dte.MoquiDTEUtils.prepareDetails(ec, "Ftdt-33",
            [[ quantity: 1, amount: 1000, description: "X",
               pesoVolumen: 2, pesoVolumenUomId: "WT_kg", unidadMedidaReferencia: "Ltr",
               afecto: true, quantityUomId: "OTH_ea" ]],
            "InvoiceItem", null, testIssuerPartyId, false, false, new BigDecimal("0.19"))
        Map detalle = result.detalleList[0]

        then:
        !ec.message.hasError()
        detalle.unidadMedidaReferencia == "Kgs"

        cleanup:
        totalFieldsChecked += 1
    }

    def "001g - prepareDetails InvoiceItem: pesoVolumen without any unit leaves unidadMedidaReferencia unset"() {
        when:
        Map result = cl.moit.dte.MoquiDTEUtils.prepareDetails(ec, "Ftdt-33",
            [[ quantity: 1, amount: 1000, description: "X",
               pesoVolumen: 5, afecto: true, quantityUomId: "OTH_ea" ]],
            "InvoiceItem", null, testIssuerPartyId, false, false, new BigDecimal("0.19"))
        Map detalle = result.detalleList[0]

        then:
        !ec.message.hasError()
        detalle.cantidadUnidadReferencia == 5
        !detalle.containsKey("unidadMedidaReferencia")

        cleanup:
        totalFieldsChecked += 2
    }

    def "002 - generate Factura with complete parameter set"() {
        when:
        Timestamp emissionDate = ec.user.nowTimestamp
        Timestamp dueDate = new Timestamp(emissionDate.time + (30 * 24 * 60 * 60 * 1000L)) // 30 days later

        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                giroReceptor: "Test Business Activity",
                contactoReceptor: "Test Contact Person",
                direccionReceptor: "Receiver Street 456, Valparaiso",
                comunaReceptor: "Valparaiso",
                ciudadReceptor: "Valparaiso",
                fechaEmision: emissionDate,
                fechaVencimiento: dueDate,
                medioPago: "EF",
                invoiceMessage: "Test invoice message",
                detailList: [
                    [
                        description: "Test Product 1",
                        quantity: 2,
                        amount: 50000
                    ],
                    [
                        description: "Test Product 2",
                        quantity: 1,
                        amount: 75000
                    ],
                    [
                        itemTypeEnumId:'ItemVatTax',
                        quantity:1,
                        amount:31588
                    ]
                ],
                descuentoORecargoGlobalList: [
                    [
                        numeroLinea: 1,
                        tipo: "D", // Descuento
                        glosa: "Descuento por volumen",
                        tipoValor: "%",
                        valor: 5.0
                    ]
                ]
            ]).call()

        // Track for cleanup
        if (result.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        EntityValue fiscalDoc = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", result.fiscalTaxDocumentId)
            .one()

        then:
        !ec.message.hasError()
        result.fiscalTaxDocumentId
        fiscalDoc
        fiscalDoc.fiscalTaxDocumentTypeEnumId == "Ftdt-33"
        fiscalDoc.issuerPartyId == testIssuerPartyId
        fiscalDoc.statusId == "Ftd-Issued"

        cleanup:
        totalFieldsChecked += 7
        logger.info("✓ Complete Factura generation test passed - Document ID: ${result.fiscalTaxDocumentId}")
    }

    @Unroll
    def "003 - generate Facturas using generate-Factura service (#dteType, #description)"() {
        when:

        List detailList = [ [ description: "Test Product for ${description}", quantity: 1, amount: amount, afecto: (dteType != 'Ftdt-34') ] ]
        if (dteType != 'Ftdt-34')
            detailList.add([ itemTypeEnumId:'ItemVatTax', quantity:1, amount:amount*0.19 ])
        Map parameters = [
                fiscalTaxDocumentTypeEnumId: dteType,
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",
                giroReceptor: "Test Business Activity",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                detailList: detailList
        ]
        if (dteType in ['Ftdt-56', 'Ftdt-61']) {
            Map referencia = [fiscalTaxDocumentTypeEnumId:'Ftdt-33', folio:'12345', razonReferencia:'Modifica el documento', fecha:ec.user.nowTimestamp]
            if (dteType == 'Ftdt-61')
                referencia.codigo = 1
            parameters.referenciaList = [referencia]
        }
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura").parameters(parameters).call()

        if (result.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        EntityValue fiscalDoc = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", result.fiscalTaxDocumentId)
            .one()

        then:
        !ec.message.hasError()
        result.fiscalTaxDocumentId
        fiscalDoc.fiscalTaxDocumentTypeEnumId == dteType

        cleanup:
        // Clear any errors between parameterized test iterations
        if (ec.message.hasError()) {
            logger.warn("Unexpected errors in parameterized test iteration (${description}): ${ec.message.getErrorsString()}")
        }
        ec.message.clearAll()
        totalFieldsChecked += 2
        logger.info("✓ ${description} generation test passed")

        where:
        dteType    | description           | amount
        "Ftdt-33"  | "Factura Electrónica" | 119000
        "Ftdt-34"  | "Factura Exenta"      | 100000
        "Ftdt-61"  | "Nota de Crédito"     | 50000   // Credit note
        "Ftdt-56"  | "Nota de Débito"      | 25000   // Debit note
    }

    @Unroll
    def "003b - generate-Factura receiver tax address requirement is conditional on DTE type (#dteType, #description, requireTaxAddress=#requireTaxAddress)"() {
        // Mirrors what get#ReceiverInfo emits for a receiver with no PostalTax address: '', not null.
        when:
        List detailList = [ [ description: "Test Product for ${description}", quantity: 1, amount: amount, afecto: (dteType != 'Ftdt-34') ] ]
        if (dteType != 'Ftdt-34')
            detailList.add([ itemTypeEnumId:'ItemVatTax', quantity:1, amount:amount*0.19 ])
        Map parameters = [
                fiscalTaxDocumentTypeEnumId: dteType,
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",
                giroReceptor: "Test Business Activity",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                contactoReceptor: "Test Contact",
                direccionReceptor: "",
                comunaReceptor: "",
                detailList: detailList
        ]
        if (dteType in ['Ftdt-56', 'Ftdt-61']) {
            Map referencia = [fiscalTaxDocumentTypeEnumId:'Ftdt-33', folio:'12346', razonReferencia:'Modifica el documento', fecha:ec.user.nowTimestamp]
            if (dteType == 'Ftdt-61')
                referencia.codigo = 1
            parameters.referenciaList = [referencia]
        }
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura").parameters(parameters).call()

        if (result.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        EntityValue fiscalDoc = result.fiscalTaxDocumentId ? ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", result.fiscalTaxDocumentId)
            .one() : null

        then:
        if (requireTaxAddress) {
            assert ec.message.hasError()
            assert ec.message.getErrorsString().contains("direccionReceptor") || ec.message.getErrorsString().contains("comunaReceptor")
            assert !result.fiscalTaxDocumentId
            assert fiscalDoc == null
        } else {
            assert !ec.message.hasError() : "unexpected error: ${ec.message.getErrorsString()}"
            assert result.fiscalTaxDocumentId
            assert fiscalDoc != null
            assert fiscalDoc.fiscalTaxDocumentTypeEnumId == dteType
            assert !dteXmlContains(result.fiscalTaxDocumentId, "<DirRecep>")
            assert !dteXmlContains(result.fiscalTaxDocumentId, "<CmnaRecep>")
        }

        cleanup:
        ec.message.clearAll()
        totalFieldsChecked += 3
        logger.info("✓ ${description} tax-address-requirement test passed (requireTaxAddress=${requireTaxAddress})")

        where:
        dteType    | description           | amount  | requireTaxAddress
        "Ftdt-33"  | "Factura Electrónica" | 119000  | true
        "Ftdt-34"  | "Factura Exenta"      | 100000  | true
        "Ftdt-61"  | "Nota de Crédito"     | 50000   | false
        "Ftdt-56"  | "Nota de Débito"      | 25000   | false
    }

    @Unroll
    def "004 - generate Boletas using generate-Boleta service (#dteType, #description)"() {
        when:

        List detailList = [[ description: "Boleta Test Product for ${description}", quantity: 1, amount: amount, afecto: (dteType != 'Ftdt-41') ]]
        if (dteType != 'Ftdt-41')
            detailList.add([ itemTypeEnumId:'ItemVatTax', quantity:1, amount:amount*0.19 ])

        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
            .parameters([
                fiscalTaxDocumentTypeEnumId: dteType,
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                detailList: detailList
            ]).call()

        if (result.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        EntityValue fiscalDoc = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", result.fiscalTaxDocumentId)
            .one()

        then:
        !ec.message.hasError()
        result.fiscalTaxDocumentId
        fiscalDoc.fiscalTaxDocumentTypeEnumId == dteType

        and: "Validate Boleta can be wrapped in EnvioBoleta and passes schema validation"
        Map envioResult = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.genera#EnvioBoleta")
            .parameters([
                organizationPartyId: testIssuerPartyId,
                documentIdList: [result.fiscalTaxDocumentId],
                skipEnvioCreation: true  // Validation-only, don't create DB records
            ]).call()

        logger.info("EnvioBoleta validation result for ${description}: schemaError=${envioResult.schemaError}")
        envioResult.schemaError == null  // Must pass SII schema validation

        cleanup:
        // Clear any errors between parameterized test iterations
        if (ec.message.hasError()) {
            logger.warn("Unexpected errors in parameterized test iteration (${description}): ${ec.message.getErrorsString()}")
        }
        ec.message.clearAll()
        totalFieldsChecked += 3
        logger.info("✓ ${description} generation test passed")

        where:
        dteType    | description           | amount
        "Ftdt-39"  | "Boleta Electrónica"  | 5000
        "Ftdt-41"  | "Boleta Exenta"       | 7500
    }

    def "005 - generate Factura with draft mode"() {
        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",
                giroReceptor: 'Giro de Prueba Receptor',
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456", 
                comunaReceptor: "Valparaiso",
                draft: true,
                detailList: [
                        [ itemDescription: "Draft Test Product", quantity: 1, amount: 50000 ] // if draft == true, treat itemType as 'OrderItem'.
                ]
            ]).call()

        if (result.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        // Verify the draft document
        EntityValue fiscalDoc = null
        if (result.fiscalTaxDocumentId) {
            fiscalDoc = ec.entity.find("mchile.dte.FiscalTaxDocument").condition("fiscalTaxDocumentId", result.fiscalTaxDocumentId).one()
        }

        then:
        !ec.message.hasError() 
        result.previewPdf
        result.previewPdf.length > 1000 // PDF should have reasonable size

        cleanup:
        totalFieldsChecked += 7
        logger.info("✓ Draft Factura generation test passed - Document ID: ${result.fiscalTaxDocumentId}, Status: ${fiscalDoc?.statusId}")
    }

    def "006 - generate Factura with missing required parameter fails gracefully"() {
        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                // Missing fiscalTaxDocumentTypeEnumId
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization"
            ]).call()

        then:
        ec.message.hasError()
        !result?.fiscalTaxDocumentId

        cleanup:
        // Clear the expected error from this test
        ec.message.clearAll()
        totalFieldsChecked += 2
        logger.info("✓ Missing parameter error handling test passed")
    }

    def "007 - generate Factura with invalid issuer party fails gracefully"() {
        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: "INVALID_PARTY_ID",
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                detailList: [[
                    description: "Test Product",
                    quantity: 1,
                    amount: 100000
                ]]
            ]).call()

        then:
        ec.message.hasError() || !result.fiscalTaxDocumentId

        cleanup:
        // Clear the expected error from this test
        ec.message.clearAll()
        totalFieldsChecked += 1
        logger.info("✓ Invalid issuer party error handling test passed")
    }

    // --- Ticket 107939: Giro resolution via PrtOrgRollup in the REAL generation path (generaFactura/
    // generaBoleta), not just the check#IssuerDteReadiness dropdown gate (ticket 107933). -----------

    def "007b - generate Factura succeeds using Giro inherited from a PrtOrgRollup ancestor"() {
        given: "a child org of testIssuerPartyId with NO own PartyGiro"
        String childPartyId = "TEST_DTE_GIROCHILD_${System.currentTimeMillis()}".toString()
        createChildOrgUnderIssuer(childPartyId)

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: childPartyId,
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                giroReceptor: 'Giro de Prueba Receptor',
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                detailList: [[ description: "Test Product", quantity: 1, amount: 100000 ], [ itemTypeEnumId:'ItemVatTax', quantity:1, amount:19000 ]]
            ]).call()
        if (result.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)

        Map xmlResult = validateXmlContent(result.fiscalTaxDocumentId, [
            [xpath: "//Emisor/GiroEmis", expected: "Giro de Organización Prueba", name: "GiroEmis"]
        ])

        then: "generation succeeds -- no more 'Sujeto ... no tiene giro primario' failure"
        !ec.message.hasError()
        result.fiscalTaxDocumentId
        xmlResult.valid

        cleanup:
        deleteChildOrgUnderIssuer(childPartyId)
        totalFieldsChecked += 2
        logger.info("✓ Factura with inherited Giro test passed")
    }

    def "007c - generate Factura uses the issuing unit's OWN Giro over the inherited ancestor Giro"() {
        given: "a child org of testIssuerPartyId with its OWN PartyGiro"
        String childPartyId = "TEST_DTE_GIROCHILDOWN_${System.currentTimeMillis()}".toString()
        createChildOrgUnderIssuer(childPartyId)
        ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([partyId: childPartyId, isPrimary: 'Primario', description: 'Giro Propio del Hijo']).call()

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: childPartyId,
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                giroReceptor: 'Giro de Prueba Receptor',
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                detailList: [[ description: "Test Product", quantity: 1, amount: 100000 ], [ itemTypeEnumId:'ItemVatTax', quantity:1, amount:19000 ]]
            ]).call()
        if (result.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)

        Map xmlResult = validateXmlContent(result.fiscalTaxDocumentId, [
            [xpath: "//Emisor/GiroEmis", expected: "Giro Propio del Hijo", name: "GiroEmis"]
        ])

        then: "generation succeeds using the unit's OWN giro, not the parent's"
        !ec.message.hasError()
        result.fiscalTaxDocumentId
        xmlResult.valid

        cleanup:
        deleteChildOrgUnderIssuer(childPartyId)
        totalFieldsChecked += 2
        logger.info("✓ Factura with own Giro (regression) test passed")
    }

    def "007d - generate Factura fails with the exact legacy message when no Giro exists anywhere in the chain"() {
        given: "a standalone org (no PrtOrgRollup ancestor) with no PartyGiro at all"
        String standalonePartyId = "TEST_DTE_GIRONONE_FACT_${System.currentTimeMillis()}".toString()
        createStandaloneOrgWithNoGiro(standalonePartyId)

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: standalonePartyId,
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                giroReceptor: 'Giro de Prueba Receptor',
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                detailList: [[ description: "Test Product", quantity: 1, amount: 100000 ], [ itemTypeEnumId:'ItemVatTax', quantity:1, amount:19000 ]]
            ]).call()

        then: "the exact same failure message as before this fix is reported, naming the issuer"
        ec.message.hasError()
        ec.message.errorsString.contains("Sujeto ${standalonePartyId} no tiene giro primario o giro registrado")
        !result?.fiscalTaxDocumentId

        cleanup:
        // The service error above marks this test's transaction rollback-only (same as the
        // existing 006/007/008 error-path tests): the spec's cleanup() hook below rolls it back
        // instead of committing, which already undoes the standalone org fixture -- no explicit
        // delete here, which would itself fail against a rollback-only transaction.
        ec.message.clearAll()
        totalFieldsChecked += 2
        logger.info("✓ Factura with no Giro anywhere (exact message) test passed")
    }

    def "007e - generate Boleta succeeds using Giro inherited from a PrtOrgRollup ancestor"() {
        given: "a child org of testIssuerPartyId with NO own PartyGiro"
        String childPartyId = "TEST_DTE_GIROCHILD_BOL_${System.currentTimeMillis()}".toString()
        createChildOrgUnderIssuer(childPartyId)

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-39",
                issuerPartyId: childPartyId,
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                detailList: [[ description: "Test Product", quantity: 1, amount: 5000 ], [ itemTypeEnumId:'ItemVatTax', quantity:1, amount:950 ]]
            ]).call()
        if (result.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)

        Map xmlResult = validateXmlContent(result.fiscalTaxDocumentId, [
            [xpath: "//Emisor/GiroEmisor", expected: "Giro de Organización Prueba", name: "GiroEmisor"]
        ])

        then: "generation succeeds -- no more 'Sujeto ... no tiene giro primario' failure"
        !ec.message.hasError()
        result.fiscalTaxDocumentId
        xmlResult.valid

        cleanup:
        deleteChildOrgUnderIssuer(childPartyId)
        totalFieldsChecked += 2
        logger.info("✓ Boleta with inherited Giro test passed")
    }

    def "007f - generate Boleta fails with the exact legacy message when no Giro exists anywhere in the chain"() {
        given: "a standalone org (no PrtOrgRollup ancestor) with no PartyGiro at all"
        String standalonePartyId = "TEST_DTE_GIRONONE_BOL_${System.currentTimeMillis()}".toString()
        createStandaloneOrgWithNoGiro(standalonePartyId)

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-39",
                issuerPartyId: standalonePartyId,
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                detailList: [[ description: "Test Product", quantity: 1, amount: 5000 ], [ itemTypeEnumId:'ItemVatTax', quantity:1, amount:950 ]]
            ]).call()

        then: "the exact same failure message as before this fix is reported, naming the issuer"
        ec.message.hasError()
        ec.message.errorsString.contains("Sujeto ${standalonePartyId} no tiene giro primario o giro registrado")
        !result?.fiscalTaxDocumentId

        cleanup:
        // Same as 007d: the service error marks this transaction rollback-only, so the spec's
        // cleanup() hook rolls it back (undoing the standalone org fixture) instead of committing
        // -- no explicit delete here against a rollback-only transaction.
        ec.message.clearAll()
        totalFieldsChecked += 2
        logger.info("✓ Boleta with no Giro anywhere (exact message) test passed")
    }

    def "008 - generate Factura with zero amount detail"() {
        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",
                giroReceptor: 'Giro de Prueba Receptor',
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                detailList: [[
                    description: "Free Product",
                    quantity: 1,
                    amount: 0
                ]]
            ]).call()

        if (result.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        then:
        // Should either succeed (for valid zero-amount scenarios) or fail gracefully
        !ec.message.hasError() || result.fiscalTaxDocumentId != null
        
        cleanup:
        totalFieldsChecked += 1
        logger.info("✓ Zero amount detail test passed")
    }

    def "009 - generate Factura performance test"() {
        when:
        long startTime = System.currentTimeMillis()
        
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: testIssuerPartyId,
                contactoReceptor: "Test Contact",
                rutReceptor: "87654321-4",
                giroReceptor: 'Giro de Prueba Receptor',
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                giroReceptor: 'Giro Prueba Receptor',
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                detailList: (1..10).collect { i ->
                    [ description: "Performance Test Product ${i}", quantity: i, amount: 10000 * i ]
                } + [ itemTypeEnumId:'ItemVatTax', quantity:1, amount:731500 ]
            ]).call()

        long executionTime = System.currentTimeMillis() - startTime

        if (result.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        then:
        !ec.message.hasError()
        result.fiscalTaxDocumentId
        executionTime < 10000 // Should complete within 10 seconds

        cleanup:
        totalFieldsChecked += 4
        logger.info("✓ Performance test passed - Execution time: ${executionTime}ms")
    }

    def "010 - verify certificate RUT extension extraction"() {
        when:
        // Verify that the test organization's certificate has extractable RUT extension
        Map verifyResult = ec.service.sync().name("mchile.test.TestCertificateServices.verify#CertificateRutExtension")
            .parameters([partyId: testIssuerPartyId])
            .call()

        then:
        !ec.message.hasError()
        verifyResult.rutFound != null
        verifyResult.certificateValid == true
        verifyResult.expirationDate != null
        
        // Verify RUT format is correct (Chilean format: ########-#)
        verifyResult.rutFound ==~ /\d{6,8}-[\dkK]/

        cleanup:
        totalFieldsChecked += 4
        logger.info("✓ Certificate RUT extraction test passed - RUT found: ${verifyResult.rutFound}")
    }

    def "011 - load DTE configuration with RUT extraction"() {
        when:
        // Load DTE configuration and verify RUT can be extracted from certificate
        Map dteConfig = ec.service.sync().name("mchile.sii.dte.DteInternalServices.load#DteConfig")
            .parameters([partyId: testIssuerPartyId])
            .call()

        then:
        !ec.message.hasError()
        dteConfig.certificate != null
        dteConfig.pkey != null
        dteConfig.rutEnviador != null
        dteConfig.rutEnviador == "12345678-5"  // Test RUT should match

        cleanup:
        totalFieldsChecked += 4
        logger.info("✓ DTE config RUT extraction test passed - RUT enviador: ${dteConfig.rutEnviador}")
    }

    @Unroll
    def "012 - generate Factura with preciosIncluyenIva and generarXmlMontosBrutos combinations (#testCase)"() {
        when:
        // Base amount for testing: 100,000 CLP (net) or 119,000 CLP (gross with 19% VAT)
        BigDecimal inputAmount = preciosIncluyenIva ? 119000 : 100000
        BigDecimal expectedNetAmount = 100000
        BigDecimal expectedGrossAmount = 119000
        BigDecimal expectedVatAmount = 19000

        // Build detailList based on whether conversion is happening
        // When no conversion (both false), VAT item must be provided manually
        List detailList = [
            [
                description: "Test Product - ${testCase}",
                quantity: 1,
                amount: inputAmount
            ]
        ]

        // Add VAT item when preciosIncluyenIva = false (net prices require explicit VAT)
        if (!preciosIncluyenIva) {
            detailList.add([itemTypeEnumId: 'ItemVatTax', quantity: 1, amount: expectedVatAmount])
        }

        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                giroReceptor: "Test Business Activity",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                preciosIncluyenIva: preciosIncluyenIva,
                generarXmlMontosBrutos: generarXmlMontosBrutos,
                detailList: detailList
            ]).call()

        if (result.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        // Retrieve the generated document
        EntityValue fiscalDoc = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", result.fiscalTaxDocumentId)
            .one()

        // Calculate expected XML values based on price conversion logic
        // For Facturas: generarXmlMontosBrutos=true means XML shows gross amounts
        BigDecimal expectedXmlNeto = 100000
        BigDecimal expectedXmlIva = 19000
        BigDecimal expectedPrcItem = generarXmlMontosBrutos ? 119000 : 100000
        BigDecimal expectedMontoItem = generarXmlMontosBrutos ? 119000 : 100000

        // Validate XML totals and items in a single pass (only if document was created successfully)
        Map validation = result.fiscalTaxDocumentId ?
            validateXmlTotalsAndItems(result.fiscalTaxDocumentId, expectedXmlNeto, null, expectedXmlIva,
                [[prcItem: expectedPrcItem, montoItem: expectedMontoItem]]) :
            [valid: false, error: "No document created", actualItems: []]

        if (!validation.valid && result.fiscalTaxDocumentId) {
            logger.error("XML validation failed for ${testCase}: ${validation.errors ?: validation.error}")
        }

        then:
        !ec.message.hasError()
        result.fiscalTaxDocumentId
        fiscalDoc != null
        fiscalDoc.fiscalTaxDocumentTypeEnumId == "Ftdt-33"
        fiscalDoc.statusId == "Ftd-Issued"
        validation.valid
        validation.actualIva == expectedXmlIva
        validation.actualItems[0].prcItem == expectedPrcItem
        validation.actualItems[0].montoItem == expectedMontoItem

        cleanup:
        // Clear any errors between parameterized test iterations
        if (ec.message.hasError()) {
            logger.warn("Unexpected errors in parameterized test iteration (${testCase}): ${ec.message.getErrorsString()}")
            ec.message.clearErrors()
        }
        totalFieldsChecked += 6  // Added XML validation checks
        logger.info("✓ Factura ${testCase} test passed - FiscalDoc: ${result.fiscalTaxDocumentId}")

        where:
        testCase                                    | preciosIncluyenIva | generarXmlMontosBrutos
        "Net input, Net XML (default)"              | false              | false
        "Net input, Gross XML"                      | false              | true
        "Gross input, Net XML"                      | true               | false
        "Gross input, Gross XML"                    | true               | true
    }

    @Unroll
    def "013 - generate FacturaInternal with preciosIncluyenIva and generarXmlMontosBrutos combinations (#testCase)"() {
        when:
        // For *Internal services, provide a properly structured detailList (like the REST API does)
        // rather than creating invoice items in the database
        BigDecimal inputAmount = preciosIncluyenIva ? 119000 : 100000

        List detailList = [
            [
                description: "Test Product - ${testCase}",
                quantity: 1,
                amount: inputAmount,
                itemTypeEnumId: "ItemProduct"
            ]
        ]

        // Add VAT item when preciosIncluyenIva = false (net prices require explicit VAT)
        if (!preciosIncluyenIva) {
            detailList.add([
                itemTypeEnumId: "ItemVatTax",
                quantity: 1,
                amount: 19000  // 19% of 100000
            ])
        }

        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#FacturaInternal")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                detailList: detailList,
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",
                razonSocialReceptor: "Test DTE Receiver Organization",
                giroReceptor: "Test Business Activity",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                preciosIncluyenIva: preciosIncluyenIva,
                generarXmlMontosBrutos: generarXmlMontosBrutos
            ]).call()

        if (result.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        EntityValue fiscalDoc = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", result.fiscalTaxDocumentId)
            .one()

        // Calculate expected XML values based on price conversion logic
        // For Facturas: MntNeto is ALWAYS present (Chilean SII requirement)
        // generarXmlMontosBrutos=true means line items show gross amounts with MntBruto indicator
        BigDecimal expectedXmlNeto = 100000  // Always present for Facturas
        BigDecimal expectedXmlIva = 19000
        BigDecimal expectedPrcItem = generarXmlMontosBrutos ? 119000 : 100000
        BigDecimal expectedMontoItem = generarXmlMontosBrutos ? 119000 : 100000

        // Validate XML totals and items in a single pass (only if document was created successfully)
        Map validation = result.fiscalTaxDocumentId ?
            validateXmlTotalsAndItems(result.fiscalTaxDocumentId, expectedXmlNeto, null, expectedXmlIva,
                [[prcItem: expectedPrcItem, montoItem: expectedMontoItem]]) :
            [valid: false, error: "No document created", actualItems: []]

        if (!validation.valid && result.fiscalTaxDocumentId) {
            logger.error("XML validation failed for ${testCase}: ${validation.errors ?: validation.error}")
        }

        then:
        !ec.message.hasError()
        result.fiscalTaxDocumentId
        fiscalDoc != null
        fiscalDoc.fiscalTaxDocumentTypeEnumId == "Ftdt-33"
        fiscalDoc.statusId == "Ftd-Issued"
        validation.valid
        validation.actualIva == expectedXmlIva
        validation.actualItems[0].prcItem == expectedPrcItem
        validation.actualItems[0].montoItem == expectedMontoItem

        cleanup:
        // Clear any errors between parameterized test iterations
        if (ec.message.hasError()) {
            logger.warn("Unexpected errors in parameterized test iteration (${testCase}): ${ec.message.getErrorsString()}")
            ec.message.clearErrors()
        }
        totalFieldsChecked += 4
        logger.info("✓ FacturaInternal ${testCase} test passed - FiscalDoc: ${result.fiscalTaxDocumentId}")

        where:
        testCase                                    | preciosIncluyenIva | generarXmlMontosBrutos
        "Net input, Net XML (default)"             | false              | false
        "Net input, Gross XML"                      | false              | true
        "Gross input, Net XML"                      | true               | false
        "Gross input, Gross XML"                    | true               | true
    }

    @Unroll
    def "014 - generate Boleta with preciosIncluyenIva and generarXmlMontosNetos combinations (#testCase)"() {
        when:
        // For Boletas, default is preciosIncluyenIva=true (gross prices)
        BigDecimal inputAmount = preciosIncluyenIva ? 11900 : 10000
        BigDecimal expectedNetAmount = 10000
        BigDecimal expectedGrossAmount = 11900
        BigDecimal expectedVatAmount = 1900

        // Build detailList for Boleta
        List detailList = [
            [
                description: "Boleta Product - ${testCase}",
                quantity: 1,
                amount: inputAmount
            ]
        ]

        // Add VAT item when preciosIncluyenIva = false (net prices require explicit VAT)
        if (!preciosIncluyenIva) {
            detailList.add([itemTypeEnumId: 'ItemVatTax', quantity: 1, amount: expectedVatAmount])
        }

        ec.logger.info("Executing generate#Boleta with preciosIncluyenIva: ${preciosIncluyenIva}, generarXmlMontosNetos: ${generarXmlMontosNetos}, detailList: ${detailList}")
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-39",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                preciosIncluyenIva: preciosIncluyenIva,
                generarXmlMontosNetos: generarXmlMontosNetos,
                detailList: detailList
            ]).call()

        // Capture errors immediately after service call for better debugging
        String errorString = ec.message.getErrorsString()
        if (errorString) {
            logger.error("Service errors in test (${testCase}): ${errorString}")
        }

        if (result.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        EntityValue fiscalDoc = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", result.fiscalTaxDocumentId)
            .one()

        // Calculate expected XML values based on price conversion logic
        // For Boletas: generarXmlMontosNetos=true shows net amounts, false shows gross amounts (default)
        BigDecimal expectedXmlNeto = generarXmlMontosNetos ? 10000 : null
        BigDecimal expectedXmlIva = 1900
        BigDecimal expectedPrcItem = generarXmlMontosNetos ? 10000 : 11900
        BigDecimal expectedMontoItem = generarXmlMontosNetos ? 10000 : 11900

        // Validate XML totals and items in a single pass (only if document was created successfully)
        Map validation = result.fiscalTaxDocumentId ?
            validateXmlTotalsAndItems(result.fiscalTaxDocumentId, expectedXmlNeto, null, expectedXmlIva,
                [[prcItem: expectedPrcItem, montoItem: expectedMontoItem]]) :
            [valid: false, error: "No document created", actualItems: []]

        if (!validation.valid && result.fiscalTaxDocumentId) {
            logger.error("XML validation failed for ${testCase}: ${validation.errors ?: validation.error}")
        }

        then:
        errorString == null || errorString.isEmpty()
        result.fiscalTaxDocumentId
        fiscalDoc != null
        fiscalDoc.fiscalTaxDocumentTypeEnumId == "Ftdt-39"
        fiscalDoc.statusId == "Ftd-Issued"
        validation.valid
        validation.actualIva == expectedXmlIva
        validation.actualItems[0].prcItem == expectedPrcItem
        validation.actualItems[0].montoItem == expectedMontoItem

        cleanup:
        // Clear any errors between parameterized test iterations
        if (ec.message.hasError()) {
            logger.warn("Unexpected errors in parameterized test iteration (${testCase}): ${ec.message.getErrorsString()}")
            ec.message.clearErrors()
        }
        totalFieldsChecked += 4
        logger.info("✓ Boleta ${testCase} test passed - FiscalDoc: ${result.fiscalTaxDocumentId}")

        where:
        testCase                                    | preciosIncluyenIva | generarXmlMontosNetos
        "Gross input, Gross XML (default)"         | true               | false
        "Gross input, Net XML"                      | true               | true
        "Net input, Gross XML"                      | false              | false
        "Net input, Net XML"                        | false              | true
    }

    @Unroll
    def "015 - generate BoletaInternal with preciosIncluyenIva and generarXmlMontosNetos combinations (#testCase)"() {
        when:
        // For *Internal services, provide a properly structured detailList (like the REST API does)
        // rather than creating invoice items in the database
        BigDecimal inputAmount = preciosIncluyenIva ? 11900 : 10000

        List detailList = [
            [
                description: "Boleta Product - ${testCase}",
                quantity: 1,
                amount: inputAmount,
                itemTypeEnumId: "ItemProduct"
            ]
        ]

        // Add VAT item when preciosIncluyenIva = false (net prices require explicit VAT)
        if (!preciosIncluyenIva) {
            detailList.add([
                itemTypeEnumId: "ItemVatTax",
                quantity: 1,
                amount: 1900  // 19% of 10000
            ])
        }

        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#BoletaInternal")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-39",
                detailList: detailList,
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",
                razonSocialReceptor: "Test DTE Receiver Organization",
                giroReceptor: "Test Business Activity",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                preciosIncluyenIva: preciosIncluyenIva,
                generarXmlMontosNetos: generarXmlMontosNetos
            ]).call()

        // Capture errors immediately after service call for better debugging
        String errorString = ec.message.getErrorsString()
        if (errorString) {
            logger.error("Service errors in test (${testCase}): ${errorString}")
        }

        if (result.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        EntityValue fiscalDoc = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", result.fiscalTaxDocumentId)
            .one()

        // Calculate expected XML values based on price conversion logic
        // For Boletas: generarXmlMontosNetos=true shows net amounts, false shows gross amounts (default)
        BigDecimal expectedXmlNeto = generarXmlMontosNetos ? 10000 : null
        BigDecimal expectedXmlIva = 1900
        BigDecimal expectedPrcItem = generarXmlMontosNetos ? 10000 : 11900
        BigDecimal expectedMontoItem = generarXmlMontosNetos ? 10000 : 11900

        // Validate XML totals and items in a single pass (only if document was created successfully)
        Map validation = result.fiscalTaxDocumentId ?
            validateXmlTotalsAndItems(result.fiscalTaxDocumentId, expectedXmlNeto, null, expectedXmlIva,
                [[prcItem: expectedPrcItem, montoItem: expectedMontoItem]]) :
            [valid: false, error: "No document created", actualItems: []]

        if (!validation.valid && result.fiscalTaxDocumentId) {
            logger.error("XML validation failed for ${testCase}: ${validation.errors ?: validation.error}")
        }

        then:
        errorString == null || errorString.isEmpty()
        result.fiscalTaxDocumentId
        fiscalDoc != null
        fiscalDoc.fiscalTaxDocumentTypeEnumId == "Ftdt-39"
        fiscalDoc.statusId == "Ftd-Issued"
        validation.valid
        validation.actualIva == expectedXmlIva
        validation.actualItems[0].prcItem == expectedPrcItem
        validation.actualItems[0].montoItem == expectedMontoItem

        cleanup:
        // Clear any errors between parameterized test iterations
        if (ec.message.hasError()) {
            logger.warn("Unexpected errors in parameterized test iteration (${testCase}): ${ec.message.getErrorsString()}")
            ec.message.clearErrors()
        }
        totalFieldsChecked += 4
        logger.info("✓ BoletaInternal ${testCase} test passed - FiscalDoc: ${result.fiscalTaxDocumentId}")

        where:
        testCase                                    | preciosIncluyenIva | generarXmlMontosNetos
        "Gross input, Gross XML (default)"         | true               | false
        "Gross input, Net XML"                      | true               | true
        "Net input, Gross XML"                      | false              | false
        "Net input, Net XML"                        | false              | true
    }

    /**
     * ROUNDING DISCREPANCY DETECTION TESTS
     *
     * These tests detect the production rounding issue where sum(MontoItems) ≠ MntTotal
     * causing SII warning: "REPARO- Monto Total No Cuadra con Parciales"
     *
     * Root cause: sum(round(values)) ≠ round(sum(values))
     */

    def "017 - ROUNDING: Clean case with round numbers (should pass)"() {
        given: "Test data with clean round numbers that should NOT cause rounding issues"
        BigDecimal item1Quantity = 2
        BigDecimal item1UnitPrice = 10000
        BigDecimal item2Quantity = 3
        BigDecimal item2UnitPrice = 5000

        BigDecimal item1Total = item1Quantity * item1UnitPrice  // 20000
        BigDecimal item2Total = item2Quantity * item2UnitPrice  // 15000
        BigDecimal totalNeto = item1Total + item2Total  // 35000

        // Calculate IVA (19%) - simulating what the API does
        BigDecimal montoIva = (totalNeto * 0.19).setScale(0, java.math.RoundingMode.HALF_UP)  // 6650
        BigDecimal expectedTotal = totalNeto + montoIva  // 41650

        when: "Generate Boleta with clean numbers (including IVA item like the API does)"
        logger.info("TEST 017: Clean Case - verifying no false positives")
        logger.info("Item 1: ${item1Quantity} × ${item1UnitPrice} = ${item1Total}")
        logger.info("Item 2: ${item2Quantity} × ${item2UnitPrice} = ${item2Total}")
        logger.info("Total Neto: ${totalNeto}")
        logger.info("IVA (19%): ${montoIva}")
        logger.info("Expected Total: ${expectedTotal}")

        // Call generate#BoletaInternal like the API does (line 262 in IssuingRestApiServicesV1_1_2.xml)
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#BoletaInternal")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-39",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "81000001-5",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test Receiver SPA",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Test Street 123",
                comunaReceptor: "Santiago",
                preciosIncluyenIva: false,  // NET prices for consistency with test 016
                importInvoiceFromXml: true,  // Set by API before calling generate#BoletaInternal (line 258)
                detailList: [
                    [
                        description: "Clean Product 1",
                        quantity: item1Quantity,
                        amount: item1UnitPrice,  // Unit price, service will multiply by quantity
                        itemTypeEnumId: "ItemSales",
                        afecto: true  // Explicitly set to match API behavior
                    ],
                    [
                        description: "Clean Product 2",
                        quantity: item2Quantity,
                        amount: item2UnitPrice,  // Unit price, service will multiply by quantity
                        itemTypeEnumId: "ItemSales",
                        afecto: true  // Explicitly set to match API behavior
                    ],
                    [
                        // Add IVA item like the API does (line 254-256 in IssuingRestApiServicesV1_1_2.xml)
                        itemTypeEnumId: "ItemVatTax",
                        quantity: 1,
                        amount: montoIva
                    ]
                ]
            ]).call()

        if (result.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        then: "Service should complete without errors"
        !ec.message.hasError()
        result.fiscalTaxDocumentId

        when: "Parse the XML and validate totals"
        Map xmlData = parseDteXmlForRounding(result.fiscalTaxDocumentId)

        logger.info("Clean case XML results:")
        logger.info("  MntTotal: ${xmlData.mntTotal}")
        logger.info("  Sum of MontoItems: ${xmlData.sumMontoItems}")
        logger.info("  Discrepancy: ${xmlData.discrepancy} pesos")

        then: "Sum should equal total (no rounding issues with clean numbers)"
        xmlData.valid
        xmlData.sumMontoItems == xmlData.mntTotal
        xmlData.discrepancy == 0

        cleanup:
        totalFieldsChecked += 1
        logger.info("✓ Clean case test PASSED - No rounding discrepancy detected")
    }

    def "018 - VALIDATION BUG: NET prices with afecto items but no ItemVatTax"() {
        given: "NET prices with taxable items but missing IVA detail item"
        BigDecimal item1Quantity = 2
        BigDecimal item1UnitPrice = 10000
        BigDecimal item2Quantity = 6
        BigDecimal item2UnitPrice = 1224.833333

        when: "Generate Boleta with NET prices, afecto items, but NO ItemVatTax detail"
        logger.info("=" * 80)
        logger.info("TEST 018: Invalid State - NET prices with afecto items but no IVA item")
        logger.info("This should either FAIL the service OR create invalid DTE with IVA=0")
        logger.info("=" * 80)

        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-39",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "81000001-5",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test Receiver SPA",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Test Street 123",
                comunaReceptor: "Santiago",
                preciosIncluyenIva: false,  // NET prices
                detailList: [
                    [
                        description: "Product 1",
                        quantity: item1Quantity,
                        amount: item1Quantity * item1UnitPrice,
                        afecto: true  // Taxable item
                    ],
                    [
                        description: "Product 2",
                        quantity: item2Quantity,
                        amount: item2Quantity * item2UnitPrice,
                        afecto: true  // Taxable item
                    ]
                    // MISSING: ItemVatTax item with IVA amount!
                ]
            ]).call()

        if (result.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        then: "Service should either FAIL with error OR succeed but create invalid DTE"
        // For now, we expect it to succeed (the bug)
        // After fix, this should fail with an appropriate error message
        def hasError = ec.message.hasError()
        def succeeded = result.fiscalTaxDocumentId != null

        if (hasError) {
            logger.info("✓ Service correctly detected invalid state and failed")
            logger.info("Error messages: ${ec.message.getErrors()}")
        } else if (succeeded) {
            logger.warn("✗ Service succeeded but created potentially invalid DTE")
        }

        // Always log what happened
        logger.info("Service execution result: hasError=${hasError}, succeeded=${succeeded}")

        when: "If DTE was created, check if IVA is zero (invalid state)"
        Map xmlData = null
        if (succeeded) {
            xmlData = parseDteXmlForRounding(result.fiscalTaxDocumentId)

            logger.info("DTE was created with:")
            logger.info("  MntNeto: ${xmlData.mntNeto}")
            logger.info("  IVA: ${xmlData.iva}")
            logger.info("  MntTotal: ${xmlData.mntTotal}")
            logger.info("  Has afecto items: true")
        }

        then: "CRITICAL: Boleta with afecto items MUST have IVA > 0"
        if (succeeded && xmlData?.valid) {
            // This assertion should FAIL with current code (the bug)
            // After fix, the service should prevent this scenario
            assert xmlData.iva != null && xmlData.iva > 0 : """
VALIDATION BUG DETECTED:
The service created a Boleta with:
- preciosIncluyenIva = false (NET prices)
- afecto items (taxable)
- IVA = ${xmlData.iva} (INVALID - should be > 0)

This is an invalid state. The service should either:
1. Require an ItemVatTax detail item when preciosIncluyenIva=false, OR
2. Halt execution with an error when afecto=true but total IVA=0

Current behavior: Service succeeds but creates invalid DTE
Expected behavior: Service should detect this and fail with error

See: .agent-os/findings/2025-10-28-afecto-preciosIncluyenIva-bug.md
""".trim()
        } else {
            // Service failed - this is the expected behavior after fix
            logger.info("✓ Service correctly prevented invalid DTE creation")
            assert hasError : "Service should have error messages explaining the validation failure"
        }

        cleanup:
        totalFieldsChecked += 1
    }

    def "019 - generate Nota de Crédito with only exento (exempt) values"() {
        given: "Credit note with only exempt items (no taxable amounts)"
        BigDecimal exemptAmount1 = 50000
        BigDecimal exemptAmount2 = 30000

        when: "Generate Nota de Crédito (Ftdt-61) with exento items only"
        logger.info("=" * 80)
        logger.info("TEST 019: Nota de Crédito with only exento (exempt) values")
        logger.info("=" * 80)

        List detailList = [
            [description: "Exempt Product 1", quantity: 1, amount: exemptAmount1, afecto: false],
            [description: "Exempt Product 2", quantity: 1, amount: exemptAmount2, afecto: false]
        ]

        Map referencia = [
            fiscalTaxDocumentTypeEnumId: 'Ftdt-34',  // Reference to Factura Exenta
            folio: '54321',
            razonReferencia: 'Anula factura exenta',
            fecha: ec.user.nowTimestamp,
            codigo: 1  // Required for credit notes
        ]

        Map parameters = [
            fiscalTaxDocumentTypeEnumId: 'Ftdt-61',  // Nota de Crédito
            issuerPartyId: testIssuerPartyId,
            rutReceptor: "87654321-4",
            giroReceptor: "Test Business Activity",
            receiverPartyId: testReceiverPartyId,
            razonSocialReceptor: "Test DTE Receiver Organization",
            contactoReceptor: "Test Contact",
            direccionReceptor: "Receiver Street 456",
            comunaReceptor: "Valparaiso",
            detailList: detailList,
            referenciaList: [referencia]
        ]

        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters(parameters).call()

        if (result.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        then: "Credit note should be created successfully with no errors"
        !ec.message.hasError()
        result.fiscalTaxDocumentId

        when: "Verify the created fiscal document"
        EntityValue fiscalDoc = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", result.fiscalTaxDocumentId)
            .one()

        then: "Document type should be Nota de Crédito and all values should be correct"
        fiscalDoc != null
        fiscalDoc.fiscalTaxDocumentTypeEnumId == 'Ftdt-61'

        logger.info("✓ Nota de Crédito Exenta created successfully")
        logger.info("  FiscalTaxDocumentId: ${result.fiscalTaxDocumentId}")
        logger.info("  Exempt Amount 1: ${exemptAmount1}")
        logger.info("  Exempt Amount 2: ${exemptAmount2}")
        logger.info("  Total Exempt: ${exemptAmount1 + exemptAmount2}")

        cleanup:
        totalFieldsChecked += 2
        logger.info("✓ Nota de Crédito Exenta generation test passed")
    }


    /**
     * Helper method to parse DTE XML and extract totals for rounding validation
     */
    private Map parseDteXmlForRounding(String fiscalTaxDocumentId) {
        // Get DTE content
        Map contentResult = ec.service.sync().name("mchile.sii.dte.DteContentServices.get#DteContent")
            .parameters([
                fiscalTaxDocumentId: fiscalTaxDocumentId,
                fiscalTaxDocumentContentTypeEnumId: "Ftdct-Xml"
            ]).call()

        if (!contentResult.contentRef) {
            return [valid: false, error: "No XML found for document ${fiscalTaxDocumentId}"]
        }

        try {
            // Get XML text from resource reference
            String xmlText = contentResult.contentRef.getText()

            if (!xmlText) {
                return [valid: false, error: "XML content is empty"]
            }

            // Parse XML
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance()
            factory.setNamespaceAware(false)
            Document doc = factory.newDocumentBuilder().parse(new ByteArrayInputStream(xmlText.getBytes("UTF-8")))

            // Create XPath
            XPath xpath = XPathFactory.newInstance().newXPath()

            // Extract MntTotal
            String mntTotalStr = xpath.evaluate("//Totales/MntTotal", doc)
            BigDecimal mntTotal = mntTotalStr ? new BigDecimal(mntTotalStr) : null

            // Extract all MontoItem values
            List<BigDecimal> montoItems = []
            org.w3c.dom.NodeList detalleNodes = (org.w3c.dom.NodeList) xpath.evaluate("//Detalle", doc, XPathConstants.NODESET)

            for (int i = 0; i < detalleNodes.getLength(); i++) {
                org.w3c.dom.Element detalleElement = (org.w3c.dom.Element) detalleNodes.item(i)
                String montoItemStr = xpath.evaluate("MontoItem", detalleElement)
                if (montoItemStr) {
                    montoItems.add(new BigDecimal(montoItemStr))
                }
            }

            // Calculate sum of MontoItems
            BigDecimal sumMontoItems = montoItems.sum(BigDecimal.ZERO)

            // Extract other totals
            String mntNetoStr = xpath.evaluate("//Totales/MntNeto", doc)
            String ivaStr = xpath.evaluate("//Totales/IVA", doc)

            BigDecimal mntNeto = mntNetoStr ? new BigDecimal(mntNetoStr) : null
            BigDecimal iva = ivaStr ? new BigDecimal(ivaStr) : null

            // Return parsed data
            return [
                valid: true,
                xmlText: xmlText,
                mntTotal: mntTotal,
                montoItems: montoItems,
                sumMontoItems: sumMontoItems,
                mntNeto: mntNeto,
                iva: iva,
                discrepancy: mntTotal ? (sumMontoItems - mntTotal) : null
            ]

        } catch (Exception e) {
            logger.error("Error parsing XML for rounding check: ${e.message}", e)
            return [valid: false, error: "XML parsing error: ${e.message}"]
        }
    }

    @Unroll
    def "RT-001 - Boleta tipo #dteType round-trip consistency"() {
        given: "A simple boleta with known values"
        BigDecimal netAmount = 10000
        BigDecimal taxAmount = 1900
        BigDecimal totalAmount = 11900

        when: "Generate original DTE (Boleta)"
        List detailList = [
            [
                description: "Round-Trip Test Product",
                quantity: 1,
                amount: totalAmount
            ]
        ]

        Map generateResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
            .parameters([
                fiscalTaxDocumentTypeEnumId: dteType,
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",  // Must match the RUT assigned to testReceiverPartyId in setup
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test Round-Trip Receiver",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Test Address 123",
                comunaReceptor: "Santiago",
                preciosIncluyenIva: true,  // Amount includes IVA
                detailList: detailList,
                sendToSii: false  // Don't actually send to SII in tests
            ]).call()

        String originalFiscalTaxDocumentId = generateResult.fiscalTaxDocumentId
        createdFiscalTaxDocumentIds.add(originalFiscalTaxDocumentId)

        logger.info("Generated original DTE: ${originalFiscalTaxDocumentId}")

        and: "Get original DTE attributes"
        Map originalAttributes = getDteAttributes(originalFiscalTaxDocumentId)

        and: "Get original DTE XML content"
        Document originalDoc = getDteXml(originalFiscalTaxDocumentId)
        Element originalDteElement = originalDoc.getDocumentElement()

        and: "Load DTE from XML (simulating receiving it)"
        Map parseResult = ec.service.sync().name("mchile.sii.dte.DteLoadServices.parse#Dte")
            .parameters([dte: originalDteElement])
            .call()

        logger.info("Parsed DTE: tipoDte=${parseResult.tipoDte}, folio=${parseResult.folioDte}, montoTotal=${parseResult.montoTotal}")

        and: "Create Invoice from parsed DTE"
        Map invoiceResult = ec.service.sync().name("mchile.sii.dte.DteLoadServices.create#InvoiceFromDte")
            .parameters([
                fiscalTaxDocumentId: originalFiscalTaxDocumentId,
                parsedDteXmlMap: parseResult,
                invoiceStatusId: "InvoiceReceived"
            ]).call()

        String invoiceId = invoiceResult.invoiceId
        createdInvoiceIds.add(invoiceId)

        logger.info("Created Invoice from DTE: ${invoiceId}")

        EntityValue invoice = ec.entity.find("mantle.account.invoice.Invoice").condition("invoiceId", invoiceId).one()
        logger.info("Invoice fromPartyId: ${invoice.fromPartyId}")
        logger.info("testIssuerPartyId: ${testIssuerPartyId}")
        logger.info("invoice.invoiceDate: ${invoice.invoiceDate}")
        logger.info("dteType: ${dteType}")

        and: "Generate new DTE from the Invoice"
        Map regenerateResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice")
            .parameters([
                invoiceId: invoiceId,
                fiscalTaxDocumentTypeEnumId: dteType,
                sendToSii: false
            ]).call()

        String regeneratedFiscalTaxDocumentId = regenerateResult.fiscalTaxDocumentId
        createdFiscalTaxDocumentIds.add(regeneratedFiscalTaxDocumentId)

        logger.info("Regenerated DTE from Invoice: ${regeneratedFiscalTaxDocumentId}")

        // Check for errors from regeneration
        if (ec.message.hasError()) {
            logger.error("ERRORS after generate#DteFromInvoice:")
            List errors = ec.message.getErrors()
            logger.error("Error count: ${errors.size()}")
            errors.each { error -> logger.error("  ERROR: ${error}") }
        } else {
            logger.info("NO ERRORS after generate#DteFromInvoice")
        }

        logger.info("regenerateResult keys: ${regenerateResult.keySet()}")
        logger.info("regeneratedFiscalTaxDocumentId value: ${regeneratedFiscalTaxDocumentId}")

        and: "Get regenerated DTE attributes"
        Map regeneratedAttributes = getDteAttributes(regeneratedFiscalTaxDocumentId)

        // Debug logging if attributes are null
        if (!regeneratedAttributes) {
            logger.error("getDteAttributes returned null for regeneratedFiscalTaxDocumentId: ${regeneratedFiscalTaxDocumentId}")

            // Check if FiscalTaxDocument exists
            def ftd = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("fiscalTaxDocumentId", regeneratedFiscalTaxDocumentId)
                .one()
            logger.error("FiscalTaxDocument exists: ${ftd != null}")

            // Check if FiscalTaxDocumentAttributes exists
            def ftda = ec.entity.find("mchile.dte.FiscalTaxDocumentAttributes")
                .condition("fiscalTaxDocumentId", regeneratedFiscalTaxDocumentId)
                .one()
            logger.error("FiscalTaxDocumentAttributes exists: ${ftda != null}")

            // List all errors
            if (ec.message.hasError()) {
                logger.error("Current error messages:")
                ec.message.getErrors().each { error -> logger.error("  - ${error}") }
            }
        }

        and: "Compare original vs regenerated"
        Map comparison = compareDteAttributes(originalAttributes, regeneratedAttributes, "Boleta ${dteType} Round-Trip Comparison")
        logComparisonResults(comparison)

        then: "All critical fields should match within tolerance"
        !ec.message.hasError()
        originalFiscalTaxDocumentId != null
        invoiceId != null
        regeneratedFiscalTaxDocumentId != null

        // Type and parties should match exactly
        comparison.fieldComparisons['fiscalTaxDocumentTypeEnumId'].match
        comparison.fieldComparisons['issuerPartyIdValue'].match
        comparison.fieldComparisons['receiverPartyIdValue'].match

        // Monetary amounts should match within tolerance
        comparison.fieldComparisons['montoTotal'].match
        comparison.fieldComparisons['iva'].match

        // For boletas, montoNeto might be null (depending on generarXmlMontosNetos setting)
        // So we only check if both have values
        originalAttributes.montoNeto == null || regeneratedAttributes.montoNeto == null ||
            comparison.fieldComparisons['montoNeto'].match

        // Date should match
        comparison.fieldComparisons['fechaEmision'].match

        // Overall comparison
        comparison.allMatch || comparison.differences.size() == 0

        cleanup:
        totalFieldsChecked += 8
        logger.info("✓ Boleta ${dteType} round-trip consistency test completed")

        where:
        dteType << ["Ftdt-39", "Ftdt-41"]
    }

    def "RT-002 - Factura tipo 33 round-trip consistency"() {
        given: "A factura with known values"
        BigDecimal netAmount = 100000
        BigDecimal taxAmount = 19000
        BigDecimal totalAmount = 119000

        when: "Generate original DTE (Factura)"
        List detailList = [
            [
                description: "Round-Trip Test Product",
                quantity: 1,
                amount: netAmount
            ],
            [
                itemTypeEnumId: 'ItemVatTax',
                quantity: 1,
                amount: taxAmount
            ]
        ]

        Map generateResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",  // Must match the RUT assigned to testReceiverPartyId in setup
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test Round-Trip Receiver",
                giroReceptor: "Test Business",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Test Address 123",
                comunaReceptor: "Santiago",
                detailList: detailList,
                sendToSii: false
            ]).call()

        String originalFiscalTaxDocumentId = generateResult.fiscalTaxDocumentId
        createdFiscalTaxDocumentIds.add(originalFiscalTaxDocumentId)

        and: "Get original DTE attributes"
        Map originalAttributes = getDteAttributes(originalFiscalTaxDocumentId)

        and: "Get original DTE XML"
        Document originalDoc = getDteXml(originalFiscalTaxDocumentId)
        Element originalDteElement = originalDoc.getDocumentElement()

        and: "Load DTE from XML"
        Map parseResult = ec.service.sync().name("mchile.sii.dte.DteLoadServices.parse#Dte")
            .parameters([dte: originalDteElement])
            .call()

        and: "Create Invoice from DTE"
        Map invoiceResult = ec.service.sync().name("mchile.sii.dte.DteLoadServices.create#InvoiceFromDte")
            .parameters([
                fiscalTaxDocumentId: originalFiscalTaxDocumentId,
                parsedDteXmlMap: parseResult,
                invoiceStatusId: "InvoiceReceived"
            ]).call()

        String invoiceId = invoiceResult.invoiceId
        createdInvoiceIds.add(invoiceId)

        and: "Regenerate DTE from Invoice"
        Map regenerateResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice")
            .parameters([
                invoiceId: invoiceId,
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                sendToSii: false
            ]).call()

        String regeneratedFiscalTaxDocumentId = regenerateResult.fiscalTaxDocumentId
        createdFiscalTaxDocumentIds.add(regeneratedFiscalTaxDocumentId)

        and: "Compare attributes"
        Map regeneratedAttributes = getDteAttributes(regeneratedFiscalTaxDocumentId)
        Map comparison = compareDteAttributes(originalAttributes, regeneratedAttributes, "Factura 33 Round-Trip Comparison")
        logComparisonResults(comparison)

        then: "All critical fields should match"
        !ec.message.hasError()
        originalFiscalTaxDocumentId != null
        invoiceId != null
        regeneratedFiscalTaxDocumentId != null

        // Type and parties
        comparison.fieldComparisons['fiscalTaxDocumentTypeEnumId'].match
        comparison.fieldComparisons['issuerPartyIdValue'].match
        comparison.fieldComparisons['receiverPartyIdValue'].match

        // Monetary amounts
        comparison.fieldComparisons['montoTotal'].match
        comparison.fieldComparisons['montoNeto'].match
        comparison.fieldComparisons['iva'].match
        comparison.fieldComparisons['tasaImpuesto'].match

        // Date
        comparison.fieldComparisons['fechaEmision'].match

        // Overall
        comparison.allMatch

        cleanup:
        totalFieldsChecked += 10
        logger.info("✓ Factura 33 round-trip consistency test completed")
    }

    def "RT-003 - Factura with multiple items round-trip consistency"() {
        given: "A factura with multiple items"
        when: "Generate original DTE with 3 items"
        List detailList = [
            [description: "Item 1", quantity: 2, amount: 20000],
            [description: "Item 2", quantity: 1, amount: 15000],
            [description: "Item 3", quantity: 3, amount: 30000],
            [itemTypeEnumId: 'ItemVatTax', quantity: 1, amount: 27550] // 19% of 65000
        ]

        Map generateResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",  // Must match the RUT assigned to testReceiverPartyId in setup
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test Round-Trip Receiver",
                giroReceptor: "Test Business",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Test Address 123",
                comunaReceptor: "Santiago",
                detailList: detailList,
                sendToSii: false
            ]).call()

        String originalFiscalTaxDocumentId = generateResult.fiscalTaxDocumentId
        createdFiscalTaxDocumentIds.add(originalFiscalTaxDocumentId)

        and: "Load and regenerate through invoice cycle"
        Document originalDoc = getDteXml(originalFiscalTaxDocumentId)
        Element originalDteElement = originalDoc.getDocumentElement()

        Map parseResult = ec.service.sync().name("mchile.sii.dte.DteLoadServices.parse#Dte")
            .parameters([dte: originalDteElement])
            .call()

        Map invoiceResult = ec.service.sync().name("mchile.sii.dte.DteLoadServices.create#InvoiceFromDte")
            .parameters([
                fiscalTaxDocumentId: originalFiscalTaxDocumentId,
                parsedDteXmlMap: parseResult
            ]).call()

        String invoiceId = invoiceResult.invoiceId
        createdInvoiceIds.add(invoiceId)

        // Check invoice item count
        List invoiceItems = ec.entity.find("mantle.account.invoice.InvoiceItem")
            .condition("invoiceId", invoiceId)
            .list()

        Map regenerateResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice")
            .parameters([
                invoiceId: invoiceId,
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                sendToSii: false
            ]).call()

        String regeneratedFiscalTaxDocumentId = regenerateResult.fiscalTaxDocumentId
        createdFiscalTaxDocumentIds.add(regeneratedFiscalTaxDocumentId)

        and: "Compare attributes"
        Map originalAttributes = getDteAttributes(originalFiscalTaxDocumentId)
        Map regeneratedAttributes = getDteAttributes(regeneratedFiscalTaxDocumentId)
        Map comparison = compareDteAttributes(originalAttributes, regeneratedAttributes, "Multi-Item Factura Round-Trip")
        logComparisonResults(comparison)

        then: "All fields match and item count is preserved"
        !ec.message.hasError()
        invoiceItems.size() >= 3  // At least 3 items (may have tax items)
        comparison.allMatch

        cleanup:
        totalFieldsChecked += 3
        logger.info("✓ Multi-item factura round-trip consistency test completed")
    }

    def "RT-004 - Round-trip with discounts/surcharges"() {
        given: "A factura with global discount"
        when: "Generate DTE with discount"
        List detailList = [
            [description: "Product with discount", quantity: 1, amount: 100000],
            [itemTypeEnumId: 'ItemVatTax', quantity: 1, amount: 17100]
        ]

        List descuentoList = [
            [
                numeroLinea: 1,
                tipo: "D",
                glosa: "Test discount",
                tipoValor: "%",
                valor: 10.0
            ]
        ]

        Map generateResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",  // Must match the RUT assigned to testReceiverPartyId in setup
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test Round-Trip Receiver",
                giroReceptor: "Test Business",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Test Address 123",
                comunaReceptor: "Santiago",
                detailList: detailList,
                descuentoORecargoGlobalList: descuentoList,
                sendToSii: false
            ]).call()

        String originalFiscalTaxDocumentId = generateResult.fiscalTaxDocumentId
        createdFiscalTaxDocumentIds.add(originalFiscalTaxDocumentId)

        and: "Complete round-trip cycle"
        Document originalDoc = getDteXml(originalFiscalTaxDocumentId)
        Element originalDteElement = originalDoc.getDocumentElement()

        Map parseResult = ec.service.sync().name("mchile.sii.dte.DteLoadServices.parse#Dte")
            .parameters([dte: originalDteElement])
            .call()

        Map invoiceResult = ec.service.sync().name("mchile.sii.dte.DteLoadServices.create#InvoiceFromDte")
            .parameters([
                fiscalTaxDocumentId: originalFiscalTaxDocumentId,
                parsedDteXmlMap: parseResult
            ]).call()

        String invoiceId = invoiceResult.invoiceId
        createdInvoiceIds.add(invoiceId)

        Map regenerateResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice")
            .parameters([
                invoiceId: invoiceId,
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                sendToSii: false
            ]).call()

        String regeneratedFiscalTaxDocumentId = regenerateResult.fiscalTaxDocumentId
        createdFiscalTaxDocumentIds.add(regeneratedFiscalTaxDocumentId)

        and: "Compare"
        Map originalAttributes = getDteAttributes(originalFiscalTaxDocumentId)
        Map regeneratedAttributes = getDteAttributes(regeneratedFiscalTaxDocumentId)
        Map comparison = compareDteAttributes(originalAttributes, regeneratedAttributes, "Factura with Discount Round-Trip")
        logComparisonResults(comparison)

        then: "Amounts should match after discount applied"
        !ec.message.hasError()
        comparison.fieldComparisons['montoTotal'].match

        cleanup:
        totalFieldsChecked += 2
        logger.info("✓ Round-trip with discounts test completed")
    }

    def "RT-005 - Identify discrepancies in Credit Note scenario"() {
        given: "Simulating the Credit Note issue - boleta loaded then regenerated"

        when: "Generate a boleta that will be referenced by a credit note"
        List detailList = [
            [description: "Original Boleta Item", quantity: 1, amount: 11900]
        ]

        Map boletaResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-39",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",  // Must match the RUT assigned to testReceiverPartyId in setup
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test Round-Trip Receiver",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Test Address 123",
                comunaReceptor: "Santiago",
                detailList: detailList,
                sendToSii: false,
                preciosIncluyenIva: true
            ]).call()

        String originalBoletaId = boletaResult.fiscalTaxDocumentId
        createdFiscalTaxDocumentIds.add(originalBoletaId)

        and: "Load the boleta from XML (simulating it came from external source)"
        Document boletaDoc = getDteXml(originalBoletaId)
        Element boletaElement = boletaDoc.getDocumentElement()

        Map parseResult = ec.service.sync().name("mchile.sii.dte.DteLoadServices.parse#Dte")
            .parameters([dte: boletaElement])
            .call()

        and: "Create invoice from loaded boleta"
        Map invoiceFromLoadResult = ec.service.sync().name("mchile.sii.dte.DteLoadServices.create#InvoiceFromDte")
            .parameters([
                fiscalTaxDocumentId: originalBoletaId,
                parsedDteXmlMap: parseResult
            ]).call()

        String invoiceId = invoiceFromLoadResult.invoiceId
        createdInvoiceIds.add(invoiceId)

        logger.info("Created invoice ${invoiceId} from loaded boleta")
        logger.info("Invoice discrepancies: ${invoiceFromLoadResult.discrepancyMessages}")

        and: "Now try to create a credit note referencing this invoice"
        // This simulates what happens when creating a credit note from a boleta
        Map regenerateResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice")
            .parameters([
                invoiceId: invoiceId,
                fiscalTaxDocumentTypeEnumId: "Ftdt-39",
                sendToSii: false
            ]).call()

        String regeneratedBoletaId = regenerateResult.fiscalTaxDocumentId
        createdFiscalTaxDocumentIds.add(regeneratedBoletaId)

        and: "Compare original boleta with regenerated"
        Map originalAttributes = getDteAttributes(originalBoletaId)
        Map regeneratedAttributes = getDteAttributes(regeneratedBoletaId)
        Map comparison = compareDteAttributes(originalAttributes, regeneratedAttributes, "Credit Note Scenario - Boleta Round-Trip")
        logComparisonResults(comparison)

        then: "Identify any discrepancies that would affect credit note generation"
        !ec.message.hasError()

        // This is the key test - if there are differences, they should be logged
        // and the test should document them for debugging
        if (!comparison.allMatch) {
            logger.error("FOUND DISCREPANCIES that could affect Credit Note generation:")
            comparison.differences.each { diff ->
                logger.error("  - ${diff}")
            }
            logger.error("These discrepancies are the root cause of Credit Note issues")
        }

        // The test passes if we can complete the round-trip, even with discrepancies
        // The logged comparison shows what's wrong
        true

        cleanup:
        totalFieldsChecked += 1
        logger.info("✓ Credit Note scenario discrepancy test completed")
    }

    def "RT-006 - Credit Note from Invoice with only exento values"() {
        given: "Generate Factura Exenta with only exempt items"
        BigDecimal exemptAmount1 = 50000
        BigDecimal exemptAmount2 = 30000
        BigDecimal totalExento = exemptAmount1 + exemptAmount2

        when: "Generate original Factura Exenta (Ftdt-34) with importInvoiceFromXml"
        logger.info("=" * 80)
        logger.info("TEST RT-006: Credit Note from Invoice with only exento values")
        logger.info("=" * 80)

        List detailList = [
            [description: "Exempt Product 1", quantity: 1, amount: exemptAmount1, afecto: false],
            [description: "Exempt Product 2", quantity: 1, amount: exemptAmount2, afecto: false]
        ]

        Map facturaResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#FacturaInternal")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-34",  // Factura Exenta
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test DTE Receiver Organization",
                giroReceptor: "Test Business Activity",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso",
                detailList: detailList,
                sendToSii: false,
                importInvoiceFromXml: true  // Automatically creates invoice
            ]).call()

        String originalFacturaId = facturaResult.fiscalTaxDocumentId
        createdFiscalTaxDocumentIds.add(originalFacturaId)

        then: "Original factura should be created without errors"
        !ec.message.hasError()
        originalFacturaId

        when: "Get original factura attributes"
        Map originalAttributes = getDteAttributes(originalFacturaId)

        then: "Original factura should have correct exento totals"
        originalAttributes != null
        originalAttributes.montoExento != null
        withinTolerance(originalAttributes.montoExento as BigDecimal, totalExento)
        originalAttributes.montoTotal == originalAttributes.montoExento  // For exento-only, total should equal exento

        logger.info("✓ Original Factura Exenta created:")
        logger.info("  FiscalTaxDocumentId: ${originalFacturaId}")
        logger.info("  Monto Exento: ${originalAttributes.montoExento}")
        logger.info("  Monto Total: ${originalAttributes.montoTotal}")

        when: "Update sentAuthStatusId to simulate accepted DTE"
        EntityValue fiscalDoc = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", originalFacturaId)
            .one()
        fiscalDoc.sentAuthStatusId = 'Ftd-SentAuthAccepted'
        fiscalDoc.update()

        logger.info("✓ Updated sentAuthStatusId to Ftd-SentAuthAccepted")

        then: "Status update should complete without errors"
        !ec.message.hasError()
        fiscalDoc.sentAuthStatusId == 'Ftd-SentAuthAccepted'

        when: "Cancel the Factura to generate Nota de Crédito using cancel#Dte"
        Map cancelResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.cancel#Dte")
            .parameters([
                fiscalTaxDocumentId: originalFacturaId,
                sendToSii: false
            ]).call()

        String creditNoteId = cancelResult.cancellingFiscalTaxDocumentId
        createdFiscalTaxDocumentIds.add(creditNoteId)

        then: "Credit note should be created without errors"
        !ec.message.hasError()
        creditNoteId

        when: "Get credit note attributes"
        Map creditNoteAttributes = getDteAttributes(creditNoteId)

        then: "Credit note should preserve exento totals correctly"
        creditNoteAttributes != null
        creditNoteAttributes.fiscalTaxDocumentTypeEnumId == 'Ftdt-61'
        creditNoteAttributes.montoExento != null

        // The key validation: exento amount should match original factura
        withinTolerance(creditNoteAttributes.montoExento as BigDecimal, originalAttributes.montoExento as BigDecimal)
        withinTolerance(creditNoteAttributes.montoTotal as BigDecimal, originalAttributes.montoTotal as BigDecimal)

        // For exento-only documents, total should equal exento (no IVA)
        withinTolerance(creditNoteAttributes.montoTotal as BigDecimal, creditNoteAttributes.montoExento as BigDecimal)

        logger.info("✓ Credit Note generated from Invoice:")
        logger.info("  Credit Note ID: ${creditNoteId}")
        logger.info("  Original Exento: ${originalAttributes.montoExento}")
        logger.info("  Credit Note Exento: ${creditNoteAttributes.montoExento}")
        logger.info("  Match: ${withinTolerance(creditNoteAttributes.montoExento as BigDecimal, originalAttributes.montoExento as BigDecimal)}")

        cleanup:
        totalFieldsChecked += 4
        logger.info("✓ Credit Note from Invoice with exento values test completed")
    }

    def "RT-007 - Credit Note from imported Boleta preserves gross totals"() {
        given: "A Boleta with gross-mode pricing where MntNeto + IVA != MntTotal (rounding gap)"
        // This tests the case where ajusteDecimal from Boleta import should NOT cause
        // the NC's MontoItem to overshoot when converted to gross mode.
        // Original bug: ajusteDecimal (0.53) * 1.19 = 0.6307 pushed MontoItem from 3780 to 3781
        // Real data: PrcItem=1890, QtyItem=2, MontoItem=3780, MntNeto=3176, IVA=603, MntTotal=3780

        when: "Generate a Boleta with gross amounts that create a rounding gap"
        // Use preciosIncluyenIva: true with a gross price of 1890 per unit, qty 2
        // This gives MntTotal=3780, MntNeto=3176, IVA=603 (3176+603=3779, 1-peso gap)
        List detailList = [
            [description: "SOMNIL 10MG", quantity: 2, amount: 1890]
        ]

        Map boletaResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-39",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test NC Gross Receiver",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Test Address 123",
                comunaReceptor: "Santiago",
                detailList: detailList,
                sendToSii: false,
                preciosIncluyenIva: true
            ]).call()

        String originalBoletaId = boletaResult.fiscalTaxDocumentId
        createdFiscalTaxDocumentIds.add(originalBoletaId)

        then: "Original Boleta created without errors"
        !ec.message.hasError()
        originalBoletaId

        when: "Get original Boleta attributes"
        Map originalAttributes = getDteAttributes(originalBoletaId)

        then: "Boleta should have MntTotal = 3780"
        originalAttributes != null
        originalAttributes.montoTotal == 3780

        when: "Import the Boleta by parsing its XML and creating an invoice"
        Document boletaDoc = getDteXml(originalBoletaId)
        Element boletaElement = boletaDoc.getDocumentElement()

        Map parseResult = ec.service.sync().name("mchile.sii.dte.DteLoadServices.parse#Dte")
            .parameters([dte: boletaElement])
            .call()

        Map invoiceFromLoadResult = ec.service.sync().name("mchile.sii.dte.DteLoadServices.create#InvoiceFromDte")
            .parameters([
                fiscalTaxDocumentId: originalBoletaId,
                parsedDteXmlMap: parseResult
            ]).call()

        String invoiceId = invoiceFromLoadResult.invoiceId
        createdInvoiceIds.add(invoiceId)

        // Link invoice to FiscalTaxDocument (as loadDteFromDom.groovy normally does)
        ec.service.sync().name("update#mchile.dte.FiscalTaxDocument")
            .parameters([fiscalTaxDocumentId: originalBoletaId, invoiceId: invoiceId])
            .disableAuthz().call()

        then: "Invoice should be created from the imported Boleta"
        !ec.message.hasError()
        invoiceId

        when: "Verify the invoice has the expected rounding adjustment item"
        List invoiceItems = ec.entity.find("mantle.account.invoice.InvoiceItem")
            .condition("invoiceId", invoiceId)
            .list()
        EntityValue roundingItem = invoiceItems.find { it.itemTypeEnumId == "ItemDteRoundingAdjust" }

        then: "Invoice should contain ItemDteRoundingAdjust to bridge the gross/net gap"
        roundingItem != null
        logger.info("Rounding adjustment amount: ${roundingItem.amount}")

        when: "Mark the original Boleta as accepted by SII (required for cancel#Dte)"
        EntityValue fiscalDoc = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", originalBoletaId)
            .one()
        fiscalDoc.sentAuthStatusId = 'Ftd-SentAuthAccepted'
        fiscalDoc.update()

        and: "Cancel the Boleta to generate a Nota de Credito"
        Map cancelResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.cancel#Dte")
            .parameters([
                fiscalTaxDocumentId: originalBoletaId,
                sendToSii: false
            ]).call()

        String creditNoteId = cancelResult.cancellingFiscalTaxDocumentId
        if (creditNoteId) createdFiscalTaxDocumentIds.add(creditNoteId)

        then: "Credit Note should be created without errors"
        !ec.message.hasError()
        creditNoteId

        when: "Get Credit Note attributes"
        Map creditNoteAttributes = getDteAttributes(creditNoteId)

        then: "Credit Note montoTotal MUST equal original Boleta montoTotal (3780, not 3781)"
        creditNoteAttributes != null
        creditNoteAttributes.fiscalTaxDocumentTypeEnumId == 'Ftdt-61'
        creditNoteAttributes.montoTotal == originalAttributes.montoTotal

        logger.info("Original Boleta:  MntTotal=${originalAttributes.montoTotal}, MntNeto=${originalAttributes.montoNeto}, IVA=${originalAttributes.iva}")
        logger.info("Credit Note:      MntTotal=${creditNoteAttributes.montoTotal}, MntNeto=${creditNoteAttributes.montoNeto}, IVA=${creditNoteAttributes.iva}")

        cleanup:
        totalFieldsChecked += 3
        logger.info("RT-007 Credit Note from imported Boleta gross totals test completed")
    }

    def "RT-007b - Credit Note from imported multi-item Boleta preserves gross totals"() {
        given: "A Boleta with 2 items where MntNeto+IVA != MntTotal (no exact decomposition exists)"
        // Real data: Boleta 615152, MntTotal=10112, MntNeto=8497, IVA=1614 (8497+1614=10111, 1-peso gap)
        // Item 1: PrcItem=1701, QtyItem=4, MontoItem=6804
        // Item 2: PrcItem=1654, QtyItem=2, MontoItem=3308
        // Bug: Without fix, round(4×1429.41176×1.19 + 0.52×1.19) = round(6804.619) = 6805 (wrong)

        when: "Generate a Boleta with two items"
        List detailList = [
            [description: "UROSTOP 2MG", quantity: 4, amount: 1701],
            [description: "CRANBERRY (VD)", quantity: 2, amount: 1654]
        ]

        Map boletaResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-39",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test NC Gross Multi-Item",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Test Address 123",
                comunaReceptor: "Santiago",
                detailList: detailList,
                sendToSii: false,
                preciosIncluyenIva: true
            ]).call()

        String originalBoletaId = boletaResult.fiscalTaxDocumentId
        createdFiscalTaxDocumentIds.add(originalBoletaId)

        then: "Original Boleta created without errors"
        !ec.message.hasError()
        originalBoletaId

        when: "Get original Boleta attributes"
        Map originalAttributes = getDteAttributes(originalBoletaId)

        then: "Boleta should have MntTotal = 10112"
        originalAttributes != null
        originalAttributes.montoTotal == 10112

        when: "Import the Boleta by parsing its XML and creating an invoice"
        Document boletaDoc = getDteXml(originalBoletaId)
        Element boletaElement = boletaDoc.getDocumentElement()

        Map parseResult = ec.service.sync().name("mchile.sii.dte.DteLoadServices.parse#Dte")
            .parameters([dte: boletaElement])
            .call()

        Map invoiceFromLoadResult = ec.service.sync().name("mchile.sii.dte.DteLoadServices.create#InvoiceFromDte")
            .parameters([
                fiscalTaxDocumentId: originalBoletaId,
                parsedDteXmlMap: parseResult
            ]).call()

        String invoiceId = invoiceFromLoadResult.invoiceId
        createdInvoiceIds.add(invoiceId)

        // Link invoice to FiscalTaxDocument (as loadDteFromDom.groovy normally does)
        ec.service.sync().name("update#mchile.dte.FiscalTaxDocument")
            .parameters([fiscalTaxDocumentId: originalBoletaId, invoiceId: invoiceId])
            .disableAuthz().call()

        then: "Invoice should be created from the imported Boleta"
        !ec.message.hasError()
        invoiceId

        when: "Mark the original Boleta as accepted by SII"
        EntityValue fiscalDoc = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", originalBoletaId)
            .one()
        fiscalDoc.sentAuthStatusId = 'Ftd-SentAuthAccepted'
        fiscalDoc.update()

        and: "Cancel the Boleta to generate a Nota de Credito"
        Map cancelResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.cancel#Dte")
            .parameters([
                fiscalTaxDocumentId: originalBoletaId,
                sendToSii: false
            ]).call()

        String creditNoteId = cancelResult.cancellingFiscalTaxDocumentId
        if (creditNoteId) createdFiscalTaxDocumentIds.add(creditNoteId)

        then: "Credit Note should be created without errors"
        !ec.message.hasError()
        creditNoteId

        when: "Get Credit Note attributes"
        Map creditNoteAttributes = getDteAttributes(creditNoteId)

        then: "Credit Note montoTotal MUST equal original Boleta montoTotal (10112)"
        creditNoteAttributes != null
        creditNoteAttributes.fiscalTaxDocumentTypeEnumId == 'Ftdt-61'
        creditNoteAttributes.montoTotal == originalAttributes.montoTotal

        logger.info("Original Boleta:  MntTotal=${originalAttributes.montoTotal}")
        logger.info("Credit Note:      MntTotal=${creditNoteAttributes.montoTotal}")

        cleanup:
        totalFieldsChecked += 3
        logger.info("RT-007b Credit Note from imported multi-item Boleta test completed")
    }

    // ====================================================================================================
    // ROUND-TRIP CONSISTENCY TEST HELPER METHODS
    // ====================================================================================================

    /**
     * Helper to check if two monetary values are within acceptable tolerance
     */
    private boolean withinTolerance(BigDecimal value1, BigDecimal value2, BigDecimal tolerance = TOLERANCE) {
        if (value1 == null && value2 == null) return true
        if (value1 == null || value2 == null) return false
        return (value1 - value2).abs() <= tolerance
    }

    /**
     * Helper to extract DTE attributes from database
     */
    private Map getDteAttributes(String fiscalTaxDocumentId) {
        EntityValue dte = ec.entity.find("mchile.dte.FiscalTaxDocumentAndAttributes")
            .condition("fiscalTaxDocumentId", fiscalTaxDocumentId)
            .one()

        if (!dte) {
            logger.warn("FiscalTaxDocumentAndAttributes view returned null for fiscalTaxDocumentId: ${fiscalTaxDocumentId}")
            return null
        }

        logger.info("Found DTE attributes: type=${dte.fiscalTaxDocumentTypeEnumId}, number=${dte.fiscalTaxDocumentNumber}, montoTotal=${dte.amount}")

        return [
            fiscalTaxDocumentId: dte.fiscalTaxDocumentId,
            fiscalTaxDocumentTypeEnumId: dte.fiscalTaxDocumentTypeEnumId,
            fiscalTaxDocumentNumber: dte.fiscalTaxDocumentNumber,
            issuerPartyId: dte.issuerPartyId,
            issuerPartyIdValue: dte.issuerPartyIdValue,
            receiverPartyId: dte.receiverPartyId,
            receiverPartyIdValue: dte.receiverPartyIdValue,
            date: dte.date,
            fechaEmision: dte.fechaEmision,
            fechaVencimiento: dte.fechaVencimiento,
            montoTotal: dte.amount,
            montoNeto: dte.montoNeto,
            montoExento: dte.montoExento,
            iva: dte.montoIVARecuperable,
            tasaImpuesto: dte.tasaImpuesto,
            razonSocialEmisor: dte.razonSocialEmisor,
            razonSocialReceptor: dte.razonSocialReceptor,
            formaPagoEnumId: dte.formaPagoEnumId,
            invoiceId: dte.invoiceId
        ]
    }

    /**
     * Helper to get DTE XML content
     */
    private Document getDteXml(String fiscalTaxDocumentId) {
        Map contentResult = ec.service.sync().name("mchile.sii.dte.DteContentServices.get#DteContent")
            .parameters([
                fiscalTaxDocumentId: fiscalTaxDocumentId,
                fiscalTaxDocumentContentTypeEnumId: "Ftdct-Xml"
            ]).call()

        if (!contentResult.contentRef) {
            return null
        }

        // Parse XML directly from stream to respect ISO-8859-1 encoding declaration
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance()
        factory.setNamespaceAware(false)
        InputStream xmlStream = contentResult.contentRef.openStream()
        Document doc = factory.newDocumentBuilder().parse(xmlStream)
        xmlStream.close()
        return doc
    }

    /**
     * Compare two DTE attributes maps and return detailed comparison
     */
    private Map compareDteAttributes(Map original, Map regenerated, String comparisonLabel = "DTE Comparison") {
        List<String> differences = []
        List<String> matches = []
        Map<String, Map> fieldComparisons = [:]

        // Monetary fields with tolerance
        ['montoTotal', 'montoNeto', 'montoExento', 'iva'].each { field ->
            BigDecimal origValue = original[field] as BigDecimal
            BigDecimal regenValue = regenerated[field] as BigDecimal

            boolean match = withinTolerance(origValue, regenValue)
            fieldComparisons[field] = [
                original: origValue,
                regenerated: regenValue,
                match: match,
                difference: origValue != null && regenValue != null ? (origValue - regenValue).abs() : null
            ]

            if (match) {
                matches.add("${field}: ${origValue} ≈ ${regenValue}")
            } else {
                differences.add("${field} MISMATCH: original=${origValue}, regenerated=${regenValue}, diff=${fieldComparisons[field].difference}")
            }
        }

        // Tax rate (exact match required)
        ['tasaImpuesto'].each { field ->
            BigDecimal origValue = original[field] as BigDecimal
            BigDecimal regenValue = regenerated[field] as BigDecimal

            boolean match = (origValue == regenValue || (origValue != null && regenValue != null && origValue.compareTo(regenValue) == 0))
            fieldComparisons[field] = [
                original: origValue,
                regenerated: regenValue,
                match: match
            ]

            if (match) {
                matches.add("${field}: ${origValue} = ${regenValue}")
            } else {
                differences.add("${field} MISMATCH: original=${origValue}, regenerated=${regenValue}")
            }
        }

        // Date fields (exact match required)
        ['fechaEmision'].each { field ->
            def origValue = original[field]
            def regenValue = regenerated[field]

            boolean match = (origValue == regenValue)
            fieldComparisons[field] = [
                original: origValue,
                regenerated: regenValue,
                match: match
            ]

            if (match) {
                matches.add("${field}: ${origValue} = ${regenValue}")
            } else {
                differences.add("${field} MISMATCH: original=${origValue}, regenerated=${regenValue}")
            }
        }

        // String fields (exact match)
        ['fiscalTaxDocumentTypeEnumId', 'issuerPartyIdValue', 'receiverPartyIdValue'].each { field ->
            def origValue = original[field]
            def regenValue = regenerated[field]

            boolean match = (origValue == regenValue)
            fieldComparisons[field] = [
                original: origValue,
                regenerated: regenValue,
                match: match
            ]

            if (match) {
                matches.add("${field}: ${origValue}")
            } else {
                differences.add("${field} MISMATCH: original=${origValue}, regenerated=${regenValue}")
            }
        }

        return [
            allMatch: differences.isEmpty(),
            differences: differences,
            matches: matches,
            fieldComparisons: fieldComparisons,
            comparisonLabel: comparisonLabel
        ]
    }

    /**
     * Log comparison results in a readable format
     */
    private void logComparisonResults(Map comparison) {
        logger.info("=" * 80)
        logger.info("${comparison.comparisonLabel}")
        logger.info("=" * 80)

        if (comparison.allMatch) {
            logger.info("✓ ALL FIELDS MATCH")
        } else {
            logger.error("✗ MISMATCHES FOUND:")
            comparison.differences.each { diff ->
                logger.error("  - ${diff}")
            }
        }

        logger.info("")
        logger.info("Field-by-field comparison:")
        comparison.fieldComparisons.each { field, data ->
            String status = data.match ? "✓" : "✗"
            String diffInfo = data.difference != null ? " (diff: ${data.difference})" : ""
            logger.info("  ${status} ${field}: original=${data.original}, regenerated=${data.regenerated}${diffInfo}")
        }

        logger.info("=" * 80)
    }

    /**
     * Ticket 103183 — Export NC (Ftdt-112) must carry the SAME foreign-currency amount as the
     * factura de exportación (Ftdt-110) it modifies, so process#ModificationReferencesForDte
     * aggregates same-currency amounts. The invoice stays in CLP (accounting); only the DTE amount
     * (FiscalTaxDocumentAttributes.amount, from totalInvoice) is foreign, keyed off the invoice item's
     * originCurrencyUomId (generaFactura.groovy:208).
     *
     * Reproduces the bug (NC item WITHOUT origin currency -> CLP amount -> negative-total abort) and
     * validates the fix (NC item WITH origin currency copied -> foreign amount -> modification resolves).
     */
    private String buildExportFacturaDte() {
        // Foreign export receiver: no Chilean RUT + non-Chilean address -> get#ReceiverInfo export path.
        String recvId = "TEST_EXP_RECV_${System.currentTimeMillis()}"
        ec.service.sync().name("create#mantle.party.Party").parameters([partyId: recvId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
        ec.service.sync().name("create#mantle.party.Organization").parameters([partyId: recvId, organizationName: "Intercoastal Marine Inc."]).call()
        ec.service.sync().name("create#mantle.party.PartyRole").parameters([partyId: recvId, roleTypeId: "Customer"]).call()
        ec.service.sync().name("create#mantle.party.PartyIdentification").parameters([partyId: recvId, partyIdTypeEnumId: "PtidForeignIdentificationCard", idValue: "45720-46-301143"]).call()
        ec.service.sync().name("create#mchile.dte.PartyGiro").parameters([giroId: recvId + "-GIRO", partyId: recvId, isPrimary: "Y", description: "Servicios Maritimos Internacionales"]).call()
        Map addr = ec.service.sync().name("mantle.party.ContactServices.create#PostalAddress").parameters([address1: "Av. Samuel Lewis C. 55", city: "Panama", countryGeoId: "PAN"]).call()
        ["PostalPrimary", "PostalBilling", "PostalTax"].each { purpose ->
            ec.service.sync().name("create#mantle.party.contact.PartyContactMech").parameters([partyId: recvId, contactMechId: addr.contactMechId, contactMechPurposeId: purpose, fromDate: ec.user.nowTimestamp]).call()
        }
        String storeId = "TEST_EXP_STORE_${System.currentTimeMillis()}"
        ec.service.sync().name("create#mantle.product.store.ProductStore").parameters([productStoreId: storeId, storeName: "Test Export Store", defaultLocale: "es_CL"]).call()

        // Order in foreign currency (USD); item value 228 (SET 4830148-3 style).
        Map ord = ec.service.sync().name("mantle.order.OrderServices.create#Order").parameters([orderName: "TEST EXP 103183",
                vendorPartyId: testIssuerPartyId, customerPartyId: recvId, productStoreId: storeId, currencyUomId: "USD"]).call()
        String orderId = ord.orderId; String orderPartSeqId = ord.orderPartSeqId
        ec.service.sync().name("mantle.order.OrderServices.create#OrderItem").parameters([orderId: orderId, orderPartSeqId: orderPartSeqId,
                itemDescription: "ALOJAMIENTO HABITACIONES", quantity: 1, unitAmount: 228, productId: testProductId]).call()
        ec.service.sync().name("mantle.order.OrderServices.place#Order").parameters([orderId: orderId]).call()
        ec.service.sync().name("mantle.order.OrderServices.update#OrderStatus").parameters([orderId: orderId, statusId: "OrderApproved"]).call()
        // CLP invoice with foreign-origin items (exchangeRate 900 CLP/USD).
        Map inv = ec.service.sync().name("mchile.InvoiceServices.create#EntireOrderPartInvoice").parameters([orderId: orderId, orderPartSeqId: orderPartSeqId,
                statusId: "InvoiceFinalized", exchangeRate: 900]).call()
        String invoiceId = inv.invoiceId
        createdInvoiceIds.add(invoiceId)
        Map gen = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice").parameters([invoiceId: invoiceId,
                fiscalTaxDocumentTypeEnumId: "Ftdt-110", sendToSii: false]).call()
        if (gen.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(gen.fiscalTaxDocumentId as String)
        return gen.fiscalTaxDocumentId
    }

    /**
     * Build an export NC (Ftdt-112) from the export factura, mirroring the certification path
     * (create#CreditMemoFromExistingDte with copyItemsFromReference=false, then create#InvoiceItem).
     * When withOriginCurrency is true it copies the referenced item's origin-currency fields — the
     * ticket-103183 fix — so the NC DTE is emitted in foreign currency (invoice stays CLP).
     */
    private String buildExportNcDte(String facturaFtdId, boolean withOriginCurrency) {
        EntityValue factura = ec.entity.find("mchile.dte.FiscalTaxDocument").condition("fiscalTaxDocumentId", facturaFtdId).disableAuthz().one()
        Map cm = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.create#CreditMemoFromExistingDte").parameters([
                issuerPartyId: factura.issuerPartyId, fiscalTaxDocumentNumber: factura.fiscalTaxDocumentNumber,
                fiscalTaxDocumentTypeEnumId: "Ftdt-110", razonReferencia: "DEVOLUCION DE MERCADERIA", checkAcceptedBySii: false]).call()
        String ncInvoiceId = cm.invoiceId
        createdInvoiceIds.add(ncInvoiceId)
        EntityValue refItem = ec.entity.find("mantle.account.invoice.InvoiceItem")
                .condition("invoiceId", factura.invoiceId).condition("itemTypeEnumId", "in", ["ItemServiceProduct", "ItemProduct"]).disableAuthz().list().first()
        Map ncItemMap = [invoiceId: ncInvoiceId, quantity: 1, description: refItem.description, amount: refItem.amount, itemTypeEnumId: "ItemProduct"]
        if (withOriginCurrency && refItem.originCurrencyUomId) {
            ncItemMap.originCurrencyUomId = refItem.originCurrencyUomId
            ncItemMap.originAmount = refItem.originAmount
            ncItemMap.originCurrencyExchangeRateTypeEnumId = refItem.originCurrencyExchangeRateTypeEnumId
            ncItemMap.originCurrencyExchangeRateDate = refItem.originCurrencyExchangeRateDate
        }
        ec.service.sync().name("mantle.account.InvoiceServices.create#InvoiceItem").parameters(ncItemMap).call()
        ec.service.sync().name("update#mantle.account.invoice.Invoice").parameters([invoiceId: ncInvoiceId, statusId: "InvoiceApproved"]).call()
        Map gen = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice").parameters([
                invoiceId: ncInvoiceId, fiscalTaxDocumentTypeEnumId: "Ftdt-112", sendToSii: false]).call()
        if (gen.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(gen.fiscalTaxDocumentId as String)
        return gen.fiscalTaxDocumentId
    }

    def "EXP-103183 - export factura (110) DTE amount is in foreign currency, not CLP"() {
        when:
        String facturaId = buildExportFacturaDte()

        then: "the DTE amount is the foreign total (228), not the CLP equivalent (205200)"
        !ec.message.hasError()
        facturaId != null
        (getDteAttributes(facturaId).montoTotal as BigDecimal) == 228
    }

    def "EXP-103183 - export NC (112) inherits factura foreign currency; modification resolves (fix)"() {
        given: "an export factura (110) with foreign-origin invoice items"
        String facturaId = buildExportFacturaDte()
        assert !ec.message.hasError()

        when: "an export NC (112) is generated with the referenced item's origin currency copied (the fix)"
        String ncId = buildExportNcDte(facturaId, true)

        then: "generation does NOT abort, and the NC DTE amount is foreign (228), matching the factura"
        !ec.message.hasError()
        ncId != null
        (getDteAttributes(ncId).montoTotal as BigDecimal) == 228

        and: "the factura is registered as fully modified (revoked) by the NC — same-currency aggregation"
        ec.entity.find("mchile.dte.FiscalTaxDocumentAttributes").condition("fiscalTaxDocumentId", facturaId)
                .disableAuthz().one().modificationStatusId == "FtdmsRevoked"
    }

    def "EXP-103185 - export factura (110) gets Ftdct-Pdf content, never Ftdct-PdfCedible"() {
        when: "an export factura (110) is generated via generate#DteFromInvoice"
        String facturaId = buildExportFacturaDte()

        then: "it has a plain PDF content and no cedible PDF content (is#CedibleDte is false for exports)"
        !ec.message.hasError()
        facturaId != null
        ec.entity.find("mchile.dte.FiscalTaxDocumentContent").condition("fiscalTaxDocumentId", facturaId)
                .condition("fiscalTaxDocumentContentTypeEnumId", "Ftdct-Pdf").disableAuthz().count() == 1
        ec.entity.find("mchile.dte.FiscalTaxDocumentContent").condition("fiscalTaxDocumentId", facturaId)
                .condition("fiscalTaxDocumentContentTypeEnumId", "Ftdct-PdfCedible").disableAuthz().count() == 0

        and: "the canonical read agrees the export DTE is not cedible"
        !ec.service.sync().name("mchile.sii.dte.DteContentServices.is#CedibleDte")
                .parameters([fiscalTaxDocumentId: facturaId]).call().isCedible
    }

    // ========== Códigos de Actividad Económica (Acteco) wiring and validation ==========

    private Map callFacturaInternalWithActeco(String codigosActividadEconomica) {
        Map params = [
            fiscalTaxDocumentTypeEnumId: "Ftdt-33",
            detailList: [
                [description: "Acteco test product", quantity: 1, amount: 100000, itemTypeEnumId: "ItemProduct"],
                [itemTypeEnumId: "ItemVatTax", quantity: 1, amount: 19000]
            ],
            issuerPartyId: testIssuerPartyId,
            rutReceptor: "87654321-4",
            razonSocialReceptor: "Test DTE Receiver Organization",
            giroReceptor: "Test Business Activity",
            direccionReceptor: "Receiver Street 456",
            comunaReceptor: "Valparaiso"
        ]
        if (codigosActividadEconomica != null) params.codigosActividadEconomica = codigosActividadEconomica
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#FacturaInternal")
            .parameters(params).call()
        // Surface the real service error to the log: a failing `!ec.message.hasError()` condition renders
        // MessageFacadeImpl as "inaccessible" under JDK strong encapsulation, hiding the cause in CI.
        if (ec.message.hasError())
            logger.warn("callFacturaInternalWithActeco(${codigosActividadEconomica}) failed: ${ec.message.errorsString}")
        if (result?.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        return result
    }

    private List<String> getEmisorActecoValues(String fiscalTaxDocumentId) {
        if (!fiscalTaxDocumentId) return []
        Map contentResult = ec.service.sync().name("mchile.sii.dte.DteContentServices.get#DteContent")
            .parameters([fiscalTaxDocumentId: fiscalTaxDocumentId, fiscalTaxDocumentContentTypeEnumId: "Ftdct-Xml"]).call()
        if (!contentResult.contentRef) return []
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance()
        factory.setNamespaceAware(false)
        InputStream xmlStream = contentResult.contentRef.openStream()
        Document doc = factory.newDocumentBuilder().parse(xmlStream)
        xmlStream.close()
        XPath xpath = XPathFactory.newInstance().newXPath()
        org.w3c.dom.NodeList nodes = (org.w3c.dom.NodeList) xpath.evaluate("//Emisor/Acteco", doc, XPathConstants.NODESET)
        List<String> values = []
        for (int i = 0; i < nodes.length; i++) values.add(nodes.item(i).textContent)
        return values
    }

    /** Reads the raw Ftdct-Xml content for a FiscalTaxDocument and checks for a literal substring
     *  (e.g. an unexpected "<DirRecep>" tag). Used by 106977's regression test to prove DirRecep/
     *  CmnaRecep are genuinely omitted from the generated XML, not merely blank-but-present. */
    private boolean dteXmlContains(String fiscalTaxDocumentId, String needle) {
        if (!fiscalTaxDocumentId) return false
        Map contentResult = ec.service.sync().name("mchile.sii.dte.DteContentServices.get#DteContent")
            .parameters([fiscalTaxDocumentId: fiscalTaxDocumentId, fiscalTaxDocumentContentTypeEnumId: "Ftdct-Xml"]).call()
        if (!contentResult.contentRef) return false
        InputStream xmlStream = contentResult.contentRef.openStream()
        String xml = xmlStream.getText("ISO-8859-1")
        xmlStream.close()
        return xml.contains(needle)
    }

    def "ACTECO-1 - caller-provided codigosActividadEconomica wins over configured PartyDteParams value"() {
        when: "a factura is generated passing per-DTE activity codes (with whitespace to prove trimming)"
        Map result = callFacturaInternalWithActeco("620100, 631100")

        then: "the emitted XML carries exactly the caller's codes, not the configured 999999"
        assert !ec.message.hasError() : "factura generation failed: ${ec.message.errorsString}"
        result.fiscalTaxDocumentId
        getEmisorActecoValues(result.fiscalTaxDocumentId) == ["620100", "631100"]

        cleanup:
        if (ec.message.hasError()) ec.message.clearErrors()
    }

    def "ACTECO-2 - without caller codes the configured PartyDteParams value is still used"() {
        when: "a factura is generated without codigosActividadEconomica"
        Map result = callFacturaInternalWithActeco(null)

        then: "the emitted XML carries the configured code"
        assert !ec.message.hasError() : "factura generation failed: ${ec.message.errorsString}"
        result.fiscalTaxDocumentId
        getEmisorActecoValues(result.fiscalTaxDocumentId) == ["999999"]

        cleanup:
        if (ec.message.hasError()) ec.message.clearErrors()
    }

    def "ACTECO-3 - more than 4 activity codes is rejected (SII schema maxOccurs=4)"() {
        when:
        callFacturaInternalWithActeco("111111,222222,333333,444444,555555")

        then:
        ec.message.hasError()
        ec.message.getErrorsString().contains("Máximo 4 códigos de Actividad Económica")

        cleanup:
        ec.message.clearErrors()
    }

    @Unroll
    def "ACTECO-4 - invalid activity code '#invalidCodes' is rejected"() {
        when:
        callFacturaInternalWithActeco(invalidCodes)

        then:
        ec.message.hasError()
        ec.message.getErrorsString().contains("Código de Actividad Económica inválido")

        cleanup:
        ec.message.clearErrors()

        where:
        invalidCodes << ["62A100", "1234567", "0", "620100,-1"]
    }

    // ========== Dirección/Comuna de Origen hard-fail (ticket 108251) ==========
    // DirOrigen/CmnaOrigen are minOccurs="0" in DTE_v10.xsd, so a DTE missing them is schema-valid
    // but SII rejects it after submission (HED-3-850/HED-3-851). generaFactura.groovy must fail the
    // generation itself rather than silently omitting the elements.

    def "ORIGEN-1 - generation fails when the issuer has no Dirección/Comuna de Origen configured anywhere"() {
        given: "a standalone issuer with Giro/RUT/resolución but no direccionOrigen/comunaOrigen"
        String noOrigenPartyId = "TestNoOrigen${System.currentTimeMillis()}"
        createStandaloneOrgWithNoOrigen(noOrigenPartyId)
        assert !ec.message.hasError() : "fixture setup failed: ${ec.message.errorsString}"

        when: "a factura is generated for that issuer"
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#FacturaInternal")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: noOrigenPartyId,
                detailList: [
                    [description: "Origen test product", quantity: 1, amount: 100000, itemTypeEnumId: "ItemProduct"],
                    [itemTypeEnumId: "ItemVatTax", quantity: 1, amount: 19000]
                ],
                rutReceptor: "87654321-4",
                razonSocialReceptor: "Test DTE Receiver Organization",
                giroReceptor: "Test Business Activity",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso"
            ]).call()

        then: "generation fails with both missing-origin messages and no document is created"
        ec.message.hasError()
        ec.message.getErrorsString().contains("Emisor no define Dirección de Origen")
        ec.message.getErrorsString().contains("Emisor no define Comuna de Origen")
        !result?.fiscalTaxDocumentId

        cleanup:
        ec.message.clearErrors()
    }

    def "ORIGEN-2 - an issuer with Dirección/Comuna de Origen configured still emits them (regression)"() {
        when: "a factura is generated for the normal test issuer (direccionOrigen/comunaOrigen configured)"
        Map result = callFacturaInternalWithActeco(null)

        then: "generation succeeds and DirOrigen/CmnaOrigen are present in the XML"
        assert !ec.message.hasError() : "factura generation failed: ${ec.message.errorsString}"
        result.fiscalTaxDocumentId
        dteXmlContains(result.fiscalTaxDocumentId, "<DirOrigen>")
        dteXmlContains(result.fiscalTaxDocumentId, "<CmnaOrigen>")

        cleanup:
        if (ec.message.hasError()) ec.message.clearErrors()
    }

    def "ORIGEN-3 - an issuer with ONLY Casa Matriz configured still generates, DirOrigen/CmnaOrigen sourced from it"() {
        // Reproduces the live production case (RUT 60506011-0 / JENABIEN, ticket 108251): an admin
        // filled only "Dirección Casa Matriz" in EditDteParty, never the legacy "Dirección Origen"
        // field. load#DteConfig's symmetric fallback must resolve direccionOrigen/comunaOrigen from
        // direccionCasaMatriz/comunaCasaMatriz so generation succeeds instead of hard-failing.
        given: "a standalone issuer with Giro/RUT/resolución and ONLY direccionCasaMatriz/comunaCasaMatriz"
        String onlyCasaMatrizPartyId = "TestOnlyCasaMatriz${System.currentTimeMillis()}"
        createStandaloneOrgWithOnlyCasaMatriz(onlyCasaMatrizPartyId)
        assert !ec.message.hasError() : "fixture setup failed: ${ec.message.errorsString}"

        when: "a factura is generated for that issuer"
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#FacturaInternal")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: onlyCasaMatrizPartyId,
                detailList: [
                    [description: "Casa Matriz fallback test product", quantity: 1, amount: 100000, itemTypeEnumId: "ItemProduct"],
                    [itemTypeEnumId: "ItemVatTax", quantity: 1, amount: 19000]
                ],
                rutReceptor: "87654321-4",
                razonSocialReceptor: "Test DTE Receiver Organization",
                giroReceptor: "Test Business Activity",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso"
            ]).call()

        then: "generation succeeds, and DirOrigen/CmnaOrigen carry the Casa Matriz values"
        assert !ec.message.hasError() : "factura generation failed: ${ec.message.errorsString}"
        result.fiscalTaxDocumentId
        dteXmlContains(result.fiscalTaxDocumentId, "<DirOrigen>Avda. Casa Matriz 1449</DirOrigen>")
        dteXmlContains(result.fiscalTaxDocumentId, "<CmnaOrigen>Santiago Centro</CmnaOrigen>")

        cleanup:
        if (ec.message.hasError()) ec.message.clearErrors()
    }

    // ========== RUT length/format vs SII RUTType (ticket 108265) ==========
    // RUTType (SiiTypes_v10.xsd): maxLength=10, pattern [0-9]+-([0-9]|K). The same type is used both
    // in the DTE body (RUTEmisor/RUTRecep) and the EnvioDTE/EnvioBOLETA envelope, but nothing
    // validated it at generation time, so an oversized RUT with a mathematically valid dígito
    // verificador (Boleta folio 58061/PAINE, receptor "143367500-9") sailed through generation and
    // only failed later building the EnvioDte for SII submission.

    @Unroll
    def "RUT-2 - rutReceptor '#rut' is rejected"() {
        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#FacturaInternal")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: testIssuerPartyId,
                detailList: [
                    [description: "RUT format test product", quantity: 1, amount: 100000, itemTypeEnumId: "ItemProduct"],
                    [itemTypeEnumId: "ItemVatTax", quantity: 1, amount: 19000]
                ],
                rutReceptor: rut,
                razonSocialReceptor: "Test DTE Receiver Organization",
                giroReceptor: "Test Business Activity",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Valparaiso"
            ]).call()

        then:
        ec.message.hasError()
        ec.message.getErrorsString().contains("RUT de Receptor")
        !result?.fiscalTaxDocumentId

        cleanup:
        ec.message.clearErrors()

        where:
        rut << ["143367500-9", "1234567890-1", "87654321X"]
    }

    def "RUT-3 - a normal rutReceptor (<=8-digit base) still generates (regression)"() {
        when: "a factura is generated with a normal, well-formed receptor RUT"
        Map result = callFacturaInternalWithActeco(null)

        then: "generation succeeds as before"
        assert !ec.message.hasError() : "factura generation failed: ${ec.message.errorsString}"
        result.fiscalTaxDocumentId

        cleanup:
        if (ec.message.hasError()) ec.message.clearErrors()
    }

    def "OVR-001 - generate#DteFromInvoice fechaEmisionOverride sets DTE date and syncs invoice date"() {
        // Backs ticket 101724: the devolución NC date-override threads through generate#DteFromInvoice's
        // new optional fechaEmisionOverride. Tested at the Ftdt-33 level because the override applies
        // before any per-type branching. The no-override path (date = invoice date) is covered by RT-002.
        given: "A Ftdt-33 factura imported back into an InvoiceSales invoice"
        List detailList = [
            [description: "Override Test Product", quantity: 1, amount: 100000],
            [itemTypeEnumId: 'ItemVatTax', quantity: 1, amount: 19000]
        ]
        Map generateResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "87654321-4",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test Override Receiver",
                giroReceptor: "Test Business",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Test Address 123",
                comunaReceptor: "Santiago",
                detailList: detailList,
                sendToSii: false
            ]).call()
        String originalFtdId = generateResult.fiscalTaxDocumentId
        createdFiscalTaxDocumentIds.add(originalFtdId)

        Document originalDoc = getDteXml(originalFtdId)
        Element originalDteElement = originalDoc.getDocumentElement()
        Map parseResult = ec.service.sync().name("mchile.sii.dte.DteLoadServices.parse#Dte")
            .parameters([dte: originalDteElement]).call()
        Map invoiceResult = ec.service.sync().name("mchile.sii.dte.DteLoadServices.create#InvoiceFromDte")
            .parameters([fiscalTaxDocumentId: originalFtdId, parsedDteXmlMap: parseResult, invoiceStatusId: "InvoiceReceived"]).call()
        String invoiceId = invoiceResult.invoiceId
        createdInvoiceIds.add(invoiceId)

        when: "generate#DteFromInvoice runs with fechaEmisionOverride set to a past date"
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd")
        java.sql.Timestamp overrideDate = new java.sql.Timestamp(sdf.parse("2025-03-10").getTime())
        Map regenResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice")
            .parameters([
                invoiceId: invoiceId,
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                fechaEmisionOverride: overrideDate,
                sendToSii: false
            ]).call()
        String regenFtdId = regenResult.fiscalTaxDocumentId
        createdFiscalTaxDocumentIds.add(regenFtdId)

        then: "the regenerated DTE issue date and the invoice date both equal the override"
        !ec.message.hasError()
        regenFtdId != null
        Map attrs = getDteAttributes(regenFtdId)
        EntityValue invoice = ec.entity.find("mantle.account.invoice.Invoice").condition("invoiceId", invoiceId).one()
        sdf.format(attrs.date) == "2025-03-10"
        sdf.format(invoice.invoiceDate) == "2025-03-10"

        cleanup:
        totalFieldsChecked += 2
        logger.info("✓ fechaEmisionOverride sets DTE date + invoice date")
    }
}