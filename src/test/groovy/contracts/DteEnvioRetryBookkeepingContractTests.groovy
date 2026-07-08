package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `dte-envio-retry-bookkeeping`.
   See runtime/component/MoquiChile/.agent-os/contracts/dte-envio-retry-bookkeeping.yml

   Invariant (two facets):
   1. Escalation targets are defined statuses: the terminal retry-escalation family returned by the
      canonical read mchile.sii.dte.DteEnvioServices.get#FailureEnvioStatusList is entirely contained
      in the defined StatusItem set of statusTypeId='DteEnvio'.
   2. The escalation operator is consistent: once retries are exhausted, the SII-upload scripts escalate
      using the unified `attemptCount < maxFail` boundary (continue retrying while strictly below the cap;
      escalate at/above it). The off-by-one `attemptCount <= maxFail` boundary is forbidden.

   Covers:
   - escalationTargetsAreDefinedStatuses -> every escalation target is a defined DteEnvio StatusItem
   - escalationOperatorIsConsistent      -> source-inspection guard over the two SII-upload groovy scripts

   These tests are read-only (no entity writes), so no transaction wrapping is needed.

   Mirrors contracts/DteEnvioStatusContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared moit-test user)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class DteEnvioRetryBookkeepingContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteEnvioRetryBookkeepingContractTests.class)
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

    def "escalationTargetsAreDefinedStatuses"() {
        given: "the defined DteEnvio StatusItem set"
        def statusItemList = ec.entity.find("moqui.basic.StatusItem")
                .condition("statusTypeId", "DteEnvio").selectField("statusId").disableAuthz().list()
        Set definedSet = statusItemList.collect { it.statusId } as Set

        when: "the canonical escalation-target read is called"
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.get#FailureEnvioStatusList")
                .call()
        Set statusIdList = result.statusIdList as Set

        then: "the escalation set is non-empty and every target is a defined DteEnvio StatusItem"
        !ec.message.hasError()
        definedSet.size() > 0
        statusIdList.size() > 0
        // Surface the offending literal(s) on failure.
        Set offenders = statusIdList - definedSet
        offenders.isEmpty()
        statusIdList.every { it in definedSet }
    }

    def "escalationOperatorIsConsistent"() {
        given: "the two SII-upload groovy script sources"
        String dteSource = ec.resource.getLocationReference(
                "component://MoquiChile/service/mchile/sii/dte/groovy/enviaSiiEnvioDte.groovy").getText()
        String boletaSource = ec.resource.getLocationReference(
                "component://MoquiChile/service/mchile/sii/dte/groovy/enviaSiiEnvioBoleta.groovy").getText()

        expect: "neither script uses the off-by-one boundary, and both use the unified strict-less-than boundary"
        !dteSource.contains('attemptCount <= maxFail')
        dteSource.contains('attemptCount < maxFail')
        !boletaSource.contains('attemptCount <= maxFail')
        boletaSource.contains('attemptCount < maxFail')
    }
}
