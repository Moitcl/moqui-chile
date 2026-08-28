package DTE

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/**
 * Ticket 101726 — "Guía de Despacho constituye venta".
 *
 * Behavioral tests for the duplicate-sale guard at the top of
 * service/mchile/sii/dte/groovy/generaFactura.groovy (~lines 21-56).
 *
 * The guard prevents the SAME sale (same invoiceId / orden de cobro) from being
 * documented by more than one sale-constituting DTE. A Guía de Despacho (Ftdt-52)
 * constitutes a sale ONLY when its indTrasladoEnumId is IndTraslado-1 (operación
 * constituye venta) or IndTraslado-9 (venta para exportación); other traslados
 * (e.g. IndTraslado-5, traslado interno) do NOT constitute a sale and stay exempt.
 *
 * Strategy: the guard runs EARLY (before CAF/folio consumption and load#DteConfig)
 * and returns on hit, so we drive the REAL generate#Factura service for the
 * document-under-generation, but PRE-SEED the "already existing" DTE state via
 * direct entity creates (mchile.dte.FiscalTaxDocument + mchile.dte.GuiaDespacho)
 * rather than generating a second full DTE — cheaper and deterministic.
 *
 * Positive (blocked) cases assert the specific guard message substring is present.
 * Negative (not-blocked) cases assert that specific substring is ABSENT — unrelated
 * downstream errors (missing CAF/config for the minimal fixture) are acceptable and
 * ignored, because they prove generation proceeded PAST the guard.
 */
class DteConstituyeVentaGuardTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteConstituyeVentaGuardTests.class)
    @Shared ExecutionContext ec

    // The exact substring emitted by the guard (generaFactura.groovy line ~53).
    @Shared String GUARD_MSG = "Ya existe un DTE para la orden de cobro"

    @Shared String testIssuerPartyId
    @Shared String testReceiverPartyId

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")

        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 91000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.account.invoice.Invoice", 91000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 91000, 10)

        ec.artifactExecution.disableAuthz()
        try {
            testIssuerPartyId = createIssuerParty()
            testReceiverPartyId = createReceiverParty()
            if (ec.message.hasError()) {
                String errs = ec.message.getErrorsString()
                ec.message.clearAll()
                throw new IllegalStateException("Fixture setup failed: ${errs}")
            }
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    def cleanupSpec() {
        ec.entity.tempResetSequencedIdPrimary("mchile.dte.FiscalTaxDocument")
        ec.entity.tempResetSequencedIdPrimary("mantle.account.invoice.Invoice")
        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
        if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("test cleanup", null)
        ec.message.clearAll()
    }

    // ---------------------------------------------------------------------------
    // Fixture helpers
    // ---------------------------------------------------------------------------

    // The guard runs BEFORE load#DteConfig / any party-identity resolution, so the fixture needs only
    // bare Party rows (for the Invoice + FiscalTaxDocument FKs). We deliberately do NOT create a
    // PartyIdentification: a fixed RUT would collide with other suites' parties (e.g. DteGenerationTests),
    // and check#Rut would reject it and poison the whole setup. The RUT values below are plain strings on
    // FiscalTaxDocument/generate#Factura, never validated at the guard stage.
    private String createIssuerParty() {
        String partyId = "GVG_ISSUER_${System.currentTimeMillis()}"
        ec.service.sync().name("create#mantle.party.Party")
            .parameters([partyId: partyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
        ec.service.sync().name("create#mantle.party.Organization")
            .parameters([partyId: partyId, organizationName: "Guard Test Issuer"]).call()
        ec.service.sync().name("create#mantle.party.PartyRole")
            .parameters([partyId: partyId, roleTypeId: "OrgInternal"]).call()
        return partyId
    }

    private String createReceiverParty() {
        String partyId = "GVG_RECEIVER_${System.currentTimeMillis()}"
        ec.service.sync().name("create#mantle.party.Party")
            .parameters([partyId: partyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
        ec.service.sync().name("create#mantle.party.Organization")
            .parameters([partyId: partyId, organizationName: "Guard Test Receiver"]).call()
        ec.service.sync().name("create#mantle.party.PartyRole")
            .parameters([partyId: partyId, roleTypeId: "Customer"]).call()
        return partyId
    }

    /** Minimal Invoice so the guard's forUpdate(true).one() lookup resolves. */
    private String createInvoice() {
        Map res = ec.service.sync().name("create#mantle.account.invoice.Invoice")
            .parameters([
                invoiceTypeEnumId: "InvoiceSales",
                fromPartyId: testIssuerPartyId,
                toPartyId: testReceiverPartyId,
                statusId: "InvoiceInProcess",
                invoiceDate: ec.user.nowTimestamp
            ]).call()
        return res.invoiceId
    }

    /**
     * Pre-seed an "already existing" sale-constituting DTE on the given invoice.
     * When fiscalTaxDocumentTypeEnumId == Ftdt-52, also creates the GuiaDespacho
     * extension row carrying indTrasladoEnumId.
     */
    private String seedExistingDte(String invoiceId, String typeEnumId, int number, String indTrasladoEnumId = null) {
        Map res = ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
            .parameters([
                issuerPartyId: testIssuerPartyId,
                issuerPartyIdTypeEnumId: "PtidNationalTaxId",
                issuerPartyIdValue: "12345678-5",
                fiscalTaxDocumentTypeEnumId: typeEnumId,
                fiscalTaxDocumentNumber: number,
                receiverPartyId: testReceiverPartyId,
                receiverPartyIdValue: "87654321-4",
                invoiceId: invoiceId,
                statusId: "Ftd-Issued"
            ]).call()
        String ftdId = res.fiscalTaxDocumentId
        if (typeEnumId == "Ftdt-52") {
            ec.service.sync().name("create#mchile.dte.GuiaDespacho")
                .parameters([fiscalTaxDocumentId: ftdId, indTrasladoEnumId: indTrasladoEnumId]).call()
        }
        return ftdId
    }

    /** Common minimal generate#Factura parameter map (guard-reaching). */
    private Map baseGenerateParams(String invoiceId) {
        return [
            issuerPartyId: testIssuerPartyId,
            rutReceptor: "87654321-4",
            receiverPartyId: testReceiverPartyId,
            razonSocialReceptor: "Guard Test Receiver",
            giroReceptor: "Giro Prueba Receptor",
            direccionReceptor: "Receiver Street 456",
            comunaReceptor: "Santiago",
            invoiceId: invoiceId,
            detailList: [[description: "Test Product", quantity: 1, amount: 100000]]
        ]
    }

    // ---------------------------------------------------------------------------
    // Scenarios
    // ---------------------------------------------------------------------------

    def "001 - guia-venta (IndTraslado-1) blocked by prior factura on same invoice"() {
        given: "an invoice already documented by a factura (Ftdt-33)"
        String invoiceId = createInvoice()
        seedExistingDte(invoiceId, "Ftdt-33", 1001)

        when: "generating a guia Ftdt-52 with IndTraslado-1 (constituye venta) on the SAME invoice"
        ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters(baseGenerateParams(invoiceId) + [
                fiscalTaxDocumentTypeEnumId: "Ftdt-52",
                indTrasladoEnumId: "IndTraslado-1"
            ]).call()

        then: "the guard rejects it with the duplicate-sale error"
        ec.message.hasError()
        ec.message.getErrorsString().contains(GUARD_MSG)
    }

    def "002 - factura blocked by prior guia-venta (IndTraslado-1) on same invoice"() {
        given: "an invoice already documented by a guia-venta (Ftdt-52 + GuiaDespacho IndTraslado-1)"
        String invoiceId = createInvoice()
        seedExistingDte(invoiceId, "Ftdt-52", 2001, "IndTraslado-1")

        when: "generating a factura Ftdt-33 on the SAME invoice"
        ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
            .parameters(baseGenerateParams(invoiceId) + [
                fiscalTaxDocumentTypeEnumId: "Ftdt-33"
            ]).call()

        then: "the guard rejects it with the duplicate-sale error"
        ec.message.hasError()
        ec.message.getErrorsString().contains(GUARD_MSG)
    }

    def "003 - internal-transfer guia (IndTraslado-5) NOT blocked by prior factura"() {
        given: "an invoice already documented by a factura (Ftdt-33)"
        String invoiceId = createInvoice()
        seedExistingDte(invoiceId, "Ftdt-33", 3001)

        when: "generating a guia Ftdt-52 with IndTraslado-5 (traslado interno) on the SAME invoice"
        try {
            ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
                .parameters(baseGenerateParams(invoiceId) + [
                    fiscalTaxDocumentTypeEnumId: "Ftdt-52",
                    indTrasladoEnumId: "IndTraslado-5"
                ]).call()
        } catch (Exception e) {
            // Past the guard, the minimal fixture may throw downstream (no CAF/config). Irrelevant:
            // this test only asserts the guard did NOT fire, so the throw is expected and ignored.
            logger.info("003 downstream exception past guard (expected/ignored): ${e.message}")
        }

        then: "the duplicate-sale guard does NOT fire (internal transfer does not constitute a sale)"
        // Downstream errors (missing CAF/config for the minimal fixture) are acceptable;
        // they only prove generation proceeded past the guard. What must NOT appear is the guard message.
        !ec.message.getErrorsString().contains(GUARD_MSG)
    }

    def "004 - internal-transfer guia (IndTraslado-5) does NOT block a later factura"() {
        given: "an invoice already documented by an internal-transfer guia (Ftdt-52 + GuiaDespacho IndTraslado-5)"
        String invoiceId = createInvoice()
        seedExistingDte(invoiceId, "Ftdt-52", 4001, "IndTraslado-5")

        when: "generating a factura Ftdt-33 on the SAME invoice"
        try {
            ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Factura")
                .parameters(baseGenerateParams(invoiceId) + [
                    fiscalTaxDocumentTypeEnumId: "Ftdt-33"
                ]).call()
        } catch (Exception e) {
            // Past the guard, the minimal fixture may throw downstream (no CAF/config). Irrelevant:
            // this test only asserts the guard did NOT fire, so the throw is expected and ignored.
            logger.info("004 downstream exception past guard (expected/ignored): ${e.message}")
        }

        then: "the prior non-sale guia is discarded from the existing-sales set, so the guard does NOT fire"
        !ec.message.getErrorsString().contains(GUARD_MSG)
    }
}
