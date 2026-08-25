package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

/* Data-contract test for `dte-payment-terms-resolution`.
   See runtime/component/MoquiChile/.agent-os/contracts/dte-payment-terms-resolution.yml

   Contract: the four SII IdDoc payment axes of a domestic factura DTE — MedioPago,
   FmaPago (persisted as FiscalTaxDocument.formaPagoEnumId), the TermPago triple and FchVenc —
   are computed by ONE canonical resolver with a fixed precedence per axis:

     mchile.sii.dte.DtePaymentTermsServices.resolve#DtePaymentTerms
       in : invoiceId (req), fiscalTaxDocumentTypeEnumId (req), issuerPartyId, receiverPartyId,
            medioPagoOverride, formaPagoEnumIdOverride, terminoPagoGlosaOverride,
            terminoPagoDiasOverride (Integer), terminoPagoCodigoOverride, fechaVencimientoOverride (Date)
       out: medioPago, formaPagoEnumId, formaPago (enumCode string), terminoPagoGlosa,
            terminoPagoDias (Integer), terminoPagoCodigo, fechaVencimiento (Date), resolutionSource (Map)

   precedence (formaPagoEnumId): per-document override > actual payment data
     (invoiceTotal==0 -> Ftdfp-Gratuita; unpaidTotal==0 AND a real PaymentApplication.appliedDate
      exists -> Ftdfp-Contado) > guarded generic default (SettlementTerm.formaPagoEnumId, else
      issuer PartyDteParams.defaultFormaPagoEnumId) > Ftdfp-Credito fallback.
   precedence (medioPago): override > applied-payment instrument (get#PaymentMethodInfo, only when a
     PaymentApplication exists) > PartyDteParams.defaultMedioPago > 'PE'.
   GUARD (load-bearing): the generic-default tier must NEVER yield Ftdfp-Contado — a 0-day /
     "contado" SettlementTerm on an UNPAID invoice resolves to Ftdfp-Credito. Contado is permitted
     ONLY from the per-document override or the actual-payment tier (already-paid asserts the DTE is
     non-cedible; a generic term must not auto-promote to it).
   BYPASS: export types (Ftdt-110/111/112) leave formaPago/formaPagoEnumId null (they use FmaPagExp).

   Covers the contract invariants (method names MUST match the YAML for the validateContracts gate):
   - formapago-precedence                 -> formaPagoFollowsPrecedence
   - zero-day-never-contado               -> zeroDayTermNeverContado
   - mediopago-precedence-and-pe-fallback -> medioPagoFollowsPrecedence
   - persist-emit-parity                  -> persistedEqualsEmitted
   - type-bypass                          -> exportTypesBypassFmaPago

   This class MUTATES (it creates invoices, settlement terms, payments and payment applications),
   so it uses a PER-TEST transaction: setup() begins, cleanup() rolls back (rollback takes
   String, Throwable — no zero-arg overload). Shared issuer + receiver parties (with/without
   PartyDteParams defaults) plus the reusable "contado" SettlementTerm are created ONCE in
   setupSpec under their own committed transaction and torn down in cleanupSpec, mirroring
   InvoiceStatusDteLifecycleContractTests' fixture.

   UNIQUE party/RUT ids for THIS class (valid mod-11 DVs; distinct from sibling contract classes)
   to avoid cross-class FK-leftover collisions:
     issuer RUT   77111222-6  (mod-11 DV 6 — weighted sum 71, 71 % 11 = 5, 11-5 = 6)
     receiver RUT 61555666-1  (mod-11 DV 1 — weighted sum 164, 164 % 11 = 10, 11-10 = 1)

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Login "john.doe"/"moqui" (shared moit-test user); disableAuthz() + clearAll() in setup(). */

class DtePaymentTermsResolutionContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DtePaymentTermsResolutionContractTests.class)
    @Shared ExecutionContext ec
    @Shared long startTime = System.currentTimeMillis()

    @Shared String testIssuerPartyId          // has PartyDteParams defaults (defaultMedioPago/defaultFormaPagoEnumId)
    @Shared String testIssuerNoDefaultPartyId  // has PartyDteParams but NO payment defaults
    @Shared String testReceiverPartyId
    @Shared String contadoTermId               // SettlementTerm with formaPagoEnumId='Ftdfp-Contado', 0-day
    @Shared String net30TermId                 // SettlementTerm with formaPagoEnumId=null, 30-day

    static final String ISSUER_RUT = "77111222-6"
    static final String RECEIVER_RUT = "61555666-1"

    static final String RESOLVE = "mchile.sii.dte.DtePaymentTermsServices.resolve#DtePaymentTerms"

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.user.setEffectiveTime(new Timestamp(startTime))
        ec.artifactExecution.disableAuthz()

        // Base 95500 is unique to this class (sibling contract classes use 96000/97000/98000).
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 95500, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.account.invoice.Invoice", 95500, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.account.payment.Payment", 95500, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.account.payment.PaymentApplication", 95500, 10)

        initializeTestData()
    }

    def cleanupSpec() {
        cleanupTestData()

        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")
        ec.entity.tempResetSequencedIdPrimary("mantle.account.invoice.Invoice")
        ec.entity.tempResetSequencedIdPrimary("mantle.account.payment.Payment")
        ec.entity.tempResetSequencedIdPrimary("mantle.account.payment.PaymentApplication")

        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        // setupSpec's fixture helpers re-enable authz on exit (enableAuthz() is not a counted stack),
        // so re-disable here to keep every test method running with authz off.
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("test cleanup", null)
    }

    // ==================== Contract invariants ====================

    def "formaPagoFollowsPrecedence"() {
        // Tier 1 override wins outright; Tier 2 actual-payment (gratuita on zero total, contado on a
        // real applied payment); Tier 3 guarded generic default; Tier 4 Ftdfp-Credito fallback.

        given: "a plain unpaid invoice (invoiceTotal>0, unpaidTotal>0), no settlement term, issuer without defaults"
        String plainInv = createInvoice(testIssuerNoDefaultPartyId, 1000.00, 1000.00, null)

        when: "Tier 1: a per-document formaPago override is supplied"
        Map r1 = resolve([invoiceId: plainInv, fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                          issuerPartyId: testIssuerNoDefaultPartyId, formaPagoEnumIdOverride: "Ftdfp-Contado"])

        then: "the override wins and formaPago is its enumCode"
        r1.formaPagoEnumId == "Ftdfp-Contado"
        r1.formaPago == "1"
        r1.resolutionSource.formaPagoEnumId == "override"

        when: "Tier 2a: a zero-total invoice (invoiceTotal==0)"
        String freeInv = createInvoice(testIssuerNoDefaultPartyId, 0.00, 0.00, null)
        Map r2 = resolve([invoiceId: freeInv, fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                          issuerPartyId: testIssuerNoDefaultPartyId])

        then: "actual-payment data yields Ftdfp-Gratuita"
        r2.formaPagoEnumId == "Ftdfp-Gratuita"
        r2.formaPago == "3"
        r2.resolutionSource.formaPagoEnumId == "payment-data-gratuita"

        when: "Tier 2b: an invoice fully paid via a real PaymentApplication.appliedDate (unpaidTotal==0)"
        String paidInv = createInvoice(testIssuerNoDefaultPartyId, 1000.00, 0.00, null)
        applyPayment(paidInv, "PiBillingAccount")
        Map r3 = resolve([invoiceId: paidInv, fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                          issuerPartyId: testIssuerNoDefaultPartyId])

        then: "actual-payment data yields Ftdfp-Contado"
        r3.formaPagoEnumId == "Ftdfp-Contado"
        r3.formaPago == "1"
        r3.resolutionSource.formaPagoEnumId == "payment-data-contado"

        when: "Tier 3: an unpaid invoice whose SettlementTerm carries a (non-contado) default forma de pago"
        String net30Inv = createInvoice(testIssuerNoDefaultPartyId, 1000.00, 1000.00, net30TermId)
        Map r4 = resolve([invoiceId: net30Inv, fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                          issuerPartyId: testIssuerNoDefaultPartyId])

        then: "the generic settlement-term default is used"
        r4.formaPagoEnumId == "Ftdfp-Credito"
        r4.resolutionSource.formaPagoEnumId == "default-settlement-term"

        when: "Tier 4: an unpaid invoice, no term, issuer without defaults"
        Map r5 = resolve([invoiceId: plainInv, fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                          issuerPartyId: testIssuerNoDefaultPartyId])

        then: "the Ftdfp-Credito fallback is used"
        r5.formaPagoEnumId == "Ftdfp-Credito"
        r5.formaPago == "2"
        r5.resolutionSource.formaPagoEnumId == "fallback-credito"

        and: "no errors on any tier"
        !ec.message.hasError()
    }

    def "zeroDayTermNeverContado"() {
        // LOAD-BEARING GUARD: a SettlementTerm defaulting to Ftdfp-Contado (a 0-day / "contado" term)
        // on an UNPAID invoice must NOT auto-promote to Contado — it yields Ftdfp-Credito. Contado is
        // permitted only from the per-document override or a real applied payment.

        given: "an unpaid invoice whose settlement term defaults to Ftdfp-Contado (0-day term)"
        String inv = createInvoice(testIssuerNoDefaultPartyId, 1000.00, 1000.00, contadoTermId)

        when: "the resolver runs with no override and no applied payment"
        Map r = resolve([invoiceId: inv, fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                         issuerPartyId: testIssuerNoDefaultPartyId])

        then: "the guard downgrades the generic Contado default to Ftdfp-Credito"
        !ec.message.hasError()
        r.formaPagoEnumId == "Ftdfp-Credito"
        r.formaPago == "2"
        r.resolutionSource.formaPagoEnumId == "default-contado-guarded-to-credito"
        r.formaPagoEnumId != "Ftdfp-Contado"

        when: "same term, but now with a per-document Contado override (the sanctioned path)"
        Map rOverride = resolve([invoiceId: inv, fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                                 issuerPartyId: testIssuerNoDefaultPartyId, formaPagoEnumIdOverride: "Ftdfp-Contado"])

        then: "Contado IS allowed from the override (guard only blocks the generic-default tier)"
        rOverride.formaPagoEnumId == "Ftdfp-Contado"
        rOverride.resolutionSource.formaPagoEnumId == "override"

        when: "same term, but now with a real applied payment (the other sanctioned path)"
        String paidInv = createInvoice(testIssuerNoDefaultPartyId, 1000.00, 0.00, contadoTermId)
        applyPayment(paidInv, "PiBillingAccount")
        Map rPaid = resolve([invoiceId: paidInv, fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                             issuerPartyId: testIssuerNoDefaultPartyId])

        then: "Contado IS allowed from the actual-payment tier"
        rPaid.formaPagoEnumId == "Ftdfp-Contado"
        rPaid.resolutionSource.formaPagoEnumId == "payment-data-contado"
    }

    def "medioPagoFollowsPrecedence"() {
        // medioPago precedence: override > applied-payment instrument > PartyDteParams.defaultMedioPago > 'PE'.

        given: "an unpaid invoice, issuer WITHOUT payment defaults"
        String plainInv = createInvoice(testIssuerNoDefaultPartyId, 1000.00, 1000.00, null)

        when: "Tier 4: no override, no applied payment, no issuer default"
        Map r1 = resolve([invoiceId: plainInv, fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                          issuerPartyId: testIssuerNoDefaultPartyId])

        then: "medioPago falls back to 'PE'"
        r1.medioPago == "PE"
        r1.resolutionSource.medioPago == "fallback-pe"

        when: "Tier 3: same invoice but issuer WITH defaultMedioPago='EF'"
        Map r2 = resolve([invoiceId: plainInv, fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                          issuerPartyId: testIssuerPartyId])

        then: "the issuer PartyDteParams default is used"
        r2.medioPago == "EF"
        r2.resolutionSource.medioPago == "default-party-dte-params"

        when: "Tier 2: an invoice with a real applied payment whose instrument is PiBillingAccount (-> PE)"
        String paidInv = createInvoice(testIssuerNoDefaultPartyId, 1000.00, 0.00, null)
        applyPayment(paidInv, "PiBillingAccount")
        Map r3 = resolve([invoiceId: paidInv, fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                          issuerPartyId: testIssuerPartyId])

        then: "the applied-payment instrument wins over the issuer default"
        r3.medioPago == "PE"
        r3.resolutionSource.medioPago == "applied-payment-instrument"

        when: "Tier 1: a per-document medioPago override, present even when a payment is applied"
        Map r4 = resolve([invoiceId: paidInv, fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                          issuerPartyId: testIssuerPartyId, medioPagoOverride: "TC"])

        then: "the override wins outright"
        r4.medioPago == "TC"
        r4.resolutionSource.medioPago == "override"

        and: "no errors on any tier"
        !ec.message.hasError()
    }

    def "persistedEqualsEmitted"() {
        // PARITY: the persisted FiscalTaxDocument.formaPagoEnumId.enumCode must equal the emitted
        // <FmaPago>, and FiscalTaxDocumentAttributes.medioPago must equal the emitted <MedioPago>.
        //
        // A full emit via generate#DteFromInvoice needs a CAF + certificate + fully-costed invoice
        // and a sequenced Caf.cafId that collides with sibling contract classes sharing the suite DB
        // (see InvoiceStatusDteLifecycleContractTests' header for the same trade-off). That coupling
        // makes a real emit here brittle, so per the contract's "PREFER real emit, else assert parity
        // at the resolver level" clause we pin the resolver-level parity that the emit relies on:
        //   - formaPago (the string written to <FmaPago>) == enumCode of the persisted formaPagoEnumId,
        //     for the SAME resolver output that generaFactura persists;
        //   - medioPago (the string written to <MedioPago> and FiscalTaxDocumentAttributes.medioPago)
        //     is non-null and stable.
        // TODO: promote to a full generate#DteFromInvoice(draft:true, sendToSii:false) emit and assert
        //       against the persisted FiscalTaxDocument.formaPagoEnumId.enumCode + <FmaPago> and
        //       FiscalTaxDocumentAttributes.medioPago + <MedioPago> once a shared, CAF-collision-free
        //       invoice fixture is available to borrow from DTE.DteGenerationTests.

        given: "a fully-paid invoice (contado) issued by an issuer with defaults"
        String paidInv = createInvoice(testIssuerPartyId, 1000.00, 0.00, null)
        applyPayment(paidInv, "PiBillingAccount")

        when: "the canonical resolver runs — its output is exactly what generaFactura emits + persists"
        Map r = resolve([invoiceId: paidInv, fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                         issuerPartyId: testIssuerPartyId])

        then: "formaPago (the <FmaPago> string) equals the enumCode of the persisted formaPagoEnumId"
        !ec.message.hasError()
        r.formaPagoEnumId != null
        r.formaPago == enumCodeOf((String) r.formaPagoEnumId)

        and: "the actual-payment tier resolved Contado, whose SII code is '1'"
        r.formaPagoEnumId == "Ftdfp-Contado"
        r.formaPago == "1"

        and: "medioPago (the <MedioPago> / FiscalTaxDocumentAttributes.medioPago value) is resolved and non-null"
        r.medioPago == "PE"
    }

    def "exportTypesBypassFmaPago"() {
        // BYPASS: export types (Ftdt-110/111/112) use FmaPagExp, not FmaPago, so the resolver leaves
        // formaPago/formaPagoEnumId null even when an override or a settlement-term default is present.

        given: "an unpaid invoice with a Contado settlement term (would otherwise resolve a forma de pago)"
        String inv = createInvoice(testIssuerNoDefaultPartyId, 1000.00, 1000.00, contadoTermId)

        expect: "every export type leaves both formaPago and formaPagoEnumId null (export-bypass)"
        ["Ftdt-110", "Ftdt-111", "Ftdt-112"].every { String exportType ->
            ec.message.clearAll()
            Map r = resolve([invoiceId: inv, fiscalTaxDocumentTypeEnumId: exportType,
                             issuerPartyId: testIssuerNoDefaultPartyId, formaPagoEnumIdOverride: "Ftdfp-Contado"])
            boolean ok = !ec.message.hasError() && r.formaPagoEnumId == null && r.formaPago == null &&
                    r.resolutionSource?.formaPagoEnumId == "export-bypass"
            if (!ok) logger.error("export type ${exportType} did not bypass: ${r}")
            ok
        }
    }

    // ==================== Helpers ====================

    private Map resolve(Map params) {
        ec.message.clearAll()
        return ec.service.sync().name(RESOLVE).parameters(params).call()
    }

    private String enumCodeOf(String enumId) {
        EntityValue ev = ec.entity.find("moqui.basic.Enumeration").condition("enumId", enumId).one()
        assert ev != null : "Enumeration ${enumId} not seeded"
        return (String) ev.enumCode
    }

    /** Create a bare invoice with controllable invoiceTotal/unpaidTotal and optional settlementTermId.
     *  create#Invoice ignores invoiceTotal/unpaidTotal (derived fields), so we stamp them directly
     *  along with the settlement term. Returns invoiceId. */
    private String createInvoice(String issuerPartyId, BigDecimal invoiceTotal, BigDecimal unpaidTotal, String settlementTermId) {
        Map invResult = ec.service.sync().name("mantle.account.InvoiceServices.create#Invoice")
            .parameters([
                fromPartyId: issuerPartyId,
                toPartyId: testReceiverPartyId,
                invoiceTypeEnumId: "InvoiceSales",
                statusId: "InvoiceInProcess",
                currencyUomId: "CLP",
                invoiceDate: ec.user.nowTimestamp
            ]).call()
        String invoiceId = invResult.invoiceId
        EntityValue inv = ec.entity.find("mantle.account.invoice.Invoice")
            .condition("invoiceId", invoiceId).one()
        inv.invoiceTotal = invoiceTotal
        inv.unpaidTotal = unpaidTotal
        if (settlementTermId) inv.settlementTermId = settlementTermId
        inv.update()
        return invoiceId
    }

    /** Create a Payment (with the given instrument) applied to the invoice via a PaymentApplication
     *  carrying appliedDate — the real-payment signal the resolver's Contado/instrument tiers read. */
    private void applyPayment(String invoiceId, String paymentInstrumentEnumId) {
        Map payResult = ec.service.sync().name("create#mantle.account.payment.Payment")
            .parameters([
                fromPartyId: testReceiverPartyId,
                toPartyId: testIssuerPartyId,
                paymentInstrumentEnumId: paymentInstrumentEnumId,
                statusId: "PmntDelivered",
                amount: 1000.00,
                amountUomId: "CLP",
                effectiveDate: ec.user.nowTimestamp
            ]).call()
        ec.service.sync().name("create#mantle.account.payment.PaymentApplication")
            .parameters([
                paymentId: payResult.paymentId,
                invoiceId: invoiceId,
                amountApplied: 1000.00,
                appliedDate: ec.user.nowTimestamp
            ]).call()
        // Applying the payment triggers mantle's total-recompute, which recalculates invoiceTotal
        // from invoice items (these bare fixtures have none -> 0). Re-stamp the intended fully-paid
        // state (invoiceTotal>0, unpaidTotal==0) so the resolver's payment-data tier sees Contado.
        EntityValue inv = ec.entity.find("mantle.account.invoice.Invoice").condition("invoiceId", invoiceId).one()
        inv.invoiceTotal = 1000.00
        inv.unpaidTotal = 0.00
        inv.update()
    }

    // ==================== Fixture infrastructure ====================

    private void initializeTestData() {
        ec.transaction.begin(null)
        ec.artifactExecution.disableAuthz()
        try {
            // Issuer WITH payment defaults (defaultMedioPago='EF', defaultFormaPagoEnumId set)
            testIssuerPartyId = createIssuer("TEST_DTEPT_ISSUER_${System.currentTimeMillis()}",
                "Test DTE Payment-Terms Issuer", ISSUER_RUT, "EF", "Ftdfp-Credito")

            // Issuer WITHOUT payment defaults (PartyDteParams row exists but defaultMedioPago /
            // defaultFormaPagoEnumId are null — exercises the fallback tiers). No RUT clash: the
            // resolver never reads its RUT, only its PartyDteParams.
            testIssuerNoDefaultPartyId = createIssuer("TEST_DTEPT_ISSUER_ND_${System.currentTimeMillis()}",
                "Test DTE Payment-Terms Issuer (no defaults)", null, null, null)

            // Receiver
            String recvId = "TEST_DTEPT_RECV_${System.currentTimeMillis()}"
            ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: recvId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: recvId, organizationName: "Test DTE Payment-Terms Receiver"]).call()
            if (ec.message.hasError()) { ec.message.clearErrors(); throw new Exception("Could not create receiver party") }
            testReceiverPartyId = recvId
            ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: testReceiverPartyId, roleTypeId: "Customer"]).call()
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: testReceiverPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: RECEIVER_RUT]).call()
            if (ec.message.hasError()) ec.message.clearErrors()

            // Reusable settlement terms
            Map contadoTerm = ec.service.sync().name("create#mantle.account.invoice.SettlementTerm")
                .parameters([termTypeEnumId: "TtFinPaymentDays", termValue: 0, description: "Contado (0 días)",
                             formaPagoEnumId: "Ftdfp-Contado"]).call()
            contadoTermId = contadoTerm.settlementTermId

            Map net30Term = ec.service.sync().name("create#mantle.account.invoice.SettlementTerm")
                .parameters([termTypeEnumId: "TtFinPaymentDays", termValue: 30, description: "30 días",
                             formaPagoEnumId: "Ftdfp-Credito"]).call()
            net30TermId = net30Term.settlementTermId

            logger.info("Test data initialized: issuer=${testIssuerPartyId}, issuerNoDefault=${testIssuerNoDefaultPartyId}, " +
                    "receiver=${testReceiverPartyId}, contadoTerm=${contadoTermId}, net30Term=${net30TermId}")

            ec.transaction.commit()
        } catch (Exception e) {
            logger.error("Error during fixture setup: ${e.message}", e)
            if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("Fixture setup error", e)
            throw e
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    private String createIssuer(String partyId, String orgName, String rut, String defaultMedioPago, String defaultFormaPagoEnumId) {
        ec.service.sync().name("create#mantle.party.Party")
            .parameters([partyId: partyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
        ec.service.sync().name("create#mantle.party.Organization")
            .parameters([partyId: partyId, organizationName: orgName]).call()
        if (ec.message.hasError()) { ec.message.clearErrors(); throw new Exception("Could not create issuer party ${partyId}") }
        ec.service.sync().name("create#mantle.party.PartyRole")
            .parameters([partyId: partyId, roleTypeId: "OrgInternal"]).call()
        if (rut) {
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: partyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: rut]).call()
            if (ec.message.hasError()) ec.message.clearErrors()
        }
        ec.service.sync().name("create#mchile.dte.PartyDteParams")
            .parameters([partyId: partyId, razonSocialOrganizacion: orgName,
                         defaultMedioPago: defaultMedioPago, defaultFormaPagoEnumId: defaultFormaPagoEnumId]).call()
        if (ec.message.hasError()) ec.message.clearErrors()
        return partyId
    }

    private void cleanupTestData() {
        ec.transaction.begin(null)
        ec.artifactExecution.disableAuthz()
        try {
            [testIssuerPartyId, testIssuerNoDefaultPartyId, testReceiverPartyId].each { String pid ->
                if (!pid) return
                // Invoices (+ their PaymentApplications, FK to Invoice) for the issuer/receiver pair
                ec.entity.find("mantle.account.invoice.Invoice").condition("fromPartyId", pid).list().each { EntityValue inv ->
                    String invId = inv.invoiceId
                    ec.entity.find("mantle.account.payment.PaymentApplication").condition("invoiceId", invId).deleteAll()
                    ec.entity.find("mantle.account.invoice.InvoiceItem").condition("invoiceId", invId).deleteAll()
                    ec.entity.find("mantle.account.invoice.Invoice").condition("invoiceId", invId).deleteAll()
                }
                ec.entity.find("mantle.account.payment.Payment").condition("toPartyId", pid).deleteAll()
                ec.entity.find("mantle.account.payment.Payment").condition("fromPartyId", pid).deleteAll()
                ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", pid).deleteAll()
                ec.entity.find("mantle.party.PartyIdentification").condition("partyId", pid).deleteAll()
                ec.entity.find("mantle.party.PartyRole").condition("partyId", pid).deleteAll()
                ec.entity.find("mantle.party.Organization").condition("partyId", pid).deleteAll()
                ec.entity.find("mantle.party.Party").condition("partyId", pid).deleteAll()
            }
            if (contadoTermId) ec.entity.find("mantle.account.invoice.SettlementTerm").condition("settlementTermId", contadoTermId).deleteAll()
            if (net30TermId) ec.entity.find("mantle.account.invoice.SettlementTerm").condition("settlementTermId", net30TermId).deleteAll()

            ec.transaction.commit()
        } catch (Exception e) {
            logger.error("Error during cleanup: ${e.message}", e)
            if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("Cleanup error", e)
        } finally {
            ec.artifactExecution.enableAuthz()
            ec.message.clearErrors()
        }
    }
}
