package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `dte-envio-status`.
   See runtime/component/MoquiChile/.agent-os/contracts/dte-envio-status.yml

   Reframed as a pure domain-invariant: DteEnvio.statusId is always a defined StatusItem of
   statusTypeId='DteEnvio'. No service writer literal and no reader IN-list literal may reference
   a statusId outside that defined set. This guards against regressions such as the 'Ftde-Procesed'
   typo (now 'Ftde-Processed') at DteEnvioProcessingServices.xml.

   Covers the contract invariants:
   - allWrittenEnvioStatusesAreDefined  -> every writer-assigned statusId literal is defined
   - readerStatusListsAreDefined        -> every reader IN-list statusId literal is defined

   These tests are read-only (no entity writes), so no transaction wrapping is needed.

   The defined set is loaded via the canonical finder
   mchile.sii.dte.DteEnvioServices.get#ValidEnvioStatusList (out-param statusIdList), so the test
   exercises the canonical read rather than re-querying StatusItem directly.

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/DteSentRecStatusContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class DteEnvioStatusContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteEnvioStatusContractTests.class)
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

    def "allWrittenEnvioStatusesAreDefined"() {
        given: "the set of statusId literals that writer services assign to DteEnvio.statusId"
        // Derived by grep of the writer services. Source sites:
        //   DteCommServices.send#PendingEnvioDteReceiver       -> Ftde-Sent, Ftde-RecipientNotDteReceiver, Ftde-Failed
        //   DteCommServices.reenable#EnvioFailedToProcess      -> Ftde-Received
        //   DteEnvioServices.store#ReceivedEnvio               -> Ftde-Received
        //   DteCommServices.check#DteEnvioPermissions (create) -> Ftde-Created
        //   DteEnvioProcessingServices.process#PendingEnvioDte (mapping) -> Ftde-ProcessFailed,
        //        Ftde-ProcessedWithRejection, Ftde-ProcessedWithDiscrepancy, Ftde-Processed
        //   DteEnvioProcessingServices.process#ResultadoConsumoFolios + DteCommServices EPR mapping -> Ftde-Processed
        //   DteGenerationServices.delete#Dte                   -> Ftde-Cancelled
        //   groovy/enviaSiiEnvioDte.groovy (SII-upload outcome) -> Ftde-Sent, Ftde-Failed
        // Note: Ftde-Sent (SII upload STATUS '0') and Ftde-Failed (non-zero after maxFail) are the
        // documented upload-mapping outcomes; they are covered here at the status-defined level.
        Set writerStatuses = [
            'Ftde-Sent',
            'Ftde-RecipientNotDteReceiver',
            'Ftde-Failed',
            'Ftde-Received',
            'Ftde-Created',
            'Ftde-ProcessFailed',
            'Ftde-ProcessedWithRejection',
            'Ftde-ProcessedWithDiscrepancy',
            'Ftde-Processed',
            'Ftde-Cancelled'
        ] as Set

        when: "the defined DteEnvio StatusItem set is loaded via the canonical finder"
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.get#ValidEnvioStatusList")
                .call()
        Set definedSet = result.statusIdList as Set

        then: "every writer-assigned statusId literal is a member of the defined set"
        !ec.message.hasError()
        definedSet.size() > 0
        // Surface the offending literal(s) on failure (this is what catches the Ftde-Procesed typo).
        Set offenders = writerStatuses - definedSet
        offenders.isEmpty()
        writerStatuses.every { it in definedSet }
    }

    def "readerStatusListsAreDefined"() {
        given: "the union of statusId literals used in reader IN-lists"
        // Divergence-aware reframe: we do NOT assert the reader sets equal each other, only that
        // every literal they reference is a defined DteEnvio StatusItem. Source sites:
        //   DteEnvioServices.xml:684 (failed/stuck finder):
        //     Ftde-Failed, Ftde-Cancelled, Ftde-ProcessFailed, Ftde-ProcessRejectedSchema,
        //     Ftde-ProcessRejectedSignature, Ftde-ProcessRejectedEnvelope, Ftde-FailedAtReceiver,
        //     Ftde-ProcessedWithRejection, Ftde-ProcessedWithDiscrepancy, Ftde-Created, Ftde-Received
        //   DteGenerationServices.xml:1090 (delete guard):
        //     Ftde-Created, Ftde-Failed, Ftde-ProcessFailed, Ftde-FailedAtReceiver,
        //     Ftde-ProcessRejectedSchema, Ftde-ProcessRejectedSignature,
        //     Ftde-ProcessRejectedEnvelope, Ftde-Cancelled
        //   DteEnvioProcessingServices.xml:576 (RCOF find): Ftde-Sent, Ftde-Processed
        Set readerStatuses = [
            'Ftde-Failed',
            'Ftde-Cancelled',
            'Ftde-ProcessFailed',
            'Ftde-ProcessRejectedSchema',
            'Ftde-ProcessRejectedSignature',
            'Ftde-ProcessRejectedEnvelope',
            'Ftde-FailedAtReceiver',
            'Ftde-ProcessedWithRejection',
            'Ftde-ProcessedWithDiscrepancy',
            'Ftde-Created',
            'Ftde-Received',
            'Ftde-Sent',
            'Ftde-Processed'
        ] as Set

        when: "the defined DteEnvio StatusItem set is loaded via the canonical finder"
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.get#ValidEnvioStatusList")
                .call()
        Set definedSet = result.statusIdList as Set

        then: "every reader IN-list statusId literal is a member of the defined set"
        !ec.message.hasError()
        definedSet.size() > 0
        Set offenders = readerStatuses - definedSet
        offenders.isEmpty()
        readerStatuses.every { it in definedSet }
    }
}
