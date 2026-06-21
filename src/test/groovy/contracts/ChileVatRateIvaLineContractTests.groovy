package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `chile-vat-rate-iva-line`
   (.agent-os/contracts/chile-vat-rate-iva-line.yml).

   The Chilean IVA fact has two coupled parts:

     1. The rate constant is 19% (0.19), centralized in mchile.TaxServices.get#VatTaxRate
        (TaxServices.xml:60-70; out param taxRate=0.19). It is the SINGLE source for every
        IVA computation — callers must obtain it from this service, never hard-code `* 0.19`.

     2. The VAT amount is materialized as a DEDICATED line — an InvoiceItem (or OrderItem)
        whose itemTypeEnumId='ItemVatTax' and taxAuthorityId='CL_SII', description 'IVA' —
        never folded into a product line. For invoices it is written by
        mchile.TaxServices.calculate#SalesTaxForInvoice (TaxServices.xml:116-151): that
        service entity-deletes any prior ItemSalesTax/ItemVatTax lines (123-126) BEFORE
        creating the new one (147-148), so AT MOST ONE ItemVatTax line exists per invoice.

   Three runtime invariants are pinned here (the "no source hard-codes * 0.19" half of the
   rate invariant is a source-scan property, not a runtime unit test — see the contract's
   `findings`):

     - vatRateIsCanonicalNineteen   -> get#VatTaxRate returns 0.19 (canonical rate).
     - vatLineHasItemVatTaxAndClSii -> a VAT line written by calculate#SalesTaxForInvoice
                                       has itemTypeEnumId='ItemVatTax' and taxAuthorityId='CL_SII'.
     - recomputeYieldsSingleVatLine -> recomputing tax for an invoice that already has a VAT
                                       line yields EXACTLY ONE ItemVatTax line (prior deleted).

   FIXTURE (MINIMAL). calculate#SalesTaxForInvoice (TaxServices.xml:116-151) only needs an
   Invoice that has InvoiceItem rows: it iterates the items, asks check#Afecto whether each
   counts as taxable, sums the afecto net, and writes one ItemVatTax line. check#Afecto
   (DteInternalServices.xml:761-794) treats an item with productId == null as AFECTO unless
   the issuer party carries PartySetting moit.dte.ProductDefaultIsExento='true' (we set no
   such setting). It does NOT require the parties to have RUTs, OrgInternal roles, tax
   addresses, certificates, or CAFs — so unlike InvoiceGrossNetModeContractTests (which drives
   the full generate#DteFromInvoice path), this test needs only two bare Party records (FK
   targets for Invoice.fromPartyId/toPartyId) plus an Invoice with one ItemSales item. No RUTs
   are created (so the check#Rut DV EECA is never engaged).

   Sequenced-id base 88000 (Party + Invoice) is unique to this class (90000/96000/97000/98000
   are taken by sibling tests). Shared parties are committed in setupSpec and torn down in
   cleanupSpec; per-test invoices/items live inside the per-test transaction and disappear on
   rollback. Login "john.doe"/"moqui" (shared moit-test user) + disableAuthz(). */

class ChileVatRateIvaLineContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(ChileVatRateIvaLineContractTests.class)
    @Shared ExecutionContext ec

    @Shared String testIssuerPartyId
    @Shared String testReceiverPartyId

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()

        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 88000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.account.invoice.Invoice", 88000, 10)

        initializeTestData()
    }

    def cleanupSpec() {
        cleanupTestData()

        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")
        ec.entity.tempResetSequencedIdPrimary("mantle.account.invoice.Invoice")

        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
        ec.transaction.rollback("test cleanup", null)
    }

    // ==================== Contract invariants ====================

    def "vatRateIsCanonicalNineteen"() {
        // Invariant vat-rate-is-canonical-19: the 19% IVA rate is centralized in get#VatTaxRate
        // and is the single source for every IVA computation. Trivial — no fixture needed.

        when: "Calling the canonical rate service"
        Map result = ec.service.sync().name("mchile.TaxServices.get#VatTaxRate").call()

        then: "It returns 0.19 without error"
        !ec.message.hasError()
        (result.taxRate as BigDecimal).compareTo(0.19G) == 0
    }

    def "vatLineHasItemVatTaxAndClSii"() {
        // Invariant vat-line-shape: the VAT line written by calculate#SalesTaxForInvoice is an
        // InvoiceItem with itemTypeEnumId='ItemVatTax' and taxAuthorityId='CL_SII'.

        when: "Create a sales invoice with one afecto item and run the tax calc"
        String invoiceId = createSalesInvoiceWithOneAfectoItem("Afecto item", 1, 10000)
        ec.service.sync().name("mchile.TaxServices.calculate#SalesTaxForInvoice")
            .parameters([invoiceId: invoiceId]).call()

        then: "Tax established without error"
        !ec.message.hasError()

        when: "Locate the materialized VAT line"
        EntityValue vatLine = ec.entity.find("mantle.account.invoice.InvoiceItem")
            .condition("invoiceId", invoiceId)
            .condition("itemTypeEnumId", "ItemVatTax")
            .one()

        then: "It exists with the canonical Chilean VAT shape"
        vatLine != null
        vatLine.itemTypeEnumId == "ItemVatTax"
        vatLine.taxAuthorityId == "CL_SII"
    }

    def "recomputeYieldsSingleVatLine"() {
        // Invariant single-vat-line-per-doc: recomputing tax for an invoice that already has a VAT
        // line yields EXACTLY ONE ItemVatTax line (calculate#SalesTaxForInvoice deletes the prior
        // ItemSalesTax/ItemVatTax lines before creating the new one).

        when: "Create a sales invoice with one afecto item and run the tax calc TWICE"
        String invoiceId = createSalesInvoiceWithOneAfectoItem("Afecto item", 1, 10000)
        ec.service.sync().name("mchile.TaxServices.calculate#SalesTaxForInvoice")
            .parameters([invoiceId: invoiceId]).call()
        ec.service.sync().name("mchile.TaxServices.calculate#SalesTaxForInvoice")
            .parameters([invoiceId: invoiceId]).call()

        then: "No error and EXACTLY ONE ItemVatTax line exists for the invoice"
        !ec.message.hasError()
        long vatLineCount = ec.entity.find("mantle.account.invoice.InvoiceItem")
            .condition("invoiceId", invoiceId)
            .condition("itemTypeEnumId", "ItemVatTax")
            .count()
        vatLineCount == 1L
    }

    // ==================== Helper methods ====================

    /** Create a sales invoice with one afecto (taxable) item; tax calc is the caller's responsibility. */
    private String createSalesInvoiceWithOneAfectoItem(String itemDescription, BigDecimal quantity, BigDecimal amount) {
        Map invResult = ec.service.sync().name("mantle.account.InvoiceServices.create#Invoice")
            .parameters([
                fromPartyId: testIssuerPartyId,
                toPartyId: testReceiverPartyId,
                invoiceTypeEnumId: "InvoiceSales",
                statusId: "InvoiceInProcess",
                currencyUomId: "CLP",
                invoiceDate: ec.user.nowTimestamp
            ]).call()
        String invoiceId = invResult.invoiceId

        // productId is omitted on purpose: check#Afecto treats a null-product item as afecto
        // (no moit.dte.ProductDefaultIsExento setting on the issuer party), so this item is taxed.
        ec.service.sync().name("create#mantle.account.invoice.InvoiceItem")
            .parameters([invoiceId: invoiceId, itemTypeEnumId: "ItemSales",
                description: itemDescription, quantity: quantity, amount: amount]).call()
        return invoiceId
    }

    // ==================== Fixture infrastructure ====================

    private void initializeTestData() {
        ec.artifactExecution.disableAuthz()
        try {
            String issuerId = "TEST_VATLINE_ISSUER_${System.currentTimeMillis()}"
            ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: issuerId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: issuerId, organizationName: "Test VAT Line Issuer"]).call()
            if (ec.message.hasError()) {
                ec.message.clearErrors()
                throw new Exception("Could not create test issuer party")
            }
            testIssuerPartyId = issuerId

            String recvId = "TEST_VATLINE_RECV_${System.currentTimeMillis()}"
            ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: recvId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: recvId, organizationName: "Test VAT Line Receiver"]).call()
            if (ec.message.hasError()) {
                ec.message.clearErrors()
                throw new Exception("Could not create test receiver party")
            }
            testReceiverPartyId = recvId

            logger.info("Test data initialized: issuer=${testIssuerPartyId}, receiver=${testReceiverPartyId}")
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    private void cleanupTestData() {
        ec.transaction.begin(null)
        ec.artifactExecution.disableAuthz()
        try {
            if (testIssuerPartyId) cleanupPartyDependencies(testIssuerPartyId)
            if (testReceiverPartyId) cleanupPartyDependencies(testReceiverPartyId)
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
        ec.entity.find("mantle.party.Organization").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.Party").condition("partyId", partyId).deleteAll()
    }
}
