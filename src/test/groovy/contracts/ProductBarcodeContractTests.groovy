package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `product-barcode-identification`.
   See runtime/component/MoquiChile/.agent-os/contracts/product-barcode-identification.yml

   A product barcode is a mantle.product.ProductIdentification row whose productIdTypeEnumId is one of
   the framework ProductIdentificationType enums PidtEan / PidtUpca / PidtCode39, with idValue holding
   the scanned code. Zxing scanner format strings (EAN_13, UPC_A, CODE_39) are translated to those
   enum ids before write/read, and the barcode resolves a productId for POS scan-to-cart.

   NOTE on namespace: the barcode services live in file service/mchile/ProductServices.xml. There is no
   service/tfpos/ directory, so the resolvable service names are moit.erp.pos.ProductServices.* (the location
   path is derived from the namespace before the last dot). The `tfpos.ProductServices.*` prefix seen at
   some production call sites is drift recorded separately; these tests invoke the services by their
   actually-resolvable moit.erp.pos.ProductServices.* names.

   Covers the three contract invariants:
   - zxing-type-maps-to-pidt-enum     -> zxingTypeTranslation
   - barcode-write-uses-pidt-type     -> barcodeWriteUsesPidtType
   - barcode-read-resolves-productid  -> barcodeReadResolvesProductId

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/ProductVatExemptionCategoryContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec()
   Feature methods that write entities wrap them in ec.transaction.begin/rollback (rolled back in a
   cleanup: block, since the surrounding suite does not roll back between tests).

   Fixtures use UNIQUE productId / idValue prefixes (TEST_BC_*) to avoid collisions with the ~40-class
   MoquiChileSuite. ownerPartyId '_NA_' is the framework no-op party used as a minimal Product owner. */

class ProductBarcodeContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(ProductBarcodeContractTests.class)
    @Shared ExecutionContext ec
    // Synthetic, self-contained fixtures created in each rolled-back transaction so the test does not
    // depend on demo barcode rows. Unique TEST_BC_* prefix avoids collisions with the wider suite.
    @Shared String testProductId = 'TEST_BC_PROD'
    @Shared String barcodeDefaultIdValue = 'TEST_BC_VAL_DEFAULT'
    @Shared String barcodeCode39IdValue = 'TEST_BC_VAL_CODE39'
    @Shared String barcodeReadIdValue = 'TEST_BC_VAL_READ'

    def setupSpec() {
        // init the framework, get the ec
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE); authorization is
        // disabled in setup() regardless.
        ec.user.loginUser("john.doe", "moqui")
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.artifactExecution.disableAuthz()
        ec.message.clearAll()
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
    }

    private String translateZxing(String zxingType) {
        ec.message.clearAll()
        Map result = ec.service.sync().name("moit.erp.pos.ProductServices.translate#ZxingBarcodeType")
                .parameters([zxingType: zxingType])
                .call()
        assert !ec.message.hasError()
        return (String) result.moquiType
    }

    private void createProduct() {
        // Minimal Product: productId + productTypeEnumId + ownerPartyId. '_NA_' is the framework
        // no-op party (mirrors the ownerPartyId used by ProductVatExemptionCategoryContractTests).
        ec.entity.makeValue("mantle.product.Product")
                .setAll([productId: testProductId, productName: 'Barcode Contract Test Product',
                         productTypeEnumId: 'PtService', ownerPartyId: '_NA_'])
                .create()
    }

    private void addBarcode(Map params) {
        ec.message.clearAll()
        ec.service.sync().name("moit.erp.pos.ProductServices.add#Barcode").parameters(params).call()
        assert !ec.message.hasError()
    }

    private EntityValue findIdentificationByValue(String idValue) {
        return ec.entity.find("mantle.product.ProductIdentification")
                .condition("idValue", idValue)
                .one()
    }

    def "zxingTypeTranslation"() {
        when: "each known Zxing format string is translated, plus one unknown"
        String ean13 = translateZxing('EAN_13')
        String upca = translateZxing('UPC_A')
        String code39 = translateZxing('CODE_39')
        String unknown = translateZxing('QR_CODE')

        then: "EAN_13/UPC_A/CODE_39 map to PidtEan/PidtUpca/PidtCode39 and an unknown type yields null"
        ean13 == 'PidtEan'
        upca == 'PidtUpca'
        code39 == 'PidtCode39'
        unknown == null
    }

    def "barcodeWriteUsesPidtType"() {
        given: "a product, in a rolled-back transaction"
        boolean txBegun = ec.transaction.begin(null)
        createProduct()

        when: "(a) add#Barcode is called with NO type (default 'PidtEan')"
        addBarcode([productId: testProductId, idValue: barcodeDefaultIdValue])
        EntityValue pidDefault = findIdentificationByValue(barcodeDefaultIdValue)

        then: "the ProductIdentification row carries productIdTypeEnumId PidtEan"
        pidDefault != null
        pidDefault.productId == testProductId
        pidDefault.productIdTypeEnumId == 'PidtEan'

        when: "(b) add#Barcode is called with explicit type 'PidtCode39' and a different idValue"
        addBarcode([productId: testProductId, idValue: barcodeCode39IdValue, type: 'PidtCode39'])
        EntityValue pidCode39 = findIdentificationByValue(barcodeCode39IdValue)

        then: "the ProductIdentification row carries productIdTypeEnumId PidtCode39"
        pidCode39 != null
        pidCode39.productId == testProductId
        pidCode39.productIdTypeEnumId == 'PidtCode39'

        and: "both type enum values are genuine ProductIdentificationType enums (not arbitrary strings)"
        EntityValue eanType = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumId", 'PidtEan').one()
        EntityValue code39Type = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumId", 'PidtCode39').one()
        eanType != null
        eanType.enumTypeId == 'ProductIdentificationType'
        code39Type != null
        code39Type.enumTypeId == 'ProductIdentificationType'

        cleanup: "roll back so no Product/ProductIdentification persists"
        if (txBegun) ec.transaction.rollback("Test cleanup - rolling back contract test rows", null)
    }

    def "barcodeReadResolvesProductId"() {
        given: "a product with a barcode written via add#Barcode, in a rolled-back transaction"
        boolean txBegun = ec.transaction.begin(null)
        createProduct()
        addBarcode([productId: testProductId, idValue: barcodeReadIdValue])

        when: "(a) the canonical read get#ProductIdByBarcode resolves the scanned barcode"
        ec.message.clearAll()
        Map readResult = ec.service.sync().name("moit.erp.pos.ProductServices.get#ProductIdByBarcode")
                .parameters([barcode: barcodeReadIdValue])
                .call()

        then: "it returns the correct productId"
        !ec.message.hasError()
        readResult.productId == testProductId

        when: "(b) the same ProductIdentification is findable by idValue alone"
        // moit.erp.pos.SaleServices.add#OrderItemByBarcode (SaleServices.xml:70-85) hand-rolls its own
        // entity-find-one ProductIdentification by idValue: it does NOT call get#ProductIdByBarcode
        // and skips Zxing type translation. That is a known, accepted gap (NOT fixed in this loop),
        // so this test verifies POS resolution by idValue directly rather than building a full POS
        // Order/ProductStore fixture.
        EntityValue pidByValue = findIdentificationByValue(barcodeReadIdValue)

        then: "the by-idValue lookup (what add#OrderItemByBarcode performs internally) resolves the productId"
        pidByValue != null
        pidByValue.productId == testProductId

        cleanup: "roll back so no Product/ProductIdentification persists"
        if (txBegun) ec.transaction.rollback("Test cleanup - rolling back contract test rows", null)
    }
}
