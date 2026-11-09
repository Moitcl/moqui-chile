package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

/**
 * mchile.GeneralServices.get#PartyIdByRut — same-RUT resolution across a PrtOrgRollup hierarchy.
 *
 * Multi-issuer tenants (e.g. VITACURA and its sibling issuers) register the tenant RUT on the top
 * ancestor only, but the system must stay robust if a same-RUT PartyIdentification is added to a
 * descendant sibling (a data error that used to hard-fail every DTE emission for the tenant with
 * "Más de un sujeto con mismo rut"). The resolver now disambiguates deterministically BEFORE failing:
 * when the same-RUT candidates form a rollup hierarchy, it resolves to the single candidate that is a
 * rollup-ancestor of every other candidate (the tenant that owns the RUT identity). Genuine ambiguity
 * (same RUT on two parties with no common ancestor among them) still fails, even with the default
 * failOnDuplicate=true.
 *
 * Self-contained: builds its own OrgInternal parties / rollup / PartyIdentification in a rolled-back tx.
 *
 * RUTs (mod-11 DV verified):
 *   shared-hierarchy  78123456-7  (114%11=4; DV=11-4=7)   on TENANT and its child SIBLING
 *   shared-siblings   79234567-0  (143%11=0; DV=11-0=11->0) on two siblings with no ancestor between them
 */
class PartyIdByRutHierarchyResolutionTests extends Specification {
    @Shared ExecutionContext ec

