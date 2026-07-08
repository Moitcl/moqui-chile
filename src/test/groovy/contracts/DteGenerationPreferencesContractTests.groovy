package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityList
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `dte-generation-user-preferences`.
   See runtime/component/MoquiChile/.agent-os/contracts/dte-generation-user-preferences.yml

   Contract: the UserPreferenceKey-based DTE-generation switches
   (mchile.dte.AddDiscountSubitemDescription default 'true', mchile.dte.PreferHiddenDiscountInParent
   default 'false', mchile.dte.FetchEmailFromSiiInCert default 'false') must each be declared as an
   Enumeration(enumTypeId='UserPreferenceKey') AND carry an ALL_USERS UserGroupPreference default, so
   getPreference() never returns null during generation.

   Accessor under test: mchile.sii.dte.DtePreferenceServices.get#DteGenerationPreferences
     in : (none)
     out: addDiscountSubitemDescription, preferHiddenDiscountInParent, fetchEmailFromSiiInCert (Booleans)

   These are READ-ONLY seed assertions plus a pure accessor exercise: no row mutation, no DTE
   generation, no external systems — so NO fixtures and NO per-test transaction are needed.
   (ec.user.getPreference resolves the ALL_USERS default only when logged in — the suite logs in
   john.doe in setupSpec, so the accessor returns the seeded defaults.)

   Covers the contract invariants:
   - all-keys-seeded-with-default        -> allKeysSeededWithAllUsersDefault
   - default-values-match-doctrine       -> defaultValuesMatchDoctrine
   - no-unseeded-generation-preference-read -> noUnseededGenerationPreferenceRead

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/SiiReceptionEstadoCodesContractTests.groovy. */

class DteGenerationPreferencesContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteGenerationPreferencesContractTests.class)
    @Shared ExecutionContext ec

    @Shared List<String> GENERATION_KEYS = [
            'mchile.dte.AddDiscountSubitemDescription',
            'mchile.dte.PreferHiddenDiscountInParent',
            'mchile.dte.FetchEmailFromSiiInCert'
    ]

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE).
        // getPreference resolves the ALL_USERS default only while logged in.
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
    }

    private EntityValue allUsersDefault(String preferenceKey) {
        return ec.entity.find("moqui.security.UserGroupPreference")
                .condition("userGroupId", "ALL_USERS")
                .condition("preferenceKey", preferenceKey).one()
    }

    def "allKeysSeededWithAllUsersDefault"() {
        when: "each generation key is checked for its Enumeration and ALL_USERS default"
        List missing = []
        GENERATION_KEYS.each { String key ->
            EntityValue keyEnum = ec.entity.find("moqui.basic.Enumeration")
                    .condition("enumTypeId", "UserPreferenceKey")
                    .condition("enumId", key).one()
            if (keyEnum == null) missing.add("${key} (no UserPreferenceKey Enumeration)".toString())
            if (allUsersDefault(key) == null) missing.add("${key} (no ALL_USERS UserGroupPreference)".toString())
        }

        then: "every key has both an Enumeration and an ALL_USERS UserGroupPreference"
        missing.isEmpty()
    }

    def "defaultValuesMatchDoctrine"() {
        when: "the ALL_USERS default values are read"
        Map<String, String> expected = [
                'mchile.dte.AddDiscountSubitemDescription': 'true',
                'mchile.dte.PreferHiddenDiscountInParent' : 'false',
                'mchile.dte.FetchEmailFromSiiInCert'      : 'false'
        ]
        List mismatches = []
        expected.each { String key, String expectedValue ->
            EntityValue pref = allUsersDefault(key)
            String actual = pref?.preferenceValue
            if (actual != expectedValue) mismatches.add("${key} preferenceValue=${actual} (expected ${expectedValue})".toString())
        }

        then: "each default matches the contract doctrine"
        mismatches.isEmpty()
    }

    def "noUnseededGenerationPreferenceRead"() {
        when: "every seeded mchile.dte.* preference key is checked for an ALL_USERS default"
        EntityList genKeyEnums = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumTypeId", "UserPreferenceKey")
                .condition("enumId", "like", "mchile.dte.%").list()
        List withoutDefault = []
        genKeyEnums.each { EntityValue ev ->
            if (allUsersDefault((String) ev.enumId) == null) withoutDefault.add((String) ev.enumId)
        }

        and: "the canonical accessor is invoked"
        ec.message.clearAll()
        Map prefs = ec.service.sync().name("mchile.sii.dte.DtePreferenceServices.get#DteGenerationPreferences").call()

        then: "no generation-preference key lacks an ALL_USERS default (so no read returns null)"
        !genKeyEnums.isEmpty()
        withoutDefault.isEmpty()

        and: "the accessor returns non-null Booleans for all three out-params"
        !ec.message.hasError()
        prefs.addDiscountSubitemDescription instanceof Boolean
        prefs.preferHiddenDiscountInParent instanceof Boolean
        prefs.fetchEmailFromSiiInCert instanceof Boolean
    }
}
