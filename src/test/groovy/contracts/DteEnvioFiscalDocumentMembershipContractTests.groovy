package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `dte-envio-fiscal-document-membership`.
   See runtime/component/MoquiChile/.agent-os/contracts/dte-envio-fiscal-document-membership.yml

   Invariant: a DteEnvioFiscalTaxDocument row is a membership edge between exactly one DteEnvio and
   one FiscalTaxDocument. The composite PK (envioId + fiscalTaxDocumentId) makes the pair unique, and
   the canonical roster read is mchile.sii.dte.DteEnvioServices.get#FiscalTaxDocumentListByEnvio.

   Covers:
   - rowsReferenceExistingEnvioAndDocument -> every membership row references existing endpoints (read-only)
   - duplicateMembershipPairIsRejected     -> composite PK collapses a re-stored pair to a single row
   - finderReturnsEnvioRoster              -> canonical finder returns exactly the membership ids for an envio

   The write-based methods isolate via a transaction begun in setup() and rolled back in cleanup().
   Fixtures are created with authz disabled (already on) AND entity-ECA disabled to skip the heavy DTE
   EECAs (RUT check, totals recalculation, etc.) that fire on FiscalTaxDocument/DteEnvio writes.

   Mirrors contracts/DteEnvioStatusContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared moit-test user)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class DteEnvioFiscalDocumentMembershipContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteEnvioFiscalDocumentMembershipContractTests.class)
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

    def "rowsReferenceExistingEnvioAndDocument"() {
        when: "all membership rows are loaded"
        def membershipList = ec.entity.find("mchile.dte.DteEnvioFiscalTaxDocument").disableAuthz().list()

        then: "each row references an existing DteEnvio and an existing FiscalTaxDocument (vacuous-pass if none)"
        !ec.message.hasError()
        membershipList.every { row ->
            def envio = ec.entity.find("mchile.dte.DteEnvio")
                    .condition("envioId", row.envioId).disableAuthz().one()
            def doc = ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("fiscalTaxDocumentId", row.fiscalTaxDocumentId).disableAuthz().one()
            envio != null && doc != null
        }
    }

    def "duplicateMembershipPairIsRejected"() {
        given: "one DteEnvio and one FiscalTaxDocument fixture"
        ec.artifactExecution.disableEntityEca()
        def envioId = 'TEST-ENVIO-MBR1'
        def ftdId = 'TEST-FTD-MBR1'
        ec.service.sync().name("create#mchile.dte.DteEnvio")
                .parameters([envioId: envioId, envioTypeEnumId: 'Ftde-EnvioDte', statusId: 'Ftde-Created'])
                .disableAuthz().call()
        ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                .parameters([fiscalTaxDocumentId: ftdId, issuerPartyId: 'TEST-ISSUER-MBR1',
                             issuerPartyIdTypeEnumId: 'PtidNationalTaxId',
                             issuerPartyIdValue: '11111111-1', fiscalTaxDocumentTypeEnumId: 'Ftdt-33',
                             fiscalTaxDocumentNumber: 1])
                .disableAuthz().call()

        when: "the same membership pair is created, then re-stored"
        ec.service.sync().name("create#mchile.dte.DteEnvioFiscalTaxDocument")
                .parameters([envioId: envioId, fiscalTaxDocumentId: ftdId]).disableAuthz().call()
        ec.service.sync().name("store#mchile.dte.DteEnvioFiscalTaxDocument")
                .parameters([envioId: envioId, fiscalTaxDocumentId: ftdId]).disableAuthz().call()

        then: "the composite PK collapses both writes to exactly one row for that pair"
        !ec.message.hasError()
        def pairList = ec.entity.find("mchile.dte.DteEnvioFiscalTaxDocument")
                .condition("envioId", envioId).condition("fiscalTaxDocumentId", ftdId)
                .disableAuthz().list()
        pairList.size() == 1

        cleanup:
        ec.artifactExecution.enableEntityEca()
    }

    def "finderReturnsEnvioRoster"() {
        given: "one DteEnvio with two FiscalTaxDocuments and two membership rows"
        ec.artifactExecution.disableEntityEca()
        def envioId = 'TEST-ENVIO-MBR2'
        def ftdIdA = 'TEST-FTD-MBR2A'
        def ftdIdB = 'TEST-FTD-MBR2B'
        ec.service.sync().name("create#mchile.dte.DteEnvio")
                .parameters([envioId: envioId, envioTypeEnumId: 'Ftde-EnvioDte', statusId: 'Ftde-Created'])
                .disableAuthz().call()
        ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                .parameters([fiscalTaxDocumentId: ftdIdA, issuerPartyId: 'TEST-ISSUER-MBR2',
                             issuerPartyIdTypeEnumId: 'PtidNationalTaxId',
                             issuerPartyIdValue: '22222222-2', fiscalTaxDocumentTypeEnumId: 'Ftdt-33',
                             fiscalTaxDocumentNumber: 2])
                .disableAuthz().call()
        ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                .parameters([fiscalTaxDocumentId: ftdIdB, issuerPartyId: 'TEST-ISSUER-MBR2',
                             issuerPartyIdTypeEnumId: 'PtidNationalTaxId',
                             issuerPartyIdValue: '22222222-2', fiscalTaxDocumentTypeEnumId: 'Ftdt-33',
                             fiscalTaxDocumentNumber: 3])
                .disableAuthz().call()
        ec.service.sync().name("create#mchile.dte.DteEnvioFiscalTaxDocument")
                .parameters([envioId: envioId, fiscalTaxDocumentId: ftdIdA]).disableAuthz().call()
        ec.service.sync().name("create#mchile.dte.DteEnvioFiscalTaxDocument")
                .parameters([envioId: envioId, fiscalTaxDocumentId: ftdIdB]).disableAuthz().call()

        when: "the canonical roster finder is called"
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.get#FiscalTaxDocumentListByEnvio")
                .parameters([envioId: envioId]).call()
        Set finderIds = result.fiscalTaxDocumentIdList as Set

        then: "the finder returns exactly the two membership ids, equal to a direct membership query"
        !ec.message.hasError()
        finderIds == ([ftdIdA, ftdIdB] as Set)
        def directList = ec.entity.find("mchile.dte.DteEnvioFiscalTaxDocument")
                .condition("envioId", envioId).disableAuthz().list()
        finderIds == (directList.collect { it.fiscalTaxDocumentId } as Set)

        cleanup:
        ec.artifactExecution.enableEntityEca()
    }
}
