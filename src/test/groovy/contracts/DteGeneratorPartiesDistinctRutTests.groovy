package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Behaviour test for the distinctRutOnly option of the canonical DTE-generator finder
   mchile.sii.dte.DteInfoServices.get#DteGeneratorParties.

   Background: the daily received-DTE fetch (moit.dte.DteProcessingServices.process#ReceivedDtesDaily and
   its per-config-party sub-jobs fetchDteConsultaDte / fetchDteMetadataPortalMipyme / ...) queries the SII
   per RESOLVED RUT — mchile.GeneralServices.get#RutForParty walks the PrtOrgRollup ancestry, so a
   sub-unit with a PartyDteParams row but no RUT of its own inherits its tenant's RUT. Without
   distinctRutOnly the finder returns EVERY cert-bearing descendant, so several same-RUT sub-units each
   re-run the identical per-RUT SII query and re-process the same received documents (observed for the
   VITACURA tenant: VITACURA + VITACURA_AMANDA/ANTARTICA/FARMACIA, all RUT 69255600-3). The finder's
   own fetch description already scopes the intent to "el tenant y todos sus descendientes con RUT
   diferente"; distinctRutOnly=true enforces exactly that.

   Invariant (verified against DteInfoServices.xml get#DteGeneratorParties):
     distinctRutOnly=true collapses the result to ONE config party per distinct resolved RUT, keeping the
     party that OWNS the RUT (its own PtidNationalTaxId), and PRESERVES descendants whose resolved RUT
     differs. Default (flag absent/false) returns every cert-bearing party unchanged.

   Fixture (prefixed TEST_DRO_ so it cannot collide with seed or other suites), all rolling up to
   TEST_DRO_TENANT which is the scoped root:
     TENANT   owns RUT R1, full cert            -> generator, RUT owner of R1
     SUB_A    delegates cert to TENANT, no RUT  -> generator, inherits R1
     SUB_B    delegates cert to TENANT, no RUT  -> generator, inherits R1
     SUB_DIFF delegates cert to TENANT, owns R2 -> generator, DISTINCT rut (must be preserved)

   Expected:
     default          -> {TENANT, SUB_A, SUB_B, SUB_DIFF}
     distinctRutOnly  -> {TENANT, SUB_DIFF}   (SUB_A/SUB_B collapse into the R1 owner TENANT)

   RUT idValues are built with a computed módulo-11 check digit so the check#Rut run-before EECA on
   PartyIdentification (which validates + normalises the DV) accepts them. Lifecycle mirrors the sibling
   PartyDteCertificateDelegationContractTests: fixture committed in setupSpec(), torn down in
   cleanupSpec(), authz disabled while building.

   Run: gradle cleanAll load runtime/component/MoquiChile:test */

class DteGeneratorPartiesDistinctRutTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteGeneratorPartiesDistinctRutTests.class)
    @Shared ExecutionContext ec

    @Shared final static String TENANT   = 'TEST_DRO_TENANT'    // owns RUT R1, full cert -> R1 owner
    @Shared final static String SUB_A    = 'TEST_DRO_SUB_A'     // delegated cert, no own RUT -> inherits R1
    @Shared final static String SUB_B    = 'TEST_DRO_SUB_B'     // delegated cert, no own RUT -> inherits R1
    @Shared final static String SUB_DIFF = 'TEST_DRO_SUB_DIFF'  // delegated cert, own RUT R2 -> distinct, preserved
    @Shared final static List<String> ALL_ORGS = [TENANT, SUB_A, SUB_B, SUB_DIFF]
    @Shared final static List<String> SUBS      = [SUB_A, SUB_B, SUB_DIFF]

    // Distinct RUT bodies; the check digit is computed at build time so the DV EECA accepts them.
    @Shared final static String R1_BODY = '60000000'
    @Shared final static String R2_BODY = '61000000'
    @Shared String r1   // "60000000-4"
    @Shared String r2   // "61000000-2"

    // Standard Chilean RUT módulo-11 check digit for a numeric body.
    private static String rutDv(String body) {
        int sum = 0, weight = 2
        for (int i = body.length() - 1; i >= 0; i--) {
            sum += Character.getNumericValue(body.charAt(i)) * weight
            weight = (weight == 7) ? 2 : weight + 1
        }
        int r = 11 - (sum % 11)
        return r == 11 ? '0' : (r == 10 ? 'K' : String.valueOf(r))
    }

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        r1 = "${R1_BODY}-${rutDv(R1_BODY)}".toString()
        r2 = "${R2_BODY}-${rutDv(R2_BODY)}".toString()

        boolean authzDisabled = ec.artifactExecution.disableAuthz()
        boolean beganTx = ec.transaction.begin(null)
        try {
            // Organizations + OrgInternal role (required so PrtOrgRollup resolves in expand#ChildOrganizationList).
            for (String orgId in ALL_ORGS) {
                ec.entity.makeValue("mantle.party.Party")
                        .setAll([partyId: orgId, partyTypeEnumId: 'PtyOrganization']).create()
                ec.entity.makeValue("mantle.party.Organization")
                        .setAll([partyId: orgId, organizationName: "Test DRO Org ${orgId}".toString()]).create()
                ec.entity.makeValue("mantle.party.PartyRole")
                        .setAll([partyId: orgId, roleTypeId: 'OrgInternal']).create()
            }
            // Each sub rolls up to TENANT (the scoped root + RUT owner).
            for (String childId in SUBS) {
                ec.entity.makeValue("mantle.party.PartyRelationship")
                        .setAll([fromPartyId: childId, toPartyId: TENANT,
                                 relationshipTypeEnumId: 'PrtOrgRollup',
                                 fromRoleTypeId: 'OrgInternal', toRoleTypeId: 'OrgInternal',
                                 fromDate: ec.user.nowTimestamp])
                        .setSequencedIdPrimary().create()
            }
            // TENANT owns a full certificate; subs delegate to it (satisfies the generator predicate and the
            // useCertificateFromPartyId FK to PartyDteParams.partyId).
            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: TENANT, certData: 'TEST_CERT_DATA', passCert: 'TEST_PASS']).create()
            for (String childId in SUBS) {
                ec.entity.makeValue("mchile.dte.PartyDteParams")
                        .setAll([partyId: childId, useCertificateFromPartyId: TENANT]).create()
            }
            // RUTs: TENANT owns R1; SUB_DIFF owns a DIFFERENT R2; SUB_A/SUB_B have none (inherit R1 via rollup).
            ec.entity.makeValue("mantle.party.PartyIdentification")
                    .setAll([partyId: TENANT, partyIdTypeEnumId: 'PtidNationalTaxId', idValue: r1]).create()
            ec.entity.makeValue("mantle.party.PartyIdentification")
                    .setAll([partyId: SUB_DIFF, partyIdTypeEnumId: 'PtidNationalTaxId', idValue: r2]).create()
        } catch (Throwable t) {
            logger.error("Error building DteGeneratorPartiesDistinctRutTests fixture", t)
            ec.transaction.rollback(beganTx, "fixture build failed", t)
            throw t
        } finally {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.commit(beganTx)
            ec.artifactExecution.enableAuthz()
        }
    }

    def cleanupSpec() {
        boolean authzDisabled = ec.artifactExecution.disableAuthz()
        boolean beganTx = ec.transaction.begin(null)
        try {
            // Delete the delegating subs before the holder: sub PartyDteParams.useCertificateFromPartyId
            // is an FK to TENANT's PartyDteParams (and Party), so the referencing rows must go first.
            for (String orgId in (SUBS + [TENANT])) {
                tryDelete { ec.entity.find("mantle.party.PartyIdentification").condition("partyId", orgId).deleteAll() }
                tryDelete { ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", orgId).deleteAll() }
                tryDelete { ec.entity.find("mantle.party.PartyRelationship").condition("fromPartyId", orgId).deleteAll() }
                tryDelete { ec.entity.find("mantle.party.PartyRelationship").condition("toPartyId", orgId).deleteAll() }
                tryDelete { ec.entity.find("mantle.party.PartyRole").condition("partyId", orgId).deleteAll() }
                tryDelete { ec.entity.find("mantle.party.Organization").condition("partyId", orgId).deleteAll() }
                tryDelete { ec.entity.find("mantle.party.Party").condition("partyId", orgId).deleteAll() }
            }
        } catch (Throwable t) {
            logger.error("Error cleaning up DteGeneratorPartiesDistinctRutTests fixture", t)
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
    def cleanup() { ec.artifactExecution.enableAuthz() }

    private Set callGenerator(Map extra) {
        Map result = ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#DteGeneratorParties")
                .parameters([rootOrganizationPartyId: TENANT] + extra).call()
        assert !ec.message.hasError()
        return (result.dteConfigPartyIdList ?: []) as Set
    }

    def "defaultReturnsEverySameRutSubUnit"() {
        when: "the generator parties are resolved with the flag absent (default false)"
        Set parties = callGenerator([:])

        then: "every cert-bearing party in the subtree is returned, including the same-RUT sub-units"
        parties == [TENANT, SUB_A, SUB_B, SUB_DIFF] as Set
    }

    def "distinctRutOnlyCollapsesSameRutToTheOwner"() {
        when: "the generator parties are resolved with distinctRutOnly=true"
        Set parties = callGenerator([distinctRutOnly: true])

        then: "same-RUT sub-units collapse into the RUT owner (the tenant), the distinct-RUT descendant is kept"
        // SUB_A and SUB_B inherit TENANT's RUT (R1) so they collapse into TENANT (the R1 owner); SUB_DIFF
        // owns a different RUT (R2) so it is preserved as its own per-RUT run.
        parties == [TENANT, SUB_DIFF] as Set
        !parties.contains(SUB_A)
        !parties.contains(SUB_B)
    }
}
