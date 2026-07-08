package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `dte-envio-internal-id-correlation`.
   See runtime/component/MoquiChile/.agent-os/contracts/dte-envio-internal-id-correlation.yml

   Invariant: a DteEnvio is correlated back to its originating envelope by internalId only. internalId
   and trackId are DISTINCT keys (internalId is the locally-assigned envelope id; trackId is the SII
   acknowledgement id) and must never be conflated. The canonical correlation read is
   mchile.sii.dte.DteEnvioServices.get#OriginatingEnvioByInternalId, which matches internalId (plus
   envelope type), never trackId.

   Covers:
   - originatingEnvioResolvedByInternalId -> finder resolves the created envio by its internalId
   - internalIdAndTrackIdAreDistinct      -> updating trackId leaves internalId untouched, and the
        finder matches internalId but never trackId

   The methods isolate via a transaction begun in setup() and rolled back in cleanup(). Fixtures are
   created with authz disabled (already on) AND entity-ECA disabled to skip heavy DTE EECAs.

   Mirrors contracts/DteEnvioStatusContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared moit-test user)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class DteEnvioInternalIdCorrelationContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteEnvioInternalIdCorrelationContractTests.class)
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
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.transaction.rollback("Test isolation rollback", null)
        ec.artifactExecution.enableAuthz()
    }

    def "originatingEnvioResolvedByInternalId"() {
        given: "a DteEnvio fixture with a known internalId"
        ec.artifactExecution.disableEntityEca()
        def envioId = 'TEST-ENVIO-CORR1'
        ec.service.sync().name("create#mchile.dte.DteEnvio")
                .parameters([envioId: envioId, envioTypeEnumId: 'Ftde-EnvioDte', statusId: 'Ftde-Created',
                             internalId: 'TEST-INTID-CORR1'])
                .disableAuthz().call()

        when: "the canonical correlation finder is called with that internalId"
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.get#OriginatingEnvioByInternalId")
                .parameters([internalId: 'TEST-INTID-CORR1']).call()

        then: "it resolves to the created envio"
        !ec.message.hasError()
        result.envioId == envioId

        cleanup:
        ec.artifactExecution.enableEntityEca()
    }

    def "internalIdAndTrackIdAreDistinct"() {
        given: "a DteEnvio fixture with internalId 'IID-A'"
        ec.artifactExecution.disableEntityEca()
        def envioId = 'TEST-ENVIO-CORR2'
        ec.service.sync().name("create#mchile.dte.DteEnvio")
                .parameters([envioId: envioId, envioTypeEnumId: 'Ftde-EnvioDte', statusId: 'Ftde-Created',
                             internalId: 'IID-A'])
                .disableAuthz().call()

        when: "its trackId is updated to 'TRK-B'"
        ec.service.sync().name("update#mchile.dte.DteEnvio")
                .parameters([envioId: envioId, trackId: 'TRK-B']).disableAuthz().call()
        def reloaded = ec.entity.find("mchile.dte.DteEnvio")
                .condition("envioId", envioId).disableAuthz().one()

        then: "internalId is unchanged and trackId is the new value (distinct keys)"
        !ec.message.hasError()
        reloaded.internalId == 'IID-A'
        reloaded.trackId == 'TRK-B'

        when: "the finder is queried with the internalId, then with the trackId value"
        Map byInternalId = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.get#OriginatingEnvioByInternalId")
                .parameters([internalId: 'IID-A']).call()
        Map byTrackId = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.get#OriginatingEnvioByInternalId")
                .parameters([internalId: 'TRK-B']).call()

        then: "internalId resolves to the envio, but the trackId value matches nothing (finder never uses trackId)"
        !ec.message.hasError()
        byInternalId.envioId == envioId
        byTrackId.envioId == null

        cleanup:
        ec.artifactExecution.enableEntityEca()
    }
}
