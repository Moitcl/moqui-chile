package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.math.RoundingMode
import java.sql.Timestamp

import DTE.TestCafHelper
import mchile.test.DteCertificateGenerator

/* Data-contract test for `invoice-gross-net-mode`.

   Invariant: Invoice.montosBrutos (a Moqui text-indicator, value 'Y' or 'N') is the SINGLE SOURCE OF
   TRUTH for whether a DTE's amounts are expressed in gross (montos brutos / IVA-included) or net
   (IVA-excluded) mode. It is persisted by generate#DteFromInvoice (Boletas Ftdt-39/Ftdt-41 = gross 'Y';
   Facturas Ftdt-33 = net 'N'). Notas de Crédito / Débito (Ftdt-61 / Ftdt-56) DO NOT re-derive the mode
   from their own DTE type — they INHERIT the persisted mode of the invoice referenced via ReferenciaDte.

   A new canonical read finder exists:
     mchile.sii.dte.DteGenerationServices.get#InvoiceGrossNetMode
       in:  invoiceId (required), fallbackFiscalTaxDocumentTypeEnumId (optional)
       out: montosBrutos ('Y'/'N'), useGrossMode (Boolean)
   It reads the persisted flag; only for a legacy null flag does it fall back to type-based inference
   (Ftdt-39 / Ftdt-41 = gross). No caller may re-derive mode from DTE type when montosBrutos is set.

   Two consequences of the contract are enforced here:

   1. ncNdInheritsReferencedMode -> the inheritance invariant. An NC (Ftdt-61) referencing a Boleta
      (gross) ends up gross ('Y'); an NC referencing a Factura (net) ends up net ('N') — i.e. the NC
      follows the REFERENCED invoice's persisted mode, not its own type. The canonical read agrees with
      the persisted flag in both directions (useGrossMode true/'Y', false/'N').

   2. grossModeSkipsTaxRecalc -> gross mode preserves the original IVA. When a Boleta (gross) is
      generated, calculate#SalesTaxForInvoice is NOT re-run during generation, so the pre-existing tax
      InvoiceItem(s) (itemTypeEnumId 'ItemVatTax'/'ItemSalesTax', as written by
      mchile.TaxServices.calculate#SalesTaxForInvoice) are neither duplicated nor recomputed: the tax
      line count and the summed tax amount are unchanged across generation. The canonical read confirms
      useGrossMode == true for the generated Boleta.

   Fixture pattern (proven): mirrors DTE/DteNetBrutoEquivalenceTests' tests 012-015 — setupSpec creates
   issuer + receiver parties (Party, Organization, PartyRole, PartyIdentification RUT, PartyDteParams w/
   synthetic test cert, PartyGiro, receiver PostalTax address) and CAFs for Ftdt-39/Ftdt-33/Ftdt-61 via
   TestCafHelper.ensureTestCaf. Helper methods build invoices + items, call
   mchile.TaxServices.calculate#SalesTaxForInvoice and generate#DteFromInvoice, and create ReferenciaDte.

   UNIQUE party/RUT ids are used for THIS class (valid mod-11 DVs; distinct from
   DteNetBrutoEquivalenceTests' 55555555-5 / 88888888-8) to avoid cross-class FK-leftover collisions:
     issuer RUT  77667788-4 (mod-11 DV 4)
     receiver RUT 76543210-3 (mod-11 DV 3)
     firmante RUT 99887766-0 (mod-11 DV 0; raw remainder 11 -> DV 0)

   Login "john.doe"/"moqui" (shared moit-test user); disableAuthz() + clearAll() in setup();
   transaction/cleanup discipline copied verbatim from DteNetBrutoEquivalenceTests (per-test
   begin/commit; party + document teardown in cleanupSpec under its own transaction). */

class InvoiceGrossNetModeContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(InvoiceGrossNetModeContractTests.class)
    @Shared ExecutionContext ec
    @Shared long startTime = System.currentTimeMillis()

    @Shared String testIssuerPartyId
    @Shared String testReceiverPartyId
    @Shared List<String> createdFiscalTaxDocumentIds = []
    @Shared List<String> createdInvoiceIds = []

    // Unique RUTs for this class (valid mod-11 DVs); deliberately distinct from DteNetBrutoEquivalenceTests
    static final String ISSUER_RUT = "77667788-4"
    static final String RECEIVER_RUT = "76543210-3"
    static final String FIRMA_RUT = "99887766-0"

    // Tax InvoiceItem discriminator: calculate#SalesTaxForInvoice writes 'ItemVatTax'; the generation
    // path also recognises 'ItemSalesTax'. We match both so the preservation check is robust.
    static final List<String> TAX_ITEM_TYPES = ["ItemVatTax", "ItemSalesTax"]

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.user.setEffectiveTime(new Timestamp(startTime))

        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 97000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 97000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.account.invoice.Invoice", 97000, 10)

        initializeTestData()
    }

    def cleanupSpec() {
        cleanupTestData()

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

    def "ncNdInheritsReferencedMode"() {
        // Core inheritance invariant: an NC follows the REFERENCED invoice's persisted mode (resolved
        // via the canonical read get#InvoiceGrossNetMode), not its own DTE type.
        //
        // We generate exactly ONE end-to-end NC (Boleta -> NC) to prove real inheritance through
        // generation. The NET direction is asserted via the canonical read on a generated Factura —
        // that read is EXACTLY what generate#DteFromInvoice now consumes for NC inheritance — plus the
        // legacy null fallback. We deliberately do NOT generate a second third-party NC in the same
        // transaction: two third-party NCs accumulate modifications against the issuer's DTEs and trip
        // DteModificationRegistrationServices' "monto modificado inferior a 0" guard, which is
        // unrelated to this contract (DteNetBrutoEquivalenceTests isolates 014/015 in separate methods
        // to avoid it).

        when: "Generate a Boleta (Ftdt-39, gross) and an NC (Ftdt-61) referencing it end-to-end"
        String boletaFolio = generateDte(createSalesInvoice("Boleta original", 1, 10000), "Ftdt-39")
        EntityValue boletaInvoice = lastReloadedInvoice
        String ncFromBoletaId = createCreditMemo("NC anula Boleta", 1, 10000, "Ftdt-39", boletaFolio)
        generateNc(ncFromBoletaId)
        EntityValue ncFromBoleta = ec.entity.find("mantle.account.invoice.Invoice")
            .condition("invoiceId", ncFromBoletaId).one()
        Map ncFromBoletaRead = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.get#InvoiceGrossNetMode")
            .parameters([invoiceId: ncFromBoletaId]).call()

        then: "Boleta persisted gross, and the NC INHERITED gross (Y) from the referenced Boleta"
        !ec.message.hasError()
        boletaInvoice?.montosBrutos == 'Y'
        ncFromBoleta?.montosBrutos == 'Y'

        and: "The canonical read agrees with the persisted flag (gross)"
        ncFromBoletaRead.useGrossMode == true
        ncFromBoletaRead.montosBrutos == 'Y'

        when: "Generate a Factura (Ftdt-33, net); the canonical read is what NC inheritance consumes"
        ec.message.clearAll()
        String facturaInvoiceId = createSalesInvoice("Factura original", 1, 10000)
        generateDte(facturaInvoiceId, "Ftdt-33")
        EntityValue facturaInvoice = lastReloadedInvoice
        Map facturaRead = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.get#InvoiceGrossNetMode")
            .parameters([invoiceId: facturaInvoiceId]).call()

        then: "Factura persisted net, and the canonical read an NC would inherit returns net (N)"
        !ec.message.hasError()
        facturaInvoice?.montosBrutos == 'N'
        facturaRead.useGrossMode == false
        facturaRead.montosBrutos == 'N'

        when: "Legacy fallback: a null-montosBrutos invoice resolves mode by referenced DTE type"
        ec.message.clearAll()
        String legacyInvoiceId = createSalesInvoiceWithoutTax("Legacy null-mode invoice", 1, 10000)
        Map legacyAsBoleta = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.get#InvoiceGrossNetMode")
            .parameters([invoiceId: legacyInvoiceId, fallbackFiscalTaxDocumentTypeEnumId: "Ftdt-39"]).call()
        Map legacyAsFactura = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.get#InvoiceGrossNetMode")
            .parameters([invoiceId: legacyInvoiceId, fallbackFiscalTaxDocumentTypeEnumId: "Ftdt-33"]).call()

        then: "A null flag falls back to type: Boleta type => gross (Y), Factura type => net (N)"
        !ec.message.hasError()
        legacyAsBoleta.useGrossMode == true
        legacyAsBoleta.montosBrutos == 'Y'
        legacyAsFactura.useGrossMode == false
        legacyAsFactura.montosBrutos == 'N'
    }

    def "grossModeSkipsTaxRecalc"() {
        // Gross mode preserves the original IVA: generation must NOT re-run calculate#SalesTaxForInvoice,
        // so the pre-established tax InvoiceItem(s) are neither duplicated nor recomputed.

        when: "Create a Boleta invoice + item and establish IVA via calculate#SalesTaxForInvoice"
        String boletaInvoiceId = createSalesInvoiceWithoutTax("Boleta tax-preservation item", 2, 5950)
        ec.service.sync().name("mchile.TaxServices.calculate#SalesTaxForInvoice")
            .parameters([invoiceId: boletaInvoiceId]).call()

        then: "Tax established without error"
        !ec.message.hasError()

        when: "Record the pre-generation tax state (count of tax lines and summed tax amount)"
        int preTaxCount = countTaxItems(boletaInvoiceId)
        BigDecimal preTaxAmount = sumTaxItems(boletaInvoiceId)
        logger.info("Pre-generation tax state: count=${preTaxCount}, amount=${preTaxAmount}")

        then: "There is at least one tax line and a positive tax amount to discriminate against"
        preTaxCount > 0
        preTaxAmount > BigDecimal.ZERO

        when: "Generate the Boleta as Ftdt-39 (gross mode)"
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice")
            .parameters([invoiceId: boletaInvoiceId, fiscalTaxDocumentTypeEnumId: "Ftdt-39", sendToSii: false]).call()
        if (result?.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        if (ec.message.hasError()) logger.error("Boleta generation errors: ${ec.message.getErrorsString()}")

        EntityValue boletaInvoice = ec.entity.find("mantle.account.invoice.Invoice")
            .condition("invoiceId", boletaInvoiceId).one()
        int postTaxCount = countTaxItems(boletaInvoiceId)
        BigDecimal postTaxAmount = sumTaxItems(boletaInvoiceId)
        logger.info("Post-generation tax state: count=${postTaxCount}, amount=${postTaxAmount}")

        Map grossRead = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.get#InvoiceGrossNetMode")
            .parameters([invoiceId: boletaInvoiceId]).call()

        then: "Boleta generated as gross mode"
        !ec.message.hasError()
        result.fiscalTaxDocumentId
        boletaInvoice?.montosBrutos == 'Y'

        and: "Tax was PRESERVED, not recalculated (discriminating check): no new tax line, same amount"
        assert postTaxCount == preTaxCount : """
Tax InvoiceItem count changed during gross-mode generation (calculate#SalesTaxForInvoice was re-run):
  pre:  ${preTaxCount}
  post: ${postTaxCount}
""".trim()
        assert postTaxAmount == preTaxAmount : """
Tax InvoiceItem amount changed during gross-mode generation (IVA was recomputed instead of preserved):
  pre:  ${preTaxAmount}
  post: ${postTaxAmount}
""".trim()

        and: "The canonical read confirms gross mode for the generated Boleta"
        grossRead.useGrossMode == true
        grossRead.montosBrutos == 'Y'
    }

    // ==================== Helper methods ====================

    @Shared EntityValue lastReloadedInvoice

    /** Create a sales invoice with one item and IVA established (the generate#DteFromInvoice prereq). */
    private String createSalesInvoice(String itemDescription, BigDecimal quantity, BigDecimal amount) {
        String invoiceId = createSalesInvoiceWithoutTax(itemDescription, quantity, amount)
        ec.service.sync().name("mchile.TaxServices.calculate#SalesTaxForInvoice")
            .parameters([invoiceId: invoiceId]).call()
        return invoiceId
    }

    /** Create a sales invoice with one item but WITHOUT calling tax calc (caller controls tax timing). */
    private String createSalesInvoiceWithoutTax(String itemDescription, BigDecimal quantity, BigDecimal amount) {
        Map invResult = ec.service.sync().name("mantle.account.InvoiceServices.create#Invoice")
            .parameters([
                fromPartyId: testIssuerPartyId,
                toPartyId: testReceiverPartyId,
                invoiceTypeEnumId: "InvoiceSales",
                statusId: "InvoiceInProcess",
                currencyUomId: "CLP",
                invoiceDate: ec.user.nowTimestamp
            ]).call()
        String invoiceId = invResult.invoiceId
        if (invoiceId) createdInvoiceIds.add(invoiceId)

        ec.service.sync().name("create#mantle.account.invoice.InvoiceItem")
            .parameters([invoiceId: invoiceId, itemTypeEnumId: "ItemSales",
                description: itemDescription, quantity: quantity, amount: amount]).call()
        return invoiceId
    }

    /** Generate a DTE from a sales invoice; returns the DTE folio. Stores reloaded invoice for assertions. */
    private String generateDte(String invoiceId, String fiscalTaxDocumentTypeEnumId) {
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice")
            .parameters([invoiceId: invoiceId, fiscalTaxDocumentTypeEnumId: fiscalTaxDocumentTypeEnumId,
                sendToSii: false]).call()
        if (result?.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(result.fiscalTaxDocumentId)
        if (ec.message.hasError()) logger.error("DTE generation errors: ${ec.message.getErrorsString()}")

        EntityValue ftd = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", result.fiscalTaxDocumentId).one()
        lastReloadedInvoice = ec.entity.find("mantle.account.invoice.Invoice")
            .condition("invoiceId", invoiceId).one()
        return ftd?.fiscalTaxDocumentNumber?.toString()
    }

    /** Create a CreditMemo invoice referencing an existing DTE via ReferenciaDte; returns the NC invoiceId. */
    private String createCreditMemo(String itemDescription, BigDecimal quantity, BigDecimal amount,
                                    String referencedFiscalTaxDocumentTypeEnumId, String referencedFolio) {
        ec.message.clearAll()
        Map ncInvResult = ec.service.sync().name("mantle.account.InvoiceServices.create#Invoice")
            .parameters([
                fromPartyId: testReceiverPartyId,
                toPartyId: testIssuerPartyId,
                invoiceTypeEnumId: "InvoiceCreditMemo",
                statusId: "InvoiceIncoming",
                currencyUomId: "CLP",
                invoiceDate: ec.user.nowTimestamp
            ]).call()
        String ncInvoiceId = ncInvResult.invoiceId
        if (ncInvoiceId) createdInvoiceIds.add(ncInvoiceId)

        ec.service.sync().name("create#mantle.account.invoice.InvoiceItem")
            .parameters([invoiceId: ncInvoiceId, itemTypeEnumId: "ItemSales",
                description: itemDescription, quantity: quantity, amount: amount]).call()

        ec.service.sync().name("create#mchile.dte.ReferenciaDte")
            .parameters([
                invoiceId: ncInvoiceId,
                referenciaTypeEnumId: "RefDteTypeInvoice",
                fiscalTaxDocumentTypeEnumId: referencedFiscalTaxDocumentTypeEnumId,
                folio: referencedFolio,
                razonReferencia: "Anula documento",
                fecha: ec.user.nowTimestamp,
                codigoReferenciaEnumId: "MCHRefDteCodeAnula"
            ]).call()
        return ncInvoiceId
    }

    /** Generate the NC (Ftdt-61) from a CreditMemo invoice. */
    private void generateNc(String ncInvoiceId) {
        ec.message.clearAll()
        Map ncResult = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#DteFromInvoice")
            .parameters([invoiceId: ncInvoiceId, fiscalTaxDocumentTypeEnumId: "Ftdt-61", sendToSii: false]).call()
        if (ncResult?.fiscalTaxDocumentId) createdFiscalTaxDocumentIds.add(ncResult.fiscalTaxDocumentId)
        if (ec.message.hasError()) logger.error("NC generation errors: ${ec.message.getErrorsString()}")
    }

    private int countTaxItems(String invoiceId) {
        return ec.entity.find("mantle.account.invoice.InvoiceItem")
            .condition("invoiceId", invoiceId)
            .condition("itemTypeEnumId", "in", TAX_ITEM_TYPES)
            .count() as int
    }

    private BigDecimal sumTaxItems(String invoiceId) {
        BigDecimal total = BigDecimal.ZERO
        ec.entity.find("mantle.account.invoice.InvoiceItem")
            .condition("invoiceId", invoiceId)
            .condition("itemTypeEnumId", "in", TAX_ITEM_TYPES)
            .list().each { EntityValue it ->
                BigDecimal amt = it.amount as BigDecimal
                BigDecimal qty = (it.quantity != null ? it.quantity as BigDecimal : BigDecimal.ONE)
                if (amt != null) total = total + (amt * qty)
            }
        return total
    }

    // ==================== Fixture infrastructure (mirrors DteNetBrutoEquivalenceTests) ====================

    private void initializeTestData() {
        ec.artifactExecution.disableAuthz()
        try {
            String issuerId = "TEST_GROSSNET_ISSUER_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: issuerId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: issuerId, organizationName: "Test Gross/Net Mode Organization"]).call()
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
                    razonSocialOrganizacion: "Test Gross/Net Mode Organization",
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
                    isPrimary: "Primario", description: "Giro de Prueba"]).call()
            if (ec.message.hasError()) ec.message.clearErrors()

            // Receiver
            String recvId = "TEST_GROSSNET_RECV_${System.currentTimeMillis()}"
            ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: recvId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: recvId, organizationName: "Test Gross/Net Receiver Organization"]).call()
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

            // Receiver giro (required for NC generation via generate#DteFromInvoice -> get#GiroPrimario)
            ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([giroId: testReceiverPartyId + "-GIRO", partyId: testReceiverPartyId,
                    isPrimary: "Primario", description: "Giro Receptor Prueba"]).call()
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

            // CAFs for Boleta (39), Factura (33), Nota de Credito (61)
            TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-39", 1000)
            TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-33", 1000)
            TestCafHelper.ensureTestCaf(ec, testIssuerPartyId, "Ftdt-61", 1000)

            logger.info("Test data initialized: issuer=${testIssuerPartyId}, receiver=${testReceiverPartyId}")
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    private String createTestPkcs12Certificate() {
        try {
            Map certData = DteCertificateGenerator.generateTestCertificateData([
                subjectDN: "CN=Test DTE Certificate,O=Test Gross/Net Organization,C=CL",
                personRut: FIRMA_RUT,
                issuerRut: ISSUER_RUT,
                password: "test123",
                alias: "test-grossnet-cert"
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
            // Delete FiscalTaxDocuments (+ dependents) BEFORE invoices: FiscalTaxDocument.invoiceId is
            // an FK to Invoice, so an invoice cannot be removed while a DTE still references it.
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
