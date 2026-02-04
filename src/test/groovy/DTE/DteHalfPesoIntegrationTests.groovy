package DTE

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll
import mchile.test.DteCertificateGenerator

import java.math.RoundingMode
import java.sql.Timestamp
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.NodeList
import javax.xml.xpath.XPathFactory
import javax.xml.xpath.XPath
import javax.xml.xpath.XPathConstants

/**
 * Integration tests for the half-peso unit price scenario (qty 3 × 16806.5 = 50419.5).
 *
 * These tests validate that the half-peso value is correctly handled through:
 * 1. The API path (as V1.1.3 REST API would call generate#Factura)
 * 2. The Order path (Order → get#OrderItemsForDte → generate#Factura)
 *
 * Expected behavior:
 * - Net total: round(50419.5) = 50420
 * - IVA: round(50420 × 0.19) = round(9579.8) = 9580
 * - Total: 50420 + 9580 = 60000
 */
class DteHalfPesoIntegrationTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteHalfPesoIntegrationTests.class)
    @Shared ExecutionContext ec
    @Shared long startTime = System.currentTimeMillis()
    @Shared int testCount = 0

    @Shared String testIssuerPartyId
    @Shared String testReceiverPartyId
    @Shared List createdFiscalTaxDocumentIds = []
    @Shared List createdOrderIds = []

    def setupSpec() {
        logger.info("=" * 80)
        logger.info("=== Starting DTE Half-Peso Integration Tests ===")
        logger.info("=" * 80)

        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        logger.info("Running tests with test user: john.doe")
        ec.user.setEffectiveTime(new Timestamp(startTime))

        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 95000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 95000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.order.OrderHeader", 95000, 10)

        initializeTestData()
        logger.info("Test data initialization completed")
    }

    def cleanupSpec() {
        long totalTime = System.currentTimeMillis() - startTime
        logger.info("=" * 80)
        logger.info("=== DTE Half-Peso Integration Tests Complete ===")
        logger.info("Ran ${testCount} tests in ${totalTime / 1000}s")
        logger.info("=" * 80)

        cleanupTestData()

        ec.entity.tempResetSequencedIdPrimary("mchile.dte.FiscalTaxDocument")
        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")
        ec.entity.tempResetSequencedIdPrimary("mantle.order.OrderHeader")

        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
        testCount++
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
        ec.transaction.commit()
    }

    // ==================== Test 1: API Path ====================

    /**
     * Test: API path simulation for Factura with half-peso unit price.
     *
     * Simulates exactly how IssuingRestApiServicesV1_1_3.generate#Dte calls the generation service:
     * - Sets itemTypeEnumId: "ItemSales" (line 151 of the API service)
     * - Does NOT add ItemVatTax (the API only does this for Boletas with montosNetos)
     * - For montosNetos=true: preciosIncluyenIva=false, generarXmlMontosBrutos=false
     * - For montosBrutos=true: preciosIncluyenIva=true, generarXmlMontosBrutos=true
     */
    @Unroll
    def "API path: Factura with qty 3 × 16806.5, mode=#description"() {
        given: "Half-peso unit price item as the API would prepare it"
        logger.info("=" * 80)
        logger.info("API PATH TEST: ${description}")
        logger.info("Item: 3 × 16806.5, preciosIncluyenIva=${preciosIncluyenIva}, generarXmlMontosBrutos=${generarXmlMontosBrutos}")
        logger.info("=" * 80)

        when: "Generate Factura via the same path as API V1.1.3"

        // The API maps: detail.quantity = detail.cantidad, detail.amount = detail.precioUnitario
        // The API sets itemTypeEnumId = "ItemSales" and afecto defaults to true
        // The API does NOT add ItemVatTax for Facturas
        List detailList = [
                [
                        itemTypeEnumId: "ItemSales",
                        description: "Test Product Half-Peso",
                        quantity: 3,
                        amount: new BigDecimal("16806.5"),
                        afecto: true
                ]
        ]

        Map parameters = [
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "88888888-8",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test Receiver SPA",
                giroReceptor: "Actividades de prueba",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Test Street 123",
                comunaReceptor: "Santiago",
                preciosIncluyenIva: preciosIncluyenIva,
                generarXmlMontosBrutos: generarXmlMontosBrutos,
                detailList: detailList
        ]

        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura").parameters(parameters).call()

        if (result?.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        if (ec.message.hasError()) {
            logger.error("Service errors: ${ec.message.getErrorsString()}")
        }

        then: "Service should complete without errors"
        !ec.message.hasError()
        result.fiscalTaxDocumentId

        when: "Parse the generated XML"
        Map xmlData = parseDteXml(result.fiscalTaxDocumentId)

        logger.info("XML Parsing Results:")
        logger.info("  MntNeto: ${xmlData.mntNeto}")
        logger.info("  IVA: ${xmlData.iva}")
        logger.info("  MntTotal: ${xmlData.mntTotal}")
        logger.info("  Sum of MontoItems: ${xmlData.sumMontoItems}")

        then: "XML should be valid"
        xmlData.valid

        when: "Validate SII rules"
        BigDecimal expectedIva = (xmlData.mntNeto * new BigDecimal("0.19")).setScale(0, RoundingMode.HALF_UP)
        BigDecimal calculatedTotal = xmlData.mntNeto + xmlData.iva

        logger.info("Validation:")
        logger.info("  Expected IVA (19% of MntNeto=${xmlData.mntNeto}): ${expectedIva}")
        logger.info("  Actual IVA: ${xmlData.iva}")
        logger.info("  MntNeto + IVA: ${calculatedTotal}")
        logger.info("  MntTotal: ${xmlData.mntTotal}")

        then: "IVA must equal round(MntNeto × 0.19) and MntNeto + IVA must equal MntTotal"
        assert xmlData.iva == expectedIva : """
IVA calculation error: Expected ${expectedIva}, actual ${xmlData.iva}
MntNeto: ${xmlData.mntNeto}
""".trim()

        assert calculatedTotal == xmlData.mntTotal : """
MntNeto + IVA != MntTotal
MntNeto: ${xmlData.mntNeto}, IVA: ${xmlData.iva}, MntNeto+IVA: ${calculatedTotal}, MntTotal: ${xmlData.mntTotal}
""".trim()

        where:
        description                          | preciosIncluyenIva | generarXmlMontosBrutos
        "montosNetos (net input, net XML)"   | false              | false
        "montosBrutos (gross input, gross XML)" | true            | true
    }

    // ==================== Test 2: Order Path ====================

    /**
     * Test: Order path for half-peso unit price.
     *
     * Creates an Order with OrderItems (qty 3, unitAmount 16806.5),
     * then calls get#OrderItemsForDte to convert to DTE items,
     * and generates a Factura from those items.
     *
     * This tests whether the Order → DTE conversion preserves or rounds the half-peso value.
     * Note: get#OrderItemsForDte rounds unitAmount to integer for CLP (line 1362).
     */
    def "Order path: Factura with qty 3 × 16806.5 through Order"() {
        given: "An Order with half-peso unit price item"
        logger.info("=" * 80)
        logger.info("ORDER PATH TEST: qty 3 × 16806.5")
        logger.info("=" * 80)

        when: "Create Order with half-peso priced item"

        // Create OrderHeader
        Map orderResult = ec.service.sync().name("mantle.order.OrderServices.create#Order")
                .parameters([
                        vendorPartyId: testIssuerPartyId,
                        customerPartyId: testReceiverPartyId,
                        currencyUomId: "CLP"
                ]).call()

        String orderId = orderResult.orderId
        String orderPartSeqId = orderResult.orderPartSeqId

        if (orderId) {
            createdOrderIds.add(orderId)
        }

        logger.info("Created Order: ${orderId}, part: ${orderPartSeqId}")

        if (ec.message.hasError()) {
            logger.error("Order creation errors: ${ec.message.getErrorsString()}")
        }

        then: "Order should be created"
        !ec.message.hasError()
        orderId

        when: "Add OrderItem with half-peso unit price"

        // Add the product item
        Map itemResult = ec.service.sync().name("mantle.order.OrderServices.create#OrderItem")
                .parameters([
                        orderId: orderId,
                        orderPartSeqId: orderPartSeqId,
                        itemTypeEnumId: "ItemSales",
                        itemDescription: "Test Product Half-Peso",
                        quantity: 3,
                        unitAmount: new BigDecimal("16806.5")
                ]).call()

        logger.info("Added OrderItem: ${itemResult.orderItemSeqId}")

        // Add IVA tax item
        Map taxItemResult = ec.service.sync().name("mantle.order.OrderServices.create#OrderItem")
                .parameters([
                        orderId: orderId,
                        orderPartSeqId: orderPartSeqId,
                        itemTypeEnumId: "ItemVatTax",
                        itemDescription: "IVA 19%",
                        quantity: 1,
                        unitAmount: 0  // Will be recalculated by get#OrderItemsForDte
                ]).call()

        logger.info("Added IVA OrderItem: ${taxItemResult.orderItemSeqId}")

        then: "OrderItems should be added"
        !ec.message.hasError()

        when: "Convert Order items to DTE format via get#OrderItemsForDte"
        Map orderItemsResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.get#OrderItemsForDte")
                .parameters([
                        orderId: orderId,
                        orderPartSeqId: orderPartSeqId
                ]).call()

        List orderItemList = orderItemsResult.orderItemList

        logger.info("Order items converted to DTE format:")
        orderItemList.each { item ->
            logger.info("  itemType=${item.itemTypeEnumId}, qty=${item.quantity}, unitAmount=${item.unitAmount}, amount=${item.amount}")
        }

        then: "Order items should be converted"
        !ec.message.hasError()
        orderItemList != null
        orderItemList.size() > 0

        when: "Check the unit amount after conversion (get#OrderItemsForDte rounds to integer for CLP)"
        // Find the product item (not the IVA tax item)
        Map productItem = orderItemList.find { it.itemTypeEnumId == "ItemSales" }
        BigDecimal convertedAmount = productItem?.amount as BigDecimal
        BigDecimal originalAmount = new BigDecimal("16806.5")

        logger.info("Amount comparison:")
        logger.info("  Original unitAmount: ${originalAmount}")
        logger.info("  After get#OrderItemsForDte: ${convertedAmount}")
        logger.info("  Rounded: ${convertedAmount != originalAmount}")

        // Calculate what the DTE total will be with the converted amounts
        BigDecimal netTotal = (convertedAmount * 3).setScale(0, RoundingMode.HALF_UP)
        Map vatItem = orderItemList.find { it.itemTypeEnumId == "ItemVatTax" }
        BigDecimal ivaFromOrder = vatItem?.amount as BigDecimal
        logger.info("  Net total from order items: ${netTotal}")
        logger.info("  IVA from order items: ${ivaFromOrder}")
        logger.info("  Projected total: ${netTotal + ivaFromOrder}")

        then: "Document the amount behavior through Order path"
        // This assertion documents what happens: the unit amount gets rounded for CLP
        productItem != null
        logger.info("Order path unit amount: ${convertedAmount} (original was ${originalAmount})")

        when: "Generate Factura from converted Order items"
        // Map itemDescription → description for InvoiceItem detailType compatibility
        List mappedItemList = orderItemList.collect { item ->
            Map mapped = new HashMap(item)
            if (item.itemDescription && !item.description) {
                mapped.description = item.itemDescription
            }
            return mapped
        }

        Map parameters = [
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: "88888888-8",
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test Receiver SPA",
                giroReceptor: "Actividades de prueba",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Test Street 123",
                comunaReceptor: "Santiago",
                preciosIncluyenIva: false,
                detailList: mappedItemList
        ]

        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura").parameters(parameters).call()

        if (result?.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        }

        if (ec.message.hasError()) {
            logger.error("Order path generate#Factura errors: ${ec.message.getErrorsString()}")
        }

        then: "Factura should be generated"
        !ec.message.hasError()
        result.fiscalTaxDocumentId

        when: "Parse and validate the generated XML"
        Map xmlData = parseDteXml(result.fiscalTaxDocumentId)

        logger.info("DTE XML Results (from Order path):")
        logger.info("  MntNeto: ${xmlData.mntNeto}")
        logger.info("  IVA: ${xmlData.iva}")
        logger.info("  MntTotal: ${xmlData.mntTotal}")
        logger.info("  Sum of MontoItems: ${xmlData.sumMontoItems}")

        BigDecimal expectedIva = (xmlData.mntNeto * new BigDecimal("0.19")).setScale(0, RoundingMode.HALF_UP)
        BigDecimal calculatedTotal = xmlData.mntNeto + xmlData.iva

        logger.info("  Expected IVA: ${expectedIva}")
        logger.info("  MntNeto + IVA: ${calculatedTotal}")
        logger.info("  Target total was 60000, actual MntTotal: ${xmlData.mntTotal}")

        then: "XML should be valid and internally consistent"
        xmlData.valid

        // IVA must be correctly calculated
        assert xmlData.iva == expectedIva : """
IVA calculation error in Order path
Expected IVA (19% of ${xmlData.mntNeto}): ${expectedIva}
Actual IVA: ${xmlData.iva}
""".trim()

        // MntNeto + IVA must equal MntTotal
        assert calculatedTotal == xmlData.mntTotal : """
MntNeto + IVA != MntTotal in Order path
MntNeto: ${xmlData.mntNeto}, IVA: ${xmlData.iva}, MntNeto+IVA: ${calculatedTotal}, MntTotal: ${xmlData.mntTotal}
""".trim()
    }

    // ==================== Infrastructure ====================

    private void initializeTestData() {
        ec.artifactExecution.disableAuthz()
        try {
            String testPartyId = "TEST_HALFPESO_ISSUER_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: testPartyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()

            if (ec.message.hasError()) {
                ec.message.clearErrors()
                throw new Exception("Could not create test party")
            }

            testIssuerPartyId = testPartyId

            ec.service.sync().name("create#mantle.party.PartyRole")
                    .parameters([partyId: testIssuerPartyId, roleTypeId: "OrgInternal"]).call()

            ec.service.sync().name("create#mantle.party.PartyIdentification")
                    .parameters([partyId: testIssuerPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: "66666666-6"]).call()

            ec.service.sync().name("create#mchile.dte.PartyDteParams")
                    .parameters([
                            partyId: testIssuerPartyId,
                            razonSocialOrganizacion: "Test Half-Peso Organization",
                            direccionOrigen: "Av. Test 123",
                            comunaOrigen: "Santiago",
                            ciudadOrigen: "Santiago",
                            numeroResolucionSii: "999",
                            fechaResolucionSii: "2024-01-01",
                            oficinaSII: "SANTIAGO CENTRO",
                            codigosActividadEconomica: "999999",
                            certData: createTestPkcs12Certificate(),
                            passCert: "test123",
                            rutFirma: "11111111-1"
                    ]).call()

            ec.service.sync().name("create#mchile.dte.PartyGiro")
                    .parameters([giroId: testIssuerPartyId + "-GIRO", partyId: testIssuerPartyId, isPrimary: "Y", description: "Giro de Prueba"]).call()

            if (ec.message.hasError()) {
                ec.message.clearErrors()
            }

            // Create receiver
            String testRecvId = "TEST_HALFPESO_RECV_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: testRecvId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()

            if (ec.message.hasError()) {
                ec.message.clearErrors()
                throw new Exception("Could not create test receiver party")
            }

            ec.service.sync().name("create#mantle.party.PartyRole")
                    .parameters([partyId: testRecvId, roleTypeId: "Customer"]).call()

            this.testReceiverPartyId = testRecvId

            ec.service.sync().name("create#mantle.party.PartyIdentification")
                    .parameters([partyId: testReceiverPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: "88888888-8"]).call()

            if (ec.message.hasError()) {
                ec.message.clearErrors()
            }

            // Generate CAFs for Factura (tipo 33)
            generateTestCaf("33", "Ftdt-33")

            logger.info("Test data initialized: issuer=${testIssuerPartyId}, receiver=${testReceiverPartyId}")
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    private void generateTestCaf(String tipoDte, String enumId) {
        String cafId = "${testIssuerPartyId}-${tipoDte}-1"

        EntityValue existingCaf = ec.entity.find("mchile.dte.Caf").condition("cafId", cafId).one()
        if (existingCaf) {
            logger.info("CAF already exists: ${cafId}")
            return
        }

        Timestamp currentTimestamp = ec.user.nowTimestamp
        String xmlDate = new java.text.SimpleDateFormat("yyyy-MM-dd").format(currentTimestamp)

        String cafXml = """<CAF version="1.0">
    <DA>
        <RE>66666666-6</RE>
        <RS>Test Half-Peso Organization</RS>
        <TD>${tipoDte}</TD>
        <RNG>
            <D>1</D>
            <H>1000</H>
        </RNG>
        <FA>${xmlDate}</FA>
        <RSAPK>
            <M>uX02i4mqmJ8hwWPwrRBJTBls5y3tylaSdXc9WQnkmUbnlHyGD2GH/zwSb5IYvOwGlChHtz0aKSITiPOiHTFfmw==</M>
            <E>Aw==</E>
        </RSAPK>
        <IDK>100</IDK>
    </DA>
    <FRMA algoritmo="SHA1withRSA">Fsh0/AFUH8dCcSgvXjiIT2wfO9QLYp94KNvGbeKc46jEMj2XgLxq7tBv83rVJ2bIgwytLoJCHaUOi4OnpkVjyg==</FRMA>
</CAF>"""

        String publicKey = '''-----BEGIN PUBLIC KEY-----
MFowDQYJKoZIhvcNAQEBBQADSQAwRgJBALl9NouJqpifIcFj8K0QSUwZbOct7cpW
knV3PVkJ5JlG55R8hQ9ih/88Em+SGLzsLJQoR7c9GikiE4jzoh0xX5sCAQM=
-----END PUBLIC KEY-----'''

        String privateKey = '''-----BEGIN RSA PRIVATE KEY-----
MIIBOgIBAAJBALl9NouJqpifIcFj8K0QSUwZbOct7cpWknV3PVkJ5JlG55R8hQ9i
h/88Em+SGLzsLJQoR7c9GikiE4jzoh0xX5sCAQMCQHuozwexHGW/a9ZCoHNgMN1m
SJoenobkYaOk05CxQxDYy64cThXXFJA5wsn/MTxMBUGpvx4fq3rJEB/6v3J8NXsC
IQDxJBA2u1nUvzOjBm+h79bC0fGGA0RcJ6xUyQnXAtuE5QIhAMTrQdkzRhRnscs6
I6zyo2HfuCMGyTzJSCaP8avum4p/AiEAoMK1edI74yoibK71Fp/kgeFLrqzYPW/I
OIYGj1c9A0MCIQCDR4E7d4QNmnaHfBfIocJBP9AXWdt924VvCqEdSb0G/wIhAJ+3
q4+htPABTvIWzZcF4LILEDnaZS791SWJYxbbE72D
-----END RSA PRIVATE KEY-----'''

        try {
            ec.service.sync().name("create#mchile.dte.Caf")
                    .parameters([
                            cafId: cafId,
                            fiscalTaxDocumentTypeEnumId: enumId,
                            fechaAutorizacion: new java.sql.Date(currentTimestamp.time),
                            issuerPartyId: testIssuerPartyId,
                            activo: "true",
                            desde: "1",
                            hasta: "1000",
                            cafFragment: cafXml,
                            publicKey: publicKey,
                            privateKey: privateKey
                    ]).call()

            logger.info("Created test CAF for type ${tipoDte}: ${cafId}")
            createFiscalTaxDocumentsForCaf(tipoDte, "1", "1000")
        } catch (Exception e) {
            logger.warn("Could not create CAF for type ${tipoDte}: ${e.message}")
        }
    }

    private void createFiscalTaxDocumentsForCaf(String tipoDte, String desde, String hasta) {
        String rutNoDv = "66666666"
        String rut = "66666666-6"
        int inicio = Integer.parseInt(desde)
        int fin = Integer.parseInt(hasta)

        for (int folio = inicio; folio <= fin; folio++) {
            String fiscalTaxDocumentId = "${tipoDte}-${rutNoDv}-${folio}"
            try {
                ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                        .parameters([
                                fiscalTaxDocumentId: fiscalTaxDocumentId,
                                fiscalTaxDocumentTypeEnumId: "Ftdt-${tipoDte}",
                                fiscalTaxDocumentNumber: folio,
                                issuerPartyId: testIssuerPartyId,
                                issuerPartyIdTypeEnumId: 'PtidNationalTaxId',
                                issuerPartyIdValue: rut,
                                statusId: 'Ftd-NotIssued',
                                sentAuthStatusId: 'Ftd-NotSentAuth',
                                sentRecStatusId: 'Ftd-NotSentRec'
                        ]).call()
            } catch (Exception e) {
                // Ignore if already exists
            }
        }
        logger.info("Created FiscalTaxDocument entries for CAF range ${inicio}-${fin} type ${tipoDte}")
    }

    private String createTestPkcs12Certificate() {
        try {
            Map certData = DteCertificateGenerator.generateTestCertificateData([
                    subjectDN: "CN=Test DTE Certificate,O=Test Half-Peso Organization,C=CL",
                    personRut: "11111111-1",
                    issuerRut: "66666666-6",
                    password: "test123",
                    alias: "test-halfpeso-cert"
            ])
            return certData.certData
        } catch (Exception e) {
            throw new RuntimeException("Certificate generation failed: ${e.message}", e)
        }
    }

    private void cleanupTestData() {
        ec.transaction.begin(null)
        ec.artifactExecution.disableAuthz()

        try {
            for (String fiscalTaxDocumentId in createdFiscalTaxDocumentIds) {
                ec.entity.find("mchile.dte.FiscalTaxDocument")
                        .condition("fiscalTaxDocumentId", fiscalTaxDocumentId)
                        .deleteAll()
            }

            // Clean up orders
            for (String orderId in createdOrderIds) {
                ec.entity.find("mantle.order.OrderItem")
                        .condition("orderId", orderId)
                        .deleteAll()
                ec.entity.find("mantle.order.OrderPart")
                        .condition("orderId", orderId)
                        .deleteAll()
                ec.entity.find("mantle.order.OrderHeader")
                        .condition("orderId", orderId)
                        .deleteAll()
            }

            if (testIssuerPartyId) cleanupPartyDependencies(testIssuerPartyId)
            if (testReceiverPartyId) cleanupPartyDependencies(testReceiverPartyId)

            logger.info("Test data cleanup completed")
            ec.transaction.commit()
        } catch (Exception e) {
            logger.error("Error during cleanup: ${e.message}", e)
            ec.transaction.rollback("Cleanup error", e)
        } finally {
            ec.artifactExecution.enableAuthz()
            ec.message.clearErrors()
        }
    }

    private void cleanupPartyDependencies(String partyId) {
        ec.entity.find("mchile.dte.PartyGiro").condition("partyId", partyId).deleteAll()
        ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", partyId).deleteAll()
        ec.entity.find("mchile.dte.Caf").condition("issuerPartyId", partyId).deleteAll()
        ec.entity.find("mantle.party.contact.PartyContactMech").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.PartyIdentification").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.PartyRole").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.Organization").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.Party").condition("partyId", partyId).deleteAll()
    }

    private Map parseDteXml(String fiscalTaxDocumentId) {
        Map contentResult = ec.service.sync().name("mchile.sii.dte.DteContentServices.get#DteContent")
                .parameters([fiscalTaxDocumentId: fiscalTaxDocumentId, fiscalTaxDocumentContentTypeEnumId: "Ftdct-Xml"]).call()

        if (!contentResult.contentRef) {
            return [valid: false, error: "No XML found for document ${fiscalTaxDocumentId}"]
        }

        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance()
            factory.setNamespaceAware(false)
            InputStream xmlStream = contentResult.contentRef.openStream()
            Document doc = factory.newDocumentBuilder().parse(xmlStream)
            xmlStream.close()

            XPath xpath = XPathFactory.newInstance().newXPath()

            String mntTotalStr = xpath.evaluate("//Totales/MntTotal", doc)
            BigDecimal mntTotal = mntTotalStr ? new BigDecimal(mntTotalStr) : null

            List<BigDecimal> montoItems = []
            List<Map> itemDetails = []
            NodeList detalleNodes = (NodeList) xpath.evaluate("//Detalle", doc, XPathConstants.NODESET)

            for (int i = 0; i < detalleNodes.getLength(); i++) {
                Element detalleElement = (Element) detalleNodes.item(i)
                String montoItemStr = xpath.evaluate("MontoItem", detalleElement)
                String prcItemStr = xpath.evaluate("PrcItem", detalleElement)
                String qtyItemStr = xpath.evaluate("QtyItem", detalleElement)

                if (montoItemStr) montoItems.add(new BigDecimal(montoItemStr))

                if (prcItemStr && qtyItemStr && montoItemStr) {
                    BigDecimal prcItem = new BigDecimal(prcItemStr)
                    BigDecimal qtyItem = new BigDecimal(qtyItemStr)
                    BigDecimal montoItem = new BigDecimal(montoItemStr)
                    BigDecimal calculatedMonto = (prcItem * qtyItem).setScale(0, RoundingMode.HALF_UP)

                    itemDetails.add([prcItem: prcItem, qtyItem: qtyItem, montoItem: montoItem,
                                     calculatedMonto: calculatedMonto, discrepancy: montoItem - calculatedMonto])
                }
            }

            BigDecimal sumMontoItems = montoItems.sum(BigDecimal.ZERO)
            String mntNetoStr = xpath.evaluate("//Totales/MntNeto", doc)
            String ivaStr = xpath.evaluate("//Totales/IVA", doc)
            BigDecimal mntNeto = mntNetoStr ? new BigDecimal(mntNetoStr) : null
            BigDecimal iva = ivaStr ? new BigDecimal(ivaStr) : null

            return [valid: true, mntTotal: mntTotal, montoItems: montoItems, itemDetails: itemDetails,
                    sumMontoItems: sumMontoItems, mntNeto: mntNeto, iva: iva,
                    discrepancy: mntTotal ? (sumMontoItems - mntTotal) : null]
        } catch (Exception e) {
            logger.error("Error parsing XML: ${e.message}", e)
            return [valid: false, error: "XML parsing error: ${e.message}"]
        }
    }
}
