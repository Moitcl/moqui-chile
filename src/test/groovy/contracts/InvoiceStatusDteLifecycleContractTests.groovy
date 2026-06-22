package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

import mchile.test.DteCertificateGenerator

/* Data-contract test for `invoice-status-dte-lifecycle`.
   See runtime/component/MoquiChile/.agent-os/contracts/invoice-status-dte-lifecycle.yml

   Contract: an Invoice that participates in DTE issuance moves through a DTE-coupled statusId
   lifecycle, with the single source of truth being the canonical READ
     mchile.sii.dte.DteGenerationServices.get#InvoiceIssuingInfo
       in:  invoiceId (required), fiscalTaxDocumentTypeEnumId (required)
       out: invoiceToStatusId, issuerPartyId, receiverPartyId, ...
   (DteGenerationServices.xml:634-730). It computes the target Invoice.statusId per DTE-type group
   and enforces a validStatusIdList gate (errors at :705-707 when the source statusId is not
   eligible). The canonical WRITERS are generate#DteFromInvoice (applies invoiceToStatusId when
   !draft) and delete#Dte (reverts an OrgInternal-issued invoice to InvoiceInProcess/InvoiceReceived).

   Covers the contract invariants (method names MUST match the YAML for the validateContracts gate):
   - sales-inprocess-advances-to-finalized   -> salesInProcessAdvancesToFinalized
       get#InvoiceIssuingInfo for a Ftdt-33 (sales) invoice in 'InvoiceInProcess' returns
       invoiceToStatusId == 'InvoiceFinalized' (DteGenerationServices.xml:652-658).
   - purchase-incoming-advances-to-approved   -> purchaseReceivedAdvancesToApproved
       get#InvoiceIssuingInfo for a Ftdt-46 (FCE / purchase) invoice in 'InvoiceReceived' returns
       invoiceToStatusId == 'InvoiceApproved' (DteGenerationServices.xml:671-677).
   - invalid-source-status-rejected           -> invalidSourceStatusRejected
       get#InvoiceIssuingInfo errors when the source statusId is not in the type's validStatusIdList
       (Ftdt-33 invoice in 'InvoiceCancelled' -> gate at :705-707).
   - delete-reverts-internal-issued-invoice   -> deleteRevertsToInProcess
       delete#Dte reverts an OrgInternal-issued invoice from 'InvoiceFinalized' back to
       'InvoiceInProcess' (DteGenerationServices.xml:1148-1158). The minimal fixture is built
       DIRECTLY (an InvoiceFinalized invoice + a Ftd-Issued FiscalTaxDocument linked to it, issued
       by the OrgInternal party) rather than via the generate#DteFromInvoice/CAF path, whose
       sequenced Caf.cafId collides with sibling contract classes that share the suite DB. The
       delete#Dte pre-guards (DteGenerationServices.xml:1087-1091) pass with NotSent* statuses, and
       the CAF-revert lookup (:1174-1183) is harmlessly skipped when no CAF exists.
   - manual-intervention-status-exists        -> manualInterventionStatusSeeded
       StatusItem 'InvoiceRequiresManualIntervention' (statusTypeId='Invoice') is seeded in
       data/ACADteData.xml (seq 66); the import path lands mismatched documents on it.

   This class MUTATES (it generates/deletes DTEs), so it uses a PER-TEST transaction:
   setup() begins, cleanup() rolls back (rollback takes String, Throwable — no zero-arg overload).
   Shared issuer + receiver parties + CAFs are created ONCE in setupSpec under their own committed
   transaction and torn down in cleanupSpec, mirroring InvoiceGrossNetModeContractTests' fixture.

   UNIQUE party/RUT ids for THIS class (valid mod-11 DVs; distinct from sibling contract classes)
   to avoid cross-class FK-leftover collisions:
     issuer RUT   77123456-9  (mod-11 DV 9 — verified: weighted sum 112, 112 % 11 = 2, 11-2 = 9)
     receiver RUT 61234567-8  (mod-11 DV 8 — verified: weighted sum 124, 124 % 11 = 3, 11-3 = 8)
     firmante RUT 62345678-1  (mod-11 DV 1 — verified: weighted sum 153, 153 % 11 = 10, 11-10 = 1)

   Login "john.doe"/"moqui" (shared moit-test user); disableAuthz() + clearAll() in setup(). */

class InvoiceStatusDteLifecycleContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(InvoiceStatusDteLifecycleContractTests.class)
    @Shared ExecutionContext ec
    @Shared long startTime = System.currentTimeMillis()

    @Shared String testIssuerPartyId
    @Shared String testReceiverPartyId

    static final String ISSUER_RUT = "77123456-9"
    static final String RECEIVER_RUT = "61234567-8"
    static final String FIRMA_RUT = "62345678-1"

    static final String READ = "mchile.sii.dte.DteGenerationServices.get#InvoiceIssuingInfo"

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.user.setEffectiveTime(new Timestamp(startTime))
        ec.artifactExecution.disableAuthz()

        // Base 98000 is unique to this class — 96000 collides with committed invoices from
        // DteNetBrutoEquivalenceTests and 97000 with InvoiceGrossNetModeContractTests.
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 98000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 98000, 10)
        ec.entity.tempSetSequencedIdPrimary("mantle.account.invoice.Invoice", 98000, 10)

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
        // The setupSpec fixture helpers bracket their work with disableAuthz()/enableAuthz(),
        // and Moqui's enableAuthz() FULLY re-enables authz (it is NOT a counted stack). So after
        // setupSpec finishes, authz is ENABLED. Re-disable here so EVERY test method runs with
        // authz off (matching the sibling FtdSiiActionDeadlineContractTests, which keeps authz
        // disabled for the whole class). Without this, create#Invoice / View on StatusItem throw
        // ArtifactAuthorizationException.
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.transaction.rollback("test cleanup", null)
    }

    // ==================== Contract invariants ====================

    def "salesInProcessAdvancesToFinalized"() {
        // GENERATION (sales): a Ftdt-33 invoice in InvoiceInProcess must advance to InvoiceFinalized.
        // The canonical read computes invoiceToStatusId; we assert the read directly (no generation
        // needed — this is exactly what generate#DteFromInvoice consumes).

        given: "a sales (Ftdt-33) invoice in InvoiceInProcess"
        String invoiceId = createInvoice("InvoiceSales", "InvoiceInProcess")

        when: "the canonical read computes the issuing info for Ftdt-33"
        Map result = ec.service.sync().name(READ)
            .parameters([invoiceId: invoiceId, fiscalTaxDocumentTypeEnumId: "Ftdt-33"]).call()

        then: "no error and the invoice advances to InvoiceFinalized"
        !ec.message.hasError()
        result.invoiceToStatusId == "InvoiceFinalized"

        and: "issuer/receiver resolve to the sales orientation (issuer = fromParty)"
        result.issuerPartyId == testIssuerPartyId
        result.receiverPartyId == testReceiverPartyId
    }

    def "purchaseReceivedAdvancesToApproved"() {
        // GENERATION (purchase / FCE): a Ftdt-46 invoice in InvoiceReceived must advance to
        // InvoiceApproved. For Ftdt-46 the issuer/receiver orientation is flipped (issuer = toParty).

        given: "an invoice in InvoiceReceived to be issued as Ftdt-46 (Factura de Compra Electrónica)"
        String invoiceId = createInvoice("InvoiceSales", "InvoiceReceived")

        when: "the canonical read computes the issuing info for Ftdt-46"
        Map result = ec.service.sync().name(READ)
            .parameters([invoiceId: invoiceId, fiscalTaxDocumentTypeEnumId: "Ftdt-46"]).call()

        then: "no error and the invoice advances to InvoiceApproved"
        !ec.message.hasError()
        result.invoiceToStatusId == "InvoiceApproved"

        and: "Ftdt-46 flips the orientation: issuer = toParty, receiver = fromParty"
        result.issuerPartyId == testReceiverPartyId
        result.receiverPartyId == testIssuerPartyId
    }

    def "invalidSourceStatusRejected"() {
        // GATE: an invoice whose source statusId is not in the DTE type's validStatusIdList is
        // REJECTED rather than silently advanced (DteGenerationServices.xml:705-707). A Ftdt-33
        // (sales) invoice in InvoiceCancelled is not in the sales validStatusIdList.

        given: "a sales invoice in InvoiceCancelled (ineligible for Ftdt-33 issuance)"
        String invoiceId = createInvoice("InvoiceSales", "InvoiceCancelled")

        when: "the canonical read is asked for Ftdt-33 issuing info"
        ec.service.sync().name(READ)
            .parameters([invoiceId: invoiceId, fiscalTaxDocumentTypeEnumId: "Ftdt-33"]).call()

        then: "the gate rejects the ineligible source status"
        ec.message.hasError()
    }

    def "deleteRevertsToInProcess"() {
        // DELETION: delete#Dte reverts an OrgInternal-issued invoice from InvoiceFinalized back to
        // InvoiceInProcess (DteGenerationServices.xml:1148-1158). The OrgInternal branch fires when
        // get#IsPartyOrgInternal(issuerPartyId) is true and the linked invoice is in the eligible
        // set (InvoiceFinalized is in the list at :1152), setting statusId = InvoiceInProcess.
        //
        // We build the minimal fixture DIRECTLY rather than through generate#DteFromInvoice + a CAF:
        // the CAF/folio path collides on the sequenced Caf.cafId with sibling contract classes that
        // share the suite DB (e.g. InvoiceGrossNetModeContractTests committed cafId 81000), and the
        // CAF is irrelevant to this invariant. delete#Dte's pre-guards (DteGenerationServices.xml:
        // 1087-1091) require statusId == 'Ftd-Issued', sentRecStatusId != 'Ftd-SentRec', and
        // sentAuthStatusId NOT in the SII-sent set; we satisfy them with the NotSent* values. The
        // CAF-revert lookup at :1174-1183 finds no CAF and is harmlessly skipped (the guarded if at
        // :1181 is false on an empty list).

        given: "a sales invoice in InvoiceFinalized, OrgInternal-issued"
        String invoiceId = createInvoice("InvoiceSales", "InvoiceFinalized")

        and: "a genuine Ftd-Issued FiscalTaxDocument linked to the invoice, whose delete#Dte guards pass"
        String ftdId = "33-77123456-900001"
        ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
            .parameters([
                fiscalTaxDocumentId: ftdId,
                issuerPartyId: testIssuerPartyId,
                issuerPartyIdTypeEnumId: "PtidNationalTaxId",
                issuerPartyIdValue: ISSUER_RUT,
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                fiscalTaxDocumentNumber: 900001,
                statusId: "Ftd-Issued",
                sentAuthStatusId: "Ftd-NotSentAuth",
                sentRecStatusId: "Ftd-NotSentRec",
                receiverPartyId: testReceiverPartyId,
                receiverPartyIdTypeEnumId: "PtidNationalTaxId",
                receiverPartyIdValue: RECEIVER_RUT,
                invoiceId: invoiceId
            ]).call()

        expect: "the fixture is in place: Ftd-Issued DTE linked to a Finalized invoice"
        !ec.message.hasError()
        EntityValue ftd = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .condition("fiscalTaxDocumentId", ftdId).one()
        ftd?.statusId == "Ftd-Issued"
        ftd?.invoiceId == invoiceId

        when: "delete#Dte is called on the OrgInternal-issued DTE"
        ec.message.clearAll()
        ec.service.sync().name("mchile.sii.dte.DteGenerationServices.delete#Dte")
            .parameters([fiscalTaxDocumentId: ftdId]).call()
        if (ec.message.hasError()) logger.error("delete#Dte errors: ${ec.message.getErrorsString()}")
        EntityValue afterDelete = ec.entity.find("mantle.account.invoice.Invoice")
            .condition("invoiceId", invoiceId).one()

        then: "the invoice is reverted to InvoiceInProcess"
        !ec.message.hasError()
        afterDelete?.statusId == "InvoiceInProcess"
    }

    def "manualInterventionStatusSeeded"() {
        // IMPORT landing pad: the InvoiceRequiresManualIntervention StatusItem must exist for the
        // import path (create#InvoiceFromDte) to land an unreconcilable total mismatch.

        when: "looking up the manual-intervention StatusItem"
        EntityValue status = ec.entity.find("moqui.basic.StatusItem")
            .condition("statusId", "InvoiceRequiresManualIntervention").one()

        then: "it is seeded under the Invoice status type"
        status != null
        status.statusTypeId == "Invoice"
    }

    def "billableStatusListCanonical"() {
        // F1: get#BillableInvoiceStatusList is the single source of truth for the issuable status
        // list; the issuance gate get#InvoiceIssuingInfo now routes its validStatusIdList through it.
        // Pin the finder's output so the gate and the list cannot drift.
        String FINDER = "mchile.sii.dte.DteGenerationServices.get#BillableInvoiceStatusList"
        Set salesList = ["InvoiceInProcess", "InvoiceFinalized", "InvoiceSent", "InvoiceAcked", "InvoicePmtRecvd", "InvoiceWriteOff"] as Set
        Set purchaseList = ["InvoiceIncoming", "InvoiceReceived", "InvoiceApproved", "InvoicePmtSent", "InvoiceBilledThrough"] as Set

        when: "the sales list is requested both by direction and by a sales DTE type"
        Map byDir = ec.service.sync().name(FINDER).parameters([direction: "sales"]).call()
        Map byType = ec.service.sync().name(FINDER).parameters([fiscalTaxDocumentTypeEnumId: "Ftdt-33"]).call()

        then: "both return exactly the canonical sales list"
        !ec.message.hasError()
        (byDir.statusIdList as Set) == salesList
        (byType.statusIdList as Set) == salesList

        and: "the sales list never contains InvoiceCancelled (the value LoadDte's filter excludes)"
        !(byDir.statusIdList.contains("InvoiceCancelled"))

        when: "the purchase list is requested both by direction and by a purchase DTE type"
        Map pByDir = ec.service.sync().name(FINDER).parameters([direction: "purchase"]).call()
        Map pByType = ec.service.sync().name(FINDER).parameters([fiscalTaxDocumentTypeEnumId: "Ftdt-46"]).call()

        then: "both return exactly the canonical purchase list, disjoint from the sales list"
        !ec.message.hasError()
        (pByDir.statusIdList as Set) == purchaseList
        (pByType.statusIdList as Set) == purchaseList
        salesList.intersect(purchaseList).isEmpty()

        when: "an unmapped DTE type is requested"
        Map unmapped = ec.service.sync().name(FINDER).parameters([fiscalTaxDocumentTypeEnumId: "Ftdt-XYZ"]).call()

        then: "the finder returns an empty list rather than erroring"
        !ec.message.hasError()
        !unmapped.statusIdList
    }

    def "salesBillableListMatchesGateAndExcludesCancelled"() {
        // F1: the finder list the gate now routes through is exactly the gate's accepted set for a
        // sales DTE, and InvoiceCancelled is excluded. This is the equivalence that makes LoadDte's
        // `statusId in statusIdList` filter behavior-identical to the prior `not-equals InvoiceCancelled`
        // (LoadDte is already InvoiceSales-only, and a sales invoice's only non-cancelled statuses are
        // exactly this list).
        String FINDER = "mchile.sii.dte.DteGenerationServices.get#BillableInvoiceStatusList"
        List salesList = (List) ec.service.sync().name(FINDER).parameters([direction: "sales"]).call().statusIdList

        expect: "the gate ACCEPTS every status in the finder's sales list for a Ftdt-33"
        salesList.every { String st ->
            ec.message.clearAll()
            String invId = createInvoice("InvoiceSales", st)
            ec.service.sync().name(READ)
                .parameters([invoiceId: invId, fiscalTaxDocumentTypeEnumId: "Ftdt-33"]).call()
            boolean accepted = !ec.message.hasError()
            if (!accepted) logger.error("gate rejected billable status ${st}: ${ec.message.getErrorsString()}")
            accepted
        }

        and: "the gate REJECTS InvoiceCancelled (not in the list — the value LoadDte excludes)"
        ec.message.clearAll()
        String cancelledInv = createInvoice("InvoiceSales", "InvoiceCancelled")
        ec.service.sync().name(READ)
            .parameters([invoiceId: cancelledInv, fiscalTaxDocumentTypeEnumId: "Ftdt-33"]).call()
        ec.message.hasError()
    }

    // ==================== Helper methods ====================

    /** Create a bare invoice (no items, no tax) in a given type/status. Returns invoiceId.
     *  create#Invoice coerces the new invoice to the type's default initial status
     *  (InvoiceInProcess) and ignores the statusId param, so we force the requested status with a
     *  direct entity update (bypassing status-flow validation — fine for a contract fixture). */
    private String createInvoice(String invoiceTypeEnumId, String statusId) {
        Map invResult = ec.service.sync().name("mantle.account.InvoiceServices.create#Invoice")
            .parameters([
                fromPartyId: testIssuerPartyId,
                toPartyId: testReceiverPartyId,
                invoiceTypeEnumId: invoiceTypeEnumId,
                statusId: statusId,
                currencyUomId: "CLP",
                invoiceDate: ec.user.nowTimestamp
            ]).call()
        String invoiceId = invResult.invoiceId
        EntityValue inv = ec.entity.find("mantle.account.invoice.Invoice")
            .condition("invoiceId", invoiceId).one()
        if (inv.statusId != statusId) {
            inv.statusId = statusId
            inv.update()
        }
        return invoiceId
    }

    // ==================== Fixture infrastructure (mirrors InvoiceGrossNetModeContractTests) ====================

    private void initializeTestData() {
        ec.transaction.begin(null)
        ec.artifactExecution.disableAuthz()
        try {
            String issuerId = "TEST_INVSTATUS_ISSUER_${System.currentTimeMillis()}"

            ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: issuerId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: issuerId, organizationName: "Test Invoice-Status Lifecycle Organization"]).call()
            if (ec.message.hasError()) {
                ec.message.clearErrors()
                throw new Exception("Could not create test issuer party")
            }
            testIssuerPartyId = issuerId

            // OrgInternal: required so delete#Dte's get#IsPartyOrgInternal check reverts the invoice.
            ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: testIssuerPartyId, roleTypeId: "OrgInternal"]).call()

            ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: testIssuerPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: ISSUER_RUT]).call()

            ec.service.sync().name("create#mchile.dte.PartyDteParams")
                .parameters([
                    partyId: testIssuerPartyId,
                    razonSocialOrganizacion: "Test Invoice-Status Lifecycle Organization",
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
            String recvId = "TEST_INVSTATUS_RECV_${System.currentTimeMillis()}"
            ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: recvId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: recvId, organizationName: "Test Invoice-Status Receiver Organization"]).call()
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

            ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([giroId: testReceiverPartyId + "-GIRO", partyId: testReceiverPartyId,
                    isPrimary: "Y", description: "Giro Receptor Prueba"]).call()
            if (ec.message.hasError()) ec.message.clearErrors()

            // NOTE: deleteRevertsToInProcess no longer drives the real CAF/folio generation path
            // (the sequenced Caf.cafId collides with sibling contract classes sharing the suite DB).
            // It builds a Ftd-Issued FiscalTaxDocument fixture directly, so NO CAF and NO receiver
            // PostalTax address are required here.

            logger.info("Test data initialized: issuer=${testIssuerPartyId}, receiver=${testReceiverPartyId}")

            ec.transaction.commit()
        } catch (Exception e) {
            logger.error("Error during fixture setup: ${e.message}", e)
            if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("Fixture setup error", e)
            throw e
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    private String createTestPkcs12Certificate() {
        try {
            Map certData = DteCertificateGenerator.generateTestCertificateData([
                subjectDN: "CN=Test DTE Certificate,O=Test Invoice-Status Organization,C=CL",
                personRut: FIRMA_RUT,
                issuerRut: ISSUER_RUT,
                password: "test123",
                alias: "test-invstatus-cert"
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
            // FiscalTaxDocuments (+ dependents) issued by the test issuer must go BEFORE invoices:
            // FiscalTaxDocument.invoiceId is an FK to Invoice. (Generated DTEs are rolled back per-test,
            // but defend against any that escaped the rollback boundary.)
            if (testIssuerPartyId) {
                ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("issuerPartyId", testIssuerPartyId).list().each { EntityValue ftd ->
                        String id = ftd.fiscalTaxDocumentId
                        ec.entity.find("mchile.dte.FiscalTaxDocumentContent").condition("fiscalTaxDocumentId", id).deleteAll()
                        ec.entity.find("mchile.dte.FiscalTaxDocumentAttributes").condition("fiscalTaxDocumentId", id).deleteAll()
                        ec.entity.find("mchile.dte.ReferenciaDte").condition("fiscalTaxDocumentId", id).deleteAll()
                        ec.entity.find("mchile.dte.FiscalTaxDocument").condition("fiscalTaxDocumentId", id).deleteAll()
                    }
            }

            // Invoices created for this issuer/receiver pair.
            if (testIssuerPartyId && testReceiverPartyId) {
                ec.entity.find("mantle.account.invoice.Invoice")
                    .condition("fromPartyId", testIssuerPartyId)
                    .condition("toPartyId", testReceiverPartyId).list().each { EntityValue inv ->
                        String invId = inv.invoiceId
                        ec.entity.find("mantle.account.invoice.InvoiceItem").condition("invoiceId", invId).deleteAll()
                        ec.entity.find("mchile.dte.ReferenciaDte").condition("invoiceId", invId).deleteAll()
                        ec.entity.find("mantle.account.invoice.Invoice").condition("invoiceId", invId).deleteAll()
                    }
            }

            if (testIssuerPartyId) cleanupPartyDependencies(testIssuerPartyId)
            if (testReceiverPartyId) cleanupPartyDependencies(testReceiverPartyId)

            ec.transaction.commit()
        } catch (Exception e) {
            logger.error("Error during cleanup: ${e.message}", e)
            if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("Cleanup error", e)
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
