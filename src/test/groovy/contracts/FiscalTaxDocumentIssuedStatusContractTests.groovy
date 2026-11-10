package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityCondition
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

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
   - neverIssuedAnuladoExcludedFromLibro           -> a never-issued placeholder FTD moved to
                                                       Ftd-Cancelled by anular#Folios is excluded from a
                                                       libro/RCOF-shaped query by the sentAuthStatusId
                                                       guard, not by its (real, non-null) 'date'

   neverIssuedAnuladoExcludedFromLibro writes a fixture row and rolls its own transaction back; the
   other three tests are read-only.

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
            'Ftd-Cancelled',
            'Ftd-LocallyUnknown'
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
        // anular#Folios (DteFolioServices.xml:1202-1474): SII-confirmed void of a never-issued folio.
        def notIssuedToCancelled = ec.entity.find("moqui.basic.StatusFlowTransition")
                .condition("statusFlowId", "Default")
                .condition("statusId", "Ftd-NotIssued")
                .condition("toStatusId", "Ftd-Cancelled").one()
        // anular#Folios: SII reports the folio was already recepcionado/used (DteEntities.xml:150, added
        // for the "Anulación de Folios" feature).
        def notIssuedToLocallyUnknown = ec.entity.find("moqui.basic.StatusFlowTransition")
                .condition("statusFlowId", "Default")
                .condition("statusId", "Ftd-NotIssued")
                .condition("toStatusId", "Ftd-LocallyUnknown").one()

        then: "each writer transition exists in the Default StatusFlowTransition graph"
        notIssuedToIssued != null
        notIssuedToBlocked != null
        blockedToNotIssued != null
        notIssuedToCancelled != null
        notIssuedToLocallyUnknown != null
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

    def "neverIssuedAnuladoExcludedFromLibro"() {
        // This is a data-shape unit test, not an end-to-end call into anular#Folios (which needs a live
        // SII session) — out of scope for a unit contract test. It instead reproduces, field-for-field,
        // the two writes anular#Folios actually performs:
        //   1. create#mchile.dte.FiscalTaxDocument with load#CafInternal's exact createMap
        //      (DteFolioServices.xml:260-261) — no `date` param.
        //   2. update#mchile.dte.FiscalTaxDocument with only statusId:'Ftd-Cancelled'
        //      (DteFolioServices.xml:1387-1389) — no `date` param either.
        given: "a never-issued placeholder FiscalTaxDocument fixture, isolated in its own transaction"
        ec.transaction.begin(null)
        ec.artifactExecution.disableEntityEca()
        String ftdId = 'TEST-FTD-ANULADO1'
        String issuerPartyId = 'TEST-ISSUER-ANULADO1'
        // distinct from TEST-DTE-ORG's seeded RUT; its Ftdt-33 folios 1..100 are seed-reserved
        String issuerPartyIdValue = '90123456-6'
        String fiscalTaxDocumentTypeEnumId = 'Ftdt-33'
        ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                .parameters([fiscalTaxDocumentId: ftdId, fiscalTaxDocumentTypeEnumId: fiscalTaxDocumentTypeEnumId,
                             fiscalTaxDocumentNumber: 1, issuerPartyId: issuerPartyId,
                             issuerPartyIdTypeEnumId: 'PtidNationalTaxId', issuerPartyIdValue: issuerPartyIdValue,
                             statusId: 'Ftd-NotIssued', sentAuthStatusId: 'Ftd-NotSentAuth',
                             sentRecStatusId: 'Ftd-NotSentRec'])
                .disableAuthz().call()

        expect: "the entity engine's own 'date' field default (DteEntities.xml:20) fires on create, even though load#CafInternal's createMap never passes 'date' — the placeholder's date is NOT null, it's the CAF-load timestamp"
        !ec.message.hasError()
        def created = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("fiscalTaxDocumentId", ftdId).disableAuthz().one()
        created != null
        created.date != null

        when: "the folio is voided at SII, moving it Ftd-NotIssued -> Ftd-Cancelled exactly as anular#Folios does (statusId only, no 'date')"
        ec.service.sync().name("update#mchile.dte.FiscalTaxDocument")
                .parameters([fiscalTaxDocumentId: ftdId, statusId: 'Ftd-Cancelled'])
                .disableAuthz().call()

        then: "the update succeeded, left 'date' untouched (still the CAF-load timestamp, not null), and left sentAuthStatusId untouched -- anular#Folios only writes statusId"
        !ec.message.hasError()
        def cancelled = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("fiscalTaxDocumentId", ftdId).disableAuthz().one()
        cancelled.statusId == 'Ftd-Cancelled'
        cancelled.date != null
        cancelled.sentAuthStatusId == 'Ftd-NotSentAuth'

        and: "positive control: the fixture IS a normal member of the libro/RCOF status set when no sentAuthStatusId or date condition is applied, proving the view-entity join alone doesn't exclude it"
        def undatedMatch = ec.entity.find("mchile.dte.FiscalTaxDocumentAndAttributes")
                .condition("fiscalTaxDocumentId", ftdId)
                .condition("statusId", EntityCondition.ComparisonOperator.IN, ['Ftd-Issued', 'Ftd-Cancelled'])
                .disableAuthz().list()
        undatedMatch.size() == 1

        and: "the window check: the fixture's real, non-null 'date' falls inside a +/-24h window around itself, so the window itself is not what excludes it below"
        Timestamp fixtureDate = cancelled.date as Timestamp
        Timestamp fromDate = new Timestamp(fixtureDate.time - 24L * 60L * 60L * 1000L)
        Timestamp thruDate = new Timestamp(fixtureDate.time + 24L * 60L * 60L * 1000L)
        def libroWindowMatchWithoutGuard = ec.entity.find("mchile.dte.FiscalTaxDocumentAndAttributes")
                .condition("fiscalTaxDocumentId", ftdId)
                .condition("fiscalTaxDocumentTypeEnumId", fiscalTaxDocumentTypeEnumId)
                .condition("issuerPartyId", issuerPartyId)
                .condition("statusId", EntityCondition.ComparisonOperator.IN, ['Ftd-Issued', 'Ftd-Cancelled'])
                .condition("date", EntityCondition.ComparisonOperator.GREATER_THAN_EQUAL_TO, fromDate)
                .condition("date", EntityCondition.ComparisonOperator.LESS_THAN, thruDate)
                .disableAuthz().list()
        libroWindowMatchWithoutGuard.size() == 1

        and: "the invariant under test: reproducing the fixed DteRcofServices.xml get#ResumenRcof query shape (lines 76-87) -- same window, same statusId pair, plus its sentAuthStatusId guard -- excludes the never-sent placeholder regardless of the date window matching"
        def libroWindowMatchWithGuard = ec.entity.find("mchile.dte.FiscalTaxDocumentAndAttributes")
                .condition("fiscalTaxDocumentId", ftdId)
                .condition("fiscalTaxDocumentTypeEnumId", fiscalTaxDocumentTypeEnumId)
                .condition("statusId", EntityCondition.ComparisonOperator.IN, ['Ftd-Issued', 'Ftd-Cancelled'])
                .condition("sentAuthStatusId", EntityCondition.ComparisonOperator.IN,
                        ['Ftd-SentAuthAccepted', 'Ftd-SentAuthAcceptedWithDiscrepancies', 'Ftd-SentAuthUnverified'])
                .condition("issuerPartyId", issuerPartyId)
                .condition("date", EntityCondition.ComparisonOperator.GREATER_THAN_EQUAL_TO, fromDate)
                .condition("date", EntityCondition.ComparisonOperator.LESS_THAN, thruDate)
                .disableAuthz().list()
        libroWindowMatchWithGuard.isEmpty()

        cleanup:
        ec.artifactExecution.enableEntityEca()
        ec.transaction.rollback("Test isolation rollback", null)
    }
}
