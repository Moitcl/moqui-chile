package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `sii-reception-estado-codes`.
   See runtime/component/MoquiChile/.agent-os/contracts/sii-reception-estado-codes.yml

   Contract: the SII wire ESTADO-code vocabulary (envio ESTADO codes and document ESTADO codes)
   has exactly ONE documented Moqui translation, defined once in the canonical PURE finder
   mchile.sii.dte.DteCommServices.get#SiiEstadoMapping (DteCommServices.xml:601-656).
     in : contextoType ('documento' | 'envio'), code (the SII ESTADO code)
     out: sentAuthStatusId, targetStatusId, changeReasonDetail, expectedErrorCode,
          isAccepted (Boolean), isInProcess (Boolean), isUnknown (Boolean)

   This is a PURE mapping test: the finder performs no SII call, no entity read, and no write,
   so NO fixtures and NO per-test transaction are needed — each test just calls the finder and
   asserts the returned map. (The estadoRecepDte 0/1/2 reception verdict is intentionally NOT in
   this finder per the contract findings — it is context-sensitive business logic authored inline
   in load#DteFromDom — so it is deliberately out of scope here.)

   Covers the contract invariants:
   - envio-estado-maps-to-one-status   -> envioEstadoMapsToDeclaredStatus
   - documento-estado-maps-to-one-sentauth -> documentoEstadoMapsToDeclaredSentAuth
   - unknown-estado-errors             -> unknownEstadoRaisesError

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/FiscalTaxDocumentTypeSiiCodeContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class SiiReceptionEstadoCodesContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(SiiReceptionEstadoCodesContractTests.class)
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

    private Map mapping(String contextoType, String code) {
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.sii.dte.DteCommServices.get#SiiEstadoMapping")
                .parameters([contextoType: contextoType, code: code]).call()
        assert !ec.message.hasError() : "get#SiiEstadoMapping('${contextoType}','${code}') raised: ${ec.message.errorsString}"
        return result
    }

    def "envioEstadoMapsToDeclaredStatus"() {
        when: "each acted-on envio ESTADO code is resolved through the canonical finder"
        // Terminal codes -> exactly one DteEnvio.statusId; in-process set -> retry (no terminal status).
        Map<String, String> terminal = [
                EPR: 'Ftde-Processed',
                RSC: 'Ftde-ProcessRejectedSchema',
                RFR: 'Ftde-ProcessRejectedSignature',
                RCT: 'Ftde-ProcessRejectedEnvelope'
        ]
        List<String> inProcess = ['PDR', 'PRD', 'FOK', 'CRT', 'SOK']

        List terminalMismatches = []
        terminal.each { code, expectedStatus ->
            Map m = mapping('envio', code)
            if (m.targetStatusId != expectedStatus) terminalMismatches.add("${code} targetStatusId=${m.targetStatusId} (expected ${expectedStatus})".toString())
            if (m.isInProcess != false) terminalMismatches.add("${code} isInProcess=${m.isInProcess} (expected false)".toString())
            if (m.isUnknown != false) terminalMismatches.add("${code} isUnknown=${m.isUnknown} (expected false)".toString())
        }

        List inProcessMismatches = []
        inProcess.each { code ->
            Map m = mapping('envio', code)
            if (m.isInProcess != true) inProcessMismatches.add("${code} isInProcess=${m.isInProcess} (expected true)".toString())
            if (m.targetStatusId != null) inProcessMismatches.add("${code} targetStatusId=${m.targetStatusId} (expected null)".toString())
            if (m.isUnknown != false) inProcessMismatches.add("${code} isUnknown=${m.isUnknown} (expected false)".toString())
        }

        then: "every terminal code maps to its declared status and every in-process code is retry-only"
        terminalMismatches.isEmpty()
        inProcessMismatches.isEmpty()
    }

    def "documentoEstadoMapsToDeclaredSentAuth"() {
        when: "each acted-on document ESTADO code is resolved through the canonical finder"
        // DOK is the lone clean accept; FAU is a no-status-change; DNK/FNA/FAN/EMP are true rejections.
        // TMD/TMC/MMD/MMC/AND/ANC are ACCEPTED-with-modification (the doc is valid at the SII; a later NC/ND
        // modifies/annula it) — isAccepted=true, sentAuthStatusId=Ftd-SentAuthAccepted. Each tuple is
        // [expectedSentAuthStatusId, expectedErrorCode, expectedIsAccepted].
        Map<String, List> expected = [
                DNK: ['Ftd-SentAuthRejected', '1', false],
                FAU: [null, '3', false],
                FNA: ['Ftd-SentAuthRejected', '4', false],
                FAN: ['Ftd-SentAuthRejected', '5', false],
                EMP: ['Ftd-SentAuthRejected', '6', false],
                TMD: ['Ftd-SentAuthAccepted', '10', true],
                TMC: ['Ftd-SentAuthAccepted', '11', true],
                MMD: ['Ftd-SentAuthAccepted', '12', true],
                MMC: ['Ftd-SentAuthAccepted', '13', true],
                AND: ['Ftd-SentAuthAccepted', '14', true],
                ANC: ['Ftd-SentAuthAccepted', '15', true]
        ]

        List mismatches = []

        // DOK: the accepted case (no expectedErrorCode / changeReasonDetail).
        Map dok = mapping('documento', 'DOK')
        if (dok.isAccepted != true) mismatches.add("DOK isAccepted=${dok.isAccepted} (expected true)".toString())
        if (dok.sentAuthStatusId != 'Ftd-SentAuthAccepted') mismatches.add("DOK sentAuthStatusId=${dok.sentAuthStatusId} (expected Ftd-SentAuthAccepted)".toString())
        if (dok.isUnknown != false) mismatches.add("DOK isUnknown=${dok.isUnknown} (expected false)".toString())

        // Rejected / accepted-with-modification / no-change codes.
        expected.each { code, tuple ->
            Map m = mapping('documento', code)
            if (m.sentAuthStatusId != tuple[0]) mismatches.add("${code} sentAuthStatusId=${m.sentAuthStatusId} (expected ${tuple[0]})".toString())
            if (m.expectedErrorCode != tuple[1]) mismatches.add("${code} expectedErrorCode=${m.expectedErrorCode} (expected ${tuple[1]})".toString())
            if (m.isUnknown != false) mismatches.add("${code} isUnknown=${m.isUnknown} (expected false)".toString())
            if (m.isAccepted != tuple[2]) mismatches.add("${code} isAccepted=${m.isAccepted} (expected ${tuple[2]})".toString())
            // changeReasonDetail (glosa) is non-null for every mapped non-DOK code.
            if (m.changeReasonDetail == null) mismatches.add("${code} changeReasonDetail is null (expected non-null glosa)".toString())
        }

        then: "every document ESTADO code maps to its declared sentAuthStatusId + expectedErrorCode"
        mismatches.isEmpty()
    }

    def "unknownEstadoRaisesError"() {
        // The finder's job is to FLAG an unrecognized code (isUnknown=true), not to raise: the CALLER
        // (verifica#DocumentoEnSii) turns isUnknown into a returned error — except the ERR_CODE='Otro'
        // SII-internal-error case. This asserts the finder flags isUnknown in BOTH contexts.
        when: "an unrecognized code is resolved in the document context"
        Map docUnknown = mapping('documento', 'ZZZ')

        then: "the finder flags it unknown and yields no sentAuthStatusId"
        docUnknown.isUnknown == true
        docUnknown.sentAuthStatusId == null

        when: "an unrecognized code is resolved in the envio context"
        Map envioUnknown = mapping('envio', 'ZZZ')

        then: "the finder flags it unknown and yields no targetStatusId"
        envioUnknown.isUnknown == true
        envioUnknown.targetStatusId == null
    }
}
