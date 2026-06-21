package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

/**
 * Contract: dte-import-owner-selection-setting (domain-invariant)
 *   .agent-os/contracts/dte-import-owner-selection-setting.yml
 *
 * Per-party PartySettingType flags (DteLoadUseReceiverAsOwner / DteLoadUseIssuerAsOwner,
 * default 'N') select which internal-org party (issuer or receiver) becomes the owner of
 * an imported received DTE. The owner is then walked up the PrtOrgRollup chain to its top
 * ancestor (the tenant) so the owner is always a top-level org, never a sub-organization.
 *
 * CANONICAL READ exercised here:
 *   mchile.sii.dte.DteEnvioProcessingServices.get#PartyIdProcessingDetailForEnvio
 *   (DteEnvioProcessingServices.xml:618-677)
 *   - in:  envioId (required) -> entity-find-one mchile.dte.DteEnvio (error if missing)
 *   - resolves issuerPartyId   via get#PartyIdByRut(idValue=envio.rutEmisor,  createUnknown:false, failOnNotFound:false)
 *   - resolves receiverPartyId via get#PartyIdByRut(idValue=envio.rutReceptor, createUnknown:false,
 *                                                   failOnDuplicate:true, failOnNotFound:false, roleTypeId:'OrgInternal')
 *   - issuerInternalRole/receiverInternalRole via get#IsPartyOrgInternal (OrgInternal PartyRole existence)
 *   - SYMMETRIC flag read (bug fix): reads PartySetting DteLoadUseIssuerAsOwner on the ISSUER and
 *     DteLoadUseReceiverAsOwner on the RECEIVER.
 *   - owner selection (symmetric precedence):
 *       if BOTH flags 'Y' -> RETURN ERROR "No se puede dejar como owner tanto a receptor como emisor!"
 *       else-if receiver flagged -> owner = receiverPartyId
 *       else-if issuer flagged   -> owner = issuerPartyId
 *       else (neither flagged)   -> default = issuer-when-internal
 *   - walks owner up PrtOrgRollup (relationshipTypeEnumId='PrtOrgRollup', date-filtered,
 *     excluding self-references) to the single top ancestor -> organizationPartyIdAsOwnerWhenCreating
 *   - out: issuerPartyId, receiverPartyId, organizationPartyIdAsOwnerWhenCreating
 *
 * FOUR INVARIANTS (method names match the YAML):
 *   1. settingValuesAreYorN
 *        Trivial seed check: PartySettingType DteLoadUseReceiverAsOwner and DteLoadUseIssuerAsOwner
 *        exist with defaultValue='N' (data/AAAInstallData.xml:58-59). No fixtures.
 *   2. issuerAndReceiverOwnerMutuallyExclusive
 *        issuer (OrgInternal) + receiver (OrgInternal); DteEnvio rutEmisor=issuer, rutReceptor=receiver;
 *        BOTH flags 'Y' (DteLoadUseReceiverAsOwner on the RECEIVER AND DteLoadUseIssuerAsOwner on the
 *        ISSUER). Calling the finder hard-errors -> "owner tanto a receptor como emisor". This guards
 *        the bug fix: the error fires ONLY when BOTH flags are set, so the issuer flag MUST be read.
 *   3. ownerResolvesToTopAncestor
 *        receiver (OrgInternal) with DteLoadUseReceiverAsOwner='Y' and a PrtOrgRollup chain
 *        receiver -> parent -> TOP; issuer that is NOT OrgInternal. organizationPartyIdAsOwnerWhenCreating
 *        must equal the TOP ancestor partyId, not the receiver itself.
 *   4. receiverFlagPrecedenceWithInternalIssuer
 *        receiver (OrgInternal, NO rollup parent) flagged DteLoadUseReceiverAsOwner='Y'; issuer
 *        (OrgInternal) NOT flagged. The case the bug fix flips: previously a spurious error, now NO
 *        error and the receiver is selected as owner (top ancestor IS the receiver, no rollup chain).
 *
 * RUTs (all fresh, unique to THIS class, mod-11 DV verified):
 *   test2 issuer   64567890-7   (sum 191; 191%11=4; DV=11-4=7)
 *   test2 receiver 65678901-8   (sum 190; 190%11=3; DV=11-3=8)  -- unique + OrgInternal -> failOnDuplicate:true safe
 *   test3 chain parent 66789012-8   (sum 179; 179%11=3; DV=11-3=8)   -- on taParentPartyId
 *   test3 chain top    67890123-7   (sum 158; 158%11=4; DV=11-4=7)   -- on taTopPartyId (expected owner)
 *   test3 receiver 68901234-5   (sum 127; 127%11=6; DV=11-6=5)   -- unique + OrgInternal -> failOnDuplicate:true safe
 *   test3 issuer   69012345-2   (sum 86;  86%11=9;  DV=11-9=2)   -- party WITHOUT OrgInternal role
 *   test4 issuer   70123456-1   (sum 98;  98%11=10; DV=11-10=1)  -- OrgInternal, NOT flagged
 *   test4 receiver 71234567-5   (sum 127; 127%11=6; DV=11-6=5)   -- unique + OrgInternal -> failOnDuplicate:true safe; flagged owner, no rollup parent
 *
 * Sequence band: 71500 (Party) — verified free against the suite (CafAutoRequest/CafValidity use 71000,
 * CafFolioRollup uses 77100; 71500 sits in an unused gap). DteEnvio uses 71600 (no other class bases
 * DteEnvio below 80000). Reset in cleanupSpec.
 *
 * MUTATION ISOLATION: per-test transaction begin in setup(), rollback in cleanup(). The
 * mutual-exclusivity test marks the tx rollback-only; the per-test rollback handles that cleanly.
 * Persistent fixtures (parties, RUTs, rollup, DteEnvios, PartySetting) are created in setupSpec and
 * removed in cleanupSpec, so per-test rollback never destroys them.
 */
