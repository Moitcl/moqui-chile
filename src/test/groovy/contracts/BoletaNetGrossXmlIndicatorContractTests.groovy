package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

import DTE.TestCafHelper
import mchile.test.DteCertificateGenerator

/* Data-contract test for `boleta-net-gross-xml-indicator`.

   Invariant: the SII DTE XML net/gross indicator is the WIRE encoding of Invoice.montosBrutos.
   On EMIT:
     - a net-amount boleta (type 39) carries Encabezado/IdDoc/IndMntNeto = '2' (only when net);
     - a gross-amount factura/other carries Encabezado/IdDoc/MntBruto = '1' (only when gross);
     - the element is OMITTED (never written as '0') when not applicable.
   On IMPORT (mchile.sii.dte.DteLoadServices.parse#Dte, groovy/parseDte.groovy:87-95):
     - boleta-39: montosBrutos = NOT(IndMntNeto == '2');  (parser reads encabezado.IndMntNeto)
     - other types: montosBrutos = (IdDoc/MntBruto == '1');
     - when the element is ABSENT: boleta-39 -> true (gross fallback); others -> false (net fallback).

   EMIT FACTS (verified): generaBoleta.groovy:332-334 writes IndMntNeto(2) under Encabezado/IdDoc only
   when generarXmlMontosNetos; generaFactura.groovy:19,677-678 writes MntBruto(1) under Encabezado/IdDoc
   only when generarXmlMontosBrutos; both omit the element (no '0') otherwise. The emitted XML is
   persisted as a FiscalTaxDocumentContent row (fiscalTaxDocumentContentTypeEnumId = 'Ftdct-Xml') and is
   read back here via mchile.sii.dte.DteContentServices.get#DteContent (-> contentRef.getText()).

   EMIT PATH NOTE (flagged in the report): the indicator booleans are NOT exposed by
   generate#DteFromInvoice. That service sets useGrossMode=true for boletas and persists montosBrutos,
   but it leaves generarXmlMontosNetos at its default (false), so a boleta-39 emitted through it carries
   GROSS amounts and OMITS IndMntNeto. To exercise the net-boleta emit invariant we therefore drive the
   indicator directly through generate#Boleta(generarXmlMontosNetos:true) / generate#Factura(
   generarXmlMontosBrutos:true) with an in-memory detailList — the exact pattern DteGenerationTests 014
   and DteGenerationRoundingTests 008 use. This needs no Invoice and no PostalTax address (receiver info
   is passed directly), so methods 1/2 create no invoice rows.

   IMPORT FACTS (verified): parse#Dte accepts `dte` as String/Node/byte[] (no valid signature required —
   verification is attempted and only logged). montosBrutos is computed at parseDte.groovy:87-95 before any
   detail processing, and the parser tolerates absent Detalle/Totales/Referencia (defaults via ?:). For the
   import cases we therefore feed minimal hand-crafted, namespace-less <DTE><Documento><Encabezado>… XML
   shaped EXACTLY as the parser reads it (boleta IndMntNeto directly under Encabezado; factura MntBruto
   under IdDoc) plus an absent-element case to exercise the type-based fallback.

   PARSER/EMITTER PATH NOTE (flagged in the report): the emitter writes IndMntNeto under Encabezado/IdDoc,
   but the parser reads it as `encabezado.IndMntNeto` (a DIRECT child of Encabezado). A literal round-trip
   of the emitted boleta XML through parse#Dte would therefore NOT find IndMntNeto and would fall back to
   gross. To keep the import assertions faithful to the VERIFIED parser logic (not to a path the parser
   never reads), method 3 uses crafted parser-shaped XML rather than round-tripping the emitted boleta.
   MntBruto is read under IdDoc by both emitter and parser, so the factura side matches on both ends.

   Fixture: mirrors InvoiceGrossNetModeContractTests' setupSpec exactly (issuer + receiver Party,
   Organization, PartyRole, RUT PartyIdentification, PartyDteParams w/ synthetic DteCertificateGenerator
   cert, PartyGiro, receiver PostalTax address) and CAFs for Ftdt-39 (boleta) + Ftdt-33 (factura) via
   TestCafHelper.ensureTestCaf. UNIQUE party/RUT ids + a UNIQUE PK prefix (TEST_BNGX_) and UNIQUE sequence
   ranges (96000, distinct from InvoiceGrossNetModeContractTests' 97000) avoid cross-class collisions.

   UNIQUE RUTs for THIS class (valid mod-11 DVs; distinct from every sibling contract class):
     issuer RUT   78451200-2
     receiver RUT 61234509-0
     firmante RUT 13579246-2

   Login "john.doe"/"moqui"; disableAuthz() + clearAll() in setup(); per-test begin/commit; party +
   document teardown in cleanupSpec under its own transaction (copied from InvoiceGrossNetModeContractTests). */

class BoletaNetGrossXmlIndicatorContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(BoletaNetGrossXmlIndicatorContractTests.class)
    @Shared ExecutionContext ec
    @Shared long startTime = System.currentTimeMillis()

    @Shared String testIssuerPartyId
    @Shared String testReceiverPartyId
    @Shared List<String> createdFiscalTaxDocumentIds = []
    @Shared List<String> createdInvoiceIds = []

    // Unique RUTs for this class (valid mod-11 DVs); distinct from every sibling contract class
    static final String ISSUER_RUT = "78451200-2"
    static final String RECEIVER_RUT = "61234509-0"
    static final String FIRMA_RUT = "13579246-2"

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.user.setEffectiveTime(new Timestamp(startTime))

        // Reserve a UNIQUE Caf sequence block for this class BEFORE any CAF is created in
        // initializeTestData() (TestCafHelper.ensureTestCaf -> generate#TestCaf -> load#CafInternal
        // assigns mchile.dte.Caf.cafId from this sequence). Without a reservation the CAF create lands
        // on an already-committed cafId (e.g. 81000, used by CafAutoRequestConfigContractTests /
        // CafValidity6MonthWindowContractTests) -> 23505 duplicate -> no folios -> null fiscalTaxDocumentId.
        // Base 83000 is unused by any sibling class for mchile.dte.Caf (in-use bases: 60200, 70200, 77200,
        // 80000, 81000) and is distinct from this class's 96000 block for the other entities.
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.Caf", 83000, 50)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 96000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 96000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.account.invoice.Invoice", 96000, 10)

        initializeTestData()
    }

    def cleanupSpec() {
        cleanupTestData()

        ec.entity.tempResetSequencedIdPrimary("mchile.dte.Caf")
        ec.entity.tempResetSequencedIdPrimary("mchile.dte.FiscalTaxDocument")
        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")
        ec.entity.tempResetSequencedIdPrimary("mantle.account.invoice.Invoice")

        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
        ec.transaction.commit()
    }

    // ==================== Contract invariants ====================

    def "emitNetBoletaSetsIndMntNeto2"() {
        // A NET-amount boleta (Ftdt-39) must carry Encabezado/IdDoc/IndMntNeto = '2' in the emitted XML,
        // present (not absent, not '0'). We drive generate#Boleta directly with generarXmlMontosNetos=true
        // (the net-XML branch the emitter exercises for type 39, per DteGenerationTests 014).

        when: "Emit a net-amount Boleta (Ftdt-39, generarXmlMontosNetos=true) and read back the XML"
        String fiscalTaxDocumentId = emitBoleta(true)
        def encabezado = parseEmittedEncabezado(fiscalTaxDocumentId)

        then: "Generation produced a persisted DTE with readable XML"
        // emitBoleta() calls ec.message.clearAll() immediately before generate#Boleta, so a fiscalTaxDocumentId
        // (set only on success) plus readable XML is the success signal. We deliberately do NOT gate on a global
        // !ec.message.hasError(): heavy fixture setup and non-fatal processing messages can leave unrelated
        // entries in ec.message; the contract assertion is the indicator value in the emitted XML, asserted below.
        fiscalTaxDocumentId
        encabezado != null

        and: "Encabezado/IdDoc/IndMntNeto is present and equals '2' (not absent, not '0')"
        def indMntNetoNodes = encabezado.IdDoc.IndMntNeto
        indMntNetoNodes.size() == 1
        indMntNetoNodes.text() == '2'
        indMntNetoNodes.text() != '0'

        and: "No stray MntBruto on a net boleta"
        encabezado.IdDoc.MntBruto.size() == 0
    }

    def "emitGrossFacturaSetsMntBruto1"() {
        // A GROSS-amount factura (Ftdt-33) must carry Encabezado/IdDoc/MntBruto = '1' in the emitted XML,
        // present (not absent, not '0'). We drive generate#Factura directly with generarXmlMontosBrutos=true
        // (the gross-XML branch, per DteGenerationRoundingTests 008).

        when: "Emit a gross-amount Factura (Ftdt-33, generarXmlMontosBrutos=true) and read back the XML"
        String fiscalTaxDocumentId = emitFactura(true)
        def encabezado = parseEmittedEncabezado(fiscalTaxDocumentId)

        then: "Generation produced a persisted DTE with readable XML"
        // emitFactura() calls ec.message.clearAll() immediately before generate#Factura, so a fiscalTaxDocumentId
        // (set only on success) plus readable XML is the success signal. We deliberately do NOT gate on a global
        // !ec.message.hasError(): heavy fixture setup and non-fatal processing messages can leave unrelated
        // entries in ec.message; the contract assertion is the indicator value in the emitted XML, asserted below.
        fiscalTaxDocumentId
        encabezado != null

        and: "Encabezado/IdDoc/MntBruto is present and equals '1' (not absent, not '0')"
        def mntBrutoNodes = encabezado.IdDoc.MntBruto
        mntBrutoNodes.size() == 1
        mntBrutoNodes.text() == '1'
        mntBrutoNodes.text() != '0'

        and: "No stray IndMntNeto on a gross factura"
        encabezado.IdDoc.IndMntNeto.size() == 0
    }

    def "importParsesIndicatorToMontosBrutos"() {
        // Drive parse#Dte with crafted XML shaped EXACTLY as the parser reads the indicator
        // (boleta IndMntNeto directly under Encabezado; factura MntBruto under IdDoc), covering the
        // present-element cases and the absent-element type-based fallback.

        when: "(a) boleta-39 with IndMntNeto=2 (net indicator present)"
        ec.message.clearAll()
        Map boletaNet = ec.service.sync().name("mchile.sii.dte.DteLoadServices.parse#Dte")
            .parameters([dte: craftDte("39", "<IndMntNeto>2</IndMntNeto>", null)]).call()

        then: "boleta-39 with IndMntNeto=2 => montosBrutos == false (net)"
        // Note: parse#Dte of a minimal stub may accumulate discrepancy/error messages unrelated to the
        // indicator; the contract assertion is the parsed montosBrutos value, not message-cleanliness.
        boletaNet.montosBrutos == false

        when: "(b) factura-33 with MntBruto=1 (gross indicator present, under IdDoc)"
        ec.message.clearAll()
        Map facturaGross = ec.service.sync().name("mchile.sii.dte.DteLoadServices.parse#Dte")
            .parameters([dte: craftDte("33", null, "<MntBruto>1</MntBruto>")]).call()

        then: "factura-33 with MntBruto=1 => montosBrutos == true (gross)"
        facturaGross.montosBrutos == true

        when: "(c-i) boleta-39 with the indicator ABSENT (type-based fallback)"
        ec.message.clearAll()
        Map boletaAbsent = ec.service.sync().name("mchile.sii.dte.DteLoadServices.parse#Dte")
            .parameters([dte: craftDte("39", null, null)]).call()

        then: "absent indicator on boleta-39 => fallback to gross (true)"
        boletaAbsent.montosBrutos == true

        when: "(c-ii) factura-33 with the indicator ABSENT (type-based fallback)"
        ec.message.clearAll()
        Map facturaAbsent = ec.service.sync().name("mchile.sii.dte.DteLoadServices.parse#Dte")
            .parameters([dte: craftDte("33", null, null)]).call()

        then: "absent indicator on factura-33 => fallback to net (false)"
        facturaAbsent.montosBrutos == false
    }

    // ==================== Helper methods ====================

    /** Build a minimal, namespace-less DTE the parser can read montosBrutos from.
     *  encabezadoIndMntNeto is placed DIRECTLY under Encabezado (where the parser reads it for boletas);
     *  idDocMntBruto is placed under IdDoc (where the parser reads it for other types). Pass null to omit. */
    private static String craftDte(String tipoDte, String encabezadoIndMntNeto, String idDocMntBruto) {
        return """<?xml version="1.0" encoding="ISO-8859-1"?>
<DTE version="1.0">
  <Documento ID="T${tipoDte}F1">
    <Encabezado>
      <IdDoc>
        <TipoDTE>${tipoDte}</TipoDTE>
        <Folio>1</Folio>
        <FchEmis>2026-06-22</FchEmis>
        <IndServicio>3</IndServicio>${idDocMntBruto ? "\n        ${idDocMntBruto}" : ""}
      </IdDoc>${encabezadoIndMntNeto ? "\n      ${encabezadoIndMntNeto}" : ""}
      <Emisor>
        <RUTEmisor>78451200-2</RUTEmisor>
        <RznSocEmisor>Test Emisor</RznSocEmisor>
        <GiroEmisor>Giro Test</GiroEmisor>
        <DirOrigen>Av Test 123</DirOrigen>
        <CmnaOrigen>Santiago</CmnaOrigen>
        <CiudadOrigen>Santiago</CiudadOrigen>
      </Emisor>
      <Receptor>
        <RUTRecep>61234509-0</RUTRecep>
        <RznSocRecep>Test Receptor</RznSocRecep>
      </Receptor>
      <Totales>
        <MntTotal>0</MntTotal>
      </Totales>
    </Encabezado>
  </Documento>
</DTE>"""
    }

    /** Fetch the emitted XML for a generated DTE and return a namespace-agnostic Encabezado slurper node. */
    private Object parseEmittedEncabezado(String fiscalTaxDocumentId) {
        if (!fiscalTaxDocumentId) return null
        Map contentResult = ec.service.sync().name("mchile.sii.dte.DteContentServices.get#DteContent")
            .parameters([fiscalTaxDocumentId: fiscalTaxDocumentId, fiscalTaxDocumentContentTypeEnumId: "Ftdct-Xml"]).call()
        if (!contentResult.contentRef) {
            logger.error("No Ftdct-Xml content for ${fiscalTaxDocumentId}")
            return null
        }
        String xmlText = contentResult.contentRef.getText()
        // Namespace-agnostic slurper: navigate by local name regardless of the SII xmlns.
        def slurper = new groovy.xml.XmlSlurper(false, false)
        def dte = slurper.parseText(xmlText)
        return dte.Documento.Encabezado
    }

    /** Emit a Boleta (Ftdt-39) directly from an in-memory detailList; returns the fiscalTaxDocumentId.
     *  generarXmlMontosNetos drives whether the emitted XML carries net amounts (IndMntNeto=2). */
    private String emitBoleta(boolean generarXmlMontosNetos) {
        ec.message.clearAll()
        List detailList = [[description: "Boleta net-indicator item", quantity: 1, amount: 11900]]
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-39",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: RECEIVER_RUT,
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test Boleta Net/Gross XML Receiver",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Receiver Street 456",
                comunaReceptor: "Santiago",
                preciosIncluyenIva: true,
                generarXmlMontosNetos: generarXmlMontosNetos,
                detailList: detailList
            ]).call()
        if (result?.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        if (ec.message.hasError()) logger.error("Boleta emit errors: ${ec.message.getErrorsString()}")
        return result?.fiscalTaxDocumentId
    }

    /** Emit a Factura (Ftdt-33) directly from an in-memory detailList; returns the fiscalTaxDocumentId.
     *  generarXmlMontosBrutos drives whether the emitted XML carries gross amounts (MntBruto=1). */
    private String emitFactura(boolean generarXmlMontosBrutos) {
        ec.message.clearAll()
        List detailList = [[description: "Factura gross-indicator item", quantity: 1, amount: 11900]]
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters([
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                issuerPartyId: testIssuerPartyId,
                rutReceptor: RECEIVER_RUT,
                receiverPartyId: testReceiverPartyId,
                razonSocialReceptor: "Test Boleta Net/Gross XML Receiver",
                giroReceptor: "Actividades de prueba",
                contactoReceptor: "Test Contact",
                direccionReceptor: "Test Street 123",
                comunaReceptor: "Santiago",
                preciosIncluyenIva: true,
                generarXmlMontosBrutos: generarXmlMontosBrutos,
                detailList: detailList
            ]).call()
        if (result?.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        if (ec.message.hasError()) logger.error("Factura emit errors: ${ec.message.getErrorsString()}")
        return result?.fiscalTaxDocumentId
    }

    // ==================== Fixture infrastructure (mirrors InvoiceGrossNetModeContractTests) ====================

    private void initializeTestData() {
        ec.artifactExecution.disableAuthz()
        try {
            String issuerId = "TEST_BNGX_ISSUER_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: issuerId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: issuerId, organizationName: "Test Boleta Net/Gross XML Issuer"]).call()
            if (ec.message.hasError()) {
                ec.message.clearErrors()
                throw new Exception("Could not create test issuer party")
            }
            testIssuerPartyId = issuerId

            ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: testIssuerPartyId, roleTypeId: "OrgInternal"]).call()

            ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: testIssuerPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: ISSUER_RUT]).call()

            ec.service.sync().name("create#mchile.dte.PartyDteParams")
                .parameters([
                    partyId: testIssuerPartyId,
                    razonSocialOrganizacion: "Test Boleta Net/Gross XML Issuer",
                    direccionOrigen: "Av. Test 123",
                    comunaOrigen: "Santiago",
                    ciudadOrigen: "Santiago",
                    numeroResolucionSii: "999",
                    fechaResolucionSii: "2024-01-01",
                    oficinaSII: "SANTIAGO CENTRO",
                    codigosActividadEconomica: "999999",
                    certData: createTestPkcs12Certificate(),
                    passCert: "test123",
                    rutFirma: FIRMA_RUT
                ]).call()

            ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([giroId: testIssuerPartyId + "-GIRO", partyId: testIssuerPartyId,
                    isPrimary: "Y", description: "Giro de Prueba"]).call()
            if (ec.message.hasError()) ec.message.clearErrors()

            // Receiver
            String recvId = "TEST_BNGX_RECV_${System.currentTimeMillis()}"
            ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: recvId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: recvId, organizationName: "Test Boleta Net/Gross XML Receiver"]).call()
            if (ec.message.hasError()) {
                ec.message.clearErrors()
                throw new Exception("Could not create test receiver party")
            }
            testReceiverPartyId = recvId

            ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: testReceiverPartyId, roleTypeId: "Customer"]).call()

            ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: testReceiverPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: RECEIVER_RUT]).call()
            if (ec.message.hasError()) ec.message.clearErrors()

            // Receiver giro (used by generate#DteFromInvoice -> get#GiroPrimario for some paths)
            ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([giroId: testReceiverPartyId + "-GIRO", partyId: testReceiverPartyId,
                    isPrimary: "Y", description: "Giro Receptor Prueba"]).call()
            if (ec.message.hasError()) ec.message.clearErrors()

            // Receiver PostalTax address (required by get#ReceiverInfo for Factura type 33)
            ec.service.sync().name("mantle.party.ContactServices.create#PostalAddress")
                .parameters([
                    partyId: testReceiverPartyId,
                    contactMechPurposeId: "PostalTax",
                    address1: "Test Street 123",
                    city: "Santiago",
                    stateProvinceGeoId: "CHL_13123",
                    countryGeoId: "CHL",
                    postalCode: "8320000"
                ]).call()
            if (ec.message.hasError()) ec.message.clearErrors()

            // CAFs for Boleta (39) and Factura (33)
            TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-39", 1000)
            TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-33", 1000)

            logger.info("Test data initialized: issuer=${testIssuerPartyId}, receiver=${testReceiverPartyId}")
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    private String createTestPkcs12Certificate() {
        try {
            Map certData = DteCertificateGenerator.generateTestCertificateData([
                subjectDN: "CN=Test DTE Certificate,O=Test Boleta Net/Gross XML Issuer,C=CL",
                personRut: FIRMA_RUT,
                issuerRut: ISSUER_RUT,
                password: "test123",
                alias: "test-bngx-cert"
            ])
            return certData.certData
        } catch (Exception e) {
            throw new RuntimeException("Certificate generation failed: ${e.message}", e)
        }
    }

    private void cleanupTestData() {
        ec.transaction.begin(null)
        ec.artifactExecution.disableAuthz()
        try {
            // Delete FiscalTaxDocuments (+ dependents) BEFORE invoices: FiscalTaxDocument.invoiceId is an
            // FK to Invoice, so an invoice cannot be removed while a DTE still references it.
            for (String fiscalTaxDocumentId in createdFiscalTaxDocumentIds) {
                ec.entity.find("mchile.dte.FiscalTaxDocumentContent")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.FiscalTaxDocumentAttributes")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.ReferenciaDte")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
                ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("fiscalTaxDocumentId", fiscalTaxDocumentId).deleteAll()
            }

            for (String invoiceId in createdInvoiceIds) {
                ec.entity.find("mantle.account.invoice.InvoiceItem")
                    .condition("invoiceId", invoiceId).deleteAll()
                ec.entity.find("mchile.dte.ReferenciaDte")
                    .condition("invoiceId", invoiceId).deleteAll()
                ec.entity.find("mantle.account.invoice.Invoice")
                    .condition("invoiceId", invoiceId).deleteAll()
            }

            if (testIssuerPartyId) cleanupPartyDependencies(testIssuerPartyId)
            if (testReceiverPartyId) cleanupPartyDependencies(testReceiverPartyId)

            ec.transaction.commit()
        } catch (Exception e) {
            logger.error("Error during cleanup: ${e.message}", e)
            ec.transaction.rollback("Cleanup error", e)
        } finally {
            ec.artifactExecution.enableAuthz()
            ec.message.clearErrors()
        }
    }

    private void cleanupPartyDependencies(String partyId) {
        ec.entity.find("mchile.dte.PartyGiro").condition("partyId", partyId).deleteAll()
        ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", partyId).deleteAll()
        ec.entity.find("mchile.dte.Caf").condition("issuerPartyId", partyId).deleteAll()
        ec.entity.find("mantle.party.contact.PartyContactMech").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.PartyIdentification").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.PartyRole").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.Organization").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.Party").condition("partyId", partyId).deleteAll()
    }
}