    static final String HIER_RUT = "78123456-7"
    static final String SIBS_RUT = "79234567-0"

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        if (!ec.user.loginUser("john.doe", "moqui")) throw new RuntimeException("Failed to login - ensure test data is loaded")
    }
    def cleanupSpec() { ec.user.logoutUser(); ec.destroy() }

    def setup() {
        ec.message.clearAll(); ec.artifactExecution.disableAuthz(); ec.transaction.begin(null)
        buildFixture()
    }
    def cleanup() {
        if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback(null, null)
        ec.artifactExecution.enableAuthz(); ec.message.clearAll()
    }

    private void org(String partyId, String ownerPartyId) {
        ec.entity.makeValue("mantle.party.Party").setAll([partyId: partyId, partyTypeEnumId: "PtyOrganization", ownerPartyId: ownerPartyId]).createOrUpdate()
        ec.entity.makeValue("mantle.party.Organization").setAll([partyId: partyId, organizationName: "PIRHT ${partyId}".toString()]).createOrUpdate()
        ec.entity.makeValue("mantle.party.PartyRole").setAll([partyId: partyId, roleTypeId: "OrgInternal"]).createOrUpdate()
    }
    private void rollup(String fromPartyId, String toPartyId) {
        Timestamp past = new Timestamp(System.currentTimeMillis() - 86400000L)
        ec.entity.makeValue("mantle.party.PartyRelationship").setAll([partyRelationshipId: "${fromPartyId}-${toPartyId}".toString(),
                relationshipTypeEnumId: "PrtOrgRollup", fromPartyId: fromPartyId, fromRoleTypeId: "OrgInternal",
                toPartyId: toPartyId, toRoleTypeId: "OrgInternal", fromDate: past]).createOrUpdate()
    }
    private void rut(String partyId, String idValue) {
        // Seed same-RUT rows with the check#Rut EECA bypassed, reproducing the production state where a
        // duplicate PartyIdentification already exists (moit-dte enforces uniqueness via
        // moquichile.rut.allowDuplicatesForSameOwner=false, so the guard would otherwise block creation).
        boolean already = ec.artifactExecution.disableEntityEca()
        try {
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                    .parameters([partyId: partyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: idValue]).call()
        } finally {
            if (!already) ec.artifactExecution.enableEntityEca()
        }
    }

    private void buildFixture() {
        // Shared-hierarchy: TENANT (top) + child SIBLING, both carrying HIER_RUT.
        org("PIRHT_TENANT", "_NA_")
        org("PIRHT_SIBLING", "PIRHT_TENANT")
        rollup("PIRHT_SIBLING", "PIRHT_TENANT")
        rut("PIRHT_TENANT", HIER_RUT)
        rut("PIRHT_SIBLING", HIER_RUT)

        // Shared-siblings: two children of TENANT, neither an ancestor of the other, both carrying SIBS_RUT.
        org("PIRHT_C1", "PIRHT_TENANT")
        org("PIRHT_C2", "PIRHT_TENANT")
        rollup("PIRHT_C1", "PIRHT_TENANT")
        rollup("PIRHT_C2", "PIRHT_TENANT")
        rut("PIRHT_C1", SIBS_RUT)
        rut("PIRHT_C2", SIBS_RUT)
    }

    private Map resolve(String rutValue) {
        ec.service.sync().name("mchile.GeneralServices.get#PartyIdByRut")
                .parameters([idValue: rutValue, createUnknown: false, failOnNotFound: true,
                             organizationPartyIdAsOwnerWhenCreating: "PIRHT_TENANT"]).call()
    }

    def "resolvesToTopAncestorWhenSharedRutFormsHierarchy"() {
        when: "the tenant RUT is (erroneously) also on a descendant sibling and the emisor is resolved by RUT"
        Map r = resolve(HIER_RUT)

        then: "no duplicate error: it resolves deterministically to the top ancestor (the tenant), not the sibling"
        !ec.message.hasError()
        r.partyId == "PIRHT_TENANT"
    }

    def "stillFailsWhenSharedRutHasNoCommonAncestor"() {
        when: "the same RUT is on two siblings with no ancestor between them, with the default failOnDuplicate"
        resolve(SIBS_RUT)

        then: "genuine ambiguity is preserved: it hard-errors rather than guessing"
        ec.message.hasError()
        ec.message.errorsString.contains("Más de un sujeto con mismo rut")
    }

    // Regression guard for ticket #107160: MOIT's real RUT and a test fixture's RUT must resolve
    // unambiguously to their own, distinct parties, even when both exist in the same database.
    // Self-contained (doesn't depend on which -Ptypes are loaded), like the fixture above.
    static final String REAL_ORG_RUT = "76514104-4"
    // Not TEST-DTE-ORG's own seeded RUT (99999999-9): moquichile-test data loads alongside this
    // self-contained fixture, so reusing that value here would collide with the real seed row
    // instead of testing an independent one. Also not any of the repdigit RUTs (11111111-1 ..
    // 99999999-9): several other MoquiChile Spock specs (e.g. DteGenerationRoundingTests) use
    // them as a rutReceptor and commit their transaction in cleanup() instead of rolling back, so
    // a repdigit value can collide across test runs depending on class execution order.
    // 90123456-6 is mod-11 verified and grepped clean across MoquiChile's data/ and src/test/.
    static final String FAKE_TEST_RUT = "90123456-6"

    def "realOrgRutIsNotConfusedWithAnUnrelatedTestPartysRut"() {
        given: "a real-org-like party carrying MOIT's own RUT, and an unrelated test-fixture-like party carrying a distinct fake test RUT"
        org("PIRHT_REAL_ORG", "_NA_")
        org("PIRHT_TEST_FIXTURE", "_NA_")
        rut("PIRHT_REAL_ORG", REAL_ORG_RUT)
        rut("PIRHT_TEST_FIXTURE", FAKE_TEST_RUT)

        when: "each RUT is resolved independently"
        Map realOrgResult = resolve(REAL_ORG_RUT)
        Map testFixtureResult = resolve(FAKE_TEST_RUT)

        then: "each resolves cleanly to its own party, with no error and no cross-confusion"
        !ec.message.hasError()
        realOrgResult.partyId == "PIRHT_REAL_ORG"
        testFixtureResult.partyId == "PIRHT_TEST_FIXTURE"
        realOrgResult.partyId != testFixtureResult.partyId
    }
}