class DteImportOwnerSelectionContractTests extends Specification {

    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteImportOwnerSelectionContractTests.class)
    @Shared ExecutionContext ec

    // Fresh, class-unique RUTs (mod-11 DV verified in the block comment above).
    @Shared String issuerRut = "64567890-7"
    @Shared String receiverRut = "65678901-8"
    @Shared String parentRut = "66789012-8"
    @Shared String topRut = "67890123-7"

    // Fresh RUTs for the receiver-flag-precedence test (test 4) — distinct from all above.
    //   rp issuer   70123456-1  (sum 98;  98%11=10; DV=11-10=1)
    //   rp receiver 71234567-5  (sum 127; 127%11=6; DV=11-6=5)
    @Shared String rpIssuerRut = "70123456-1"
    @Shared String rpReceiverRut = "71234567-5"

    // -- Fixture for the mutual-exclusivity test (test 2): both parties internal --
    @Shared String meIssuerPartyId
    @Shared String meReceiverPartyId
    @Shared String meEnvioId

    // -- Fixture for the receiver-flag-precedence test (test 4): both internal, only receiver flagged --
    @Shared String rpIssuerPartyId      // issuer (OrgInternal) — NOT flagged
    @Shared String rpReceiverPartyId    // receiver (OrgInternal, NO rollup parent) — flagged owner
    @Shared String rpEnvioId

    // -- Fixture for the top-ancestor test (test 3): receiver internal (+rollup), issuer NOT internal --
    @Shared String taIssuerPartyId      // issuer party WITHOUT OrgInternal role
    @Shared String taReceiverPartyId    // receiver (OrgInternal) — bottom of the rollup chain
    @Shared String taParentPartyId      // middle of the chain
    @Shared String taTopPartyId         // top ancestor — expected owner
    @Shared String taEnvioId

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")

        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 71500, 100)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.DteEnvio", 71600, 50)

        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
        try {
            // ===== Test-2 fixture (committed): issuer (OrgInternal,RUT) + receiver (OrgInternal,RUT) =====
            // DteEnvio rutEmisor=issuerRut, rutReceptor=receiverRut. BOTH flags set:
            // receiver DteLoadUseReceiverAsOwner='Y' AND issuer DteLoadUseIssuerAsOwner='Y'.
            // Under the symmetric logic the hard-error fires ONLY when BOTH flags are 'Y', so this
            // case now genuinely requires the issuer flag to be READ (it guards the bug fix).
            meIssuerPartyId = createInternalOrg("ME Issuer Test DIOS", issuerRut)
            meReceiverPartyId = createInternalOrg("ME Receiver Test DIOS", receiverRut)
            ec.service.sync().name("create#mantle.party.PartySetting").parameters([
                    partyId: meReceiverPartyId, partySettingTypeId: "DteLoadUseReceiverAsOwner", settingValue: "Y"]).call()
            ec.service.sync().name("create#mantle.party.PartySetting").parameters([
                    partyId: meIssuerPartyId, partySettingTypeId: "DteLoadUseIssuerAsOwner", settingValue: "Y"]).call()
            meEnvioId = createEnvio(issuerRut, receiverRut)

            // ===== Test-4 fixture (committed): receiver-flag precedence with an internal-but-unflagged issuer =====
            // The case the bug fix flips: previously a spurious error, now selects the receiver.
            // receiver (OrgInternal, NO rollup parent) flagged DteLoadUseReceiverAsOwner='Y';
            // issuer (OrgInternal) with NO DteLoadUseIssuerAsOwner setting. Expect NO error and
            // owner = receiver itself (no rollup chain -> top ancestor IS the receiver).
            rpIssuerPartyId = createInternalOrg("RP Issuer Test DIOS", rpIssuerRut)
            rpReceiverPartyId = createInternalOrg("RP Receiver Test DIOS", rpReceiverRut)
            ec.service.sync().name("create#mantle.party.PartySetting").parameters([
                    partyId: rpReceiverPartyId, partySettingTypeId: "DteLoadUseReceiverAsOwner", settingValue: "Y"]).call()
            rpEnvioId = createEnvio(rpIssuerRut, rpReceiverRut)

            // ===== Test-3 PARTIES (committed) — RUTs/flag/rollup/envío are added INSIDE the test tx =====
            // issuer: NO OrgInternal role -> get#IsPartyOrgInternal=false -> mutual-exclusivity branch
            // never fires. receiver/parent/top: OrgInternal so the PrtOrgRollup walk has clean roles.
            // RUTs are registered in the test (not here) so the test 3 receiver RUT stays distinct from
            // test 2's receiver (65678901-8) and the rollup/flag roll back with the per-test transaction.
            taIssuerPartyId = createNonInternalParty("TA Issuer Test DIOS")
            taTopPartyId = createInternalOrg("TA Top Ancestor Test DIOS", topRut)
            taParentPartyId = createInternalOrg("TA Parent Test DIOS", parentRut)
            taReceiverPartyId = createInternalOrg("TA Receiver Test DIOS", null)

            ec.transaction.commit()
        } catch (Throwable t) {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("setupSpec exception", t)
            throw t
        }
    }

    private String createInternalOrg(String name, String rut) {
        Map p = ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
        String pid = p.partyId
        ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: pid, organizationName: name]).call()
        ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: pid, roleTypeId: "OrgInternal"]).call()
        if (rut != null) {
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                    .parameters([partyId: pid, partyIdTypeEnumId: "PtidNationalTaxId", idValue: rut]).call()
        }
        return pid
    }

    private String createNonInternalParty(String name) {
        Map p = ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
        String pid = p.partyId
        ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: pid, organizationName: name]).call()
        // Deliberately NO OrgInternal PartyRole -> get#IsPartyOrgInternal returns false.
        return pid
    }

    private String createEnvio(String rutEmisor, String rutReceptor) {
        Map e = ec.service.sync().name("create#mchile.dte.DteEnvio").parameters([
                envioTypeEnumId: "Ftde-EnvioDte",
                statusId       : "Ftde-Received",
                rutEmisor      : rutEmisor,
                rutReceptor    : rutReceptor
        ]).call()
        return e.envioId
    }

    def cleanupSpec() {
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
        try {
            for (String eid : [meEnvioId, taEnvioId, rpEnvioId]) {
                if (eid) ec.entity.find("mchile.dte.DteEnvio").condition("envioId", eid).deleteAll()
            }
            List<String> pids = [meIssuerPartyId, meReceiverPartyId,
                                 taIssuerPartyId, taReceiverPartyId, taParentPartyId, taTopPartyId,
                                 rpIssuerPartyId, rpReceiverPartyId].findAll { it }
            // Rollup relationships first (FK to Party), then party-scoped child rows, then Party.
            for (String pid : pids) {
                ec.entity.find("mantle.party.PartyRelationship").condition("fromPartyId", pid).deleteAll()
                ec.entity.find("mantle.party.PartyRelationship").condition("toPartyId", pid).deleteAll()
            }
            for (String pid : pids) {
                ec.entity.find("mantle.party.PartySetting").condition("partyId", pid).deleteAll()
                ec.entity.find("mantle.party.PartyIdentification").condition("partyId", pid).deleteAll()
                ec.entity.find("mantle.party.PartyRole").condition("partyId", pid).deleteAll()
                ec.entity.find("mantle.party.Organization").condition("partyId", pid).deleteAll()
                ec.entity.find("mantle.party.Party").condition("partyId", pid).deleteAll()
            }
            ec.transaction.commit()
        } catch (Throwable t) {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("cleanupSpec exception", t)
        }
        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")
        ec.entity.tempResetSequencedIdPrimary("mchile.dte.DteEnvio")
        ec.message.clearAll()
        ec.user.logoutUser()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
        if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("test cleanup", null)
        ec.message.clearAll()
    }

    def "settingValuesAreYorN"() {
        when: "the two owner-selection PartySettingType definitions are read from seed"
        def recv = ec.entity.find("mantle.party.PartySettingType")
                .condition("partySettingTypeId", "DteLoadUseReceiverAsOwner").disableAuthz().one()
        def issr = ec.entity.find("mantle.party.PartySettingType")
                .condition("partySettingTypeId", "DteLoadUseIssuerAsOwner").disableAuthz().one()

        then: "both exist and default to 'N' (data/AAAInstallData.xml:58-59)"
        recv != null
        issr != null
        recv.defaultValue == "N"
        issr.defaultValue == "N"
    }

    def "issuerAndReceiverOwnerMutuallyExclusive"() {
        when: "the finder runs on an envío whose receiver AND issuer are BOTH flagged owner (both internal)"
        ec.service.sync().name("mchile.sii.dte.DteEnvioProcessingServices.get#PartyIdProcessingDetailForEnvio")
                .parameters([envioId: meEnvioId]).call()

        then: "the service hard-errors: receiver and issuer cannot both be owner (issuer flag IS read)"
        ec.message.hasError()
        ec.message.errorsString.contains("owner tanto a receptor como emisor")
    }

    def "receiverFlagPrecedenceWithInternalIssuer"() {
        when: "the finder runs on an envío whose receiver is flagged owner and whose issuer is internal but UNFLAGGED"
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioProcessingServices.get#PartyIdProcessingDetailForEnvio")
                .parameters([envioId: rpEnvioId]).call()

        then: "no error: only the receiver is flagged, so receiver precedence applies (the bug-fix case)"
        !ec.message.hasError()

        and: "the receiver is selected as owner; with no rollup parent the top ancestor IS the receiver"
        result.receiverPartyId == rpReceiverPartyId
        result.issuerPartyId == rpIssuerPartyId
        result.organizationPartyIdAsOwnerWhenCreating == rpReceiverPartyId
    }

    def "ownerResolvesToTopAncestor"() {
        given: "test-3 receiver gets its own unique RUT + owner flag, a receiver->parent->TOP rollup chain, and a non-internal-issuer envío"
        // Created inside the per-test tx (not setupSpec) so the receiver RUT, flag and rollup roll back
        // with the test and never clash with test 2's committed receiver RUT (65678901-8).
        // RUTs verified mod-11:
        //   receiver 68901234-5  (8+9+8+5+0+63+16+18=127; 127%11=6; DV=11-6=5)
        //   issuer   69012345-2  (10+12+12+10+6+0+18+18=86; 86%11=9; DV=11-9=2)
        String t3ReceiverRut = "68901234-5"
        String t3IssuerRut = "69012345-2"

        ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: taReceiverPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: t3ReceiverRut]).call()
        ec.service.sync().name("create#mantle.party.PartySetting").parameters([
                partyId: taReceiverPartyId, partySettingTypeId: "DteLoadUseReceiverAsOwner", settingValue: "Y"]).call()

        // PrtOrgRollup chain: receiver -> parent -> TOP (date-valid, fromDate in the past).
        Timestamp past = new Timestamp(System.currentTimeMillis() - 86400000L)
        ec.service.sync().name("create#mantle.party.PartyRelationship").parameters([
                relationshipTypeEnumId: "PrtOrgRollup",
                fromPartyId: taReceiverPartyId, fromRoleTypeId: "OrgInternal",
                toPartyId: taParentPartyId, toRoleTypeId: "OrgInternal", fromDate: past]).call()
        ec.service.sync().name("create#mantle.party.PartyRelationship").parameters([
                relationshipTypeEnumId: "PrtOrgRollup",
                fromPartyId: taParentPartyId, fromRoleTypeId: "OrgInternal",
                toPartyId: taTopPartyId, toRoleTypeId: "OrgInternal", fromDate: past]).call()

        // Issuer party (taIssuerPartyId, NO OrgInternal role) gets its RUT here for the envío's rutEmisor.
        ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: taIssuerPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: t3IssuerRut]).call()
        taEnvioId = createEnvio(t3IssuerRut, t3ReceiverRut)

        when: "the finder resolves ownership for this envío"
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioProcessingServices.get#PartyIdProcessingDetailForEnvio")
                .parameters([envioId: taEnvioId]).call()

        then: "no error (issuer not internal -> mutual-exclusivity branch never fires)"
        !ec.message.hasError()

        and: "owner is the TOP ancestor of the receiver's rollup chain, not the receiver itself"
        result.receiverPartyId == taReceiverPartyId
        result.organizationPartyIdAsOwnerWhenCreating == taTopPartyId
        result.organizationPartyIdAsOwnerWhenCreating != taReceiverPartyId
    }
}
