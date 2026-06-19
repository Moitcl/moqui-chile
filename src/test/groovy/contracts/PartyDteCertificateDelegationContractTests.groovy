package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `party-dte-certificate-delegation`.
   See runtime/component/MoquiChile/.agent-os/contracts/party-dte-certificate-delegation.yml

   Locks in the canonical "DTE-generator party = cert-bearing party" predicate exposed by the
   canonical read mchile.sii.dte.DteInfoServices.get#DteGeneratorParties. A recent moit-dte
   migration moved three enumeration sites off a cert-less PartyDteParams query onto this finder,
   so the OR-predicate below is now a load-bearing invariant for those call sites.

   The invariant (verified against DteInfoServices.xml:171-209):
     A mchile.dte.PartyDteParams row qualifies as a DTE generator IFF
        (certData IS NOT NULL AND passCert IS NOT NULL)   -- branch 1: owns a usable certificate
        OR useCertificateFromPartyId IS NOT NULL          -- branch 2: delegated certificate
   Branch 1 is an AND: a row with certData set but passCert NULL (half-configured) does NOT qualify,
   because half a certificate cannot sign. Delegated-cert parties (branch 2) are intentionally
   INCLUDED -- they generate DTEs using another party's certificate.

   Scoping: get#DteGeneratorParties takes an optional rootOrganizationPartyId. When set it calls
   mantle.ledger.LedgerServices.expand#ChildOrganizationList to resolve the org subtree (root plus
   every party reachable via date-filtered PrtOrgRollup OrgInternal->OrgInternal relationships) and
   restricts the PartyDteParams search to that subtree. We ALWAYS pass a dedicated test root here:
   calling with a null scope makes the service scan ALL parties in the DB (it pulls seed data), which
   is non-deterministic and unsuitable for an assertion. A party with a full certificate but OUTSIDE
   the root subtree must therefore be excluded -- this is what proves the scoping branch.

   This test creates its own fixture (org subtree + PartyDteParams rows) prefixed TEST_DGP_ so it
   cannot collide with seed data or other suites. We create the rows via direct entity create and
   deliberately do NOT create any PartyIdentification/RUT rows, which avoids the check#Rut DV EECA
   entirely. Fixture is built in setupSpec() with authz disabled and torn down in cleanupSpec(),
   guarded by try/catch, mirroring the read-only sibling contract tests' lifecycle conventions
   (@Shared ec, login john.doe/moqui, disableAuthz()+clearAll() in setup(), enableAuthz() in
   cleanup(), ec.destroy() in cleanupSpec()).

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test" */

class PartyDteCertificateDelegationContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(PartyDteCertificateDelegationContractTests.class)
    @Shared ExecutionContext ec

    // Fixture party ids -- all prefixed TEST_DGP_ so they cannot collide with seed or other suites.
    @Shared final static String ROOT       = 'TEST_DGP_ROOT'        // root org of the scoped subtree (no PartyDteParams)
    @Shared final static String OWNCERT    = 'TEST_DGP_OWNCERT'     // certData+passCert  -> MUST be returned (branch 1)
    @Shared final static String DELEGATED  = 'TEST_DGP_DELEGATED'   // useCertificateFromPartyId -> MUST be returned (branch 2)
    @Shared final static String NOCERT     = 'TEST_DGP_NOCERT'      // no cert fields     -> MUST be excluded
    @Shared final static String HALFCERT   = 'TEST_DGP_HALFCERT'    // certData only, passCert NULL -> MUST be excluded (AND)
    @Shared final static String OUTSIDER   = 'TEST_DGP_OUTSIDER'    // full cert but outside subtree -> MUST be excluded (scoping)

    // Children that live inside the root subtree (reachable via PrtOrgRollup to ROOT).
    @Shared final static List<String> SUBTREE_CHILDREN = [OWNCERT, DELEGATED, NOCERT, HALFCERT]
    // Every org party we create (for role/Organization/Party setup and teardown).
    @Shared final static List<String> ALL_ORGS = [ROOT, OWNCERT, DELEGATED, NOCERT, HALFCERT, OUTSIDER]

    def setupSpec() {
        // init the framework, get the ec
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE); jhp is a
        // dev-only account not present in the test DB. Authorization is disabled while we build the
        // fixture so EntityFilter row-level security cannot hide our setup rows.
        ec.user.loginUser("john.doe", "moqui")

        boolean authzDisabled = ec.artifactExecution.disableAuthz()
        boolean beganTx = ec.transaction.begin(null)
        try {
            // --- Organizations: a Party (PtyOrganization) + Organization + OrgInternal role each. ---
            // The OrgInternal PartyRole rows are required so the PrtOrgRollup relationships
            // (fromRoleTypeId/toRoleTypeId = OrgInternal) referenced by expand#ChildOrganizationList
            // resolve against existing roles.
            for (String orgId in ALL_ORGS) {
                ec.entity.makeValue("mantle.party.Party")
                        .setAll([partyId: orgId, partyTypeEnumId: 'PtyOrganization'])
                        .create()
                ec.entity.makeValue("mantle.party.Organization")
                        .setAll([partyId: orgId, organizationName: "Test DGP Org ${orgId}".toString()])
                        .create()
                ec.entity.makeValue("mantle.party.PartyRole")
                        .setAll([partyId: orgId, roleTypeId: 'OrgInternal'])
                        .create()
            }

            // --- PrtOrgRollup relationships: each subtree child rolls up to ROOT. ---
            // expand#ChildOrganizationList finds children by toPartyId=ROOT with both role types
            // OrgInternal and date-filter active, so we leave fromDate at now (default) and thruDate null.
            for (String childId in SUBTREE_CHILDREN) {
                ec.entity.makeValue("mantle.party.PartyRelationship")
                        .setAll([fromPartyId: childId, toPartyId: ROOT,
                                 relationshipTypeEnumId: 'PrtOrgRollup',
                                 fromRoleTypeId: 'OrgInternal', toRoleTypeId: 'OrgInternal',
                                 fromDate: ec.user.nowTimestamp])
                        .setSequencedIdPrimary()
                        .create()
            }
            // NOTE: OUTSIDER deliberately has NO rollup to ROOT, so it falls outside the scoped subtree.

            // --- PartyDteParams rows exercising every branch of the OR-predicate. ---
            // Branch 1 (full cert): both certData and passCert non-null -> qualifies.
            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: OWNCERT, certData: 'TEST_CERT_DATA', passCert: 'TEST_PASS'])
                    .create()
            // Branch 2 (delegated): useCertificateFromPartyId set, no own cert -> qualifies.
            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: DELEGATED, useCertificateFromPartyId: OWNCERT])
                    .create()
            // Neither branch: no cert fields at all -> excluded.
            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: NOCERT])
                    .create()
            // Half-configured: certData set but passCert NULL -> excluded, because branch 1 is an AND.
            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: HALFCERT, certData: 'TEST_CERT_DATA'])
                    .create()
            // Outsider: full cert, but no rollup to ROOT -> excluded when scoping by ROOT.
            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: OUTSIDER, certData: 'TEST_CERT_DATA', passCert: 'TEST_PASS'])
                    .create()
        } catch (Throwable t) {
            logger.error("Error building PartyDteCertificateDelegationContractTests fixture", t)
            ec.transaction.rollback(beganTx, "fixture build failed", t)
            throw t
        } finally {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.commit(beganTx)
            ec.artifactExecution.enableAuthz()
            if (authzDisabled) { /* restored by enableAuthz above */ }
        }
    }

    def cleanupSpec() {
        // Tear down all fixture rows. Guarded so a partial fixture still cleans up what exists.
        boolean authzDisabled = ec.artifactExecution.disableAuthz()
        boolean beganTx = ec.transaction.begin(null)
        try {
            for (String orgId in ALL_ORGS) {
                tryDelete { ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", orgId).deleteAll() }
                tryDelete { ec.entity.find("mantle.party.PartyRelationship").condition("fromPartyId", orgId).deleteAll() }
                tryDelete { ec.entity.find("mantle.party.PartyRelationship").condition("toPartyId", orgId).deleteAll() }
                tryDelete { ec.entity.find("mantle.party.PartyRole").condition("partyId", orgId).deleteAll() }
                tryDelete { ec.entity.find("mantle.party.Organization").condition("partyId", orgId).deleteAll() }
                tryDelete { ec.entity.find("mantle.party.Party").condition("partyId", orgId).deleteAll() }
            }
        } catch (Throwable t) {
            logger.error("Error cleaning up PartyDteCertificateDelegationContractTests fixture", t)
        } finally {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.commit(beganTx)
            ec.artifactExecution.enableAuthz()
        }
        ec.destroy()
    }

    private void tryDelete(Closure c) {
        try { c.call() } catch (Throwable t) { logger.warn("cleanup delete skipped: ${t.message}") }
    }

    def setup() {
        ec.artifactExecution.disableAuthz()
        ec.message.clearAll()
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
    }

    def "ownCertificatePartyIsGenerator"() {
        when: "the generator parties are resolved within the test root subtree"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#DteGeneratorParties")
                .parameters([rootOrganizationPartyId: ROOT])
                .call()

        then: "the party that owns a full certificate (certData + passCert) is included (branch 1)"
        !ec.message.hasError()
        result != null
        result.dteConfigPartyIdList != null
        result.dteConfigPartyIdList.contains(OWNCERT)
    }

    def "delegatedPartyIsGenerator"() {
        when: "the generator parties are resolved within the test root subtree"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#DteGeneratorParties")
                .parameters([rootOrganizationPartyId: ROOT])
                .call()

        then: "the delegated-certificate party (useCertificateFromPartyId set) is included (branch 2)"
        // Delegated-cert parties are intentionally included: they generate DTEs with another
        // party's certificate, so they qualify even with no own certData/passCert.
        !ec.message.hasError()
        result != null
        result.dteConfigPartyIdList != null
        result.dteConfigPartyIdList.contains(DELEGATED)
    }

    def "certlessPartyIsExcluded"() {
        when: "the generator parties are resolved within the test root subtree"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#DteGeneratorParties")
                .parameters([rootOrganizationPartyId: ROOT])
                .call()

        then: "parties that cannot sign are excluded"
        !ec.message.hasError()
        result != null
        result.dteConfigPartyIdList != null
        // No cert fields at all -> neither branch of the OR matches.
        !result.dteConfigPartyIdList.contains(NOCERT)
        // Half-configured (certData set, passCert NULL) -> excluded because branch 1 is an AND:
        // both certData AND passCert must be non-null to count as owning a usable certificate.
        !result.dteConfigPartyIdList.contains(HALFCERT)
    }

    def "scopingExcludesPartiesOutsideRootSubtree"() {
        when: "the generator parties are resolved within the test root subtree"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#DteGeneratorParties")
                .parameters([rootOrganizationPartyId: ROOT])
                .call()

        then: "a fully-configured party outside the root's org subtree is excluded by scoping"
        !ec.message.hasError()
        result != null
        result.dteConfigPartyIdList != null
        // OUTSIDER has a full certificate but no PrtOrgRollup to ROOT, so expand#ChildOrganizationList
        // never includes it in the scoped party list -> excluded. This proves the scoping branch.
        !result.dteConfigPartyIdList.contains(OUTSIDER)
        // Strongest check: within this subtree the qualifying set is EXACTLY the two cert-bearing
        // parties. ROOT itself has no PartyDteParams, so the result set is precisely {OWNCERT, DELEGATED}.
        (result.dteConfigPartyIdList as Set) == ([OWNCERT, DELEGATED] as Set)
    }
}
