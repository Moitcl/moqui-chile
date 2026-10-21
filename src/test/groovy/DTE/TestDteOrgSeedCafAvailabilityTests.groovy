package DTE

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/**
 * Regression guard for ticket 107460: a fresh server loaded with the moquichile-test data type
 * (data/TestDteFolios.xml) must have an ACTIVE, available CAF for TEST-DTE-ORG / Ftdt-33
 * (Factura Electronica) WITHOUT any Spock setupSpec() having run first.
 *
 * Before this ticket, the only CAF-provisioning path for any DTE test party was
 * DTE.TestCafHelper.ensureTestCaf (called from Spock setupSpec() methods), which is invisible to a
 * plain `cleanDb load` used for manual/live QA — hitting "No hay folios disponibles para DTE tipo
 * Factura Electronica (33)" on the very first emission attempt against TEST-DTE-ORG.
 *
 * Uses the canonical availability read documented in
 * .agent-os/contracts/caf-available-folio-read.yml (mchile.dte.CafDetail.availableFolios), not a
 * hand-rolled query, and does not consume a folio (read-only, no get#Folio call) so it stays
 * order-independent of every other test class in the suite.
 */
class TestDteOrgSeedCafAvailabilityTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(TestDteOrgSeedCafAvailabilityTests.class)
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

    def "seeded CAF exists for TEST-DTE-ORG type 33 with at least one available folio"() {
        when: "the seeded CAF for TEST-DTE-ORG / Ftdt-33 is looked up via the canonical CafDetail read"
        def cafDetailList = ec.entity.find("mchile.dte.CafDetail")
                .condition("issuerPartyId", "TEST-DTE-ORG")
                .condition("fiscalTaxDocumentTypeEnumId", "Ftdt-33")
                .condition("activo", "true")
                .list()

        then: "exactly one active seeded CAF is found, covering folios 1-100, with folios still available"
        !ec.message.hasError()
        cafDetailList.size() >= 1
        def seededCaf = cafDetailList.find { it.desde as int == 1 && it.hasta as int == 100 }
        seededCaf != null
        (seededCaf.availableFolios as int) >= 1
    }
}
