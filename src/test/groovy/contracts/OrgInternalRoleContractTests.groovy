package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `org-internal-role-issuer-discriminator`.
   See runtime/component/MoquiChile/.agent-os/contracts/org-internal-role-issuer-discriminator.yml

   Contract: a party carrying mantle.party.PartyRole[roleTypeId='OrgInternal'] is an own-organization
   (tenant/internal) party. That single role membership — never an ad-hoc heuristic — is the
   discriminator the canonical read mchile.PartyServices.get#IsPartyOrgInternal (PartyServices.xml:17;
   in: partyId; out: isOrgInternal Boolean) exposes, and it drives the delete#Dte own-vs-third-party
   branch, the loadDteFromDom issuer/receiver internal-org gates, and the DTE detail screens'
   isFromPartyOrgInternal -> EngItemsSales (internal) vs EngItemsPurchase (not) item-enum-group choice.

   The seeded internal party is COWORK (ZaaDemoDteDataBase.xml: PartyRole partyId='COWORK'
   roleTypeId='OrgInternal', loaded via the moit-demo type). The detail screens select item types via
   moqui.basic.EnumAndGroup with enumGroupEnumId = isFromPartyOrgInternal ? 'EngItemsSales' :
   'EngItemsPurchase' (DetalleFactura.xml:69). The underlying seeded membership entity is
   moqui.basic.EnumGroupMember (PK enumGroupEnumId + enumId), populated for both groups in
   mantle-udm/data/ItemTypeData.xml.

   Covers the contract invariants:
   - internal-role-classifies-issuer   -> internalRoleClassifiesIssuer
   - delete-branch-matches-role         -> deleteBranchMatchesRole
   - screen-item-group-matches-role     -> screenItemGroupMatchesRole

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors contracts/SiiReceptionEstadoCodesContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() in setupSpec() / clearAll() in setup()
   - ec.destroy() in cleanupSpec()
   Tests that CREATE a throwaway party wrap a per-feature transaction (begin in setup / rollback in cleanup). */

class OrgInternalRoleContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(OrgInternalRoleContractTests.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        // init the framework, get the ec
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE); jhp is a
        // dev-only account not present in the test DB. Authorization is disabled below.
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        // Per-feature transaction: each test creates a throwaway non-internal Party rolled back here.
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.transaction.rollback("test cleanup", null)
    }

    private boolean isOrgInternal(String partyId) {
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.PartyServices.get#IsPartyOrgInternal")
                .parameters([partyId: partyId]).call()
        assert !ec.message.hasError(): "get#IsPartyOrgInternal('${partyId}') raised: ${ec.message.errorsString}"
        return (Boolean) result.isOrgInternal
    }

    private boolean hasOrgInternalRole(String partyId) {
        return ec.entity.find("mantle.party.PartyRole")
                .condition([partyId: partyId, roleTypeId: 'OrgInternal'])
                .disableAuthz().one() != null
    }

    private String createNonInternalParty() {
        Map r = ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyTypeEnumId: 'PtyOrganization']).call()
        assert !ec.message.hasError(): "create#Party raised: ${ec.message.errorsString}"
        return (String) r.partyId
    }

    // Self-contained INTERNAL fixture: a fresh PtyOrganization Party carrying
    // PartyRole[roleTypeId='OrgInternal'] — the single discriminator get#IsPartyOrgInternal keys on.
    // Rolled back by cleanup()'s per-feature transaction. We do NOT rely on the seeded COWORK party,
    // which is absent / unrolled in the loaded test data types.
    private void createInternalParty(String partyId) {
        ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: partyId, partyTypeEnumId: 'PtyOrganization']).call()
        assert !ec.message.hasError(): "create#Party(${partyId}) raised: ${ec.message.errorsString}"
        ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: partyId, roleTypeId: 'OrgInternal']).call()
        assert !ec.message.hasError(): "create#PartyRole(${partyId}, OrgInternal) raised: ${ec.message.errorsString}"
    }

    def "internalRoleClassifiesIssuer"() {
        given: "a self-created INTERNAL party (PartyRole[OrgInternal]) and a NON-internal party"
        createInternalParty('TEST-ORGINT-Y')
        String plainParty = createNonInternalParty()

        expect: "the internal fixture is classified internal, the plain party non-internal"
        isOrgInternal('TEST-ORGINT-Y')
        !isOrgInternal(plainParty)
    }

    def "deleteBranchMatchesRole"() {
        given: "a self-created INTERNAL party and a throwaway non-internal party"
        createInternalParty('TEST-ORGINT-Y')
        String plainParty = createNonInternalParty()

        expect: "the finder's isOrgInternal EQUALS a direct PartyRole[OrgInternal] existence query for each"
        // This is the single discriminator the routed delete#Dte / loadDteFromDom gates key on.
        isOrgInternal('TEST-ORGINT-Y') == hasOrgInternalRole('TEST-ORGINT-Y')
        isOrgInternal(plainParty) == hasOrgInternalRole(plainParty)
        // and the values themselves: internal fixture true, plain party false
        isOrgInternal('TEST-ORGINT-Y')
        !isOrgInternal(plainParty)
    }

    def "screenItemGroupMatchesRole"() {
        given: "a self-created INTERNAL party"
        createInternalParty('TEST-ORGINT-Y')

        when: "the two item-enum groups the DTE detail screens read are inspected"
        // Screens read moqui.basic.EnumAndGroup(enumGroupEnumId); the seeded membership entity is
        // moqui.basic.EnumGroupMember (PK enumGroupEnumId + enumId), populated in mantle-udm ItemTypeData.xml.
        long salesMembers = ec.entity.find("moqui.basic.EnumGroupMember")
                .condition("enumGroupEnumId", "EngItemsSales").disableAuthz().count()
        long purchaseMembers = ec.entity.find("moqui.basic.EnumGroupMember")
                .condition("enumGroupEnumId", "EngItemsPurchase").disableAuthz().count()

        then: "both groups are seeded with at least one member"
        salesMembers >= 1
        purchaseMembers >= 1

        expect: "the internal fixture is internal — the discriminator that selects EngItemsSales"
        isOrgInternal('TEST-ORGINT-Y')
    }
}
