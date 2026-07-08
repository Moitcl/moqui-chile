package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `dte-trackid-correlation-key`.
   See runtime/component/MoquiChile/.agent-os/contracts/dte-trackid-correlation-key.yml

   Invariant: trackId is the SII sync-id; after upload DteEnvio.trackId is propagated to every member
   FiscalTaxDocument.trackId via marcarEnviados#Documentos (which also stamps
   sentAuthStatusId=Ftd-SentAuthUnverified), and the reconciliation read selects exactly the
   FiscalTaxDocument rows carrying that trackId, single-sourced by
   mchile.sii.dte.DteCommServices.get#FiscalTaxDocumentListByTrackId.

   Covers:
   - trackIdPropagatesToAllMemberDtes  -> marcarEnviados#Documentos stamps trackId + Ftd-SentAuthUnverified
                                          on every member document
   - reconcileFindsExactlyEnvioMembers -> the canonical read returns exactly the documents with that
                                          trackId, excluding others

   The write-based methods isolate via a transaction begun in setup() and rolled back in cleanup().
   Fixtures are created with authz disabled (already on) AND entity-ECA disabled to skip the heavy DTE
   EECAs (RUT check, totals recalculation, etc.) that fire on FiscalTaxDocument/DteEnvio writes.

   Mirrors contracts/DteEnvioFiscalDocumentMembershipContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared moit-test user)
   - disableAuthz() + clearAll() + transaction.begin in setup() / rollback + enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class DteTrackidCorrelationKeyContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteTrackidCorrelationKeyContractTests.class)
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

    def "trackIdPropagatesToAllMemberDtes"() {
        given: "a DteEnvio with two member FiscalTaxDocuments and their membership rows"
        ec.artifactExecution.disableEntityEca()
        def envioId = 'TEST-ENVIO-TRK1'
        def ftd1 = 'TEST-FTD-TRK1A'
        def ftd2 = 'TEST-FTD-TRK1B'
        ec.service.sync().name("create#mchile.dte.DteEnvio")
                .parameters([envioId: envioId, envioTypeEnumId: 'Ftde-EnvioDte', statusId: 'Ftde-Created'])
                .disableAuthz().call()
        ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                .parameters([fiscalTaxDocumentId: ftd1, issuerPartyId: 'TEST-ISSUER-TRK1',
                             issuerPartyIdTypeEnumId: 'PtidNationalTaxId',
                             issuerPartyIdValue: '11111111-1', fiscalTaxDocumentTypeEnumId: 'Ftdt-33',
                             fiscalTaxDocumentNumber: 1])
                .disableAuthz().call()
        ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                .parameters([fiscalTaxDocumentId: ftd2, issuerPartyId: 'TEST-ISSUER-TRK1',
                             issuerPartyIdTypeEnumId: 'PtidNationalTaxId',
                             issuerPartyIdValue: '11111111-1', fiscalTaxDocumentTypeEnumId: 'Ftdt-33',
                             fiscalTaxDocumentNumber: 2])
                .disableAuthz().call()
        ec.service.sync().name("create#mchile.dte.DteEnvioFiscalTaxDocument")
                .parameters([envioId: envioId, fiscalTaxDocumentId: ftd1]).disableAuthz().call()
        ec.service.sync().name("create#mchile.dte.DteEnvioFiscalTaxDocument")
                .parameters([envioId: envioId, fiscalTaxDocumentId: ftd2]).disableAuthz().call()

        when: "marcarEnviados#Documentos stamps the trackId onto both member documents"
        ec.service.sync().name("mchile.sii.dte.DteCommServices.marcarEnviados#Documentos")
                .parameters([trackId: 'TRK-PROP-1', documentIdList: [ftd1, ftd2]]).call()

        then: "each member carries the trackId and the unverified sent-auth status"
        !ec.message.hasError()
        def doc1 = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("fiscalTaxDocumentId", ftd1).disableAuthz().one()
        def doc2 = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("fiscalTaxDocumentId", ftd2).disableAuthz().one()
        doc1.trackId == 'TRK-PROP-1'
        doc1.sentAuthStatusId == 'Ftd-SentAuthUnverified'
        doc2.trackId == 'TRK-PROP-1'
        doc2.sentAuthStatusId == 'Ftd-SentAuthUnverified'

        cleanup:
        ec.artifactExecution.enableEntityEca()
    }

    def "reconcileFindsExactlyEnvioMembers"() {
        given: "two FiscalTaxDocuments tagged TRK-REC-1 and a third tagged TRK-OTHER"
        ec.artifactExecution.disableEntityEca()
        def ftdA = 'TEST-FTD-REC1A'
        def ftdB = 'TEST-FTD-REC1B'
        def ftdOther = 'TEST-FTD-REC1C'
        [ftdA, ftdB, ftdOther].eachWithIndex { ftdId, idx ->
            ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                    .parameters([fiscalTaxDocumentId: ftdId, issuerPartyId: 'TEST-ISSUER-REC1',
                                 issuerPartyIdTypeEnumId: 'PtidNationalTaxId',
                                 issuerPartyIdValue: '11111111-1', fiscalTaxDocumentTypeEnumId: 'Ftdt-33',
                                 fiscalTaxDocumentNumber: (idx + 1)])
                    .disableAuthz().call()
        }
        ec.service.sync().name("update#mchile.dte.FiscalTaxDocument")
                .parameters([fiscalTaxDocumentId: ftdA, trackId: 'TRK-REC-1']).disableAuthz().call()
        ec.service.sync().name("update#mchile.dte.FiscalTaxDocument")
                .parameters([fiscalTaxDocumentId: ftdB, trackId: 'TRK-REC-1']).disableAuthz().call()
        ec.service.sync().name("update#mchile.dte.FiscalTaxDocument")
                .parameters([fiscalTaxDocumentId: ftdOther, trackId: 'TRK-OTHER']).disableAuthz().call()

        when: "the canonical reconciliation read is called for TRK-REC-1"
        Map result = ec.service.sync()
                .name("mchile.sii.dte.DteCommServices.get#FiscalTaxDocumentListByTrackId")
                .parameters([trackId: 'TRK-REC-1']).call()
        Set foundIds = result.fiscalTaxDocumentIdList as Set

        then: "exactly the two TRK-REC-1 documents are returned, excluding TRK-OTHER"
        !ec.message.hasError()
        foundIds == ([ftdA, ftdB] as Set)

        cleanup:
        ec.artifactExecution.enableEntityEca()
    }
}
