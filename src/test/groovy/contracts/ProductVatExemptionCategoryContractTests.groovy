package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

/* Data-contract test for `product-vat-exemption-category`.
   See runtime/component/MoquiChile/.agent-os/contracts/product-vat-exemption-category.yml

   Verifies the canonical read mchile.sii.dte.DteInternalServices.check#Afecto
   (in: productId, issuerPartyId; out: afecto Boolean) enforces the contract precedence:
   - a dated ProductCategoryMember linking productId -> ClVatTaxExento  => afecto=false (exento)
   - a dated ProductCategoryMember linking productId -> ClVatTaxAfecto  => afecto=true  (afecto)
     ...and membership OVERRIDES the per-issuer moit.dte.ProductDefaultIsExento default.
   - with NO membership (or null productId): afecto=true UNLESS the issuer's
     moit.dte.ProductDefaultIsExento PartySetting value == 'true'.
   - the PartySettingType moit.dte.ProductDefaultIsExento exists with defaultValue 'false'.

   Covers the three contract invariants:
   - membership-drives-afecto       -> membershipOverridesDefault
   - default-on-no-membership       -> fallsBackToIssuerDefault
   - default-setting-type-exists-false -> defaultSettingTypeIsFalse

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/DteSentRecStatusContractTests.groovy and
   contracts/DteProcessingStatusChangeReasonContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec()
   Feature methods that write entities wrap them in ec.transaction.begin/rollback (rolled back in a
   cleanup: block, since the surrounding suite does not roll back between tests). */

class ProductVatExemptionCategoryContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(ProductVatExemptionCategoryContractTests.class)
    @Shared ExecutionContext ec
    // Synthetic, self-contained fixtures created in each rolled-back transaction so the test does not
    // depend on demo membership rows. The issuer Party is created so the PartySetting FK is satisfied.
    @Shared String testProductId = 'TEST_VAT_PROD'
    @Shared String testIssuerPartyId = 'TEST_VAT_ISSUER'

    def setupSpec() {
        // init the framework, get the ec
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE); jhp is a
        // dev-only account not present in the test DB. Authorization is disabled in setup().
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

    private Boolean callCheckAfecto(String productId, String issuerPartyId) {
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.check#Afecto")
                .parameters([productId: productId, issuerPartyId: issuerPartyId])
                .call()
        assert !ec.message.hasError()
        return (Boolean) result.afecto
    }

    private void createIssuerParty() {
        // Minimal Party (Organization role not required: check#Afecto only reads PartySetting by partyId).
        ec.entity.makeValue("mantle.party.Party")
                .setAll([partyId: testIssuerPartyId, partyTypeEnumId: 'PtyOrganization'])
                .create()
    }

    private void createProduct() {
        ec.entity.makeValue("mantle.product.Product")
                .setAll([productId: testProductId, productName: 'VAT Contract Test Product',
                         productTypeEnumId: 'PtService', ownerPartyId: '_NA_'])
                .create()
    }

    private void createCategoryMember(String productCategoryId) {
        // Dated membership: fromDate in the past so check#Afecto's <date-filter/> matches it.
        ec.entity.makeValue("mantle.product.category.ProductCategoryMember")
                .setAll([productId: testProductId, productCategoryId: productCategoryId,
                         fromDate: new Timestamp(0L)])
                .create()
    }

    private void setIssuerExentoDefault(String value) {
        // Per-issuer moit.dte.ProductDefaultIsExento PartySetting (PK: partyId + partySettingTypeId).
        ec.entity.makeValue("mantle.party.PartySetting")
                .setAll([partyId: testIssuerPartyId,
                         partySettingTypeId: 'moit.dte.ProductDefaultIsExento',
                         settingValue: value])
                .create()
    }

    private void callSetAfecto(String productId, boolean afecto) {
        ec.message.clearAll()
        ec.service.sync().name("mchile.sii.dte.DteInternalServices.set#Afecto")
                .parameters([productId: productId, afecto: afecto])
                .call()
        assert !ec.message.hasError()
    }

    private boolean hasCurrentMembership(String productId, String productCategoryId) {
        // Mirrors check#Afecto's <date-filter/>: a row whose [fromDate, thruDate) window contains now.
        return ec.entity.find("mantle.product.category.ProductCategoryMember")
                .condition("productId", productId)
                .condition("productCategoryId", productCategoryId)
                .conditionDate("fromDate", "thruDate", ec.user.nowTimestamp)
                .count() > 0
    }

    def "setAfectoMaintainsMutualExclusivity"() {
        given: "a product + issuer in a rolled-back transaction"
        boolean txBegun = ec.transaction.begin(null)
        createIssuerParty()
        createProduct()

        when: "set#Afecto(afecto:true)"
        callSetAfecto(testProductId, true)

        then: "the product is a current member of ClVatTaxAfecto only, and check#Afecto returns true"
        hasCurrentMembership(testProductId, 'ClVatTaxAfecto')
        !hasCurrentMembership(testProductId, 'ClVatTaxExento')
        callCheckAfecto(testProductId, testIssuerPartyId) == true

        when: "set#Afecto(afecto:false) flips the product to exento"
        callSetAfecto(testProductId, false)

        then: "the afecto membership is expired, exento is now current, and check#Afecto returns false"
        hasCurrentMembership(testProductId, 'ClVatTaxExento')
        !hasCurrentMembership(testProductId, 'ClVatTaxAfecto')
        callCheckAfecto(testProductId, testIssuerPartyId) == false

        cleanup: "roll back so no Party/Product/membership persists"
        if (txBegun) ec.transaction.rollback("Test cleanup - rolling back contract test rows", null)
    }

    def "membershipOverridesDefault"() {
        given: "a product + issuer, exercising both membership directions against the opposing default"
        boolean txBegun = ec.transaction.begin(null)
        createIssuerParty()
        createProduct()

        when: "(a) product is a member of ClVatTaxExento while the issuer default is afecto (no setting => 'false')"
        createCategoryMember('ClVatTaxExento')
        Boolean afectoWhenExentoMember = callCheckAfecto(testProductId, testIssuerPartyId)

        then: "exento membership wins over the afecto default => afecto=false"
        afectoWhenExentoMember == false

        when: "(b) product is a member of ClVatTaxAfecto while the issuer default is exento ('true')"
        // Remove the exento membership and switch to afecto membership for the same product.
        ec.entity.find("mantle.product.category.ProductCategoryMember")
                .condition("productId", testProductId)
                .condition("productCategoryId", "ClVatTaxExento")
                .deleteAll()
        createCategoryMember('ClVatTaxAfecto')
        setIssuerExentoDefault('true')
        Boolean afectoWhenAfectoMember = callCheckAfecto(testProductId, testIssuerPartyId)

        then: "afecto membership wins over the exento default => afecto=true"
        afectoWhenAfectoMember == true

        cleanup: "roll back so no Party/Product/membership/setting persists"
        if (txBegun) ec.transaction.rollback("Test cleanup - rolling back contract test rows", null)
    }

    def "fallsBackToIssuerDefault"() {
        given: "a product with NO ClVatTax* membership and an issuer, in a rolled-back transaction"
        boolean txBegun = ec.transaction.begin(null)
        createIssuerParty()
        createProduct()

        when: "(a) the issuer has no exento setting (default resolves to 'false')"
        Boolean afectoDefaultFalse = callCheckAfecto(testProductId, testIssuerPartyId)

        then: "no membership + default afecto => afecto=true"
        afectoDefaultFalse == true

        when: "(b) the issuer's moit.dte.ProductDefaultIsExento PartySetting is 'true'"
        setIssuerExentoDefault('true')
        Boolean afectoDefaultTrue = callCheckAfecto(testProductId, testIssuerPartyId)

        then: "no membership + default exento => afecto=false"
        afectoDefaultTrue == false

        when: "(c) productId is null (no product at all), default exento ('true') still in place"
        Boolean afectoNullProductDefaultTrue = callCheckAfecto(null, testIssuerPartyId)

        then: "null productId honours the exento default => afecto=false"
        afectoNullProductDefaultTrue == false

        when: "(c continued) productId is null but the issuer default is afecto ('false')"
        ec.entity.find("mantle.party.PartySetting")
                .condition("partyId", testIssuerPartyId)
                .condition("partySettingTypeId", "moit.dte.ProductDefaultIsExento")
                .deleteAll()
        Boolean afectoNullProductDefaultFalse = callCheckAfecto(null, testIssuerPartyId)

        then: "null productId honours the afecto default => afecto=true"
        afectoNullProductDefaultFalse == true

        cleanup: "roll back so no Party/Product/setting persists"
        if (txBegun) ec.transaction.rollback("Test cleanup - rolling back contract test rows", null)
    }

    def "defaultSettingTypeIsFalse"() {
        when: "the seed PartySettingType moit.dte.ProductDefaultIsExento is loaded (no writes)"
        EntityValue settingType = ec.entity.find("mantle.party.PartySettingType")
                .condition("partySettingTypeId", "moit.dte.ProductDefaultIsExento")
                .one()

        then: "it exists and its defaultValue is 'false' (afecto by default)"
        settingType != null
        settingType.defaultValue == 'false'
    }
}
