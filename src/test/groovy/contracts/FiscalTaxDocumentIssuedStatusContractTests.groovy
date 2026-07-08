package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `fiscal-tax-document-issued-status`.
   See runtime/component/MoquiChile/.agent-os/contracts/fiscal-tax-document-issued-status.yml

   Domain-invariant: FiscalTaxDocument.statusId is always a defined StatusItem of
   statusTypeId='FiscalTaxDocumentStatus' (entity/DteEntities.xml:131-143). The send/validate/content
   gate is statusId == 'Ftd-Issued'; the libro/RCOF inclusion set is exactly
   statusId IN ['Ftd-Issued','Ftd-Cancelled']. Both sets are single-sourced by the canonical read
   mchile.sii.dte.DteInfoServices.get#IssuedFiscalTaxDocumentStatusGroups (out: statusGroups).

   Covers the contract invariants:
   - statusGroupsAreDefinedStatuses                -> every ISSUED/LIBRO group status is defined
   - writtenStatusesAreDefinedAndTransitionsValid  -> writer statuses defined + writer transitions exist
   - libroReadersUseCanonicalSet                   -> statusGroups.LIBRO == ['Ftd-Issued','Ftd-Cancelled']

   These tests are read-only (no entity writes), so no transaction wrapping is needed.

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/DteEnvioStatusContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class FiscalTaxDocumentIssuedStatusContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(FiscalTaxDocumentIssuedStatusContractTests.class)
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

    def "statusGroupsAreDefinedStatuses"() {
        when: "the canonical read returns the ISSUED and LIBRO status groups"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#IssuedFiscalTaxDocumentStatusGroups")
                .call()
        Map statusGroups = result.statusGroups as Map
        // Collect every status referenced by either group.
        Set collected = ((statusGroups.ISSUED as List) + (statusGroups.LIBRO as List)) as Set

        and: "the defined FiscalTaxDocumentStatus StatusItem set is loaded"
        List definedList = ec.entity.find("moqui.basic.StatusItem")
                .condition("statusTypeId", "FiscalTaxDocumentStatus").list()*.statusId
        Set definedSet = definedList as Set

        then: "every collected group status is a defined FiscalTaxDocumentStatus StatusItem"
        !ec.message.hasError()
        collected.size() > 0
        definedSet.size() > 0
        // Surface the offending literal(s) on failure.
        Set offenders = collected - definedSet
        offenders.isEmpty()
        collected.every { it in definedSet }
    }

    def "writtenStatusesAreDefinedAndTransitionsValid"() {
        given: "the set of statusId literals that writer services assign to FiscalTaxDocument.statusId"
        Set writerStatuses = [
            'Ftd-Issued',
            'Ftd-NotIssued',
            'Ftd-Blocked',
            'Ftd-Cancelled'
        ] as Set

        when: "the defined FiscalTaxDocumentStatus StatusItem set is loaded"
        List definedList = ec.entity.find("moqui.basic.StatusItem")
                .condition("statusTypeId", "FiscalTaxDocumentStatus").list()*.statusId
        Set definedSet = definedList as Set

        then: "every writer-assigned statusId literal is a defined FiscalTaxDocumentStatus StatusItem"
        !ec.message.hasError()
        definedSet.size() > 0
        Set offenders = writerStatuses - definedSet
        offenders.isEmpty()
        writerStatuses.every { it in definedSet }

        when: "the writer transitions are looked up in the Default StatusFlowTransition graph"
        def notIssuedToIssued = ec.entity.find("moqui.basic.StatusFlowTransition")
                .condition("statusFlowId", "Default")
                .condition("statusId", "Ftd-NotIssued")
                .condition("toStatusId", "Ftd-Issued").one()
        def notIssuedToBlocked = ec.entity.find("moqui.basic.StatusFlowTransition")
                .condition("statusFlowId", "Default")
                .condition("statusId", "Ftd-NotIssued")
                .condition("toStatusId", "Ftd-Blocked").one()
        def blockedToNotIssued = ec.entity.find("moqui.basic.StatusFlowTransition")
                .condition("statusFlowId", "Default")
                .condition("statusId", "Ftd-Blocked")
                .condition("toStatusId", "Ftd-NotIssued").one()

        then: "each writer transition exists in the Default StatusFlowTransition graph"
        notIssuedToIssued != null
        notIssuedToBlocked != null
        blockedToNotIssued != null
    }

    def "libroReadersUseCanonicalSet"() {
        when: "the canonical read returns the LIBRO status group"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInfoServices.get#IssuedFiscalTaxDocumentStatusGroups")
                .call()
        Map statusGroups = result.statusGroups as Map

        then: "statusGroups.LIBRO equals the canonical libro/RCOF inclusion pair"
        !ec.message.hasError()
        (statusGroups.LIBRO as Set) == (['Ftd-Issued', 'Ftd-Cancelled'] as Set)
    }
}
