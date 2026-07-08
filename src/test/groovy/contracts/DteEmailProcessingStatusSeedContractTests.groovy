package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityList
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `dte-email-processing-status-seed`.
   See runtime/component/MoquiChile/.agent-os/contracts/dte-email-processing-status-seed.yml

   Contract: the DteEmailProcessing status flow (StatusType 'DteEmailProcessing') driving
   inbound-email deposit processing must form a single canonical StatusItem set per environment:
   DepReceived(010), DepQueued(020), DepProcessing(030), DepAnalyzing(040), DepEnviosDetected(050),
   DepProcessed(100), DepError(200), DepDuplicate(310). Writers assign DepReceived (create) and
   DepProcessed / DepError (update).

   Finder under test: mchile.sii.dte.DteCommServices.get#DteEmailProcessingStatusList
     in : (none)
     out: statusIdList (List), statusItemList (List)

   These are READ-ONLY seed assertions plus a pure finder exercise: no row mutation, no DTE
   generation, no external systems — so NO fixtures and NO per-test transaction are needed.

   Covers the contract invariants:
   - email-status-single-set     -> statusItemSetIsConsistentAcrossSeeds
   - email-status-written-defined -> writtenStatusesAreSeeded

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/SiiReceptionEstadoCodesContractTests.groovy. */

class DteEmailProcessingStatusSeedContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteEmailProcessingStatusSeedContractTests.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE).
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
    }

    def "statusItemSetIsConsistentAcrossSeeds"() {
        when: "the seeded DteEmailProcessing StatusItem set is read directly"
        EntityList statusItems = ec.entity.find("moqui.basic.StatusItem")
                .condition("statusTypeId", "DteEmailProcessing").list()
        List<String> seededStatusIds = statusItems*.statusId
        Set<String> seededStatusIdSet = seededStatusIds as Set
        List missingCode = statusItems.findAll { it.statusCode == null }.collect { "${it.statusId} statusCode is null".toString() }

        // The canonical finder must return exactly the same consistent set.
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.sii.dte.DteCommServices.get#DteEmailProcessingStatusList").call()
        Set<String> finderStatusIdSet = (result.statusIdList as List) as Set

        then: "the seed set is non-empty, statusIds are unique, every row has a statusCode"
        !statusItems.isEmpty()
        seededStatusIdSet.size() == seededStatusIds.size()
        missingCode.isEmpty()

        and: "the finder returns exactly the same statusId set"
        !ec.message.hasError()
        finderStatusIdSet == seededStatusIdSet
    }

    def "writtenStatusesAreSeeded"() {
        when: "the writer-assigned statuses are checked against the seed and the finder"
        List<String> writtenStatuses = ['DepReceived', 'DepProcessed', 'DepError']

        Map result = ec.service.sync().name("mchile.sii.dte.DteCommServices.get#DteEmailProcessingStatusList").call()
        List<String> finderStatusIdList = result.statusIdList as List

        List notSeeded = []
        List notInFinder = []
        writtenStatuses.each { String statusId ->
            EntityValue si = ec.entity.find("moqui.basic.StatusItem")
                    .condition("statusTypeId", "DteEmailProcessing")
                    .condition("statusId", statusId).one()
            if (si == null) notSeeded.add(statusId)
            if (!finderStatusIdList.contains(statusId)) notInFinder.add(statusId)
        }

        then: "every writer-assigned status is a seeded StatusItem present in the finder's list"
        !ec.message.hasError()
        notSeeded.isEmpty()
        notInFinder.isEmpty()
    }
}
