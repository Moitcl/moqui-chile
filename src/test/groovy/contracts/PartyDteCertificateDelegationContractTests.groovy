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
        OR (neither of the above, but the row's EFFECTIVE config from          -- branch 3: inherited
            DteInternalServices.resolve#EffectivePartyDteParams -- the row overlaid onto its closest
            date-filtered, non-disabled PrtOrgRollup ancestor -- satisfies branch 1 or branch 2)
   Branch 1 is an AND: a row with certData set but passCert NULL (half-configured) does NOT qualify,
   because half a certificate cannot sign. Delegated-cert parties (branch 2) are intentionally
   INCLUDED -- they generate DTEs using another party's certificate. Branch 3 covers display-only
   sub-units (e.g. VITACURA_FARMACIA under VITACURA) that sign with an ancestor's certificate.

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

    // --- Delegation-resolution fixture (for the certificate-resolution invariants below). These
    // exercise mchile.sii.dte.DteInternalServices.load#DteConfig, the canonical resolver that
    // honours useCertificateFromPartyId + allowCertificateUseByThirdParties (DteInternalServices.xml:72-94).
    @Shared final static String HOLDER_DENY    = 'TEST_PDCD_HOLDER_DENY'    // owns a cert, allowCertificateUseByThirdParties = 'N'
    @Shared final static String HOLDER_ALLOW   = 'TEST_PDCD_HOLDER_ALLOW'   // owns a cert, allow = 'Y'
    @Shared final static String HOLDER_NOCERT  = 'TEST_PDCD_HOLDER_NOCERT'  // PartyDteParams row exists but holds NO certificate, allow = 'Y'
    @Shared final static String DELEG_DENIED   = 'TEST_PDCD_DELEG_DENIED'   // -> HOLDER_DENY, no rollup  => external, blocked by flag
    @Shared final static String DELEG_ALLOWED  = 'TEST_PDCD_DELEG_ALLOWED'  // -> HOLDER_ALLOW            => permitted by flag
    @Shared final static String DELEG_SIBLING  = 'TEST_PDCD_DELEG_SIBLING'  // -> HOLDER_DENY, rolls up to it => internal sibling, permitted despite flag
    @Shared final static String DELEG_NOCERT   = 'TEST_PDCD_DELEG_NOCERT'   // -> HOLDER_NOCERT           => target holds no cert, resolves nothing

    // A valid-base64 but non-keystore blob. load#DteConfig base64-decodes certData then KeyStore.load()s
    // it; a non-PKCS12 payload throws java.io.IOException which the service CATCHES (adds a non-error
    // "danger" message + failedToLoadCertificate=true), so it never aborts the resolution path we assert
    // on. It MUST be valid base64 — an invalid-base64 string would throw an UNcaught
    // IllegalArgumentException from decodeBase64(). "QUJDREVGMTIzNDU2" decodes to 12 bytes.
    @Shared final static String DUMMY_CERT_B64 = 'QUJDREVGMTIzNDU2'

    // --- Inherited-certificate fixture (branch 3): cert-less PartyDteParams rows whose effective
    // (child-overlaid-onto-ancestor, resolve#EffectivePartyDteParams) config carries a certificate or a
    // delegation. Real case: VITACURA_FARMACIA, a display-only child of the cert-bearing VITACURA.
    @Shared final static String INHCHILD    = 'TEST_DGP_INHCHILD'    // cert-less row, rolls up to OWNCERT   -> MUST be returned
    @Shared final static String DELEGCHILD  = 'TEST_DGP_DELEGCHILD'  // cert-less row, rolls up to DELEGATED -> MUST be returned
    @Shared final static String NOCERTCHILD = 'TEST_DGP_NOCERTCHILD' // cert-less row, rolls up to NOCERT (no cert anywhere up) -> excluded
    @Shared final static String HALFCHILD   = 'TEST_DGP_HALFCHILD'   // cert-less row, rolls up to HALFCERT (certData only) -> excluded (AND)
    @Shared final static String EXPCHILD    = 'TEST_DGP_EXPCHILD'    // cert-less row, only an EXPIRED rollup to OWNCERT -> excluded
    @Shared final static String DISPARENT   = 'TEST_DGP_DISPARENT'   // full cert but Party.disabled='Y', outside ROOT subtree
    @Shared final static String DISCHILD    = 'TEST_DGP_DISCHILD'    // cert-less row, rolls up only to the DISABLED DISPARENT -> excluded

    // Children that live inside the root subtree (reachable via PrtOrgRollup to ROOT).
    @Shared final static List<String> SUBTREE_CHILDREN = [OWNCERT, DELEGATED, NOCERT, HALFCERT]
    // Grandchildren inside the root subtree: [child, parent] pairs (child rolls up to parent).
    @Shared final static List<List<String>> SUBTREE_GRANDCHILDREN = [[INHCHILD, OWNCERT], [DELEGCHILD, DELEGATED],
                                                                     [NOCERTCHILD, NOCERT], [HALFCHILD, HALFCERT]]
    // Every org party we create (for role/Organization/Party setup and teardown).
    @Shared final static List<String> ALL_ORGS = [ROOT, OWNCERT, DELEGATED, NOCERT, HALFCERT, OUTSIDER,
                                                  HOLDER_DENY, HOLDER_ALLOW, HOLDER_NOCERT,
                                                  DELEG_DENIED, DELEG_ALLOWED, DELEG_SIBLING, DELEG_NOCERT,
                                                  INHCHILD, DELEGCHILD, NOCERTCHILD, HALFCHILD, EXPCHILD, DISPARENT, DISCHILD]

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
                        .setAll([partyId: orgId, partyTypeEnumId: 'PtyOrganization',
                                 disabled: (orgId == DISPARENT ? 'Y' : 'N')])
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

            // --- Delegation-resolution fixture (load#DteConfig) -------------------------------------
            // Certificate holders. DUMMY_CERT_B64 is valid base64 so decodeBase64() succeeds; the
            // subsequent PKCS12 load fails as a caught IOException (non-error), which is fine: every
            // assertion below keys off the FLAG-GATE branch, which runs BEFORE the cert load.
            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: HOLDER_DENY, certData: DUMMY_CERT_B64, passCert: 'x',
                             allowCertificateUseByThirdParties: 'N'])
                    .create()
            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: HOLDER_ALLOW, certData: DUMMY_CERT_B64, passCert: 'x',
                             allowCertificateUseByThirdParties: 'Y'])
                    .create()
            // Holder whose PartyDteParams row exists but carries NO certificate; allow='Y' so the flag
            // gate passes and the only thing left to observe is "no certificate could be resolved".
            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: HOLDER_NOCERT, allowCertificateUseByThirdParties: 'Y'])
                    .create()

            // Delegators. useCertificateFromPartyId is an FK to PartyDteParams.partyId, so every target
            // referenced here must already exist (the DB enforces the "target exists" half of the
            // invariant; we test the "target holds a certificate" + flag-gate halves behaviourally).
            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: DELEG_DENIED, useCertificateFromPartyId: HOLDER_DENY]).create()
            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: DELEG_ALLOWED, useCertificateFromPartyId: HOLDER_ALLOW]).create()
            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: DELEG_SIBLING, useCertificateFromPartyId: HOLDER_DENY]).create()
            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: DELEG_NOCERT, useCertificateFromPartyId: HOLDER_NOCERT]).create()

            // DELEG_SIBLING rolls UP to HOLDER_DENY (PrtOrgRollup, OrgInternal->OrgInternal): this makes
            // it an INTERNAL sibling of the cert holder, which load#DteConfig exempts from the
            // allowCertificateUseByThirdParties='Y' requirement (expand#ParentOrganizationList walks this).
            ec.entity.makeValue("mantle.party.PartyRelationship")
                    .setAll([fromPartyId: DELEG_SIBLING, toPartyId: HOLDER_DENY,
                             relationshipTypeEnumId: 'PrtOrgRollup',
                             fromRoleTypeId: 'OrgInternal', toRoleTypeId: 'OrgInternal',
                             fromDate: ec.user.nowTimestamp])
                    .setSequencedIdPrimary()
                    .create()

            // --- Inherited-certificate fixture (branch 3) -------------------------------------------
            // Grandchildren of ROOT (so expand#ChildOrganizationList(ROOT), which recurses, reaches them),
            // each rolling up to one subtree child via an active OrgInternal->OrgInternal PrtOrgRollup.
            for (List<String> pair in SUBTREE_GRANDCHILDREN) {
                ec.entity.makeValue("mantle.party.PartyRelationship")
                        .setAll([fromPartyId: pair[0], toPartyId: pair[1],
                                 relationshipTypeEnumId: 'PrtOrgRollup',
                                 fromRoleTypeId: 'OrgInternal', toRoleTypeId: 'OrgInternal',
                                 fromDate: ec.user.nowTimestamp])
                        .setSequencedIdPrimary()
                        .create()
            }
            // EXPCHILD: its only rollup (to the full-cert OWNCERT) has already ended, so neither the
            // subtree expansion nor the date-filtered ancestor walk may see it.
            long dayMs = 24L * 60L * 60L * 1000L
            ec.entity.makeValue("mantle.party.PartyRelationship")
                    .setAll([fromPartyId: EXPCHILD, toPartyId: OWNCERT,
                             relationshipTypeEnumId: 'PrtOrgRollup',
                             fromRoleTypeId: 'OrgInternal', toRoleTypeId: 'OrgInternal',
                             fromDate: new java.sql.Timestamp(ec.user.nowTimestamp.time - 10 * dayMs),
                             thruDate: new java.sql.Timestamp(ec.user.nowTimestamp.time - dayMs)])
                    .setSequencedIdPrimary()
                    .create()
            // DISCHILD: active rollup, but to a DISABLED parent (outside ROOT's subtree).
            ec.entity.makeValue("mantle.party.PartyRelationship")
                    .setAll([fromPartyId: DISCHILD, toPartyId: DISPARENT,
                             relationshipTypeEnumId: 'PrtOrgRollup',
                             fromRoleTypeId: 'OrgInternal', toRoleTypeId: 'OrgInternal',
                             fromDate: ec.user.nowTimestamp])
                    .setSequencedIdPrimary()
                    .create()

            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: DISPARENT, certData: 'TEST_CERT_DATA', passCert: 'TEST_PASS'])
                    .create()
            // Display-only (cert-less, no delegation) rows, like VITACURA_FARMACIA's.
            for (String childId in [INHCHILD, DELEGCHILD, NOCERTCHILD, HALFCHILD, EXPCHILD, DISCHILD]) {
                ec.entity.makeValue("mchile.dte.PartyDteParams")
                        .setAll([partyId: childId, razonSocialOrganizacion: "Test DGP display ${childId}".toString(),
                                 direccionOrigen: 'Av. Test 123'])
                        .create()
            }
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
            // Delegating rows first: useCertificateFromPartyId is an FK to the holder's PartyDteParams row.
            tryDelete {
                ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", "in", ALL_ORGS)
                        .condition("useCertificateFromPartyId", "is-not-null", null).deleteAll()
            }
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
        // Strongest check: within this subtree the qualifying set is EXACTLY the own-cert party, the
        // delegated party, and the two cert-less children that inherit from them (branch 3). ROOT has no
        // PartyDteParams; NOCERT/HALFCERT and their children have no usable cert anywhere up the chain.
        (result.dteConfigPartyIdList as Set) == ([OWNCERT, DELEGATED, INHCHILD, DELEGCHILD] as Set)
    }

    def "inheritedCertificateChildIsGenerator"() {
        // Branch 3: a PartyDteParams row with no certData/passCert and no useCertificateFromPartyId still
        // qualifies when its EFFECTIVE config (resolve#EffectivePartyDteParams: child overlaid onto the
        // closest PrtOrgRollup ancestor) has a full certificate or a delegation — "can generate" == "can sign".
        when: "the generator parties are resolved within the test root subtree"
        Map scoped = ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#DteGeneratorParties")
                .parameters([rootOrganizationPartyId: ROOT])
                .call()

        then: "the cert-less child is included"
        !ec.message.hasError()
        scoped?.dteConfigPartyIdList != null
        scoped.dteConfigPartyIdList.contains(childId)

        when: "the child alone is passed as an explicit candidate (its ancestor is NOT in the list)"
        Map explicit = ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#DteGeneratorParties")
                .parameters([partyIdList: [childId]])
                .call()

        then: "it still qualifies: the ancestor walk is independent of the candidate list"
        !ec.message.hasError()
        (explicit.dteConfigPartyIdList as Set) == ([childId] as Set)

        where:
        childId    | parentKind
        INHCHILD   | 'full-certificate parent (certData + passCert)'
        DELEGCHILD | 'delegating parent (useCertificateFromPartyId only)'
    }

    def "inheritedChildExcludedWhenOptedOutOrDistinctRut"() {
        // Branch 3 runs only when includeInheritedCertificate (default true) AND NOT distinctRutOnly.
        when: "inheritance is explicitly opted out"
        Map optedOut = ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#DteGeneratorParties")
                .parameters([rootOrganizationPartyId: ROOT, includeInheritedCertificate: false])
                .call()

        then: "the inheriting children are absent; own-cert and delegated parties remain"
        !ec.message.hasError()
        optedOut?.dteConfigPartyIdList != null
        !optedOut.dteConfigPartyIdList.contains(INHCHILD)
        !optedOut.dteConfigPartyIdList.contains(DELEGCHILD)
        (optedOut.dteConfigPartyIdList as Set) == ([OWNCERT, DELEGATED] as Set)

        when: "the per-RUT collapse is requested"
        Map distinctRut = ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#DteGeneratorParties")
                .parameters([rootOrganizationPartyId: ROOT, distinctRutOnly: true])
                .call()

        then: "the inheriting children are absent; the cert-bearing parent is still returned"
        // Fixture parties carry no PartyIdentification, so each lands in its own __norut__ bucket;
        // only the children's absence and the parent's presence are asserted.
        !ec.message.hasError()
        distinctRut?.dteConfigPartyIdList != null
        !distinctRut.dteConfigPartyIdList.contains(INHCHILD)
        !distinctRut.dteConfigPartyIdList.contains(DELEGCHILD)
        distinctRut.dteConfigPartyIdList.contains(OWNCERT)
    }

    def "certlessPartyWithoutCertAncestorIsNotGenerator"() {
        when: "the generator parties are resolved within the test root subtree"
        Map scoped = ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#DteGeneratorParties")
                .parameters([rootOrganizationPartyId: ROOT])
                .call()

        then: "cert-less rows whose ancestors hold no usable certificate or delegation are excluded"
        !ec.message.hasError()
        scoped?.dteConfigPartyIdList != null
        // Parent NOCERT has no cert fields and ROOT has no PartyDteParams row.
        !scoped.dteConfigPartyIdList.contains(NOCERTCHILD)
        // Parent HALFCERT has certData but no passCert: the inherited cert is still half a cert (AND).
        !scoped.dteConfigPartyIdList.contains(HALFCHILD)

        when: "candidates whose only cert-bearing ancestor is unreachable (expired rollup / disabled parent)"
        Map explicit = ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#DteGeneratorParties")
                .parameters([partyIdList: [NOCERTCHILD, HALFCHILD, EXPCHILD, DISCHILD]])
                .call()

        then: "none qualifies: the ancestor walk is date-filtered and skips disabled parties"
        !ec.message.hasError()
        explicit.dteConfigPartyIdList != null
        explicit.dteConfigPartyIdList.isEmpty()
    }

    // True if any error message contains the given fragment.
    private boolean errorsContain(String fragment) {
        return ec.message.errors.any { it?.contains(fragment) }
    }

    def "partyIdListScopesToCandidatesAndEmptyYieldsEmpty"() {
        // get#DteGeneratorParties accepts an explicit partyIdList (used by FindDTE/FindCAF and
        // check#ProductionEnvironment) instead of expanding an org subtree. It must apply the SAME
        // cert predicate to exactly the supplied candidates — and a NON-NULL but EMPTY list must
        // return an empty result, NOT a full system scan (the ignore-if-empty guard).

        when: "an explicit candidate list mixing a cert-bearing and a cert-less party"
        Map scoped = ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#DteGeneratorParties")
                .parameters([partyIdList: [OWNCERT, NOCERT]])
                .call()

        then: "only the cert-bearing candidate is returned"
        !ec.message.hasError()
        (scoped.dteConfigPartyIdList as Set) == ([OWNCERT] as Set)

        when: "an empty candidate list"
        Map empty = ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#DteGeneratorParties")
                .parameters([partyIdList: []])
                .call()

        then: "the result is empty — an empty filter must NOT fall through to a system-wide scan"
        !ec.message.hasError()
        empty.dteConfigPartyIdList == []
    }

    def "delegationTargetMustHoldCertificate"() {
        given: "a delegation pointing at an EXISTING holder that holds no certificate (allow='Y')"
        // The DB FK on useCertificateFromPartyId already guarantees the target ROW exists; this asserts
        // the second half of the invariant — the target must actually HOLD a certificate. With allow='Y'
        // the third-party flag gate passes, so the only observable effect is that no certificate resolves.

        when: "the canonical resolver runs for the delegating party"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.load#DteConfig")
                .parameters([partyId: DELEG_NOCERT, failIfNotFound: false])
                .call()

        then: "resolution succeeds without error but yields NO usable certificate"
        // failIfNotFound:false avoids needing a RUT/PartyIdentification on the test party. A cert-less
        // target means load#DteConfig never enters the keystore-load block, so there is no error and
        // no certificate — exactly the failure mode the 'target must hold a certificate' invariant guards.
        !ec.message.hasError()
        result != null
        result.certificate == null
    }

    def "externalDelegationRequiresFlag"() {
        // Cross-tenant (external) delegation resolves a certificate ONLY when the holder's
        // allowCertificateUseByThirdParties = 'Y'. The exception is an INTERNAL sibling: a delegator that
        // rolls up to the holder via PrtOrgRollup is same-tenant, not third-party, so the flag is not required.
        String thirdPartyError = 'does not allow third-party usage'

        when: "external delegation to a holder that does NOT allow third-party use (no rollup, flag='N')"
        ec.message.clearAll()
        ec.service.sync().name("mchile.sii.dte.DteInternalServices.load#DteConfig")
                .parameters([partyId: DELEG_DENIED, failIfNotFound: false]).call()
        then: "it is rejected"
        errorsContain(thirdPartyError)

        when: "external delegation to a holder that DOES allow third-party use (flag='Y')"
        ec.message.clearAll()
        ec.service.sync().name("mchile.sii.dte.DteInternalServices.load#DteConfig")
                .parameters([partyId: DELEG_ALLOWED, failIfNotFound: false]).call()
        then: "no third-party-usage rejection (a dummy-cert load failure is a caught non-error 'danger' message)"
        !errorsContain(thirdPartyError)

        when: "internal sibling delegation: delegator rolls up to the holder, flag='N'"
        ec.message.clearAll()
        ec.service.sync().name("mchile.sii.dte.DteInternalServices.load#DteConfig")
                .parameters([partyId: DELEG_SIBLING, failIfNotFound: false]).call()
        then: "permitted despite the flag, because it is same-tenant rather than third-party"
        !errorsContain(thirdPartyError)

        cleanup:
        ec.message.clearAll()
    }
}
