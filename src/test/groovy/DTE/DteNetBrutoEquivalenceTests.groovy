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
 * Net/Bruto Equivalence Tests for DTE Generation
 *
 * These tests validate that when generating DTEs (Boleta type 39 and Factura type 33),
 * both net input (preciosIncluyenIva=false) and bruto input (preciosIncluyenIva=true)
 * produce IDENTICAL results in the generated XML.
 *
 * Key validation criteria:
 * 1. MntTotal should be identical between bruto and neto input modes
 * 2. PrcItem values should be identical (no 0.5 peso differences)
 * 3. MontoItem values should be identical
 * 4. IVA calculation should be consistent
 *
 * Test Cases:
 * - Caso 1: Two items with specific gross/net prices
 * - Caso 2: Seven items from real-world pharmacy scenario
 */
class DteNetBrutoEquivalenceTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteNetBrutoEquivalenceTests.class)
    @Shared ExecutionContext ec
    @Shared long startTime = System.currentTimeMillis()
    @Shared int testCount = 0

    @Shared String testIssuerPartyId
    @Shared String testReceiverPartyId
    @Shared List createdFiscalTaxDocumentIds = []
    @Shared List<String> createdInvoiceIds = []

    // IVA rate in Chile
    static final BigDecimal IVA_RATE = new BigDecimal("0.19")
    static final BigDecimal IVA_FACTOR = new BigDecimal("1.19")

    // Caso 1: Two items test data
    // Item 1: qty=2, gross=6140, net=5159.6638655462184873949579832
    // Item 2: qty=2, gross=995, net=836.1344537815126050420168067
    static final Map CASO1_ITEM1 = [
        description: "Caso 1 - Item 1",
        quantity: 2,
        grossPrice: new BigDecimal("6140"),
        netPrice: new BigDecimal("5159.6638655462184873949579832")
    ]
    static final Map CASO1_ITEM2 = [
        description: "Caso 1 - Item 2",
        quantity: 2,
        grossPrice: new BigDecimal("995"),
        netPrice: new BigDecimal("836.1344537815126050420168067")
    ]

    // Caso 1 Expected Totals for Boleta (gross XML):
    // MntNeto=11992, IVA=2278, MntTotal=14270
    // Item 2: PrcItem=995.000000, MontoItem=1990
    static final BigDecimal CASO1_EXPECTED_MNT_NETO = new BigDecimal("11992")
    static final BigDecimal CASO1_EXPECTED_IVA = new BigDecimal("2278")
    static final BigDecimal CASO1_EXPECTED_MNT_TOTAL = new BigDecimal("14270")
    static final BigDecimal CASO1_ITEM2_EXPECTED_PRC_ITEM = new BigDecimal("995")
    static final BigDecimal CASO1_ITEM2_EXPECTED_MONTO_ITEM = new BigDecimal("1990")

    // Caso 2: Seven items from real-world pharmacy scenario (caso2-1_1_3.json)
    static final List<Map> CASO2_ITEMS = [
        [description: "CALCIO/ VITAMINA D3 500 MG/400 UI (VD)", quantity: 1, grossPrice: new BigDecimal("1890")],
        [description: "CRANBERRY (VD)", quantity: 2, grossPrice: new BigDecimal("1630")],
        [description: "PIASCLEDINE 300MG", quantity: 2, grossPrice: new BigDecimal("22831")],
        [description: "LEVOTIROXINA 75 MCG", quantity: 2, grossPrice: new BigDecimal("1367")],
        [description: "KARTIGEL (VD)", quantity: 1, grossPrice: new BigDecimal("7783")],
        [description: "TELLMI-D 80/12,5 MG", quantity: 2, grossPrice: new BigDecimal("8996")],
        [description: "ACIDO ACETILSALICILICO 100 MG (CAJA 100)", quantity: 1, grossPrice: new BigDecimal("819")]
    ]

    def setupSpec() {
        logger.info("=" * 80)
        logger.info("=== Starting DTE Net/Bruto Equivalence Tests ===")
        logger.info("=" * 80)
        logger.info("These tests validate that net and bruto input produce identical results.")
        logger.info("=" * 80)

        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        logger.info("Running tests with test user: john.doe")
        ec.user.setEffectiveTime(new Timestamp(startTime))

        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 96000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 96000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.account.invoice.Invoice", 96000, 10)

        initializeTestData()
        logger.info("Test data initialization completed")
    }

    def cleanupSpec() {
        long totalTime = System.currentTimeMillis() - startTime
        logger.info("=" * 80)
        logger.info("=== DTE Net/Bruto Equivalence Tests Complete ===")
        logger.info("Ran ${testCount} tests in ${totalTime / 1000}s")
        logger.info("=" * 80)

        cleanupTestData()

        ec.entity.tempResetSequencedIdPrimary("mchile.dte.FiscalTaxDocument")
        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")
        ec.entity.tempResetSequencedIdPrimary("mantle.account.invoice.Invoice")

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

    // ==================== Caso 1: Boleta Tests ====================

    @Unroll
    def "001 - Boleta (type 39) Caso 1: #inputMode input should produce expected totals"() {
        given: "Caso 1 items with #inputMode prices"
        logger.info("=" * 80)
        logger.info("TEST: Boleta Caso 1 with ${inputMode} input")
        logger.info("preciosIncluyenIva=${preciosIncluyenIva}, generarXmlMontosBrutos=${generarXmlMontosBrutos}")
        logger.info("=" * 80)

        List detailList = [
            [
                itemTypeEnumId: "ItemSales",
                description: CASO1_ITEM1.description,
                quantity: CASO1_ITEM1.quantity,
                amount: preciosIncluyenIva ? CASO1_ITEM1.grossPrice : CASO1_ITEM1.netPrice,
                afecto: true
            ],
            [
                itemTypeEnumId: "ItemSales",
                description: CASO1_ITEM2.description,
                quantity: CASO1_ITEM2.quantity,
                amount: preciosIncluyenIva ? CASO1_ITEM2.grossPrice : CASO1_ITEM2.netPrice,
                afecto: true
            ]
        ]

        logger.info("Item 1: qty=${CASO1_ITEM1.quantity}, amount=${detailList[0].amount}")
        logger.info("Item 2: qty=${CASO1_ITEM2.quantity}, amount=${detailList[1].amount}")

        when: "Generate Boleta"
        Map parameters = [
            fiscalTaxDocumentTypeEnumId: "Ftdt-39",
            issuerPartyId: testIssuerPartyId,
            rutReceptor: "88888888-8",
            receiverPartyId: testReceiverPartyId,
            razonSocialReceptor: "Test Receiver SPA",
            contactoReceptor: "Test Contact",
            direccionReceptor: "Test Street 123",
            comunaReceptor: "Santiago",
            preciosIncluyenIva: preciosIncluyenIva,
            generarXmlMontosBrutos: generarXmlMontosBrutos,
            detailList: detailList
        ]

        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
            .parameters(parameters).call()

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

        logger.info("XML Results:")
        logger.info("  MntNeto: ${xmlData.mntNeto} (expected: ${CASO1_EXPECTED_MNT_NETO})")
        logger.info("  IVA: ${xmlData.iva} (expected: ${CASO1_EXPECTED_IVA})")
        logger.info("  MntTotal: ${xmlData.mntTotal} (expected: ${CASO1_EXPECTED_MNT_TOTAL})")

        // Log item details
        xmlData.itemDetails?.eachWithIndex { item, idx ->
            logger.info("  Item ${idx + 1}: PrcItem=${item.prcItem}, MontoItem=${item.montoItem}")
        }

        // Check Item 2 PrcItem specifically
        Map item2 = xmlData.itemDetails?.getAt(1)
        if (item2) {
            logger.info("  Item 2 PrcItem: ${item2.prcItem} (expected: ${CASO1_ITEM2_EXPECTED_PRC_ITEM})")
            logger.info("  Item 2 MontoItem: ${item2.montoItem} (expected: ${CASO1_ITEM2_EXPECTED_MONTO_ITEM})")
        }

        then: "XML should be valid and match expected totals"
        xmlData.valid

        // Validate totals
        xmlData.mntNeto == CASO1_EXPECTED_MNT_NETO
        xmlData.iva == CASO1_EXPECTED_IVA
        xmlData.mntTotal == CASO1_EXPECTED_MNT_TOTAL

        // Validate Item 2 PrcItem (critical: must be 995, not 994.5)
        item2 != null
        item2.prcItem == CASO1_ITEM2_EXPECTED_PRC_ITEM
        item2.montoItem == CASO1_ITEM2_EXPECTED_MONTO_ITEM

        where:
        inputMode | preciosIncluyenIva | generarXmlMontosBrutos
        "bruto"   | true               | true
        "neto"    | false              | true
    }

    // ==================== Caso 1: Factura Tests ====================

    @Unroll
    def "002 - Factura (type 33) Caso 1: #inputMode input should produce equivalent results"() {
        given: "Caso 1 items with #inputMode prices for Factura"
        logger.info("=" * 80)
        logger.info("TEST: Factura Caso 1 with ${inputMode} input")
        logger.info("preciosIncluyenIva=${preciosIncluyenIva}, generarXmlMontosBrutos=${generarXmlMontosBrutos}")
        logger.info("=" * 80)

        List detailList = [
            [
                itemTypeEnumId: "ItemSales",
                description: CASO1_ITEM1.description,
                quantity: CASO1_ITEM1.quantity,
                amount: preciosIncluyenIva ? CASO1_ITEM1.grossPrice : CASO1_ITEM1.netPrice,
                afecto: true
            ],
            [
                itemTypeEnumId: "ItemSales",
                description: CASO1_ITEM2.description,
                quantity: CASO1_ITEM2.quantity,
                amount: preciosIncluyenIva ? CASO1_ITEM2.grossPrice : CASO1_ITEM2.netPrice,
                afecto: true
            ]
        ]

        logger.info("Item 1: qty=${CASO1_ITEM1.quantity}, amount=${detailList[0].amount}")
        logger.info("Item 2: qty=${CASO1_ITEM2.quantity}, amount=${detailList[1].amount}")

        when: "Generate Factura"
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

        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters(parameters).call()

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

        logger.info("XML Results:")
        logger.info("  MntNeto: ${xmlData.mntNeto}")
        logger.info("  IVA: ${xmlData.iva}")
        logger.info("  MntTotal: ${xmlData.mntTotal}")

        // Log item details
        xmlData.itemDetails?.eachWithIndex { item, idx ->
            logger.info("  Item ${idx + 1}: PrcItem=${item.prcItem}, MontoItem=${item.montoItem}")
        }

        then: "XML should be valid"
        xmlData.valid

        // For Factura, validate internal consistency
        // IVA should be round(MntNeto * 0.19)
        BigDecimal expectedIva = (xmlData.mntNeto * IVA_RATE).setScale(0, RoundingMode.HALF_UP)
        xmlData.iva == expectedIva

        // MntTotal should equal MntNeto + IVA
        xmlData.mntTotal == xmlData.mntNeto + xmlData.iva

        where:
        inputMode | preciosIncluyenIva | generarXmlMontosBrutos
        "bruto"   | true               | false
        "neto"    | false              | false
    }

    // ==================== Caso 1: Equivalence Comparison ====================

    def "003 - Boleta Caso 1: bruto and neto input MUST produce identical XML values"() {
        given: "Generate Boleta with bruto input"
        logger.info("=" * 80)
        logger.info("TEST: Boleta Caso 1 - Bruto vs Neto Equivalence")
        logger.info("=" * 80)

        // Generate with bruto input
        List brutoDetailList = [
            [itemTypeEnumId: "ItemSales", description: CASO1_ITEM1.description,
             quantity: CASO1_ITEM1.quantity, amount: CASO1_ITEM1.grossPrice, afecto: true],
            [itemTypeEnumId: "ItemSales", description: CASO1_ITEM2.description,
             quantity: CASO1_ITEM2.quantity, amount: CASO1_ITEM2.grossPrice, afecto: true]
        ]

        Map brutoParams = [
            fiscalTaxDocumentTypeEnumId: "Ftdt-39",
            issuerPartyId: testIssuerPartyId,
            rutReceptor: "88888888-8",
            receiverPartyId: testReceiverPartyId,
            razonSocialReceptor: "Test Receiver SPA",
            contactoReceptor: "Test Contact",
            direccionReceptor: "Test Street 123",
            comunaReceptor: "Santiago",
            preciosIncluyenIva: true,
            generarXmlMontosBrutos: true,
            detailList: brutoDetailList
        ]

        when: "Generate Boleta with bruto input"
        Map brutoResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
            .parameters(brutoParams).call()

        if (brutoResult?.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(brutoResult.fiscalTaxDocumentId)
        }

        then: "Bruto generation should succeed"
        !ec.message.hasError()
        brutoResult.fiscalTaxDocumentId

        when: "Generate Boleta with neto input"
        ec.message.clearAll()

        List netoDetailList = [
            [itemTypeEnumId: "ItemSales", description: CASO1_ITEM1.description,
             quantity: CASO1_ITEM1.quantity, amount: CASO1_ITEM1.netPrice, afecto: true],
            [itemTypeEnumId: "ItemSales", description: CASO1_ITEM2.description,
             quantity: CASO1_ITEM2.quantity, amount: CASO1_ITEM2.netPrice, afecto: true]
        ]

        Map netoParams = [
            fiscalTaxDocumentTypeEnumId: "Ftdt-39",
            issuerPartyId: testIssuerPartyId,
            rutReceptor: "88888888-8",
            receiverPartyId: testReceiverPartyId,
            razonSocialReceptor: "Test Receiver SPA",
            contactoReceptor: "Test Contact",
            direccionReceptor: "Test Street 123",
            comunaReceptor: "Santiago",
            preciosIncluyenIva: false,
            generarXmlMontosBrutos: true,
            detailList: netoDetailList
        ]

        Map netoResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
            .parameters(netoParams).call()

        if (netoResult?.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(netoResult.fiscalTaxDocumentId)
        }

        then: "Neto generation should succeed"
        !ec.message.hasError()
        netoResult.fiscalTaxDocumentId

        when: "Compare both XML outputs"
        Map brutoXml = parseDteXml(brutoResult.fiscalTaxDocumentId)
        Map netoXml = parseDteXml(netoResult.fiscalTaxDocumentId)

        logger.info("BRUTO XML Results:")
        logger.info("  MntNeto: ${brutoXml.mntNeto}")
        logger.info("  IVA: ${brutoXml.iva}")
        logger.info("  MntTotal: ${brutoXml.mntTotal}")
        brutoXml.itemDetails?.eachWithIndex { item, idx ->
            logger.info("  Item ${idx + 1}: PrcItem=${item.prcItem}, MontoItem=${item.montoItem}")
        }

        logger.info("NETO XML Results:")
        logger.info("  MntNeto: ${netoXml.mntNeto}")
        logger.info("  IVA: ${netoXml.iva}")
        logger.info("  MntTotal: ${netoXml.mntTotal}")
        netoXml.itemDetails?.eachWithIndex { item, idx ->
            logger.info("  Item ${idx + 1}: PrcItem=${item.prcItem}, MontoItem=${item.montoItem}")
        }

        then: "Both XMLs should be valid"
        brutoXml.valid
        netoXml.valid

        and: "Totals MUST be identical"
        assert brutoXml.mntNeto == netoXml.mntNeto : """
MntNeto mismatch between bruto and neto input:
  Bruto MntNeto: ${brutoXml.mntNeto}
  Neto MntNeto:  ${netoXml.mntNeto}
""".trim()

        assert brutoXml.iva == netoXml.iva : """
IVA mismatch between bruto and neto input:
  Bruto IVA: ${brutoXml.iva}
  Neto IVA:  ${netoXml.iva}
""".trim()

        assert brutoXml.mntTotal == netoXml.mntTotal : """
MntTotal mismatch between bruto and neto input:
  Bruto MntTotal: ${brutoXml.mntTotal}
  Neto MntTotal:  ${netoXml.mntTotal}
""".trim()

        and: "Item PrcItem values MUST be identical (no 0.5 peso differences)"
        brutoXml.itemDetails?.size() == netoXml.itemDetails?.size()

        brutoXml.itemDetails?.eachWithIndex { brutoItem, idx ->
            Map netoItem = netoXml.itemDetails?.getAt(idx)
            assert brutoItem.prcItem == netoItem.prcItem : """
PrcItem mismatch for Item ${idx + 1}:
  Bruto PrcItem: ${brutoItem.prcItem}
  Neto PrcItem:  ${netoItem.prcItem}
  Difference:    ${(brutoItem.prcItem - netoItem.prcItem).abs()} pesos
""".trim()

            assert brutoItem.montoItem == netoItem.montoItem : """
MontoItem mismatch for Item ${idx + 1}:
  Bruto MontoItem: ${brutoItem.montoItem}
  Neto MontoItem:  ${netoItem.montoItem}
  Difference:      ${(brutoItem.montoItem - netoItem.montoItem).abs()} pesos
""".trim()
        }
    }

    // ==================== Caso 2: Seven Items Tests ====================

    @Unroll
    def "004 - Boleta (type 39) Caso 2: #inputMode input with seven items"() {
        given: "Caso 2 items (seven pharmacy items) with #inputMode prices"
        logger.info("=" * 80)
        logger.info("TEST: Boleta Caso 2 (7 items) with ${inputMode} input")
        logger.info("preciosIncluyenIva=${preciosIncluyenIva}, generarXmlMontosBrutos=${generarXmlMontosBrutos}")
        logger.info("=" * 80)

        List detailList = CASO2_ITEMS.collect { item ->
            BigDecimal amount = preciosIncluyenIva ?
                item.grossPrice :
                (item.grossPrice / IVA_FACTOR).setScale(10, RoundingMode.HALF_UP)

            logger.info("${item.description}: qty=${item.quantity}, amount=${amount}")

            [
                itemTypeEnumId: "ItemSales",
                description: item.description,
                quantity: item.quantity,
                amount: amount,
                afecto: true
            ]
        }

        when: "Generate Boleta"
        Map parameters = [
            fiscalTaxDocumentTypeEnumId: "Ftdt-39",
            issuerPartyId: testIssuerPartyId,
            rutReceptor: "04753490-9",
            receiverPartyId: testReceiverPartyId,
            razonSocialReceptor: "ISABEL MARGARITA LEAY OLIVOS",
            contactoReceptor: "Carlos Soto",
            direccionReceptor: "Av. Providencia 1234",
            comunaReceptor: "Providencia",
            preciosIncluyenIva: preciosIncluyenIva,
            generarXmlMontosBrutos: generarXmlMontosBrutos,
            detailList: detailList
        ]

        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
            .parameters(parameters).call()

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

        logger.info("XML Results:")
        logger.info("  MntNeto: ${xmlData.mntNeto}")
        logger.info("  IVA: ${xmlData.iva}")
        logger.info("  MntTotal: ${xmlData.mntTotal}")
        logger.info("  Sum of MontoItems: ${xmlData.sumMontoItems}")

        xmlData.itemDetails?.eachWithIndex { item, idx ->
            logger.info("  Item ${idx + 1}: PrcItem=${item.prcItem}, MontoItem=${item.montoItem}")
        }

        then: "XML should be valid and internally consistent"
        xmlData.valid

        // Sum of MontoItems should equal MntTotal (for Boleta with gross XML)
        xmlData.sumMontoItems == xmlData.mntTotal

        // IVA should be consistent
        BigDecimal expectedIva = (xmlData.mntNeto * IVA_RATE).setScale(0, RoundingMode.HALF_UP)
        xmlData.iva == expectedIva

        where:
        inputMode | preciosIncluyenIva | generarXmlMontosBrutos
        "bruto"   | true               | true
        "neto"    | false              | true
    }

    def "005 - Boleta Caso 2: bruto and neto input MUST produce identical XML values"() {
        given: "Caso 2 items for equivalence comparison"
        logger.info("=" * 80)
        logger.info("TEST: Boleta Caso 2 - Bruto vs Neto Equivalence (7 items)")
        logger.info("=" * 80)

        // Generate with bruto input
        List brutoDetailList = CASO2_ITEMS.collect { item ->
            [itemTypeEnumId: "ItemSales", description: item.description,
             quantity: item.quantity, amount: item.grossPrice, afecto: true]
        }

        Map brutoParams = [
            fiscalTaxDocumentTypeEnumId: "Ftdt-39",
            issuerPartyId: testIssuerPartyId,
            rutReceptor: "04753490-9",
            receiverPartyId: testReceiverPartyId,
            razonSocialReceptor: "ISABEL MARGARITA LEAY OLIVOS",
            contactoReceptor: "Carlos Soto",
            direccionReceptor: "Av. Providencia 1234",
            comunaReceptor: "Providencia",
            preciosIncluyenIva: true,
            generarXmlMontosBrutos: true,
            detailList: brutoDetailList
        ]

        when: "Generate Boleta with bruto input"
        Map brutoResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
            .parameters(brutoParams).call()

        if (brutoResult?.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(brutoResult.fiscalTaxDocumentId)
        }

        then: "Bruto generation should succeed"
        !ec.message.hasError()
        brutoResult.fiscalTaxDocumentId

        when: "Generate Boleta with neto input"
        ec.message.clearAll()

        List netoDetailList = CASO2_ITEMS.collect { item ->
            BigDecimal netAmount = (item.grossPrice / IVA_FACTOR).setScale(10, RoundingMode.HALF_UP)
            [itemTypeEnumId: "ItemSales", description: item.description,
             quantity: item.quantity, amount: netAmount, afecto: true]
        }

        Map netoParams = [
            fiscalTaxDocumentTypeEnumId: "Ftdt-39",
            issuerPartyId: testIssuerPartyId,
            rutReceptor: "04753490-9",
            receiverPartyId: testReceiverPartyId,
            razonSocialReceptor: "ISABEL MARGARITA LEAY OLIVOS",
            contactoReceptor: "Carlos Soto",
            direccionReceptor: "Av. Providencia 1234",
            comunaReceptor: "Providencia",
            preciosIncluyenIva: false,
            generarXmlMontosBrutos: true,
            detailList: netoDetailList
        ]

        Map netoResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
            .parameters(netoParams).call()

        if (netoResult?.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(netoResult.fiscalTaxDocumentId)
        }

        then: "Neto generation should succeed"
        !ec.message.hasError()
        netoResult.fiscalTaxDocumentId

        when: "Compare both XML outputs"
        Map brutoXml = parseDteXml(brutoResult.fiscalTaxDocumentId)
        Map netoXml = parseDteXml(netoResult.fiscalTaxDocumentId)

        logger.info("BRUTO XML Results:")
        logger.info("  MntNeto: ${brutoXml.mntNeto}, IVA: ${brutoXml.iva}, MntTotal: ${brutoXml.mntTotal}")

        logger.info("NETO XML Results:")
        logger.info("  MntNeto: ${netoXml.mntNeto}, IVA: ${netoXml.iva}, MntTotal: ${netoXml.mntTotal}")

        // Detailed item comparison
        logger.info("Item-by-item comparison:")
        brutoXml.itemDetails?.eachWithIndex { brutoItem, idx ->
            Map netoItem = netoXml.itemDetails?.getAt(idx)
            String match = (brutoItem.prcItem == netoItem?.prcItem) ? "MATCH" : "MISMATCH"
            logger.info("  Item ${idx + 1}: Bruto PrcItem=${brutoItem.prcItem}, Neto PrcItem=${netoItem?.prcItem} [${match}]")
        }

        then: "Both XMLs should be valid"
        brutoXml.valid
        netoXml.valid

        and: "MntTotal MUST be identical"
        assert brutoXml.mntTotal == netoXml.mntTotal : """
MntTotal mismatch between bruto and neto input:
  Bruto MntTotal: ${brutoXml.mntTotal}
  Neto MntTotal:  ${netoXml.mntTotal}
  Difference:     ${(brutoXml.mntTotal - netoXml.mntTotal).abs()} pesos
""".trim()

        and: "All PrcItem values MUST be identical (no 0.5 peso differences)"
        brutoXml.itemDetails?.eachWithIndex { brutoItem, idx ->
            Map netoItem = netoXml.itemDetails?.getAt(idx)
            assert brutoItem.prcItem == netoItem.prcItem : """
PrcItem mismatch for Item ${idx + 1} (${CASO2_ITEMS[idx].description}):
  Bruto PrcItem: ${brutoItem.prcItem}
  Neto PrcItem:  ${netoItem.prcItem}
  Difference:    ${(brutoItem.prcItem - netoItem.prcItem).abs()} pesos
""".trim()
        }
    }

    // ==================== Factura Caso 2 Tests ====================

    @Unroll
    def "006 - Factura (type 33) Caso 2: #inputMode input with seven items"() {
        given: "Caso 2 items for Factura with #inputMode prices"
        logger.info("=" * 80)
        logger.info("TEST: Factura Caso 2 (7 items) with ${inputMode} input")
        logger.info("=" * 80)

        List detailList = CASO2_ITEMS.collect { item ->
            BigDecimal amount = preciosIncluyenIva ?
                item.grossPrice :
                (item.grossPrice / IVA_FACTOR).setScale(10, RoundingMode.HALF_UP)

            [
                itemTypeEnumId: "ItemSales",
                description: item.description,
                quantity: item.quantity,
                amount: amount,
                afecto: true
            ]
        }

        when: "Generate Factura"
        Map parameters = [
            fiscalTaxDocumentTypeEnumId: "Ftdt-33",
            issuerPartyId: testIssuerPartyId,
            rutReceptor: "04753490-9",
            receiverPartyId: testReceiverPartyId,
            razonSocialReceptor: "ISABEL MARGARITA LEAY OLIVOS",
            giroReceptor: "Actividades comerciales",
            contactoReceptor: "Carlos Soto",
            direccionReceptor: "Av. Providencia 1234",
            comunaReceptor: "Providencia",
            preciosIncluyenIva: preciosIncluyenIva,
            generarXmlMontosBrutos: generarXmlMontosBrutos,
            detailList: detailList
        ]

        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters(parameters).call()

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

        logger.info("XML Results:")
        logger.info("  MntNeto: ${xmlData.mntNeto}")
        logger.info("  IVA: ${xmlData.iva}")
        logger.info("  MntTotal: ${xmlData.mntTotal}")

        then: "XML should be valid and internally consistent"
        xmlData.valid

        // IVA should be consistent with MntNeto
        BigDecimal expectedIva = (xmlData.mntNeto * IVA_RATE).setScale(0, RoundingMode.HALF_UP)
        xmlData.iva == expectedIva

        // For Factura net XML: MntTotal = MntNeto + IVA
        // (MntNeto is the sum of net MontoItems)
        xmlData.mntTotal == xmlData.mntNeto + xmlData.iva

        // Verify MntNeto matches sum of MontoItems (which are net amounts in net XML mode)
        xmlData.mntNeto == xmlData.sumMontoItems

        where:
        inputMode | preciosIncluyenIva | generarXmlMontosBrutos
        "bruto"   | true               | false
        "neto"    | false              | false
    }

    def "007 - Factura Caso 2: bruto and neto input MUST produce identical XML values"() {
        given: "Caso 2 items for Factura equivalence comparison"
        logger.info("=" * 80)
        logger.info("TEST: Factura Caso 2 - Bruto vs Neto Equivalence (7 items)")
        logger.info("=" * 80)

        // Generate with bruto input
        List brutoDetailList = CASO2_ITEMS.collect { item ->
            [itemTypeEnumId: "ItemSales", description: item.description,
             quantity: item.quantity, amount: item.grossPrice, afecto: true]
        }

        Map brutoParams = [
            fiscalTaxDocumentTypeEnumId: "Ftdt-33",
            issuerPartyId: testIssuerPartyId,
            rutReceptor: "04753490-9",
            receiverPartyId: testReceiverPartyId,
            razonSocialReceptor: "ISABEL MARGARITA LEAY OLIVOS",
            giroReceptor: "Actividades comerciales",
            contactoReceptor: "Carlos Soto",
            direccionReceptor: "Av. Providencia 1234",
            comunaReceptor: "Providencia",
            preciosIncluyenIva: true,
            generarXmlMontosBrutos: false,
            detailList: brutoDetailList
        ]

        when: "Generate Factura with bruto input"
        Map brutoResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters(brutoParams).call()

        if (brutoResult?.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(brutoResult.fiscalTaxDocumentId)
        }

        then: "Bruto generation should succeed"
        !ec.message.hasError()
        brutoResult.fiscalTaxDocumentId

        when: "Generate Factura with neto input"
        ec.message.clearAll()

        List netoDetailList = CASO2_ITEMS.collect { item ->
            BigDecimal netAmount = (item.grossPrice / IVA_FACTOR).setScale(10, RoundingMode.HALF_UP)
            [itemTypeEnumId: "ItemSales", description: item.description,
             quantity: item.quantity, amount: netAmount, afecto: true]
        }

        Map netoParams = [
            fiscalTaxDocumentTypeEnumId: "Ftdt-33",
            issuerPartyId: testIssuerPartyId,
            rutReceptor: "04753490-9",
            receiverPartyId: testReceiverPartyId,
            razonSocialReceptor: "ISABEL MARGARITA LEAY OLIVOS",
            giroReceptor: "Actividades comerciales",
            contactoReceptor: "Carlos Soto",
            direccionReceptor: "Av. Providencia 1234",
            comunaReceptor: "Providencia",
            preciosIncluyenIva: false,
            generarXmlMontosBrutos: false,
            detailList: netoDetailList
        ]

        Map netoResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters(netoParams).call()

        if (netoResult?.fiscalTaxDocumentId) {
            createdFiscalTaxDocumentIds.add(netoResult.fiscalTaxDocumentId)
        }

        then: "Neto generation should succeed"
        !ec.message.hasError()
        netoResult.fiscalTaxDocumentId

        when: "Compare both XML outputs"
        Map brutoXml = parseDteXml(brutoResult.fiscalTaxDocumentId)
        Map netoXml = parseDteXml(netoResult.fiscalTaxDocumentId)

        logger.info("BRUTO XML Results:")
        logger.info("  MntNeto: ${brutoXml.mntNeto}, IVA: ${brutoXml.iva}, MntTotal: ${brutoXml.mntTotal}")

        logger.info("NETO XML Results:")
        logger.info("  MntNeto: ${netoXml.mntNeto}, IVA: ${netoXml.iva}, MntTotal: ${netoXml.mntTotal}")

        then: "Both XMLs should be valid"
        brutoXml.valid
        netoXml.valid

        and: "Totals MUST be identical or within acceptable tolerance"
        assert brutoXml.mntTotal == netoXml.mntTotal : """
MntTotal mismatch between bruto and neto input:
  Bruto MntTotal: ${brutoXml.mntTotal}
  Neto MntTotal:  ${netoXml.mntTotal}
  Difference:     ${(brutoXml.mntTotal - netoXml.mntTotal).abs()} pesos
""".trim()
    }

    // ==================== NC/ND Gross Mode Inheritance Tests ====================
    // Tests use generate#DteFromInvoice (the invoice→DTE path) which sets montosBrutos on the invoice

    def "012 - montosBrutos field is persisted as Y for Boleta (type 39)"() {
        when: "Create a sales invoice for Boleta generation"
        Map invoiceResult = ec.service.sync().name("mantle.account.InvoiceServices.create#Invoice")
            .parameters([
                fromPartyId: testIssuerPartyId,
                toPartyId: testReceiverPartyId,
                invoiceTypeEnumId: "InvoiceSales",
                statusId: "InvoiceInProcess",
                currencyUomId: "CLP",
                invoiceDate: ec.user.nowTimestamp
            ]).call()
        String invoiceId = invoiceResult.invoiceId
        if (invoiceId) createdInvoiceIds.add(invoiceId)

        ec.service.sync().name("create#mantle.account.invoice.InvoiceItem")
            .parameters([invoiceId: invoiceId, itemTypeEnumId: "ItemSales",
                description: "Test Boleta Item", quantity: 2, amount: 5950]).call()

        // Add IVA to invoice (generate#DteFromInvoice expects invoiceTotal to include tax)
        ec.service.sync().name("mchile.TaxServices.calculate#SalesTaxForInvoice")
            .parameters([invoiceId: invoiceId]).call()

        then: "Invoice should be created"
        invoiceId != null
        !ec.message.hasError()

        when: "Generate Boleta (Ftdt-39) via generate#DteFromInvoice"
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice")
            .parameters([invoiceId: invoiceId, fiscalTaxDocumentTypeEnumId: "Ftdt-39", sendToSii: false]).call()

        if (result?.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        if (ec.message.hasError()) logger.error("Boleta generation errors: ${ec.message.getErrorsString()}")

        then: "Boleta should be generated without errors"
        !ec.message.hasError()
        result.fiscalTaxDocumentId

        when: "Reload the invoice to check montosBrutos"
        EntityValue invoice = ec.entity.find("mantle.account.invoice.Invoice")
            .condition("invoiceId", invoiceId).one()

        then: "montosBrutos should be 'Y' for Boleta (always gross mode)"
        invoice != null
        invoice.montosBrutos == 'Y'
    }

    def "013 - montosBrutos field is persisted as N for Factura (type 33)"() {
        when: "Create a sales invoice for Factura generation"
        Map invoiceResult = ec.service.sync().name("mantle.account.InvoiceServices.create#Invoice")
            .parameters([
                fromPartyId: testIssuerPartyId,
                toPartyId: testReceiverPartyId,
                invoiceTypeEnumId: "InvoiceSales",
                statusId: "InvoiceInProcess",
                currencyUomId: "CLP",
                invoiceDate: ec.user.nowTimestamp
            ]).call()
        String invoiceId = invoiceResult.invoiceId
        if (invoiceId) createdInvoiceIds.add(invoiceId)

        ec.service.sync().name("create#mantle.account.invoice.InvoiceItem")
            .parameters([invoiceId: invoiceId, itemTypeEnumId: "ItemSales",
                description: "Test Factura Item", quantity: 2, amount: 5000]).call()

        // Add IVA to invoice (generate#DteFromInvoice expects invoiceTotal to include tax)
        ec.service.sync().name("mchile.TaxServices.calculate#SalesTaxForInvoice")
            .parameters([invoiceId: invoiceId]).call()

        then: "Invoice should be created"
        invoiceId != null
        !ec.message.hasError()

        when: "Generate Factura (Ftdt-33) via generate#DteFromInvoice"
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice")
            .parameters([invoiceId: invoiceId, fiscalTaxDocumentTypeEnumId: "Ftdt-33", sendToSii: false]).call()

        if (result?.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        if (ec.message.hasError()) logger.error("Factura generation errors: ${ec.message.getErrorsString()}")

        then: "Factura should be generated without errors"
        !ec.message.hasError()
        result.fiscalTaxDocumentId

        when: "Reload the invoice to check montosBrutos"
        EntityValue invoice = ec.entity.find("mantle.account.invoice.Invoice")
            .condition("invoiceId", invoiceId).one()

        then: "montosBrutos should be 'N' for Factura (net mode)"
        invoice != null
        invoice.montosBrutos == 'N'
    }

    def "014 - NC from Boleta inherits gross mode (montosBrutos=Y)"() {
        when: "Create and generate a Boleta as the original DTE"
        Map boletaInvResult = ec.service.sync().name("mantle.account.InvoiceServices.create#Invoice")
            .parameters([
                fromPartyId: testIssuerPartyId,
                toPartyId: testReceiverPartyId,
                invoiceTypeEnumId: "InvoiceSales",
                statusId: "InvoiceInProcess",
                currencyUomId: "CLP",
                invoiceDate: ec.user.nowTimestamp
            ]).call()
        String boletaInvoiceId = boletaInvResult.invoiceId
        if (boletaInvoiceId) createdInvoiceIds.add(boletaInvoiceId)

        ec.service.sync().name("create#mantle.account.invoice.InvoiceItem")
            .parameters([invoiceId: boletaInvoiceId, itemTypeEnumId: "ItemSales",
                description: "Original Boleta Item", quantity: 1, amount: 10000]).call()

        ec.service.sync().name("mchile.TaxServices.calculate#SalesTaxForInvoice")
            .parameters([invoiceId: boletaInvoiceId]).call()

        Map boletaResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice")
            .parameters([invoiceId: boletaInvoiceId, fiscalTaxDocumentTypeEnumId: "Ftdt-39", sendToSii: false]).call()

        if (boletaResult?.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(boletaResult.fiscalTaxDocumentId)

        then: "Boleta should be generated"
        !ec.message.hasError()
        boletaResult.fiscalTaxDocumentId

        when: "Get the Boleta's folio and verify montosBrutos='Y'"
        EntityValue boletaFtd = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", boletaResult.fiscalTaxDocumentId).one()
        String boletaFolio = boletaFtd.fiscalTaxDocumentNumber.toString()

        EntityValue boletaInvoice = ec.entity.find("mantle.account.invoice.Invoice")
            .condition("invoiceId", boletaInvoiceId).one()

        then: "Boleta invoice should have montosBrutos='Y'"
        boletaFolio != null
        boletaInvoice?.montosBrutos == 'Y'

        when: "Create NC (CreditMemo) referencing the Boleta"
        ec.message.clearAll()

        Map ncInvoiceResult = ec.service.sync().name("mantle.account.InvoiceServices.create#Invoice")
            .parameters([
                fromPartyId: testReceiverPartyId,
                toPartyId: testIssuerPartyId,
                invoiceTypeEnumId: "InvoiceCreditMemo",
                statusId: "InvoiceIncoming",
                currencyUomId: "CLP",
                invoiceDate: ec.user.nowTimestamp
            ]).call()
        String ncInvoiceId = ncInvoiceResult.invoiceId
        if (ncInvoiceId) createdInvoiceIds.add(ncInvoiceId)

        ec.service.sync().name("create#mantle.account.invoice.InvoiceItem")
            .parameters([invoiceId: ncInvoiceId, itemTypeEnumId: "ItemSales",
                description: "NC - Anula Boleta", quantity: 1, amount: 10000]).call()

        ec.service.sync().name("create#mchile.dte.ReferenciaDte")
            .parameters([
                invoiceId: ncInvoiceId,
                referenciaTypeEnumId: "RefDteTypeInvoice",
                fiscalTaxDocumentTypeEnumId: "Ftdt-39",
                folio: boletaFolio,
                razonReferencia: "Anula documento",
                fecha: ec.user.nowTimestamp,
                codigoReferenciaEnumId: "MCHRefDteCodeAnula"
            ]).call()

        then: "NC invoice should be created"
        ncInvoiceId != null
        !ec.message.hasError()

        when: "Generate NC (Ftdt-61) via generate#DteFromInvoice"
        ec.message.clearAll()

        Map ncResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice")
            .parameters([invoiceId: ncInvoiceId, fiscalTaxDocumentTypeEnumId: "Ftdt-61",
                sendToSii: false]).call()

        if (ncResult?.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(ncResult.fiscalTaxDocumentId)
        if (ec.message.hasError()) logger.error("NC generation errors: ${ec.message.getErrorsString()}")

        then: "NC should be generated without errors"
        !ec.message.hasError()
        ncResult.fiscalTaxDocumentId

        when: "Verify NC invoice inherited montosBrutos='Y' from Boleta"
        EntityValue ncInvoice = ec.entity.find("mantle.account.invoice.Invoice")
            .condition("invoiceId", ncInvoiceId).one()

        then: "NC invoice should inherit gross mode from referenced Boleta"
        ncInvoice != null
        ncInvoice.montosBrutos == 'Y'
    }

    def "015 - NC from Factura uses net mode (montosBrutos=N)"() {
        when: "Create and generate a Factura as the original DTE"
        Map facturaInvResult = ec.service.sync().name("mantle.account.InvoiceServices.create#Invoice")
            .parameters([
                fromPartyId: testIssuerPartyId,
                toPartyId: testReceiverPartyId,
                invoiceTypeEnumId: "InvoiceSales",
                statusId: "InvoiceInProcess",
                currencyUomId: "CLP",
                invoiceDate: ec.user.nowTimestamp
            ]).call()
        String facturaInvoiceId = facturaInvResult.invoiceId
        if (facturaInvoiceId) createdInvoiceIds.add(facturaInvoiceId)

        ec.service.sync().name("create#mantle.account.invoice.InvoiceItem")
            .parameters([invoiceId: facturaInvoiceId, itemTypeEnumId: "ItemSales",
                description: "Original Factura Item", quantity: 1, amount: 10000]).call()

        ec.service.sync().name("mchile.TaxServices.calculate#SalesTaxForInvoice")
            .parameters([invoiceId: facturaInvoiceId]).call()

        Map facturaResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice")
            .parameters([invoiceId: facturaInvoiceId, fiscalTaxDocumentTypeEnumId: "Ftdt-33", sendToSii: false]).call()

        if (facturaResult?.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(facturaResult.fiscalTaxDocumentId)

        then: "Factura should be generated"
        !ec.message.hasError()
        facturaResult.fiscalTaxDocumentId

        when: "Get the Factura's folio and verify montosBrutos='N'"
        EntityValue facturaFtd = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", facturaResult.fiscalTaxDocumentId).one()
        String facturaFolio = facturaFtd.fiscalTaxDocumentNumber.toString()

        EntityValue facturaInvoice = ec.entity.find("mantle.account.invoice.Invoice")
            .condition("invoiceId", facturaInvoiceId).one()

        then: "Factura invoice should have montosBrutos='N'"
        facturaFolio != null
        facturaInvoice?.montosBrutos == 'N'

        when: "Create NC (CreditMemo) referencing the Factura"
        ec.message.clearAll()

        Map ncInvoiceResult = ec.service.sync().name("mantle.account.InvoiceServices.create#Invoice")
            .parameters([
                fromPartyId: testReceiverPartyId,
                toPartyId: testIssuerPartyId,
                invoiceTypeEnumId: "InvoiceCreditMemo",
                statusId: "InvoiceIncoming",
                currencyUomId: "CLP",
                invoiceDate: ec.user.nowTimestamp
            ]).call()
        String ncInvoiceId = ncInvoiceResult.invoiceId
        if (ncInvoiceId) createdInvoiceIds.add(ncInvoiceId)

        ec.service.sync().name("create#mantle.account.invoice.InvoiceItem")
            .parameters([invoiceId: ncInvoiceId, itemTypeEnumId: "ItemSales",
                description: "NC - Anula Factura", quantity: 1, amount: 10000]).call()

        ec.service.sync().name("create#mchile.dte.ReferenciaDte")
            .parameters([
                invoiceId: ncInvoiceId,
                referenciaTypeEnumId: "RefDteTypeInvoice",
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                folio: facturaFolio,
                razonReferencia: "Anula documento",
                fecha: ec.user.nowTimestamp,
                codigoReferenciaEnumId: "MCHRefDteCodeAnula"
            ]).call()

        then: "NC invoice should be created"
        ncInvoiceId != null
        !ec.message.hasError()

        when: "Generate NC (Ftdt-61) via generate#DteFromInvoice"
        ec.message.clearAll()

        Map ncResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice")
            .parameters([invoiceId: ncInvoiceId, fiscalTaxDocumentTypeEnumId: "Ftdt-61",
                sendToSii: false]).call()

        if (ncResult?.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(ncResult.fiscalTaxDocumentId)
        if (ec.message.hasError()) logger.error("NC generation errors: ${ec.message.getErrorsString()}")

        then: "NC should be generated without errors"
        !ec.message.hasError()
        ncResult.fiscalTaxDocumentId

        when: "Verify NC invoice inherited montosBrutos='N' from Factura"
        EntityValue ncInvoice = ec.entity.find("mantle.account.invoice.Invoice")
            .condition("invoiceId", ncInvoiceId).one()

        then: "NC invoice should inherit net mode from referenced Factura"
        ncInvoice != null
        ncInvoice.montosBrutos == 'N'
    }

    // ==================== Infrastructure ====================

    private void initializeTestData() {
        ec.artifactExecution.disableAuthz()
        try {
            String testPartyId = "TEST_NETBRUTO_ISSUER_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: testPartyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()

            ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: testPartyId, organizationName: "Test Net/Bruto Equivalence Organization"]).call()

            if (ec.message.hasError()) {
                ec.message.clearErrors()
                throw new Exception("Could not create test party")
            }

            testIssuerPartyId = testPartyId

            ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: testIssuerPartyId, roleTypeId: "OrgInternal"]).call()

            // Bypass check#Rut EECA: duplicate RUT may exist from other test classes with incomplete cleanup
            boolean wasDisabled = ec.artifactExecution.disableEntityEca()
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: testIssuerPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: "55555555-5"]).call()
            if (!wasDisabled) ec.artifactExecution.enableEntityEca()

            ec.service.sync().name("create#mchile.dte.PartyDteParams")
                .parameters([
                    partyId: testIssuerPartyId,
                    razonSocialOrganizacion: "Test Net/Bruto Equivalence Organization",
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
            String testRecvId = "TEST_NETBRUTO_RECV_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: testRecvId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()

            ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: testRecvId, organizationName: "Test Receiver Organization"]).call()

            if (ec.message.hasError()) {
                ec.message.clearErrors()
                throw new Exception("Could not create test receiver party")
            }

            ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: testRecvId, roleTypeId: "Customer"]).call()

            this.testReceiverPartyId = testRecvId

            // Bypass check#Rut EECA: duplicate RUT may exist from other test classes with incomplete cleanup
            wasDisabled = ec.artifactExecution.disableEntityEca()
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: testReceiverPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: "88888888-8"]).call()
            if (!wasDisabled) ec.artifactExecution.enableEntityEca()

            if (ec.message.hasError()) {
                ec.message.clearErrors()
            }

            // Create Party Giro for receiver (required for NC generation via generate#DteFromInvoice)
            ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([giroId: testReceiverPartyId + "-GIRO", partyId: testReceiverPartyId, isPrimary: "Y", description: "Giro Receptor Prueba"]).call()

            if (ec.message.hasError()) { ec.message.clearErrors() }

            // Create PostalTax address for receiver (required by get#ReceiverInfo for Factura type 33)
            Map cmResult = ec.service.sync().name("mantle.party.ContactServices.create#PostalAddress")
                .parameters([
                    partyId: testReceiverPartyId,
                    contactMechPurposeId: "PostalTax",
                    address1: "Test Street 123",
                    city: "Santiago",
                    stateProvinceGeoId: "CHL_13123",
                    countryGeoId: "CHL",
                    postalCode: "8320000"
                ]).call()

            if (ec.message.hasError()) { ec.message.clearErrors() }

            // Generate CAFs for Boleta (tipo 39), Factura (tipo 33), and Nota de Credito (tipo 61)
            generateTestCaf("39", "Ftdt-39")
            generateTestCaf("33", "Ftdt-33")
            generateTestCaf("61", "Ftdt-61")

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
        <RE>55555555-5</RE>
        <RS>Test Net/Bruto Equivalence Organization</RS>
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
        String rutNoDv = "55555555"
        String rut = "55555555-5"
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
                subjectDN: "CN=Test DTE Certificate,O=Test Net/Bruto Organization,C=CL",
                personRut: "11111111-1",
                issuerRut: "55555555-5",
                password: "test123",
                alias: "test-netbruto-cert"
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
            // Clean up created invoices and their items
            for (String invoiceId in createdInvoiceIds) {
                ec.entity.find("mantle.account.invoice.InvoiceItem")
                    .condition("invoiceId", invoiceId).deleteAll()
                ec.entity.find("mchile.dte.ReferenciaDte")
                    .condition("invoiceId", invoiceId).deleteAll()
                ec.entity.find("mantle.account.invoice.Invoice")
                    .condition("invoiceId", invoiceId).deleteAll()
            }

            for (String fiscalTaxDocumentId in createdFiscalTaxDocumentIds) {
                ec.entity.find("mchile.dte.FiscalTaxDocumentContent")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.FiscalTaxDocumentAttributes")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.ReferenciaDte")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId)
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