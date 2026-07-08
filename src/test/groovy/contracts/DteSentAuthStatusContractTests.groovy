package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `dte-sent-auth-status`.
   See runtime/component/MoquiChile/.agent-os/contracts/dte-sent-auth-status.yml

   Domain-invariant: FiscalTaxDocument.sentAuthStatusId is always one of the defined
   FiscalTaxDocumentSentAuth StatusItems (entity/DteEntities.xml:95-107). The "accepted by SII"
   predicate that gates NC/ND generation is exactly sentAuthStatusId IN
   ['Ftd-SentAuthAccepted','Ftd-SentAuthAcceptedWithDiscrepancies'], single-sourced by the canonical
   read mchile.sii.dte.DteGenerationServices.get#SiiAcceptedStatusList (out: statusIdList).

   Covers the contract invariants:
   - acceptedSetIsCanonicalAndDefined       -> accepted pair canonical + defined StatusItems
   - allWrittenSentAuthStatusesAreDefined   -> every writer sentAuthStatusId literal is defined
   - siiEstadoTargetsAreDefined             -> SII ESTADO->status mapping targets are defined

   These tests are read-only (no entity writes), so no transaction wrapping is needed.

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/DteEnvioStatusContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class DteSentAuthStatusContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteSentAuthStatusContractTests.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        // init the framework, get the ec
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE); jhp is a
        // dev-only account not present in the test DB. Authorization is disabled in setup().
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

    def "acceptedSetIsCanonicalAndDefined"() {
        when: "the canonical accepted-by-SII read is called"
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.get#SiiAcceptedStatusList")
                .call()
        List statusIdList = result.statusIdList as List

        and: "the defined FiscalTaxDocumentSentAuth StatusItem set is loaded"
        List definedList = ec.entity.find("moqui.basic.StatusItem")
                .condition("statusTypeId", "FiscalTaxDocumentSentAuth").list()*.statusId
        Set definedSet = definedList as Set

        then: "the accepted set is the canonical NC/ND pair and every element is defined"
        !ec.message.hasError()
        (statusIdList as Set) == (['Ftd-SentAuthAccepted', 'Ftd-SentAuthAcceptedWithDiscrepancies'] as Set)
        definedSet.size() > 0
        statusIdList.every { it in definedSet }
    }

    def "allWrittenSentAuthStatusesAreDefined"() {
        given: "the set of sentAuthStatusId literals that writer services assign"
        Set writerStatuses = [
            'Ftd-SentAuthAccepted',
            'Ftd-SentAuthRejected',
            'Ftd-SentAuthAcceptedWithDiscrepancies',
            'Ftd-InvalidSchema',
            'Ftd-NotSentAuth'
        ] as Set

        when: "the defined FiscalTaxDocumentSentAuth StatusItem set is loaded"
        List definedList = ec.entity.find("moqui.basic.StatusItem")
                .condition("statusTypeId", "FiscalTaxDocumentSentAuth").list()*.statusId
        Set definedSet = definedList as Set

        then: "every writer-assigned sentAuthStatusId literal is defined"
        !ec.message.hasError()
        definedSet.size() > 0
        Set offenders = writerStatuses - definedSet
        offenders.isEmpty()
        writerStatuses.every { it in definedSet }
    }

    def "siiEstadoTargetsAreDefined"() {
        given: "the SII getEstDte ESTADO->sentAuthStatusId mapping targets"
        Set targets = ['Ftd-SentAuthAccepted', 'Ftd-SentAuthRejected'] as Set

        when: "the defined FiscalTaxDocumentSentAuth StatusItem set is loaded"
        List definedList = ec.entity.find("moqui.basic.StatusItem")
                .condition("statusTypeId", "FiscalTaxDocumentSentAuth").list()*.statusId
        Set definedSet = definedList as Set

        then: "every SII mapping target is a defined FiscalTaxDocumentSentAuth StatusItem"
        !ec.message.hasError()
        definedSet.size() > 0
        Set offenders = targets - definedSet
        offenders.isEmpty()
        targets.every { it in definedSet }
    }
}
