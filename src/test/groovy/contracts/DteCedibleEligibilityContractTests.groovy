package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `dte-cedible-eligibility`
   (.agent-os/contracts/dte-cedible-eligibility.yml).

   REFRAME (vs the older dte-cedible-document-type-set hypothesis): cedible eligibility is NOT a flat
   "type is in {Ftdt-33,34,43,46,52}" membership test. It is a function of TYPE + FORMA-DE-PAGO + a
   SHIPMENT REFERENCE — because a cedible PDF is a cesión/factoring document, and only credit facturas
   and guías that back a factura are actually transferable:

     is#CedibleDte(fiscalTaxDocumentId) -> isCedible iff
       (type in [Ftdt-33,Ftdt-34,Ftdt-43,Ftdt-46] AND FiscalTaxDocument.formaPagoEnumId == 'Ftdfp-Credito')
       OR
       (type == Ftdt-52 AND a mchile.dte.ReferenciaDte exists with referenciaTypeEnumId='RefDteTypeShipment'
        whose shipmentId == the guía's FiscalTaxDocument.shipmentId).

   The contado/gratuita factura (Ftdfp-Contado etc.) and the standalone guía (no referencing factura) are
   the key NEW negatives that the old flat type-set could not express. Ftdt-43 (Liquidación-Factura) IS
   now included (the verified-disagreement question in the predecessor contract resolved to "cedible when
   credit"). Both finders live in service/mchile/sii/dte/DteContentServices.xml.

   Commercial-acceptance eligibility (aceptación comercial) is a SEPARATE, simpler rule — a closed type
   set [Ftdt-33,Ftdt-34,Ftdt-43,Ftdt-46,Ftdt-52] single-sourced by is#AcceptanceEligibleDteType — pinned
   here so neither half re-hand-lists the other.

   Three invariants (names match the YAML invariants[].test refs):
     - cedibleEligibilityFollowsTypeAndTerms -> is#CedibleDte honors type + formaPago + shipment-reference.
     - acceptanceSetSingleSourced            -> is#AcceptanceEligibleDteType is the canonical acceptance set.
     - pdfCedibleContentOnlyForCedibleTypes  -> every doc carrying a Ftdct-PdfCedible content is cedible.

   FIXTURE. FiscalTaxDocument has four not-null create-only columns (issuerPartyId, issuerPartyIdValue,
   fiscalTaxDocumentTypeEnumId, fiscalTaxDocumentNumber; issuerPartyIdTypeEnumId defaults). No EECA fires
   on FiscalTaxDocument create (Dte.eecas.xml only hooks FiscalTaxDocumentAttributes + OrderItem), so a
   direct ec.entity.makeValue(...).setAll([...]).create() with those columns set is safe and self-contained
   — we do NOT drive the full generate#DteFromInvoice path. All fixtures live inside the per-test
   transaction and vanish on rollback; ids are clearly fake ('CEDTEST-...', 'SHIPTEST-...'). No RUTs are
   created (the check#Rut DV EECA on PartyIdentification is never engaged).

   Login "john.doe"/"moqui" (shared moit-test user) + disableAuthz(). Mirrors the lifecycle of
   ChileVatRateIvaLineContractTests / FiscalTaxDocumentTermContractTests.

   To run: "gradle cleanAll load runtime/component/MoquiChile:test". */

class DteCedibleEligibilityContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteCedibleEligibilityContractTests.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
        ec.transaction.rollback("test cleanup", null)
    }

    // ==================== Contract invariants ====================

    def "cedibleEligibilityFollowsTypeAndTerms"() {
        // Invariant cedible-eligibility-follows-type-and-terms: is#CedibleDte is a function of
        // TYPE + formaPagoEnumId + a RefDteTypeShipment reference — NOT a flat type-set membership.

        given: "fixtures exercising every branch of the cedible rule"
        // Credit facturas -> cedible
        String credito33 = makeFtd("CEDTEST-33-CR", "Ftdt-33", 1001, "Ftdfp-Credito", null)
        // Contado factura -> NOT cedible (the key behavior change vs the old flat type-set)
        String contado33  = makeFtd("CEDTEST-33-CO", "Ftdt-33", 1002, "Ftdfp-Contado", null)
        // Ftdt-43 (now included) credit -> cedible
        String credito43 = makeFtd("CEDTEST-43-CR", "Ftdt-43", 1003, "Ftdfp-Credito", null)
        // Ftdt-46 credit -> cedible
        String credito46 = makeFtd("CEDTEST-46-CR", "Ftdt-46", 1004, "Ftdfp-Credito", null)
        // Guía with NO backing factura reference -> NOT cedible
        // (FiscalTaxDocument.shipmentId has a DB FK to mantle.shipment.Shipment, so the referenced
        //  Shipment row must exist before the guía FiscalTaxDocument can be created.)
        makeShipment("SHIPTEST-NOREF")
        String guiaNoRef  = makeFtd("CEDTEST-52-NR", "Ftdt-52", 1005, null, "SHIPTEST-NOREF")
        // Guía WITH a RefDteTypeShipment reference matching its shipmentId -> cedible
        makeShipment("SHIPTEST-MATCH")
        String guiaRef    = makeFtd("CEDTEST-52-RF", "Ftdt-52", 1006, null, "SHIPTEST-MATCH")
        makeShipmentRef("CEDTEST-REF-1", "SHIPTEST-MATCH")
        // A non-cedible type (boleta) even with credit forma de pago -> NOT cedible
        String boleta39   = makeFtd("CEDTEST-39-CR", "Ftdt-39", 1007, "Ftdfp-Credito", null)

        Map<String, Boolean> expected = [
                (credito33): true,
                (contado33): false,
                (credito43): true,
                (credito46): true,
                (guiaNoRef): false,
                (guiaRef)  : true,
                (boleta39) : false,
        ]

        when: "is#CedibleDte is evaluated for each fixture"
        List<String> mismatches = []
        expected.each { String ftdId, Boolean want ->
            Map res = ec.service.sync().name("mchile.sii.dte.DteContentServices.is#CedibleDte")
                    .parameters([fiscalTaxDocumentId: ftdId]).call()
            assert !ec.message.hasError()
            if (res.isCedible != want) {
                mismatches.add("${ftdId}: expected isCedible=${want} but got ${res.isCedible}".toString())
            }
        }

        then: "every branch matches the contract rule"
        mismatches.isEmpty()
    }

    def "acceptanceSetSingleSourced"() {
        // Invariant acceptance-set-single-sourced: is#AcceptanceEligibleDteType is the canonical
        // commercial-acceptance type set. Pure (no fixtures).

        given: "the eligible set and a sample of non-members"
        List<String> eligible = ["Ftdt-33", "Ftdt-34", "Ftdt-43", "Ftdt-46", "Ftdt-52"]
        List<String> ineligible = ["Ftdt-39", "Ftdt-41", "Ftdt-56", "Ftdt-61"]

        when: "is#AcceptanceEligibleDteType is evaluated for both groups"
        List<String> wrongEligible = eligible.findAll { String type ->
            Map res = ec.service.sync().name("mchile.sii.dte.DteContentServices.is#AcceptanceEligibleDteType")
                    .parameters([fiscalTaxDocumentTypeEnumId: type]).call()
            assert !ec.message.hasError()
            res.isEligible != true
        }
        List<String> wrongIneligible = ineligible.findAll { String type ->
            Map res = ec.service.sync().name("mchile.sii.dte.DteContentServices.is#AcceptanceEligibleDteType")
                    .parameters([fiscalTaxDocumentTypeEnumId: type]).call()
            assert !ec.message.hasError()
            res.isEligible != false
        }

        then: "every member is eligible and every non-member is not"
        wrongEligible.isEmpty()
        wrongIneligible.isEmpty()
    }

    def "pdfCedibleContentOnlyForCedibleTypes"() {
        // Invariant pdfcedible-content-only-for-cedible-types: the WRITE side conforms to the READ side —
        // every FiscalTaxDocument that carries a Ftdct-PdfCedible content must satisfy is#CedibleDte.
        // Asserted over whatever Ftdct-PdfCedible rows exist in the test DB; zero rows is vacuously true
        // (acceptable). The value is catching a FUTURE non-cedible PdfCedible row.

        given: "every persisted Ftdct-PdfCedible content row"
        List cedibleContent = ec.entity.find("mchile.dte.FiscalTaxDocumentContent")
                .condition("fiscalTaxDocumentContentTypeEnumId", "Ftdct-PdfCedible")
                .disableAuthz().list()

        when: "each parent FiscalTaxDocument is checked against is#CedibleDte"
        List<String> offenders = []
        cedibleContent.each { EntityValue content ->
            String ftdId = content.fiscalTaxDocumentId
            if (!ftdId) return
            Map res = ec.service.sync().name("mchile.sii.dte.DteContentServices.is#CedibleDte")
                    .parameters([fiscalTaxDocumentId: ftdId]).call()
            assert !ec.message.hasError()
            if (res.isCedible != true) {
                offenders.add("${content.fiscalTaxDocumentContentId} -> FTD ${ftdId} carries Ftdct-PdfCedible but is NOT cedible".toString())
            }
        }

        then: "no non-cedible document carries a cedible PDF (or there are no such rows)"
        offenders.isEmpty()
    }

    // ==================== Helper methods ====================

    /** Create a FiscalTaxDocument fixture directly (no EECA fires on FiscalTaxDocument create).
        formaPagoEnumId and shipmentId are optional (pass null to omit). */
    private String makeFtd(String ftdId, String typeEnumId, int number, String formaPagoEnumId, String shipmentId) {
        Map<String, Object> fields = [
                fiscalTaxDocumentId        : ftdId,
                issuerPartyId              : "CEDTEST-ISSUER",
                issuerPartyIdTypeEnumId    : "PtidNationalTaxId",  // not-null; service default doesn't apply to a direct entity create
                issuerPartyIdValue         : "11111111-1",
                fiscalTaxDocumentTypeEnumId: typeEnumId,
                fiscalTaxDocumentNumber    : number,
        ] as Map<String, Object>
        if (formaPagoEnumId != null) fields.put("formaPagoEnumId", formaPagoEnumId)
        if (shipmentId != null) fields.put("shipmentId", shipmentId)
        ec.entity.makeValue("mchile.dte.FiscalTaxDocument").setAll(fields).create()
        return ftdId
    }

    /** Create a minimal mantle.shipment.Shipment fixture so a guía FiscalTaxDocument's shipmentId FK
        resolves. shipmentId is the only not-null (PK) field on Shipment; shipmentTypeEnumId/statusId are
        nullable and no EECA fires on Shipment create, so an explicit-id setAll(...).create() is safe. */
    private void makeShipment(String shipmentId) {
        ec.entity.makeValue("mantle.shipment.Shipment").setAll([
                shipmentId: shipmentId,
        ]).create()
    }

    /** Create a RefDteTypeShipment ReferenciaDte pointing at a shipmentId (makes a matching guía cedible). */
    private void makeShipmentRef(String referenciaId, String shipmentId) {
        ec.entity.makeValue("mchile.dte.ReferenciaDte").setAll([
                referenciaId        : referenciaId,
                referenciaTypeEnumId: "RefDteTypeShipment",
                shipmentId          : shipmentId,
        ]).create()
    }
}
