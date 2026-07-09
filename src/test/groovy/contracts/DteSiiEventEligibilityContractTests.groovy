/*
 * Data-contract Spock test for `dte-sii-event-eligibility`
 * (see MoquiChile/.agent-os/contracts/dte-sii-event-eligibility.yml).
 *
 * Pins the CANONICAL eligibility rule for received-DTE SII acceptance/reclamo events so that neither
 * the moit on-demand path (enviar#ReclamoAcuse) nor the moit-dte batch path (DteProcessing) can drift
 * from mchile.sii.dte.DteCommServices.get#DteSiiEventEligibility.
 *
 * Method names MUST match the `invariants[].test` refs in the contract YAML (validateContracts checks).
 * All fixtures are created inside the per-test transaction and rolled back (cleanup) — nothing persists.
 *
 * Run: ./gradlew cleanDb load -Ptypes=<project types incl. moit-test>
 *      ./gradlew :runtime:component:MoquiChile:test
 * NOTE: status is `documented`, not `enforced` — verify this is green (and wire MoquiChile's
 *       validateContracts gate via /contract-bootstrap) before flipping the contract to enforced.
 */

package contracts

import spock.lang.Specification
import spock.lang.Shared

import org.moqui.context.ExecutionContext
import org.moqui.Moqui

import java.sql.Timestamp

class DteSiiEventEligibilityContractTests extends Specification {

