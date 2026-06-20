package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

/**
 * Contract: sii-production-environment-flag
 *
 * The per-party SII environment flags (dteIsProduction / boletaIsProduction /
 * bheIsProduction) are NOT stored columns — they are DERIVED. The single global
 * truth `systemIsProduction` (deployment property moquichile.dte.systemIsProduction)
 * gates a per-party PartySetting, yielding three Booleans:
 *
 *     <flag>IsProduction == systemIsProduction && (<Type>-PartySetting settingValue == 'true')
 *
 * where the PartySetting value is resolved NEAREST-ANCESTOR-FIRST over PrtOrgRollup
 * (a descendant with no own setting inherits the nearest ancestor's value; the
 * descendant's OWN setting — even 'false' — overrides the ancestor's). Because the
 * system gate is an AND, production is IMPOSSIBLE for any party while the system runs
 * in certification mode, regardless of the PartySetting value.
 *
 * CANONICAL READ (already exists — no production code is changed by this test):
 *   mchile.sii.dte.DteInternalServices.resolve#IsProductionFlags
 *     in : partyId (required), systemIsProduction (Boolean, OPTIONAL)
 *     out: systemIsProduction, dteIsProduction, boletaIsProduction, bheIsProduction
 *   The PartySetting types are moit.dte.DteIsProduction / moit.dte.BoletaIsProduction /
 *   moit.dte.BheIsProduction.
 *
 * WHY systemIsProduction IS PASSED EXPLICITLY:
 *   resolve#IsProductionFlags reads the global moquichile.dte.systemIsProduction
 *   property ONLY when the in-param is null. By passing the in-param explicitly we
 *   exercise BOTH the production (true) and certification (false) branches
 *   deterministically WITHOUT mutating the global property — keeping the test
 *   hermetic and independent of the build's deployment configuration.
 *
 * WHY PartySettingType ROWS ARE PROVISIONED IN setupSpec:
 *   mantle.party.PartySetting has an FK to mantle.party.PartySettingType. The three
 *   moit.dte.{Dte,Boleta,Bhe}IsProduction type rows are seeded cross-component in
 *   moit-erp (data/ABAPreferenceData.xml), but the MoquiChile test data set does not
 *   load moit-erp seed. So we create them create-if-absent here. They are harmless
 *   shared type definitions and are intentionally LEFT in place on cleanup.
 *
 * NO RUT NEEDED:
 *   resolve#IsProductionFlags -> resolve#InheritedPartySetting reads PartySetting and
 *   walks PrtOrgRollup only. It never resolves a RUT, so the test parties need only
 *   Party + Organization + OrgInternal PartyRole — no PartyIdentification, hence the
 *   check#Rut EECA never fires.
 *
 * The two invariants enforced here (names match the contract YAML `test:` refs):
 *   1. flagIsSystemAndSetting           — the AND-gate derivation across both system
 *      branches, plus the absent-setting => false case.
 *   2. flagInheritsNearestAncestorSetting — PrtOrgRollup inheritance and descendant
 *      own-setting-wins override.
 */
class SiiProductionEnvironmentFlagContractTests extends Specification {

    @Shared protected final static Logger logger = LoggerFactory.getLogger(SiiProductionEnvironmentFlagContractTests.class)
    @Shared ExecutionContext ec

    // PartySetting type ids (FK target on mantle.party.PartySetting).
    @Shared List<String> settingTypeIds = ['moit.dte.DteIsProduction', 'moit.dte.BoletaIsProduction', 'moit.dte.BheIsProduction']

    // Unique party ids for THIS class (timestamp-suffixed to avoid cross-class/run collisions).
    @Shared String stamp = "${System.currentTimeMillis()}"
    @Shared String partyP  = "TEST_SPF_P_${stamp}"     // own settings, AND-gate
    @Shared String partyP2 = "TEST_SPF_P2_${stamp}"    // no settings, absent => false
    @Shared String parentA = "TEST_SPF_A_${stamp}"     // ancestor with DteIsProduction='true'
    @Shared String childB  = "TEST_SPF_B_${stamp}"     // descendant inheriting / overriding

