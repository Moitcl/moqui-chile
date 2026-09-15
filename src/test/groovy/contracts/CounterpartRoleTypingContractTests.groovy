package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `counterpart-role-typing`.

   Contract: a Counterpart's business "side" is carried by a single discriminator,
   counterpartType in {'Customer','Supplier'}, which the writers materialize as the
   entity-level invariant:
     - moit.erp.pos.SaleServices.create#Counterpart (SaleServices.xml ~613) creates the
       Party AND a mantle.party.PartyRole [partyId, roleTypeId=counterpartType]
       (SaleServices.xml:661).
     - moit.erp.pos.SaleServices.change#Counterpart (SaleServices.xml ~592) routes the
       partyId onto OrderPart.customerPartyId when counterpartType=='Customer',
       else onto OrderPart.vendorPartyId (SaleServices.xml:605-608).

   The canonical counterpart LIST read (mchile.*.get#CounterpartList) is OpenSearch
   (Elasticsearch) bound and therefore NOT unit-testable here; these tests assert the
   underlying entity-level role-typing invariant that the ES read mirrors. The
   listFiltersByRole test does the partition at the PartyRole entity level (the same
   roleTypeId discriminator the ES index is built from), NOT via get#CounterpartList.

   Covers the contract invariants:
   - counterpart-has-matching-role  -> counterpartHasMatchingRole
   - type-drives-orderpart-side     -> typeDrivesOrderPartSide
   - list-filters-by-role           -> listFiltersByRole

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors contracts/SiiReceptionEstadoCodesContractTests.groovy skeleton:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared moit-test user)
   - disableAuthz() in setupSpec(), clearAll() in setup()
   - ec.destroy() in cleanupSpec()
   All three tests create rows, so a per-test transaction (begin/rollback) isolates them.

   RUTs below are FRESH valid mod-11 RUTs (no dots, NNNNNNNN-D), verified unused by any
   other test, so the check#Rut EECA on PartyIdentification create accepts them:
     61234567-8  62345678-1  63456789-5  64567890-7 */

class CounterpartRoleTypingContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(CounterpartRoleTypingContractTests.class)
    @Shared ExecutionContext ec

    static final String RUT_CUSTOMER = '61234567-8'  // mod-11 DV of 61234567 is 8
    static final String RUT_SUPPLIER = '62345678-1'  // mod-11 DV of 62345678 is 1
    static final String RUT_LIST_CUST = '63456789-5' // mod-11 DV of 63456789 is 5
    static final String RUT_LIST_SUPP = '64567890-7' // mod-11 DV of 64567890 is 7
    // FRESH valid mod-11 RUTs unique to this class, used only by unknownOrgStampsSuppliedRole.
    // DVs verified against the actual calculate#DigitoVerificador algorithm (GeneralServices.xml:161-174):
    //   79123456 -> s ends 6 -> char(6+47)='5'   (Supplier org)
    //   79234567 -> s ends 1 -> char(1+47)='0'   (Customer org)
    static final String RUT_UNKNOWN_SUPP = '79123456-5'
    static final String RUT_UNKNOWN_CUST = '79234567-0'

    def setupSpec() {
        // init the framework, get the ec
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE).
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.transaction.rollback("test cleanup", null)
    }

    private String createCounterpart(String counterpartType, String organizationName, String rut) {
        ec.message.clearAll()
        Map result = ec.service.sync().name("moit.erp.pos.SaleServices.create#Counterpart")
                .parameters([counterpartType: counterpartType, organizationName: organizationName, rut: rut]).call()
        assert !ec.message.hasError() : "create#Counterpart('${counterpartType}','${organizationName}','${rut}') raised: ${ec.message.errorsString}"
        assert result.partyId != null
        return result.partyId as String
    }

    def "counterpartHasMatchingRole"() {
        when: "a Customer counterpart is created through the canonical writer"
        String custPartyId = createCounterpart('Customer', 'Test CP Customer', RUT_CUSTOMER)

        then: "the Party carries exactly the Customer PartyRole"
        ec.entity.find("mantle.party.PartyRole")
                .condition([partyId: custPartyId, roleTypeId: 'Customer']).one() != null

        when: "a Supplier counterpart is created through the canonical writer"
        String suppPartyId = createCounterpart('Supplier', 'Test CP Supplier', RUT_SUPPLIER)

        then: "the Party carries exactly the Supplier PartyRole"
        ec.entity.find("mantle.party.PartyRole")
                .condition([partyId: suppPartyId, roleTypeId: 'Supplier']).one() != null
    }

    def "typeDrivesOrderPartSide"() {
        given: "a minimal order fixture (OrderHeader auto-sequences orderId) with one OrderPart"
        ec.message.clearAll()
        Map ohResult = ec.service.sync().name("create#mantle.order.OrderHeader")
                .parameters([statusId: 'OrderOpen']).call()
        assert !ec.message.hasError() : "create#mantle.order.OrderHeader raised: ${ec.message.errorsString}"
        String orderId = ohResult.orderId as String
        assert orderId != null

        ec.service.sync().name("create#mantle.order.OrderPart")
                .parameters([orderId: orderId, orderPartSeqId: '01']).call()
        assert !ec.message.hasError() : "create#mantle.order.OrderPart raised: ${ec.message.errorsString}"

        and: "two throwaway organization parties to route onto the order part sides"
        Map pCustResult = ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyTypeEnumId: 'PtyOrganization']).call()
        assert !ec.message.hasError() : "create#mantle.party.Party (cust) raised: ${ec.message.errorsString}"
        String pCust = pCustResult.partyId as String

        Map pSuppResult = ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyTypeEnumId: 'PtyOrganization']).call()
        assert !ec.message.hasError() : "create#mantle.party.Party (supp) raised: ${ec.message.errorsString}"
        String pSupp = pSuppResult.partyId as String

        when: "an existing party is routed onto the part as a Customer"
        ec.message.clearAll()
        ec.service.sync().name("moit.erp.pos.SaleServices.change#Counterpart")
                .parameters([orderId: orderId, orderPartSeqId: '01', partyId: pCust, counterpartType: 'Customer']).call()

        then: "no error and the customer side carries the party"
        !ec.message.hasError()
        ec.entity.find("mantle.order.OrderPart")
                .condition([orderId: orderId, orderPartSeqId: '01']).one()?.customerPartyId == pCust

        when: "another party is routed onto the part as a Supplier"
        ec.message.clearAll()
        ec.service.sync().name("moit.erp.pos.SaleServices.change#Counterpart")
                .parameters([orderId: orderId, orderPartSeqId: '01', partyId: pSupp, counterpartType: 'Supplier']).call()

        then: "the vendor side carries the supplier and the customer side is unchanged"
        !ec.message.hasError()
        def orderPart = ec.entity.find("mantle.order.OrderPart")
                .condition([orderId: orderId, orderPartSeqId: '01']).one()
        orderPart?.vendorPartyId == pSupp
        orderPart?.customerPartyId == pCust
    }

    def "listFiltersByRole"() {
        given: "one Customer and one Supplier counterpart created through the canonical writer"
        String custPartyId = createCounterpart('Customer', 'Test CP List Customer', RUT_LIST_CUST)
        String suppPartyId = createCounterpart('Supplier', 'Test CP List Supplier', RUT_LIST_SUPP)

        when: "the PartyRole entity is filtered to roleTypeId='Customer' over both parties"
        // The roleTypeId discriminator is exactly the field the OpenSearch-bound
        // get#CounterpartList read partitions on; assert the entity-level invariant here.
        List<String> customerRolePartyIds = ec.entity.find("mantle.party.PartyRole")
                .condition("roleTypeId", "Customer")
                .condition("partyId", "in", [custPartyId, suppPartyId])
                .list().collect { it.partyId as String }

        then: "the Customer filter returns the Customer counterpart and NOT the Supplier one"
        customerRolePartyIds.contains(custPartyId)
        !customerRolePartyIds.contains(suppPartyId)
    }

    def "unknownOrgStampsSuppliedRole"() {
        // counterpart-has-matching-role applies to the SECONDARY writer too:
        // mchile.GeneralServices.create#UnknownOrganization (GeneralServices.xml:405-452) accepts an
        // optional roleTypeId and, when supplied, must stamp a mantle.party.PartyRole[partyId, roleTypeId]
        // on the created org (mirroring create#Counterpart's role typing). This locks that invariant.
        // Owner/semaphore use the seeded '_NA_' party, matching PartyBusinessActivityGiroContractTests.
        // The check#Rut EECA validates the mod-11 DV, so the fresh valid RUTs above are used; the call
        // joins the caller tx (no force-new), so the per-test rollback in cleanup() undoes both creates.

        when: "create#UnknownOrganization is called with roleTypeId 'Supplier'"
        ec.message.clearAll()
        Map suppResult = ec.service.sync().name("mchile.GeneralServices.create#UnknownOrganization")
                .parameters([ownerPartyId       : '_NA_',
                             organizationName   : 'Unknown Org Supplier Role Test',
                             taxOrganizationName: 'Unknown Org Supplier Role Test',
                             idValue            : RUT_UNKNOWN_SUPP,
                             roleTypeId         : 'Supplier',
                             semaphorePartyId   : '_NA_',
                             semaphoreParameter : "_NA_-${RUT_UNKNOWN_SUPP}"]).call()
        assert !ec.message.hasError(): "create#UnknownOrganization(Supplier) raised: ${ec.message.errorsString}"
        String suppPartyId = suppResult.partyId as String

        then: "the created Party carries exactly the Supplier PartyRole"
        suppPartyId != null
        ec.entity.find("mantle.party.PartyRole")
                .condition([partyId: suppPartyId, roleTypeId: 'Supplier']).one() != null

        when: "create#UnknownOrganization is called with roleTypeId 'Customer'"
        ec.message.clearAll()
        Map custResult = ec.service.sync().name("mchile.GeneralServices.create#UnknownOrganization")
                .parameters([ownerPartyId       : '_NA_',
                             organizationName   : 'Unknown Org Customer Role Test',
                             taxOrganizationName: 'Unknown Org Customer Role Test',
                             idValue            : RUT_UNKNOWN_CUST,
                             roleTypeId         : 'Customer',
                             semaphorePartyId   : '_NA_',
                             semaphoreParameter : "_NA_-${RUT_UNKNOWN_CUST}"]).call()
        assert !ec.message.hasError(): "create#UnknownOrganization(Customer) raised: ${ec.message.errorsString}"
        String custPartyId = custResult.partyId as String

        then: "the created Party carries exactly the Customer PartyRole"
        custPartyId != null
        ec.entity.find("mantle.party.PartyRole")
                .condition([partyId: custPartyId, roleTypeId: 'Customer']).one() != null
    }
}
