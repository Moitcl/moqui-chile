package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

/* Data-contract test for `dte-sent-rec-status`.
   See runtime/component/MoquiChile/.agent-os/contracts/dte-sent-rec-status.yml

   Covers the three contract invariants:
   - sentrec-statuscode-unique  -> sentRecStatusCodesAreUnique
   - sentrec-claims-predicate   -> tieneReclamosMatchesRejectionStatuses
   - sentrec-flow-valid         -> writtenSentRecTransitionsAreValid

   These tests are read-only (no entity writes), so no transaction wrapping is needed.

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/DteProcessingStatusChangeReasonContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class DteSentRecStatusContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteSentRecStatusContractTests.class)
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

    def "sentRecStatusCodesAreUnique"() {
        when: "all StatusItems of the FiscalTaxDocumentSentRec status type are loaded"
        List<EntityValue> statusItems = ec.entity.find("moqui.basic.StatusItem")
                .condition("statusTypeId", "FiscalTaxDocumentSentRec")
                .list()
        List statusCodes = statusItems.collect { it.statusCode }
        // Group by statusCode to surface the offending codes if the invariant fails.
        Map<Object, List> byCode = statusCodes.groupBy { it }
        List duplicates = byCode.findAll { k, v -> v.size() > 1 }.keySet().toList()

        then: "every StatusItem carries a distinct statusCode (Ftd-SentRecFailed moved 2 -> 1)"
        statusItems.size() > 0
        // Plain duplicate check plus a descriptive message listing the offending codes if any.
        statusCodes.size() == statusCodes.unique().size()
        duplicates.isEmpty()
    }

    @Unroll
    def "tieneReclamosMatchesRejectionStatuses"() {
        given: "a sentRec statusId and the canonical reject-state set"
        // tieneReclamos must be true iff sentRecStatusId IN ['Ftd-ReceiverToReject','Ftd-ReceiverReject'].
        List rejectStates = ['Ftd-ReceiverToReject', 'Ftd-ReceiverReject']

        expect: "the canonical finder agrees with the reject-state membership for every sentRec status"
        [
            'Ftd-NotSentRec',
            'Ftd-SentRec',
            'Ftd-SentRecFailed',
            'Ftd-ReceiverAck',
            'Ftd-ReceiverAccept',
            'Ftd-ReceiverToReject',
            'Ftd-ReceiverReject',
            'Ftd-RecipientNotDteReceiver'
        ].every { String statusId ->
            ec.message.clearAll()
            Map result = ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#TieneReclamos")
                    .parameters([sentRecStatusId: statusId])
                    .call()
            !ec.message.hasError() && (result.tieneReclamos == (statusId in rejectStates))
        }
    }

    def "writtenSentRecTransitionsAreValid"() {
        given: "the set of sentRecStatusId values that writer services actually assign"
        // Derived from the service writers named in the contract YAML (canonical_writers):
        //   DteCommServices.send#PendingEnvioDteReceiver -> Ftd-SentRec, Ftd-RecipientNotDteReceiver, Ftd-SentRecFailed
        //   DteCommServices.send#RejectionOfReceviedDtes -> Ftd-ReceiverReject
        //   DteLoadServices.create#DteFromUrl            -> Ftd-NotSentRec, Ftd-SentRec
        //   groovy/loadDteFromDom.groovy                 -> Ftd-ReceiverToReject, Ftd-ReceiverAck
        Set writerAssignedStatusIds = [
            'Ftd-SentRec',
            'Ftd-RecipientNotDteReceiver',
            'Ftd-SentRecFailed',
            'Ftd-ReceiverReject',
            'Ftd-NotSentRec',
            'Ftd-ReceiverToReject',
            'Ftd-ReceiverAck'
        ] as Set

        when: "the defined FiscalTaxDocumentSentRec StatusItem set is loaded"
        Set definedStatusIds = ec.entity.find("moqui.basic.StatusItem")
                .condition("statusTypeId", "FiscalTaxDocumentSentRec")
                .list()
                .collect { it.statusId } as Set

        then: "every writer-assigned statusId is a valid member of the defined set"
        definedStatusIds.size() > 0
        Set offenders = writerAssignedStatusIds - definedStatusIds
        offenders.isEmpty()
        writerAssignedStatusIds.every { it in definedStatusIds }
    }
}
