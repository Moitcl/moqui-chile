package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `entity-filter-dte-tenant-scope`.
   See runtime/component/MoquiChile/.agent-os/contracts/entity-filter-dte-tenant-scope.yml

   Invariant enforced here: the row-level tenant scoping of DTE data is defined by
   moqui.security.EntityFilter rows under the MANTLE_USER_ORG / MANTLE_ACTIVE_ORG filter sets. The
   FiscalTaxDocument filter scopes by issuerPartyId / receiverPartyId; the DteEnvio filter additionally
   scopes by rutEmisor / rutReceptor (the rut-string fallback so a party-less envio is still visible).

   The filter expression lives in moqui.security.EntityFilter.filterMap (a Groovy expression evaluating
   to a Map) — NOT a 'filterMapJson' column (framework/entity/SecurityEntities.xml; data/AAAInstallData.xml:50-55).

   Read-only (no entity writes), so no transaction wrapping is needed.

   NOTE — why only the structural invariant is enforced (documented in the contract findings):
   the behavioral visibility half ("a row is HIDDEN when out of filterOrgIds/filterOrgRuts scope")
   cannot be asserted under the shared test user john.doe (EX_JOHN_DOE): john.doe is an ADMIN
   (data/TestData.xml:14), and an admin's matched ArtifactAuthz carries no ArtifactAuthzFilter rows, so
   ArtifactExecutionFacadeImpl.getFindFiltersForUser() returns null and EntityFilters are never applied —
   the rows stay visible regardless of scope (an admin BYPASS, not an authz denial; same limitation
   General/RutTests.groovy test 009 notes at :722-725). Enforcing the HIDDEN half needs a non-admin test
   user granted the MANTLE_USER_ORG-filtered authz on the DTE entities (a test-data addition tracked as a
   follow-up). The structural filter-key check below is the load-bearing guard and is fully enforceable.

   Mirrors contracts/DteEnvioStatusContractTests.groovy:
   - extends spock.lang.Specification, ec in setupSpec(), login "john.doe"/"moqui"
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup() / ec.destroy() in cleanupSpec() */

class EntityFilterDteTenantScopeContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(EntityFilterDteTenantScopeContractTests.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.artifactExecution.disableAuthz()
        ec.message.clearAll()
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
    }

    def "filterRowsDefineDocumentedKeys"() {
        given: "the EntityFilter rows that scope DTE data (filterMap expression, not filterMapJson)"
        List ftdFilters = ec.entity.find("moqui.security.EntityFilter")
                .condition("entityName", "mchile.dte.FiscalTaxDocument").disableAuthz().list()
        List envioFilters = ec.entity.find("moqui.security.EntityFilter")
                .condition("entityName", "mchile.dte.DteEnvio").disableAuthz().list()

        expect: "filter rows exist for both DTE entities"
        !ec.message.hasError()
        ftdFilters.size() > 0
        envioFilters.size() > 0

        and: "the FiscalTaxDocument filter scopes by issuerPartyId and receiverPartyId"
        ftdFilters.any { it.filterMap?.contains('issuerPartyId') && it.filterMap?.contains('receiverPartyId') }

        and: "the DteEnvio filter additionally scopes by rutEmisor and rutReceptor (the party-less fallback)"
        envioFilters.any {
            it.filterMap?.contains('issuerPartyId') && it.filterMap?.contains('receiverPartyId') &&
                    it.filterMap?.contains('rutEmisor') && it.filterMap?.contains('rutReceptor')
        }
    }
}
