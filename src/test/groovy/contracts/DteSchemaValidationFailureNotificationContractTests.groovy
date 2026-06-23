package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `dte-schema-validation-failure-notification` (kind: payload).
   See runtime/component/MoquiChile/.agent-os/contracts/dte-schema-validation-failure-notification.yml

   Contract: the DTE_SCHEMA_VALIDATION_FAILURE NotificationTopic seed is the single source of
   truth for the schema-validation-failure alert. Its titleTemplate references only variables the
   producer can supply (invalidDteCount, issuerCount, ...). The topic itself is the canonical read.

   This is a READ-ONLY contract over a seed row (data/ACADteData.xml) — no producer service call,
   no entity write, so NO per-test transaction is needed.

   Covers the contract invariants:
   - topic-seed-shape              -> topicSeedShape
   - payload-supplies-title-variables -> payloadSuppliesTitleVariables

   Mirrors contracts/SiiReceptionEstadoCodesContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui", disableAuthz()
   - clearAll() in setup(); ec.destroy() in cleanupSpec() */

class DteSchemaValidationFailureNotificationContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteSchemaValidationFailureNotificationContractTests.class)
    @Shared ExecutionContext ec

    static final String TOPIC = 'DTE_SCHEMA_VALIDATION_FAILURE'

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
    }

    def "topicSeedShape"() {
        when: "the NotificationTopic seed is read by topic"
        EntityValue topic = ec.entity.find("moqui.security.user.NotificationTopic")
                .condition("topic", TOPIC).one()

        then: "the seeded topic exists with the declared danger/email/title shape"
        topic != null
        topic.typeString == 'danger'
        topic.emailTemplateId == 'NOTIFICATION'
        topic.titleTemplate != null
        topic.titleTemplate.contains('${invalidDteCount}')
        topic.titleTemplate.contains('${issuerCount}')
    }

    def "payloadSuppliesTitleVariables"() {
        given: "the seeded titleTemplate"
        EntityValue topic = ec.entity.find("moqui.security.user.NotificationTopic")
                .condition("topic", TOPIC).one()
        assert topic != null : "NotificationTopic ${TOPIC} not seeded"
        String titleTemplate = topic.titleTemplate as String

        and: "the set of variables the producer is documented to supply"
        Set declared = ['invalidDteCount', 'issuerCount', 'invalidDteDetails', 'tipo', 'timestamp'] as Set

        when: "every \${...} token is extracted from the title template"
        Set tokens = (titleTemplate =~ /\$\{(\w+)\}/).collect { it[1] } as Set

        then: "no template variable references something the producer cannot supply"
        Set undeclared = (tokens - declared)
        undeclared.isEmpty()

        and: "the two count variables the contract pins are present"
        tokens.contains('invalidDteCount')
        tokens.contains('issuerCount')
    }

    def "builderRequiresTitleKeys"() {
        // F10: the canonical builder requires the two title-template variables (invalidDteCount,
        // issuerCount) and returns them in messageMap — so a producer that omits a required title key
        // fails at the service boundary instead of rendering a blank ${} title.
        String BUILDER = "mchile.sii.dte.DteEnvioServices.get#SchemaValidationFailureNotificationMessage"

        when: "the builder is called with both required title keys (+ optionals)"
        Map ok = ec.service.sync().name(BUILDER)
            .parameters([invalidDteCount: 3, issuerCount: 2, invalidDteDetails: [[a: 1]], tipo: 'dte']).call()

        then: "no error and messageMap carries the required keys plus the optional round-trip + a stamped timestamp"
        !ec.message.hasError()
        ok.messageMap != null
        ok.messageMap.invalidDteCount == 3
        ok.messageMap.issuerCount == 2
        ok.messageMap.invalidDteDetails == [[a: 1]]
        ok.messageMap.tipo == 'dte'
        ok.messageMap.timestamp != null

        when: "the builder is called missing a required title key (invalidDteCount)"
        ec.message.clearAll()
        ec.service.sync().name(BUILDER).parameters([issuerCount: 2]).call()

        then: "service input validation rejects it (the required key is enforced at the boundary)"
        ec.message.hasError()

        cleanup:
        ec.message.clearAll()
    }
}
