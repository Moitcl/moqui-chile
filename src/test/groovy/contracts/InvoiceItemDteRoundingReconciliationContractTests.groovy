package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.math.RoundingMode
import java.sql.Timestamp

/* Data-contract test for `invoice-item-dte-rounding-reconciliation`.
   See runtime/component/MoquiChile/.agent-os/contracts/invoice-item-dte-rounding-reconciliation.yml

   Contract (kind: payload): a CLP DTE detail line carries a rounded integer MontoItem
   (= round(qty*price)). When the persisted InvoiceItem amount*quantity does NOT round
   cleanly to that integer, the per-line rounding remainder is carried as an
   `ItemDteRoundingAdjust` child InvoiceItem so the item lines reconcile to the rounded
   document detail total.

   Writer under test: mchile.sii.dte.DteInternalServices.enforce#RoundedTotalInvoiceItem
   (DteInternalServices.xml:650-702). EXACT signature observed in the service XML:
     in:  invoiceId (required)   -- the ONLY parameter
     out: (none)
   Behaviour:
     1. entity-find-one Invoice; returns immediately if currencyUomId != 'CLP'.
     2. Deletes any existing ItemDteRoundingAdjust lines (+ their OrderItemBilling refs).
     3. Finds top-level (parentItemSeqId is null) non-special InvoiceItems (excludes
        ItemSalesTax / ItemDteRoundingAdjust / ItemDiscount / ItemPromoDiscount /
        ItemSurcharge / ItemExpCommissionFee).
     4. For each such item: itemTotal = quantity*amount, montoItem = round(itemTotal,0,HALF_UP).
        If itemTotal != montoItem it creates an ItemDteRoundingAdjust CHILD line
        (quantity=1, amount = montoItem - itemTotal.setScale(2,HALF_UP),
         parentItemSeqId = the parent item's seqId) so that
         (parent itemTotal + child amount) == montoItem (an integer).
   It reconciles PER PARENT LINE to that line's rounded integer montoItem; it does NOT read
   invoice.invoiceTotal and takes no target total. The document detail total it reconciles to
   is therefore sum(round(qty*amount)) over the parent lines -- an integer.

   This contract is unit-driveable directly from enforce#RoundedTotalInvoiceItem with a
   minimal Invoice + one InvoiceItem; no party/cert/DTE-XML import context is required (the
   service only does entity-find-one on the Invoice and operates on its InvoiceItems).

   Fixture: one CLP InvoiceSales Invoice (statusId InvoiceInProcess) with a single ItemSales
   line quantity=3, amount=33.34 -> itemTotal=100.02, montoItem=round(100.02)=100,
   remainder = 100 - 100.02 = -0.02 (non-zero -> a rounding child is created). After the call,
   sum over all items (parent 100.02 + child -0.02) == 100 == montoItem (integer). The values
   are chosen so the service's setScale(2,HALF_UP) on itemTotal still differs from montoItem
   (avoiding the no-op case where qty*price already has <=2 decimals summing to the integer).

   UNIQUE sequenced-id base for THIS class: 87000 (a free band; existing classes use
   60xxx/64xxx/70-71xxx/75-85xxx/90-98xxx). Reset in cleanupSpec.

   Conventions: extends spock.lang.Specification; login "john.doe"/"moqui"; disableAuthz();
   clearAll() in setup(); per-test transaction begin()/rollback("test cleanup", null). */

class InvoiceItemDteRoundingReconciliationContractTests extends Specification {
    @Shared protected final static Logger logger =
            LoggerFactory.getLogger(InvoiceItemDteRoundingReconciliationContractTests.class)
    @Shared ExecutionContext ec

    static final String ENFORCE = "mchile.sii.dte.DteInternalServices.enforce#RoundedTotalInvoiceItem"

    // create#Invoice requires non-null fromPartyId/toPartyId; two bare org parties are the only
    // fixture needed (enforce#RoundedTotalInvoiceItem itself needs no parties).
    @Shared String fromPartyId
    @Shared String toPartyId

    // Item types the enforce service excludes when summing the "real" parent lines; we exclude
    // the same set (minus ItemDteRoundingAdjust, which we DO include in the reconciliation sum).
    static final List<String> NON_PARENT_TYPES =
            ["ItemSalesTax", "ItemDiscount", "ItemPromoDiscount", "ItemSurcharge", "ItemExpCommissionFee"]

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()

        ec.entity.tempSetSequencedIdPrimary("mantle.account.invoice.Invoice", 87000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 87000, 10)