    @Shared List<String> allPartyIds = []

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        allPartyIds = [partyP, partyP2, parentA, childB]

        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
        try {
            // Provision the PartySettingType FK targets create-if-absent (moit-erp seed not loaded here).
            for (String stId in settingTypeIds) {
                if (ec.entity.find("mantle.party.PartySettingType").condition("partySettingTypeId", stId).disableAuthz().one() == null) {
                    ec.service.sync().name("create#mantle.party.PartySettingType")
                            .parameters([partySettingTypeId: stId, description: "test ${stId}", defaultValue: "false"]).disableAuthz().call()
                }
            }

            // Each party: Party + OrgInternal PartyRole + Organization. No RUT/PartyIdentification.
            for (String pid in allPartyIds) {
                ec.service.sync().name("create#mantle.party.Party")
                        .parameters([partyId: pid, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
                ec.service.sync().name("create#mantle.party.PartyRole")
                        .parameters([partyId: pid, roleTypeId: "OrgInternal"]).call()
                ec.service.sync().name("create#mantle.party.Organization")
                        .parameters([partyId: pid, organizationName: "SPF Test ${pid}"]).call()
            }

            // PrtOrgRollup: childB (child) -> parentA (parent).
            // partyRelationshipId OMITTED on purpose: a "<child>-<parent>" id overflows the
            // 40-char PK column, so let Moqui auto-sequence it.
            ec.service.sync().name("create#mantle.party.PartyRelationship").parameters([
                    relationshipTypeEnumId: "PrtOrgRollup",
                    fromPartyId           : childB, fromRoleTypeId: "OrgInternal",
                    toPartyId             : parentA, toRoleTypeId: "OrgInternal",
                    fromDate              : new Timestamp(System.currentTimeMillis() - 86400000L)
            ]).call()

            if (ec.message.hasError()) {
                String err = ec.message.errorsString
                ec.message.clearErrors()
                ec.transaction.rollback("setup failed", null)
                throw new IllegalStateException("Test setup failed: ${err}")
            }
            ec.transaction.commit()
        } catch (Throwable t) {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("setup exception", t)
            throw t
        }
    }

    def cleanupSpec() {
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
        try {
            // FK-safe order: PartySetting (FK -> PartySettingType + Party), then the rollup
            // relationship, then party-scoped child rows, then Party.
            // PartySettingType rows are intentionally LEFT (harmless shared type defs).
            for (String pid in allPartyIds) {
                ec.entity.find("mantle.party.PartySetting").condition("partyId", pid).deleteAll()
            }
            ec.entity.find("mantle.party.PartyRelationship").condition("fromPartyId", childB).deleteAll()
            for (String pid in allPartyIds) {
                ec.entity.find("mantle.party.PartyRole").condition("partyId", pid).deleteAll()
                ec.entity.find("mantle.party.Organization").condition("partyId", pid).deleteAll()
                ec.entity.find("mantle.party.Party").condition("partyId", pid).deleteAll()
            }
            ec.transaction.commit()
        } catch (Throwable t) {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("cleanup exception", t)
        }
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
        // Roll back per-test PartySetting mutations so each method starts from the
        // setupSpec baseline (no own settings on the parties it creates them for).
        if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("test cleanup", null)
        ec.message.clearAll()
    }

    /** Helper: create (or replace) a PartySetting on a party. */
    private void putSetting(String partyId, String partySettingTypeId, String settingValue) {
        ec.entity.find("mantle.party.PartySetting")
                .condition("partyId", partyId).condition("partySettingTypeId", partySettingTypeId)
                .disableAuthz().deleteAll()
        ec.service.sync().name("create#mantle.party.PartySetting")
                .parameters([partyId: partyId, partySettingTypeId: partySettingTypeId, settingValue: settingValue])
                .disableAuthz().call()
    }

    private Map resolveFlags(String partyId, boolean systemIsProduction) {
        return ec.service.sync().name("mchile.sii.dte.DteInternalServices.resolve#IsProductionFlags")
                .parameters([partyId: partyId, systemIsProduction: systemIsProduction]).call()
    }

    def "flagIsSystemAndSetting"() {
        given: "party P has DTE='true', Boleta='true', BHE='false'"
        putSetting(partyP, "moit.dte.DteIsProduction", "true")
        putSetting(partyP, "moit.dte.BoletaIsProduction", "true")
        putSetting(partyP, "moit.dte.BheIsProduction", "false")

        when: "the system is in PRODUCTION mode (in-param true)"
        Map prod = resolveFlags(partyP, true)

        then: "no error and the out-param echoes the system flag"
        !ec.message.hasError()
        prod.systemIsProduction == true

        and: "each flag == systemIsProduction && (its PartySetting == 'true')"
        prod.dteIsProduction == true       // true && 'true'
        prod.boletaIsProduction == true    // true && 'true'
        prod.bheIsProduction == false      // true && 'false'

        when: "the SAME party is resolved with the system in CERTIFICATION mode (in-param false)"
        Map cert = resolveFlags(partyP, false)

        then: "no error and the system gate forces EVERY flag false despite 'true' settings"
        // This is the key 'production is impossible in cert mode' assertion.
        !ec.message.hasError()
        cert.systemIsProduction == false
        cert.dteIsProduction == false
        cert.boletaIsProduction == false
        cert.bheIsProduction == false

        when: "a party with NO PartySetting at all is resolved in production mode"
        Map noSetting = resolveFlags(partyP2, true)

        then: "an absent setting resolves to false"
        !ec.message.hasError()
        noSetting.systemIsProduction == true
        noSetting.dteIsProduction == false
    }

    def "flagInheritsNearestAncestorSetting"() {
        given: "ancestor A has DteIsProduction='true'; child B (rollup B->A) has NO own setting"
        putSetting(parentA, "moit.dte.DteIsProduction", "true")
        // childB deliberately has no own moit.dte.DteIsProduction setting.

        when: "child B is resolved in production mode"
        Map inherited = resolveFlags(childB, true)

        then: "B inherits A's 'true' via PrtOrgRollup => dteIsProduction true"
        !ec.message.hasError()
        inherited.dteIsProduction == true

        when: "child B is given its OWN DteIsProduction='false' and resolved again"
        putSetting(childB, "moit.dte.DteIsProduction", "false")
        Map overridden = resolveFlags(childB, true)

        then: "the descendant's own setting overrides the ancestor's 'true' => false"
        !ec.message.hasError()
        overridden.dteIsProduction == false
    }
}
