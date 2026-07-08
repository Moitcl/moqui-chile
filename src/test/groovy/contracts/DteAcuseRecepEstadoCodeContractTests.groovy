package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `dte-acuse-recep-estado-code`.
   See runtime/component/MoquiChile/.agent-os/contracts/dte-acuse-recep-estado-code.yml

   Contract: the per-DTE reception verdict `estadoRecepDte` (the integer 0/1/2 carried on a
   SII Acuse de Recepción / RecepcionDTE) has exactly ONE documented Moqui translation, defined
   once in the canonical PURE finder
   mchile.sii.dte.DteLoadServices.classify#EstadoRecepDte.
     in : estadoRecepDte (Integer, nullable)
     out: bucket (String: ACCEPTED_OK | ACCEPTED_DISCREPANCIES | REJECTED | UNKNOWN),
          isAccepted    (Boolean, == 0),
          isDiscrepancy (Boolean, == 1),
          isRejected    (Boolean, == 2),
          isUnknown     (Boolean, not in {0,1,2})

   This is a PURE mapping test: the finder performs no SII call, no entity read, and no write,
   so NO fixtures and NO per-test transaction are needed — each test just calls the finder and
   asserts the returned map. The context-sensitive PRODUCER logic that decides WHICH verdict to
   emit (groovy/loadDteFromDom.groovy, which inspects the parsed DTE/acuse to choose 0, 1 or 2)
   is deliberately OUT OF SCOPE here; it is asserted only as a CLOSED SET — the producer emits
   exactly {0,1,2}, so any drift to a 4th value is routed by the finder to the UNKNOWN bucket,
   which the consumer treats as an error branch.

   Covers the contract invariants:
   - every-verdict-maps-to-one-bucket  -> everyVerdictMapsToOneBucket
   - producer-verdict-set-is-closed    -> producerVerdictSetIsClosed

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/SiiReceptionEstadoCodesContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() in setupSpec() + clearAll() in setup()
   - ec.destroy() in cleanupSpec() */

class DteAcuseRecepEstadoCodeContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteAcuseRecepEstadoCodeContractTests.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        // init the framework, get the ec
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE); jhp is a
        // dev-only account not present in the test DB. Authorization is disabled in setup().
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
    }

    private Map classify(Integer estadoRecepDte) {
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.sii.dte.DteLoadServices.classify#EstadoRecepDte")
                .parameters([estadoRecepDte: estadoRecepDte]).call()
        assert !ec.message.hasError() : "classify#EstadoRecepDte(${estadoRecepDte}) raised: ${ec.message.errorsString}"
        return result
    }

    def "everyVerdictMapsToOneBucket"() {
        when: "each in-set verdict 0/1/2 is resolved through the canonical finder"
        // [expectedBucket, isAccepted, isDiscrepancy, isRejected] — isUnknown is always false here.
        Map<Integer, List> expected = [
                0: ['ACCEPTED_OK',            true,  false, false],
                1: ['ACCEPTED_DISCREPANCIES', false, true,  false],
                2: ['REJECTED',               false, false, true]
        ]

        List mismatches = []
        expected.each { Integer verdict, List tuple ->
            Map m = classify(verdict)
            if (m.bucket != tuple[0])        mismatches.add("${verdict} bucket=${m.bucket} (expected ${tuple[0]})".toString())
            if (m.isAccepted != tuple[1])    mismatches.add("${verdict} isAccepted=${m.isAccepted} (expected ${tuple[1]})".toString())
            if (m.isDiscrepancy != tuple[2]) mismatches.add("${verdict} isDiscrepancy=${m.isDiscrepancy} (expected ${tuple[2]})".toString())
            if (m.isRejected != tuple[3])    mismatches.add("${verdict} isRejected=${m.isRejected} (expected ${tuple[3]})".toString())
            if (m.isUnknown != false)        mismatches.add("${verdict} isUnknown=${m.isUnknown} (expected false)".toString())

            // Exactly ONE of the three positive predicates must be true, and never isUnknown.
            int positives = [m.isAccepted, m.isDiscrepancy, m.isRejected].count { it == true }
            if (positives != 1)              mismatches.add("${verdict} exactly-one-positive violated: isAccepted=${m.isAccepted} isDiscrepancy=${m.isDiscrepancy} isRejected=${m.isRejected}".toString())
        }

        then: "every in-set verdict maps to exactly one bucket and exactly one positive predicate"
        mismatches.isEmpty()
    }

    def "producerVerdictSetIsClosed"() {
        // The producer (groovy/loadDteFromDom.groovy) emits ONLY {0,1,2}. This proves the verdict
        // set is CLOSED at the finder: every in-set value is recognized, and every out-of-set value
        // (including null) is routed to UNKNOWN so any future drift to a 4th value lands in the
        // consumer's error branch rather than being silently mis-bucketed as an accept/reject.
        when: "the in-set producer verdicts are resolved"
        List recognizedMismatches = []
        [0, 1, 2].each { Integer verdict ->
            Map m = classify(verdict)
            if (m.isUnknown != false) recognizedMismatches.add("${verdict} isUnknown=${m.isUnknown} (expected false — should be recognized)".toString())
        }

        and: "every out-of-set value (including null) is resolved"
        List closedMismatches = []
        [3, 99, null, -1].each { Integer verdict ->
            Map m = classify(verdict)
            if (m.isUnknown != true)      closedMismatches.add("${verdict} isUnknown=${m.isUnknown} (expected true)".toString())
            if (m.bucket != 'UNKNOWN')    closedMismatches.add("${verdict} bucket=${m.bucket} (expected UNKNOWN)".toString())
            if (m.isAccepted != false)    closedMismatches.add("${verdict} isAccepted=${m.isAccepted} (expected false)".toString())
            if (m.isDiscrepancy != false) closedMismatches.add("${verdict} isDiscrepancy=${m.isDiscrepancy} (expected false)".toString())
            if (m.isRejected != false)    closedMismatches.add("${verdict} isRejected=${m.isRejected} (expected false)".toString())
        }

        then: "the in-set verdicts are recognized and the verdict set is closed (everything else -> UNKNOWN)"
        recognizedMismatches.isEmpty()
        closedMismatches.isEmpty()
    }
}
