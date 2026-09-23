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

    def "loadCafInternalRangeConsistencyGuardBlocksSiblingSharedRutSkip"() {
        // Ticket 103953: load#CafInternal (activateCaf=true) must NOT create/activate a CAF whose
        // folio range is not fully backed by placeholder rows owned by the loading party. The
        // failure mode: placeholder rows for the range already exist under a SIBLING party that
        // shares the same RUT (the placeholder loop skips them, keyed on ${enumCode}-${rutNoDv}-${folio}),
        // so party A would end up with an active-but-hollow CAF. The whole single-transaction load
        // must roll back (no CAF created/activated for A).
        given: "party A (loader, has the RUT) and sibling party B (same RUT), EECA disabled for the RUT-check EECAs"
        ec.artifactExecution.disableEntityEca()
        // 91234563: weights 2,3,4,5,6,7,2,3 from rightmost digit:
        //   3*2 + 6*3 + 5*4 + 4*5 + 3*6 + 2*7 + 1*2 + 9*3 = 6+18+20+20+18+14+2+27 = 125; 125 mod 11 = 4; DV = 11-4 = 7.
        String sharedRut = "91234563-7"
        String rutNoDv = "91234563"
        String partyA = "TEST-CAF-RCG-A"
        String partyB = "TEST-CAF-RCG-B"
        int desde = 500, hasta = 509 // 10 folios

        ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: partyA, partyTypeEnumId: 'PtyOrganization']).disableAuthz().call()
        ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: partyA, partyIdTypeEnumId: 'PtidNationalTaxId', idValue: sharedRut]).disableAuthz().call()
        ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: partyB, partyTypeEnumId: 'PtyOrganization']).disableAuthz().call()

        and: "sibling B already holds placeholder rows for the whole [500,509] range under the shared RUT"
        (desde..hasta).each { folio ->
            ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                    .parameters([fiscalTaxDocumentId: "33-${rutNoDv}-${folio}".toString(),
                                 issuerPartyId: partyB, issuerPartyIdTypeEnumId: 'PtidNationalTaxId',
                                 issuerPartyIdValue: sharedRut, fiscalTaxDocumentTypeEnumId: 'Ftdt-33',
                                 fiscalTaxDocumentNumber: folio, statusId: 'Ftd-NotIssued'])
                    .disableAuthz().call()
        }

        and: "a synthetic (non-SII) CAF XML for party A over the SAME [500,509] range"
        byte[] cafBytes = buildSyntheticCaf(sharedRut, "Party A RCG", 33, desde, hasta)

        when: "party A attempts to load+activate that CAF"
        ec.service.sync().name("mchile.sii.dte.DteFolioServices.load#CafInternal")
                .parameters([contentByteArray: cafBytes, filename: "rcg.xml", partyId: partyA,
                             activateCaf: true, skipFrmaValidation: true])
                .disableAuthz().call()
        boolean loadFailed = ec.message.hasError()
        // The failed single-transaction load marks the tx rollback-only; reset it before verifying so
        // the count query below does not run inside the poisoned (rollback-only) transaction.
        ec.message.clearAll()
        if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("expected load failure", null)
        ec.transaction.begin(null)
        long activeCafForA = ec.entity.find("mchile.dte.Caf")
                .condition("issuerPartyId", partyA)
                .condition("activo", "true")
                .disableAuthz().count()

        then: "the load is rejected and no active CAF exists for party A (the load rolled back)"
        loadFailed
        activeCafForA == 0L

        cleanup:
        ec.message.clearAll()
        ec.artifactExecution.enableEntityEca()
    }

    // Build a synthetic, non-SII CAF XML payload (same shape generate#TestCaf produces), so
    // load#CafInternal can parse desde/hasta/RUT/type with skipFrmaValidation=true.
    private byte[] buildSyntheticCaf(String rut, String razonSocial, int tipoDte, int desde, int hasta) {
        def kpg = java.security.KeyPairGenerator.getInstance("RSA")
        kpg.initialize(1024)
        def kp = kpg.generateKeyPair()
        def pub = (java.security.interfaces.RSAPublicKey) kp.getPublic()
        def priv = (java.security.interfaces.RSAPrivateKey) kp.getPrivate()
        String modulusB64 = Base64.encoder.encodeToString(pub.modulus.toByteArray())
        String exponentB64 = Base64.encoder.encodeToString(pub.publicExponent.toByteArray())
        String publicKeyPem = "-----BEGIN PUBLIC KEY-----\n" +
                Base64.encoder.encodeToString(pub.encoded).replaceAll(".{64}", "\$0\n") + "\n-----END PUBLIC KEY-----\n"
        String privateKeyPem = "-----BEGIN PRIVATE KEY-----\n" +
                Base64.encoder.encodeToString(priv.encoded).replaceAll(".{64}", "\$0\n") + "\n-----END PRIVATE KEY-----\n"
        String today = new java.text.SimpleDateFormat("yyyy-MM-dd").format(new Date())
        String frmaB64 = Base64.encoder.encodeToString(("test-frma-" + System.currentTimeMillis()).bytes)
        StringBuilder sb = new StringBuilder()
        sb.append('<?xml version="1.0" encoding="ISO-8859-1"?>\n<AUTORIZACION>\n  <CAF version="1.0">\n    <DA>\n')
        sb.append('      <RE>').append(rut).append('</RE>\n')
        sb.append('      <RS>').append(razonSocial).append('</RS>\n')
        sb.append('      <TD>').append(tipoDte).append('</TD>\n')
        sb.append('      <RNG><D>').append(desde).append('</D><H>').append(hasta).append('</H></RNG>\n')
        sb.append('      <FA>').append(today).append('</FA>\n')
        sb.append('      <RSAPK><M>').append(modulusB64).append('</M><E>').append(exponentB64).append('</E></RSAPK>\n')
        sb.append('      <IDK>100</IDK>\n    </DA>\n')
        sb.append('    <FRMA algoritmo="SHA1withRSA">').append(frmaB64).append('</FRMA>\n  </CAF>\n')
        sb.append('  <RSASK>').append(privateKeyPem).append('</RSASK>\n')
        sb.append('  <RSAPUBK>').append(publicKeyPem).append('</RSAPUBK>\n</AUTORIZACION>\n')
        return sb.toString().getBytes("ISO-8859-1")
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