        ec.transaction.begin(null)
        try {
            fromPartyId = ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyTypeEnumId: "PtyOrganization"]).call().partyId
            toPartyId = ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyTypeEnumId: "PtyOrganization"]).call().partyId
        } finally {
            ec.transaction.commit()
        }
    }

    def cleanupSpec() {
        ec.transaction.begin(null)
        try {
            ec.entity.find("mantle.party.Party").condition("partyId", "in", [fromPartyId, toPartyId]).deleteAll()
        } finally {
            ec.transaction.commit()
        }
        ec.entity.tempResetSequencedIdPrimary("mantle.account.invoice.Invoice")
        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.transaction.rollback("test cleanup", null)
    }

    // ==================== Contract invariants ====================

    def "roundingAdjustItemTypeSeeded"() {
        // rounding-adjust-itemtype-seeded: the ItemType enum the child line FK resolves to is seeded
        // (data/ACADteData.xml line 77). Without it create#mantle.account.invoice.InvoiceItem would
        // fail the itemTypeEnumId FK when the enforce service builds the adjustment line.
        when: "looking up the ItemDteRoundingAdjust enumeration"
        EntityValue enumVal = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumId", "ItemDteRoundingAdjust")
                .condition("enumTypeId", "ItemType")
                .one()

        then: "it exists as an ItemType enumeration"
        enumVal != null
        enumVal.enumId == "ItemDteRoundingAdjust"
        enumVal.enumTypeId == "ItemType"
    }

    def "roundingAdjustReconcilesTotal"() {
        // rounding-adjust-reconciles-total: a CLP invoice whose single item line does NOT sum cleanly
        // to a rounded integer must, after enforce#RoundedTotalInvoiceItem, reconcile to that integer
        // via an ItemDteRoundingAdjust child line.
        given: "a CLP invoice with one item whose qty*amount is non-integer (3 * 33.34 = 100.02)"
        BigDecimal qty = 3 as BigDecimal
        BigDecimal unitAmount = new BigDecimal("33.34")
        BigDecimal itemTotal = qty * unitAmount                              // 100.02
        BigDecimal montoItem = itemTotal.setScale(0, RoundingMode.HALF_UP)   // 100 (the rounded detail target)

        // sanity on the fixture: it must be a genuine off-by-rounding case, AND the service's
        // setScale(2,HALF_UP) path must still differ from montoItem (so a child line IS created).
        assert itemTotal != montoItem
        assert itemTotal.setScale(2, RoundingMode.HALF_UP) != montoItem

        Map invResult = ec.service.sync().name("mantle.account.InvoiceServices.create#Invoice")
                .parameters([
                        invoiceTypeEnumId: "InvoiceSales",
                        statusId: "InvoiceInProcess",
                        fromPartyId: fromPartyId,
                        toPartyId: toPartyId,
                        currencyUomId: "CLP",
                        invoiceDate: ec.user.nowTimestamp
                ]).call()
        String invoiceId = invResult.invoiceId
        assert invoiceId != null

        ec.service.sync().name("create#mantle.account.invoice.InvoiceItem")
                .parameters([invoiceId: invoiceId, itemTypeEnumId: "ItemSales",
                             description: "Rounding reconciliation parent line",
                             quantity: qty, amount: unitAmount]).call()
        assert !ec.message.hasError()

        when: "enforce#RoundedTotalInvoiceItem is run on the CLP invoice"
        ec.service.sync().name(ENFORCE).parameters([invoiceId: invoiceId]).call()

        then: "no error and an ItemDteRoundingAdjust child line was created"
        !ec.message.hasError()
        List<EntityValue> adjustItems = ec.entity.find("mantle.account.invoice.InvoiceItem")
                .condition("invoiceId", invoiceId)
                .condition("itemTypeEnumId", "ItemDteRoundingAdjust")
                .list()
        adjustItems.size() == 1

        and: "the rounding child is a child of the parent line, qty 1"
        adjustItems[0].parentItemSeqId != null
        (adjustItems[0].quantity as BigDecimal) == (1 as BigDecimal)

        and: "the sum of all item lines (parent + ItemDteRoundingAdjust child) reconciles to montoItem (integer)"
        BigDecimal reconciledTotal = sumAllItemLines(invoiceId)
        reconciledTotal == montoItem
        reconciledTotal.stripTrailingZeros().scale() <= 0   // an integer peso amount
    }

    // ==================== Helper ====================

    /** Sum quantity*amount over every InvoiceItem on the invoice (incl. the ItemDteRoundingAdjust child),
     *  mirroring how the rounded detail total is computed from the persisted lines. */
    private BigDecimal sumAllItemLines(String invoiceId) {
        BigDecimal total = BigDecimal.ZERO
        ec.entity.find("mantle.account.invoice.InvoiceItem")
                .condition("invoiceId", invoiceId)
                .list().each { EntityValue it ->
                    BigDecimal amt = (it.amount != null ? it.amount as BigDecimal : BigDecimal.ZERO)
                    BigDecimal q = (it.quantity != null ? it.quantity as BigDecimal : BigDecimal.ONE)
                    total = total + (amt * q)
                }
        return total
    }
}
