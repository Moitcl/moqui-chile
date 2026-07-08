package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `dte-content-storage-base-url` (kind: payload).
   See runtime/component/MoquiChile/.agent-os/contracts/dte-content-storage-base-url.yml

   Contract: the base storage URL under which a party's DTE document artifacts are
   persisted/located, resolved through the canonical finder
   mchile.sii.dte.DteInternalServices.get#DocumentStorageBaseUrl
   (DteInternalServices.xml:796). The BASE resolver tested here returns the
   MOIT_DTE_BUCKET_LOCATION env value when set, else the dbresource://moit/erp/dte
   default. The per-party PartySetting + PrtOrgRollup-inheritance + tenant-prefix
   resolution is a moit-utils OVERRIDE that is NOT loaded in this suite — so this
   class tests ONLY the base env/default resolver plus the seeded PartySettingType.
   The override (the real canonical_writer of the resolved value) is owned and
   tested downstream and is intentionally out of scope here.

   This class only READS, so the per-test transaction wrapper is for isolation hygiene
   (harmless): setup() begins, cleanup() rolls back.

   Covers the contract invariants:
   - resolves-configured-base-url -> resolvesConfiguredBaseUrl
       (BASE finder returns a non-null baseUrl equal to the env-or-default fallback)
   - party-setting-type-seeded   -> partySettingTypeSeeded
       (the moit.dte.DocumentStorageBaseUrl PartySettingType is seeded;
        data/ACADteData.xml:65)

   Mirrors contracts/FtdSiiActionDeadlineContractTests.groovy:
   - extends spock.lang.Specification; login "john.doe"/"moqui"; disableAuthz();
     clearAll() in setup() */

class DteContentStorageBaseUrlContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteContentStorageBaseUrlContractTests.class)
    @Shared ExecutionContext ec

    static final String FINDER = "mchile.sii.dte.DteInternalServices.get#DocumentStorageBaseUrl"

    def setupSpec() {
        ec = Moqui.getExecutionContext()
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

    def "resolvesConfiguredBaseUrl"() {
        given: "the env-or-default expression computed exactly as the BASE resolver does"
        // Mirror of DteInternalServices.xml:833-834 so the assertion holds whether or
        // not CI sets MOIT_DTE_BUCKET_LOCATION.
        String expected = System.getenv('MOIT_DTE_BUCKET_LOCATION') ?: 'dbresource://moit/erp/dte'

        when: "the canonical finder is called (a dummy partyId; ignored by the base resolver)"
        Map result = ec.service.sync().name(FINDER)
                .parameters([partyId: 'TEST-STORAGE-PARTY']).call()

        then: "no error, and baseUrl is the non-null env-or-default fallback"
        !ec.message.hasError()
        result.baseUrl != null
        result.baseUrl == expected
    }

    def "partySettingTypeSeeded"() {
        when: "looking up the moit.dte.DocumentStorageBaseUrl PartySettingType"
        EntityValue settingType = ec.entity.find("mantle.party.PartySettingType")
                .condition("partySettingTypeId", "moit.dte.DocumentStorageBaseUrl")
                .disableAuthz().one()

        then: "the seeded type exists (data/ACADteData.xml:65)"
        settingType != null
        settingType.partySettingTypeId == "moit.dte.DocumentStorageBaseUrl"
    }
}
