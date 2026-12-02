package DTE

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification
import mchile.test.DteCertificateGenerator
import cl.moit.dte.MoquiDTEUtils

/* Functional regression test for ticket 108292's AC2: when the RespuestaDTE acknowledgment
   fails its own SII schema validation (validateDocumentSii), process#EnvioDte must NOT mark the
   transaction rollback-only via ec.message.addError — doing so would silently discard the
   document association work already done earlier in the same transaction while still returning
   processed:true (see .../memory/reference_rollback_only_stale_outparam_dte_envio_processed.md).
   Instead it must set the ackValidationFailed out-parameter, log loudly, and leave the envío's
   own processing (FiscalTaxDocument, DteEnvioFiscalTaxDocument association) intact.

   Forces the failure deterministically via a Groovy metaClass override of
   MoquiDTEUtils.validateDocumentSii (Moqui "script" services run through the Groovy MOP, so a
   static-method override here is visible to processEnvioDte.groovy's call site) rather than
   relying on an actual unsupported DTE type, since the primary fix (tipo-43/39/41/110-112
   exclusion from RecepcionDTE) already prevents that specific trigger — this guards the fallback
   path for any OTHER future validation failure. */
class EnvioDteAckValidationFailureTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(EnvioDteAckValidationFailureTests.class)
    @Shared ExecutionContext ec
    @Shared String issuerPartyId
    @Shared String receiverPartyId
    // Fresh RUTs dedicated to this spec, computed (not hand-picked) to avoid colliding with the
    // many other specs' hardcoded RUT literals on an un-reloaded test DB.
    @Shared String issuerRut = withDv("90654321")
    @Shared String receiverRut = withDv("90654322")

    private static String withDv(String body) {
        int sum = 0
        int weight = 2
        for (int i = body.length() - 1; i >= 0; i--) {
            sum += Character.getNumericValue(body.charAt(i)) * weight
            weight = (weight == 7) ? 2 : weight + 1
        }
        int rem = 11 - (sum % 11)
        String dv = rem == 11 ? "0" : rem == 10 ? "K" : String.valueOf(rem)
        return "${body}-${dv}"
    }

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
        try {
            issuerPartyId = createTestOrg("TEST_ACKFAIL_ISS_${System.currentTimeMillis()}", "Test AckFail Issuer", "OrgInternal", issuerRut)
            // "OrgInternal", not "Customer": genera#EnvioDte addresses the Caratula to SII
            // (60803000-K) rather than the real receiver, so processEnvioDte.groovy re-resolves
            // the actual local receiver by RUT scoped to roleTypeId:'OrgInternal'.
            receiverPartyId = createTestOrg("TEST_ACKFAIL_RCV_${System.currentTimeMillis()}", "Test AckFail Receiver", "OrgInternal", receiverRut)

            ec.service.sync().name("create#mantle.party.contact.PartyContactMech").parameters([
                    partyId: receiverPartyId,
                    contactMechId: ec.service.sync().name("mantle.party.ContactServices.create#PostalAddress").parameters([
                            contactNumber: "Test Address", address1: "Av Test 1", city: "Santiago",
                            stateProvinceGeoId: "CHL_13123", postalCode: "8320000", countryGeoId: "CHL"]).call().contactMechId,
                    contactMechPurposeId: "PostalTax", fromDate: ec.user.nowTimestamp]).call()

            // Both sides need a signing certificate: the issuer signs the DTE, the receiver signs the acknowledgment.
            equipWithCertificate(issuerPartyId, "Test AckFail Issuer", issuerRut)
            equipWithCertificate(receiverPartyId, "Test AckFail Receiver", receiverRut)

            TestCafHelper.ensureTestCaf(ec, issuerPartyId, "Ftdt-33", 1000)
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
    }

    def cleanup() {
        GroovySystem.metaClassRegistry.removeMetaClass(MoquiDTEUtils.class)
        ec.artifactExecution.enableAuthz()
    }

    private String createTestOrg(String partyId, String name, String roleTypeId, String rut) {
        ec.service.sync().name("create#mantle.party.Party").parameters([partyId: partyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
        ec.service.sync().name("create#mantle.party.Organization").parameters([partyId: partyId, organizationName: name]).call()
        ec.service.sync().name("create#mantle.party.PartyRole").parameters([partyId: partyId, roleTypeId: roleTypeId]).call()
        ec.service.sync().name("create#mantle.party.PartyIdentification").parameters([partyId: partyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: rut]).call()
        ec.service.sync().name("create#mchile.dte.PartyGiro").parameters([giroId: partyId + "-GIRO", partyId: partyId, isPrimary: "Y", description: "Giro de Prueba"]).call()
        if (ec.message.hasError()) ec.message.clearErrors()
        return partyId
    }

    private void equipWithCertificate(String partyId, String orgName, String rut) {
        Map pkcs12Data = DteCertificateGenerator.generateTestCertificateData([
                subjectDN: "CN=${orgName},O=${orgName},C=CL", personRut: "12345678-5",
                issuerRut: "96790240-3", password: "test123", alias: "dte-cert-${partyId}"])
        def existing = ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", partyId).one()
        if (existing) {
            existing.certData = pkcs12Data.certData
            existing.passCert = pkcs12Data.passCert
            existing.update()
        } else {
            ec.service.sync().name("create#mchile.dte.PartyDteParams").parameters([
                    partyId: partyId, razonSocialOrganizacion: orgName, direccionOrigen: "Av Test 1",
                    comunaOrigen: "Santiago", ciudadOrigen: "Santiago", numeroResolucionSii: "999",
                    fechaResolucionSii: "2024-01-01", oficinaSII: "SANTIAGO CENTRO", codigosActividadEconomica: "999999",
                    certData: pkcs12Data.certData, passCert: pkcs12Data.passCert]).call()
        }
        if (ec.message.hasError()) ec.message.clearErrors()
    }

    /** Builds a real signed EnvioDTE (tipo 33, issuer -> receiver) and stores it as a received,
     *  not-yet-processed DteEnvio row, returning its envioId. */
    private String buildReceivedEnvio() {
        Map facturaResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura").parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33", issuerPartyId: issuerPartyId, rutReceptor: receiverRut,
                receiverPartyId: receiverPartyId, razonSocialReceptor: "Test AckFail Receiver", giroReceptor: "Giro de Prueba",
                contactoReceptor: "Test Contact", direccionReceptor: "Av Test 1", comunaReceptor: "Santiago",
                detailList: [[description: "Test Product", quantity: 1, amount: 100000], [itemTypeEnumId: 'ItemVatTax', quantity: 1, amount: 19000]]]).call()
        assert !ec.message.hasError() : "factura generation failed: " + ec.message.getErrorsString()

        ec.message.clearAll()
        Map envioResult = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.genera#EnvioDte").parameters([
                organizationPartyId: issuerPartyId, documentIdList: [facturaResult.fiscalTaxDocumentId], skipEnvioCreation: true]).call()
        assert !ec.message.hasError() : "envio generation failed: " + ec.message.getErrorsString()
        byte[] signedXmlBytes = envioResult.signedXmlBytes
        assert signedXmlBytes != null

        File tempFile = File.createTempFile("ackfail-envio-", ".xml")
        tempFile.deleteOnExit()
        tempFile.bytes = signedXmlBytes

        // genera#EnvioDte builds an SII-submission envelope: its Caratula RutReceptor is SII
        // itself (60803000-K), not the document's own receiver — processEnvioDte.groovy's
        // special-case branch resolves the real receiverPartyId from the DTE in that case.
        ec.message.clearAll()
        String envioId = ec.service.sync().name("create#mchile.dte.DteEnvio").parameters([
                envioTypeEnumId: 'Ftde-EnvioDte', statusId: 'Ftde-Received', rutEmisor: issuerRut, rutReceptor: '60803000-K',
                documentLocation: "file://${tempFile.absolutePath}", fileName: tempFile.name, registerDate: ec.user.nowTimestamp]).call().envioId
        assert !ec.message.hasError() : "DteEnvio creation failed: " + ec.message.getErrorsString()
        return envioId
    }

    def "process#EnvioDte with a valid acknowledgment reports ackValidationFailed false and associates the DTE"() {
        given:
        String envioId = buildReceivedEnvio()

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioProcessingServices.process#EnvioDte")
                .parameters([envioId: envioId, sendResponse: true]).call()

        then:
        !ec.message.hasError()
        result.ackValidationFailed == false
        ec.entity.find("mchile.dte.DteEnvioFiscalTaxDocument").condition("envioId", envioId).list().size() == 1
    }

    def "process#EnvioDte with a forced acknowledgment schema failure sets ackValidationFailed, adds no error, and still associates the DTE"() {
        given:
        String envioId = buildReceivedEnvio()
        MoquiDTEUtils.metaClass.static.validateDocumentSii = { ExecutionContext ecArg, byte[] bytes, String loc ->
            throw new RuntimeException("forced test failure (ticket 108292 AC2 regression test)")
        }

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioProcessingServices.process#EnvioDte")
                .parameters([envioId: envioId, sendResponse: true]).call()

        then: "the forced validation failure does not poison the transaction or lose the association"
        !ec.message.hasError()
        result.ackValidationFailed == true
        ec.entity.find("mchile.dte.DteEnvioFiscalTaxDocument").condition("envioId", envioId).list().size() == 1

        and: "the envío's own party resolution is unaffected by the ack failure"
        def envioAfter = ec.entity.find("mchile.dte.DteEnvio").condition("envioId", envioId).one()
        envioAfter.issuerPartyId == issuerPartyId
        envioAfter.receiverPartyId == receiverPartyId
    }
}
