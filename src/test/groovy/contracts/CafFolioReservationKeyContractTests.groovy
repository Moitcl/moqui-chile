package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `caf-folio-reservation-key`.
   See runtime/component/MoquiChile/.agent-os/contracts/caf-folio-reservation-key.yml

   Invariant: a reserved folio is identified by the tuple
   (issuerPartyIdValue, fiscalTaxDocumentTypeEnumId, fiscalTaxDocumentNumber), enforced unique by the
   FiscalTaxDocumentIssuerNumber index, and the placeholder FiscalTaxDocument id is the
   load#CafInternal-format key "${siiCode}-${rutNoDv}-${folio}". Folio reservation (get#Folio) consumes
   the LOWEST Ftd-NotIssued placeholder within an active CAF's [desde,hasta] range owned by the issuer.

   Canonical reads:
   - mchile.sii.dte.DteFolioServices.get#FolioPlaceholder -> exposes the placeholder id + constructed key
   - mchile.sii.dte.DteFolioServices.get#Folio            -> consumes the lowest NotIssued folio

   Covers:
   - placeholderIdMatchesConstructedKey         -> the constructed load#CafInternal key equals the actual id
   - getFolioConsumesLowestNotIssuedPlaceholder -> get#Folio returns the lowest Ftd-NotIssued folio in range
   - identityTupleIsUnique                       -> a second row with the same identity-tuple is rejected

   The write-based methods isolate via a transaction begun in setup() and rolled back in cleanup().
   Fixtures are created with authz disabled (already on) AND entity-ECA disabled to skip the heavy DTE
   EECAs (RUT check digit, totals recalculation, etc.) that fire on FiscalTaxDocument/PartyIdentification
   writes.

   Mirrors contracts/DteEnvioFiscalDocumentMembershipContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared moit-test user)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class CafFolioReservationKeyContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(CafFolioReservationKeyContractTests.class)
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

    def "placeholderIdMatchesConstructedKey"() {
        given: "a reserved folio-placeholder FiscalTaxDocument whose id is the load#CafInternal-format key"
        ec.artifactExecution.disableEntityEca()
        ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                .parameters([fiscalTaxDocumentId: '33-76543210-100', issuerPartyId: 'TEST-CAF-OWNER',
                             issuerPartyIdTypeEnumId: 'PtidNationalTaxId', issuerPartyIdValue: '76543210-5',
                             fiscalTaxDocumentTypeEnumId: 'Ftdt-33', fiscalTaxDocumentNumber: 100,
                             statusId: 'Ftd-NotIssued'])
                .disableAuthz().call()

        when: "the canonical placeholder read constructs the key from the identity-tuple"
        Map result = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#FolioPlaceholder")
                .parameters([fiscalTaxDocumentTypeEnumId: 'Ftdt-33', issuerPartyIdValue: '76543210-5',
                             fiscalTaxDocumentNumber: 100]).call()

        then: "the matched id and the constructed placeholderId both equal the actual row id"
        !ec.message.hasError()
        result.fiscalTaxDocumentId == '33-76543210-100'
        result.placeholderId == '33-76543210-100'

        cleanup:
        ec.artifactExecution.enableEntityEca()
    }

    def "getFolioConsumesLowestNotIssuedPlaceholder"() {
        given: "an issuer with a RUT, an active CAF over [200,202], and three NotIssued placeholders 200/201/202"
        ec.artifactExecution.disableEntityEca()
        def ownerPartyId = 'TEST-CAF-OWNER2'
        // Party + PartyIdentification so get#RutForParty (called by get#Folio) resolves a rut for the issuer.
        ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: ownerPartyId, partyTypeEnumId: 'PtyOrganization'])
                .disableAuthz().call()
        ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: ownerPartyId, partyIdTypeEnumId: 'PtidNationalTaxId', idValue: '88112233-2'])
                .disableAuthz().call()
        // Active CAF: fechaAutorizacion must NOT be older than 6 months or get#Folio deactivates it.
        ec.service.sync().name("create#mchile.dte.Caf")
                .parameters([cafId: 'TEST-CAF-RSV2', activo: 'true', fiscalTaxDocumentTypeEnumId: 'Ftdt-33',
                             issuerPartyId: ownerPartyId, desde: 200, hasta: 202,
                             fechaAutorizacion: ec.user.nowTimestamp])
                .disableAuthz().call()
        // Three placeholders owned by the CAF owner (cafOwnerPartyId == issuerPartyId == partyId here).
        [200, 201, 202].each { folioNum ->
            ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                    .parameters([fiscalTaxDocumentId: "33-88112233-${folioNum}".toString(),
                                 issuerPartyId: ownerPartyId, issuerPartyIdTypeEnumId: 'PtidNationalTaxId',
                                 issuerPartyIdValue: '88112233-2', fiscalTaxDocumentTypeEnumId: 'Ftdt-33',
                                 fiscalTaxDocumentNumber: folioNum, statusId: 'Ftd-NotIssued'])
                    .disableAuthz().call()
        }

        when: "get#Folio reserves a folio for that issuer and document type"
        Map result = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#Folio")
                .parameters([fiscalTaxDocumentTypeEnumId: 'Ftdt-33', partyId: ownerPartyId]).call()

        then: "it returns the lowest Ftd-NotIssued folio in the CAF range"
        !ec.message.hasError()
        result.folio == 200
        result.cafOwnerPartyId == ownerPartyId

        cleanup:
        ec.artifactExecution.enableEntityEca()
    }

    def "identityTupleIsUnique"() {
        given: "a placeholder occupying the identity-tuple (76543210-5, Ftdt-33, 300)"
        ec.artifactExecution.disableEntityEca()
        ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                .parameters([fiscalTaxDocumentId: '33-76543210-300', issuerPartyId: 'TEST-CAF-OWNER',
                             issuerPartyIdTypeEnumId: 'PtidNationalTaxId', issuerPartyIdValue: '76543210-5',
                             fiscalTaxDocumentTypeEnumId: 'Ftdt-33', fiscalTaxDocumentNumber: 300,
                             statusId: 'Ftd-NotIssued'])
                .disableAuthz().call()

        when: "a second row with a different id but the SAME identity-tuple is created"
        boolean secondCreateFailed = false
        try {
            ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                    .parameters([fiscalTaxDocumentId: 'DUP-300', issuerPartyId: 'TEST-CAF-OWNER',
                                 issuerPartyIdTypeEnumId: 'PtidNationalTaxId', issuerPartyIdValue: '76543210-5',
                                 fiscalTaxDocumentTypeEnumId: 'Ftdt-33', fiscalTaxDocumentNumber: 300,
                                 statusId: 'Ftd-NotIssued'])
                    .disableAuthz().call()
            secondCreateFailed = ec.message.hasError()
        } catch (Throwable t) {
            secondCreateFailed = true
        }

        then: "the FiscalTaxDocumentIssuerNumber unique index rejects the duplicate identity-tuple"
        secondCreateFailed

        cleanup:
        ec.message.clearAll()
        ec.artifactExecution.enableEntityEca()
    }
}
