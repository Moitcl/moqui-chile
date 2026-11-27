package sii

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import spock.lang.Shared
import spock.lang.Specification

/* Covers ticket 108160: reenable#EnvioFailedToSend must reset attemptCount to 0 when reopening a
   failed envío for a new retry cycle, and must report the pre-reset count via
   previousAttemptCount so the caller can surface the retry history. Before this fix, the service
   only changed statusId, letting attemptCount grow unbounded across retry cycles (confirmed in
   production: envío 595505 reached 513 attempts across ~100+ manual-retry cycles). */
class ReenableEnvioFailedToSendSpec extends Specification {
    @Shared ExecutionContext ec
    @Shared List<String> testDataIds = []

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
        testDataIds.reverse().each { dataId ->
            def (entityName, pkValue) = dataId.tokenize(":")
            try {
                ec.service.sync().name("delete#mchile.dte.${entityName}")
                        .parameter("envioId", pkValue).call()
            } catch (Throwable ignored) { /* best-effort cleanup */ }
        }
        testDataIds.clear()
    }

    def "reenable#EnvioFailedToSend resets attemptCount and reports the previous value"() {
        given: "a DteEnvio stuck in Ftde-FailedAtReceiver with a high attemptCount from repeated retry cycles"
        Map createResult = ec.service.sync().name("create#mchile.dte.DteEnvio")
                .parameters([envioTypeEnumId: "Ftde-EnvioDte", statusId: "Ftde-FailedAtReceiver",
                             rutEmisor: "60911000-7", rutReceptor: "60803000-K", attemptCount: 37])
                .call()
        String envioId = createResult.envioId
        testDataIds.add("DteEnvio:${envioId}")
        ec.message.clearAll()

        when: "the envío is retried via the Retry button's service"
        Map reenableResult = ec.service.sync().name("mchile.sii.dte.DteCommServices.reenable#EnvioFailedToSend")
                .parameter("envioId", envioId).call()

        then: "no error, and the previous attemptCount is reported for the retry-history log/UI"
        !ec.message.hasError()
        reenableResult.previousAttemptCount == 37

        and: "attemptCount is reset to 0 and statusId moved to the default toStatusId (Ftde-Created)"
        Map envio = ec.entity.find("mchile.dte.DteEnvio").condition("envioId", envioId).one()
        envio.attemptCount == 0
        envio.statusId == "Ftde-Created"
    }

    def "reenable#EnvioFailedToSend resets attemptCount regardless of which failure status it starts from"() {
        given: "a DteEnvio in the other failure status (Ftde-Failed) with accumulated attempts"
        Map createResult = ec.service.sync().name("create#mchile.dte.DteEnvio")
                .parameters([envioTypeEnumId: "Ftde-EnvioDte", statusId: "Ftde-Failed",
                             rutEmisor: "60911000-7", rutReceptor: "60803000-K", attemptCount: 5])
                .call()
        String envioId = createResult.envioId
        testDataIds.add("DteEnvio:${envioId}")
        ec.message.clearAll()

        when:
        ec.service.sync().name("mchile.sii.dte.DteCommServices.reenable#EnvioFailedToSend")
                .parameter("envioId", envioId).call()

        then:
        !ec.message.hasError()
        Map envio = ec.entity.find("mchile.dte.DteEnvio").condition("envioId", envioId).one()
        envio.attemptCount == 0
    }
}
