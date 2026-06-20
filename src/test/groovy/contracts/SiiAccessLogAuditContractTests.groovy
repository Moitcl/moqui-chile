package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityException
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

/* Data-contract test for `sii-access-log-audit`.
   See runtime/component/MoquiChile/.agent-os/contracts/sii-access-log-audit.yml

   Contract: the SII access audit trail is an append-only ledger of mchile.sii.SiiAccessLog
   rows, with a fixed enum vocabulary (SiiAccessPurpose / SiiAccessAuthenticationType /
   SiiAccessResult). The "success vs failure" reporting partition is exactly
   resultEnumId == 'SiiartSuccess' vs the SiiartFailure subtree, and is computed in ONE
   canonical place: mchile.sii.SiiAccessServices.get#SiiAccessStatusByPurpose
   (SiiAccessServices.xml:17-74). Consumers (the SiiAccess.xml audit screen) must agree
   with that finder rather than re-implementing the partition inline.

   SiiAccessLog (DteEntities.xml:1485-1528) is create-only on every non-PK field
   (partyId/date/purposeEnumId/authenticationTypeEnumId/resultEnumId/errorMessage) — the
   ledger row is immutable once written. It has NO FK to Party (only 3 FKs to
   moqui.basic.Enumeration), so synthetic string partyIds need no Party fixture.

   Covers the contract invariants:
   - sii-access-enums-seeded               -> writtenEnumsAreSeeded
   - sii-access-result-success-predicate   -> successFailurePartitionHolds
   - sii-access-row-immutable              -> rowIsImmutable
   - sii-access-canonical-read-agrees      -> finderMatchesInlinePartition

   Three of the four tests MUTATE data (create SiiAccessLog rows), so each test runs inside
   a transaction begun in setup() and rolled back in cleanup() — the finder uses use-or-begin
   (default) so it joins that same transaction and sees the uncommitted rows, and the
   rollback auto-cleans every created row. (writtenEnumsAreSeeded creates nothing but the
   begin/rollback is harmless.)

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/SiiReceptionEstadoCodesContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() in setupSpec(); clearAll() in setup(); ec.destroy() in cleanupSpec() */

class SiiAccessLogAuditContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(SiiAccessLogAuditContractTests.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        // init the framework, get the ec
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE); jhp is a
        // dev-only account not present in the test DB. Authorization is disabled here.
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        // Per-test transaction: created rows are visible to the use-or-begin finder and
        // rolled back after each test for isolation.
        ec.transaction.begin(null)
    }

    def cleanup() {
        // rollback(String, Throwable) — there is no zero-arg overload.
        ec.transaction.rollback("test cleanup", null)
    }

    // Create one SiiAccessLog row through the producer (auto create-service); returns its PK.
    private String createLog(String partyId, String purposeEnumId, String resultEnumId, String errorMessage, String dateStr) {
        ec.message.clearAll()
        Map result = ec.service.sync().name("create#mchile.sii.SiiAccessLog")
                .parameters([
                        partyId: partyId,
                        purposeEnumId: purposeEnumId,
                        authenticationTypeEnumId: 'SiiaatCertificate',
                        resultEnumId: resultEnumId,
                        errorMessage: errorMessage,
                        date: Timestamp.valueOf(dateStr)
                ]).call()
        assert !ec.message.hasError() : "create#mchile.sii.SiiAccessLog raised: ${ec.message.errorsString}"
        return (String) result.siiAccessLogId
    }

    private Map status(String partyId, String purposeEnumId) {
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.sii.SiiAccessServices.get#SiiAccessStatusByPurpose")
                .parameters([partyId: partyId, purposeEnumId: purposeEnumId]).call()
        assert !ec.message.hasError() : "get#SiiAccessStatusByPurpose('${partyId}','${purposeEnumId}') raised: ${ec.message.errorsString}"
        return result
    }

    def "writtenEnumsAreSeeded"() {
        when: "every enumId the codebase writes/reads is resolved against moqui.basic.Enumeration"
        // enumId -> expected enumTypeId. The set the producer/consumer actually use.
        Map<String, String> expected = [
                // SiiAccessPurpose
                SiiapConsultaGeneral: 'SiiAccessPurpose',
                SiiapEmisionDte: 'SiiAccessPurpose',
                SiiapPasswordValidation: 'SiiAccessPurpose',
                SiiapConsultaDte: 'SiiAccessPurpose',
                SiiapPortalMipyme: 'SiiAccessPurpose',
                SiiapConsultaCesiones: 'SiiAccessPurpose',
                SiiapBhe: 'SiiAccessPurpose',
                // SiiAccessAuthenticationType
                SiiaatCertificate: 'SiiAccessAuthenticationType',
                SiiaatPassword: 'SiiAccessAuthenticationType',
                // SiiAccessResult
                SiiartSuccess: 'SiiAccessResult',
                SiiartRestClientFailure: 'SiiAccessResult',
                SiiartForbiddenFailure: 'SiiAccessResult',
                SiiartPermissionFailure: 'SiiAccessResult',
                SiiartCertificateCredentialFailure: 'SiiAccessResult',
                SiiartPasswordCredentialFailure: 'SiiAccessResult'
        ]

        List mismatches = []
        expected.each { enumId, expectedTypeId ->
            EntityValue enumValue = ec.entity.find("moqui.basic.Enumeration")
                    .condition("enumId", enumId).one()
            if (enumValue == null) {
                mismatches.add("${enumId} is not a seeded Enumeration".toString())
            } else if (enumValue.enumTypeId != expectedTypeId) {
                mismatches.add("${enumId} enumTypeId=${enumValue.enumTypeId} (expected ${expectedTypeId})".toString())
            }
        }

        then: "every written enumId resolves to a seeded Enumeration of the matching type"
        mismatches.isEmpty()
    }

    def "successFailurePartitionHolds"() {
        when: "the success/failure taxonomy structure is inspected"
        EntityValue success = ec.entity.find("moqui.basic.Enumeration").condition("enumId", "SiiartSuccess").one()
        EntityValue failure = ec.entity.find("moqui.basic.Enumeration").condition("enumId", "SiiartFailure").one()
        long failureChildren = ec.entity.find("moqui.basic.Enumeration")
                .condition("parentEnumId", "SiiartFailure").count()

        then: "SiiartSuccess is a SiiAccessResult outside the failure subtree"
        success != null
        success.enumTypeId == 'SiiAccessResult'
        success.parentEnumId != 'SiiartFailure'

        and: "SiiartFailure is the (non-empty) failure subtree root"
        failure != null
        failure.enumTypeId == 'SiiAccessResult'
        failureChildren > 0

        when: "one success row and one failure row are written for the same (party, purpose)"
        String partyId = 'TEST_SIIACCESS_PART'
        String purpose = 'SiiapConsultaGeneral'
        createLog(partyId, purpose, 'SiiartSuccess', null, '2026-03-01 10:00:00')
        createLog(partyId, purpose, 'SiiartForbiddenFailure', 'denied', '2026-03-02 10:00:00')
        Map s = status(partyId, purpose)

        then: "the finder counts the success as a success and the failure as a failure (no crossover)"
        s.lastSuccessfulDate == Timestamp.valueOf('2026-03-01 10:00:00')
        s.lastUnsuccessfulDate == Timestamp.valueOf('2026-03-02 10:00:00')
    }

    def "rowIsImmutable"() {
        given: "a ledger row"
        String partyId = 'TEST_SIIACCESS_IMMUT'
        String logId = createLog(partyId, 'SiiapConsultaDte', 'SiiartSuccess', null, '2026-04-01 10:00:00')
        EntityValue row = ec.entity.find("mchile.sii.SiiAccessLog").condition("siiAccessLogId", logId).one()

        when: "a mutation of its create-only fields is attempted via the entity API"
        row.set("resultEnumId", "SiiartForbiddenFailure")
        row.set("errorMessage", "changed")
        row.set("purposeEnumId", "SiiapBhe")
        row.update()

        then: "Moqui rejects the update — the audit row is immutable (create-only enforced at the entity layer)"
        // The 'create-only (immutable) fields [...]' detail is on the nested cause, not the outer message.
        EntityException e = thrown(EntityException)
        (e.message + (e.cause?.message ?: '')).contains("create-only")
    }

    def "finderMatchesInlinePartition"() {
        when: "Scenario A — a (party, purpose) that has had successes interleaved with failures"
        String pA = 'TEST_SIIACCESS_P1'
        String purposeA = 'SiiapConsultaDte'
        createLog(pA, purposeA, 'SiiartSuccess', null, '2026-01-01 10:00:00')
        createLog(pA, purposeA, 'SiiartRestClientFailure', 'errA', '2026-01-02 10:00:00')
        createLog(pA, purposeA, 'SiiartSuccess', null, '2026-01-03 10:00:00')
        createLog(pA, purposeA, 'SiiartForbiddenFailure', 'errB', '2026-01-04 10:00:00')
        createLog(pA, purposeA, 'SiiartPermissionFailure', 'errC', '2026-01-05 10:00:00')
        Map a = status(pA, purposeA)

        then: "first/last success bound the success rows; only failures AFTER the last success are counted"
        a.firstSuccessfulDate == Timestamp.valueOf('2026-01-01 10:00:00')
        a.lastSuccessfulDate == Timestamp.valueOf('2026-01-03 10:00:00')
        a.failCountSinceSuccess == 2
        a.lastUnsuccessfulDate == Timestamp.valueOf('2026-01-05 10:00:00')
        a.lastUnsuccessfulMessage == 'errC'

        when: "Scenario B — a (party, purpose) that has NEVER succeeded"
        String pB = 'TEST_SIIACCESS_P2'
        String purposeB = 'SiiapBhe'
        createLog(pB, purposeB, 'SiiartRestClientFailure', 'x', '2026-02-01 10:00:00')
        createLog(pB, purposeB, 'SiiartForbiddenFailure', 'y', '2026-02-02 10:00:00')
        Map b = status(pB, purposeB)

        then: "no success dates; ignore-if-empty drops the date bound so ALL failures are counted"
        b.firstSuccessfulDate == null
        b.lastSuccessfulDate == null
        b.failCountSinceSuccess == 2
        b.lastUnsuccessfulDate == Timestamp.valueOf('2026-02-02 10:00:00')
        b.lastUnsuccessfulMessage == 'y'
    }
}