    @Shared ExecutionContext ec
    @Shared int folioSeq = 1000   // unique folio per makeDte — FiscalTaxDocument has a UNIQUE index on (issuerPartyIdValue, type, number)

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
    }
    def cleanupSpec() { /* MoquiChileSuite owns ECF teardown */ }

    def setup() { ec.artifactExecution.disableAuthz(); ec.transaction.begin(null) }
    def cleanup() {
        if (ec.message.hasError()) ec.message.clearErrors()
        ec.transaction.rollback("DteSiiEventEligibilityContractTests cleanup", null)
        ec.artifactExecution.enableAuthz()
    }

    // Create a received FiscalTaxDocument (+ Attributes) fixture; returns its id. Rolled back in cleanup.
    private String makeDte(Map opts) {
        // FiscalTaxDocument.issuerPartyId is NOT-NULL (FK to Party); the eligibility read only needs a
        // valid party to satisfy the FK, so ensure a bare issuer Party exists (created inside the
        // per-test transaction, rolled back in cleanup).
        String issuerPartyId = 'DTE_ELIG_TEST_ISSUER'
        if (ec.entity.find("mantle.party.Party").condition("partyId", issuerPartyId).disableAuthz().one() == null) {
            ec.entity.makeValue("mantle.party.Party").setAll([partyId: issuerPartyId, partyTypeEnumId: 'PtyOrganization']).create()
        }
        def dte = ec.entity.makeValue("mchile.dte.FiscalTaxDocument").setAll([
                statusId                   : 'Ftd-Issued',
                issuerPartyId              : issuerPartyId,
                issuerPartyIdTypeEnumId    : 'PtidNationalTaxId',
                issuerPartyIdValue         : '76000000-0',
                fiscalTaxDocumentTypeEnumId: opts.type ?: 'Ftdt-33',
                fiscalTaxDocumentNumber    : (opts.folio ?: (++folioSeq)) as Long,
                date                       : ec.user.nowTimestamp,
                formaPagoEnumId            : opts.formaPago ?: 'Ftdfp-Credito',
                sentRecStatusId            : opts.sentRec ?: 'Ftd-SentRec'
        ]).setSequencedIdPrimary()
        dte.create()
        // Attributes carry fechaRecepcionSii; the FechaLimiteAccionSii EECA derives fechaLimiteAccionSii.
        if (opts.containsKey('recepcion')) {
            ec.entity.makeValue("mchile.dte.FiscalTaxDocumentAttributes").setAll([
                    fiscalTaxDocumentId: dte.fiscalTaxDocumentId,
                    fechaRecepcionSii  : opts.recepcion
            ]).create()
        }
        return dte.fiscalTaxDocumentId
    }

    private Map eligibility(String id) {
        return ec.service.sync().name("mchile.sii.dte.DteCommServices.get#DteSiiEventEligibility")
                .parameters([fiscalTaxDocumentId: id]).disableAuthz().call()
    }

    // 1. INVARIANT — the vocabulary is seeded and the canonical read is defined with the documented shape.
    def "coreInvariant"() {
        when: "we collect the vocabularies the rule set and the receiver-response mapping depend on"
        def reclamoEvents = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumTypeId", "SiiDte-Aceptacion_Reclamo").disableAuthz().useCache(false).list()*.enumId as Set
        def statusItems = ec.entity.find("moqui.basic.StatusItem")
                .condition("statusId", "in", ['Ftd-ReceiverAccept', 'Ftd-ReceiverReject']).disableAuthz().list()*.statusId as Set
        def docTypes = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumId", "in", ['Ftdt-33', 'Ftdt-34', 'Ftdt-43']).disableAuthz().list()*.enumId as Set
        def formaPagos = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumId", "in", ['Ftdfp-Contado', 'Ftdfp-Gratuita']).disableAuthz().list()*.enumId as Set
        and: "the canonical read service is defined"
        def sd = ec.service.getServiceDefinition("mchile.sii.dte.DteCommServices.get#DteSiiEventEligibility")

        then: "all rule-set inputs are seeded and the canonical read exists with the documented out-params"
        reclamoEvents.containsAll(['Siidterc-ReclamoContDoc', 'Siidterc-ReclamoFaltaParcial',
                                   'Siidterc-ReclamoFaltaTotal', 'Siidterc-Acepta', 'Siidterc-RecepcionConforme'])
        statusItems == ['Ftd-ReceiverAccept', 'Ftd-ReceiverReject'] as Set
        docTypes == ['Ftdt-33', 'Ftdt-34', 'Ftdt-43'] as Set
        formaPagos == ['Ftdfp-Contado', 'Ftdfp-Gratuita'] as Set
        sd != null
        sd.getOutParameterNames().containsAll(['eligible', 'reason', 'reasonCode'])
    }

    // 2. RULE SET — one crafted DTE per dimension pins the canonical verdict (first-failing-rule-wins order).
    def "ruleSet"() {
        given: "a reception date well within the 8-day plazo, and one long past it"
        Timestamp recent = ec.user.nowTimestamp
        Timestamp old = new Timestamp(ec.user.nowTimestamp.time - 30L * 24 * 60 * 60 * 1000)

        expect: "each fixture yields the documented reasonCode / eligibility"
        eligibility(makeDte([type: 'Ftdt-56', recepcion: recent])).reasonCode == 'WrongType'
        eligibility(makeDte([type: 'Ftdt-33', formaPago: 'Ftdfp-Contado', recepcion: recent])).reasonCode == 'ContadoOGratuito'
        eligibility(makeDte([type: 'Ftdt-33', formaPago: 'Ftdfp-Gratuita', recepcion: recent])).reasonCode == 'ContadoOGratuito'
        eligibility(makeDte([type: 'Ftdt-33', recepcion: old])).reasonCode == 'PlazoVencido'
        eligibility(makeDte([type: 'Ftdt-33', sentRec: 'Ftd-ReceiverAccept', recepcion: recent])).reasonCode == 'YaAccionada'

        and: "a conforming DTE (right type, credit, within plazo, not yet actioned) is eligible"
        def okOut = eligibility(makeDte([type: 'Ftdt-33', formaPago: 'Ftdfp-Credito', sentRec: 'Ftd-SentRec', recepcion: recent]))
        okOut.eligible == true
        okOut.reasonCode == null
    }

    // 3. WRITER EQUIVALENCE — the canonical writer refuses an ineligible DTE and leaves status unchanged.
    def "writerRoutesThroughCanonicalRead"() {
        given: "a DTE that is ineligible (pagado al contado)"
        String id = makeDte([type: 'Ftdt-33', formaPago: 'Ftdfp-Contado', sentRec: 'Ftd-SentRec', recepcion: ec.user.nowTimestamp])

        when: "we attempt to send a reclamo through the canonical writer"
        ec.service.sync().name("mchile.sii.dte.DteCommServices.enviar#ReclamoAcuse")
                .parameters([fiscalTaxDocumentId: id, eventTypeEnumId: 'Siidterc-ReclamoContDoc']).disableAuthz().call()

        then: "the writer errored via the eligibility guard — proving it routed through get#DteSiiEventEligibility"
        // enviar#ReclamoAcuse calls get#DteSiiEventEligibility first and `return error` BEFORE any SII call
        // or sentRecStatusId write, so the status is unchanged by construction. That `return error` marks the
        // ambient tx rollback-only, so we assert on the guard's error message rather than re-reading the DB
        // (a same-tx read would fail with "transaction not in operable status").
        ec.message.hasError()
        ec.message.getErrors().any { it.contains('No es posible enviar el evento') }

        cleanup: "swallow the expected service error so it doesn't fail the spec"
        ec.message.clearErrors()
    }
}
