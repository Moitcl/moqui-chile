package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `dte-codigo-referencia`.
   See runtime/component/MoquiChile/.agent-os/contracts/dte-codigo-referencia.yml

   Invariant: NC/ND/anulación reference semantics live on the FtdCodigoReferencia enumeration set,
   where Enumeration.enumCode IS the SII CodRef numeric written into / parsed from the DTE Referencia
   block: MCHRefDteCodeAnula -> "1", MCHRefDteCodeCorrigeTexto -> "2", MCHRefDteCodeCorrigeMonto -> "3".
   The parse-side CodRef -> enumId resolution is single-sourced by the canonical read
   mchile.sii.dte.DteInternalServices.get#CodigoReferenciaForCodRef.

   Covers:
   - codRefEnumCodesMatchSii        -> each reference-code enum carries the SII CodRef string as enumCode
   - singleEnumTypeForCodigoReferencia -> all three resolve under the single enumTypeId FtdCodigoReferencia
   - codRefRoundTripsThroughEnumCode -> the canonical CodRef -> enumId read returns the matching enumId

   These tests are read-only (no entity writes), so no transaction wrapping is needed.

   Mirrors contracts/DteEnvioStatusContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared moit-test user)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class DteCodigoReferenciaContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteCodigoReferenciaContractTests.class)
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

    def "codRefEnumCodesMatchSii"() {
        given: "the documented enumId -> SII CodRef mapping"
        Map expected = [
            'MCHRefDteCodeAnula'        : '1',
            'MCHRefDteCodeCorrigeTexto' : '2',
            'MCHRefDteCodeCorrigeMonto' : '3'
        ]

        expect: "each enum exists, carries the matching enumCode, and is typed FtdCodigoReferencia"
        !ec.message.hasError()
        expected.every { enumId, codRef ->
            def enumValue = ec.entity.find("moqui.basic.Enumeration")
                    .condition("enumId", enumId).disableAuthz().one()
            enumValue != null && enumValue.enumCode == codRef &&
                    enumValue.enumTypeId == 'FtdCodigoReferencia'
        }
    }

    def "singleEnumTypeForCodigoReferencia"() {
        given: "the three reference-code enumIds"
        List enumIds = ['MCHRefDteCodeAnula', 'MCHRefDteCodeCorrigeTexto', 'MCHRefDteCodeCorrigeMonto']

        expect: "every row resolves under the single enumTypeId FtdCodigoReferencia"
        !ec.message.hasError()
        enumIds.every { enumId ->
            def enumValue = ec.entity.find("moqui.basic.Enumeration")
                    .condition("enumId", enumId).disableAuthz().one()
            enumValue != null && enumValue.enumTypeId == 'FtdCodigoReferencia'
        }
    }

    def "codRefRoundTripsThroughEnumCode"() {
        given: "the SII CodRef numeric -> expected enumId pairs"
        Map pairs = [
            '1' : 'MCHRefDteCodeAnula',
            '2' : 'MCHRefDteCodeCorrigeTexto',
            '3' : 'MCHRefDteCodeCorrigeMonto'
        ]

        expect: "the canonical read resolves each CodRef to the matching FtdCodigoReferencia enumId"
        pairs.every { codRef, enumId ->
            ec.message.clearAll()
            Map result = ec.service.sync()
                    .name("mchile.sii.dte.DteInternalServices.get#CodigoReferenciaForCodRef")
                    .parameters([codRef: codRef]).call()
            !ec.message.hasError() && result.codigoReferenciaEnumId == enumId
        }
    }
}
