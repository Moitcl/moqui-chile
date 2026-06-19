package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `caf-available-folio-read`.

   Invariant: the canonical read of remaining CAF folios is the CafDetail view-entity's computed
   availableFolios alias, which is (hasta - desde + 1) when lastFolioUsed is null, otherwise
   (hasta - lastFolioUsed). The Caf.fiscalTaxDocumentTypeEnumId text-short field holds a valid
   FiscalTaxDocumentType enumId, which CafDetail joins through to the FiscalTaxDocumentType enumeration.

   Covers:
   - availableFoliosMatchesFormula  -> CafDetail.availableFolios matches the documented formula in both
                                       the lastFolioUsed-null and lastFolioUsed-set cases
   - cafTypeJoinsFiscalTaxDocumentType -> the Caf type field resolves to a FiscalTaxDocumentType enum

   The write-based methods isolate via a transaction begun in setup() and rolled back in cleanup().
   Caf has no required fields beyond the auto cafId; fixtures are created with authz disabled (already
   on) AND entity-ECA disabled.

   Mirrors contracts/DteEnvioFiscalDocumentMembershipContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared moit-test user)
   - disableAuthz() + clearAll() + transaction.begin in setup() / rollback + enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class CafAvailableFolioReadContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(CafAvailableFolioReadContractTests.class)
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

    def "availableFoliosMatchesFormula"() {
        given: "a CAF over folio range 100..199 with no folio used yet"
        ec.artifactExecution.disableEntityEca()
        Map createResult = ec.service.sync().name("create#mchile.dte.Caf")
                .parameters([fiscalTaxDocumentTypeEnumId: 'Ftdt-33', desde: 100, hasta: 199])
                .disableAuthz().call()
        def cafId = createResult.cafId

        when: "CafDetail is read with lastFolioUsed null"
        def detailNullUsed = ec.entity.find("mchile.dte.CafDetail")
                .condition("cafId", cafId).disableAuthz().one()

        then: "availableFolios == hasta - desde + 1 == 100"
        !ec.message.hasError()
        detailNullUsed != null
        detailNullUsed.availableFolios == 100

        when: "lastFolioUsed is advanced to 150 and CafDetail is re-read"
        ec.service.sync().name("update#mchile.dte.Caf")
                .parameters([cafId: cafId, lastFolioUsed: 150]).disableAuthz().call()
        def detailUsed = ec.entity.find("mchile.dte.CafDetail")
                .condition("cafId", cafId).disableAuthz().one()

        then: "availableFolios == hasta - lastFolioUsed == 49"
        !ec.message.hasError()
        detailUsed.availableFolios == 49

        cleanup:
        ec.artifactExecution.enableEntityEca()
    }

    def "cafTypeJoinsFiscalTaxDocumentType"() {
        given: "a CAF whose fiscalTaxDocumentTypeEnumId is Ftdt-33"
        ec.artifactExecution.disableEntityEca()
        Map createResult = ec.service.sync().name("create#mchile.dte.Caf")
                .parameters([fiscalTaxDocumentTypeEnumId: 'Ftdt-33', desde: 1, hasta: 10])
                .disableAuthz().call()
        def cafId = createResult.cafId

        when: "the Caf's type field is resolved against the FiscalTaxDocumentType enumeration"
        def caf = ec.entity.find("mchile.dte.Caf")
                .condition("cafId", cafId).disableAuthz().one()
        def typeEnum = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumId", caf.fiscalTaxDocumentTypeEnumId).disableAuthz().one()

        then: "the type field holds a valid FiscalTaxDocumentType enumId"
        !ec.message.hasError()
        caf.fiscalTaxDocumentTypeEnumId == 'Ftdt-33'
        typeEnum != null
        typeEnum.enumTypeId == 'FiscalTaxDocumentType'

        cleanup:
        ec.artifactExecution.enableEntityEca()
    }
}
