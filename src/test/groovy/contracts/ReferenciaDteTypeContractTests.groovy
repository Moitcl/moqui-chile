package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Date

/* Data-contract test for `referencia-dte-type-discriminator`.
   See runtime/component/MoquiChile/.agent-os/contracts/referencia-dte-type-discriminator.yml

   Contract: mchile.dte.ReferenciaDte.referenciaTypeEnumId (Enumeration enumTypeId=ReferenciaDteType)
   is the discriminator selecting which referenced-document FK is populated on the persisted row:
     RefDteTypeInvoice           -> invoiceId
     RefDteTypeFiscalTaxDocument -> fiscalTaxDocumentId
     RefDteTypeShipment          -> shipmentId
     RefDteTypeOrder             -> orderId (+ orderPartSeqId)
   RefDteTypeFactura is IN-MEMORY-ONLY and must never be persisted.
   Enums seeded in entity/DteEntities.xml:460-467.

   The four canonical writers (service/mchile/sii/dte/DteReferenceServices.xml) each hardcode their
   discriminator and entity-find their target FK (the target row must EXIST):
     add#InvoiceReference     -> RefDteTypeInvoice            (:57; finds mantle.account.invoice.Invoice by invoiceId)
     add#NotaDebitoReference  -> RefDteTypeFiscalTaxDocument  (:86; finds mchile.dte.FiscalTaxDocument by fiscalTaxDocumentId)
     add#ShipmentReference    -> RefDteTypeShipment           (:119; finds mantle.shipment.Shipment by shipmentId)
     add#OrderReference       -> RefDteTypeOrder              (:146; finds mantle.order.OrderPart by orderId+orderPartSeqId)
   Invoice/NotaDebito/Shipment also call verify#Rut on rutEmisorFolio (must be a valid mod-11 RUT);
   OrderReference does NOT verify a RUT.

   This class MUTATES (it creates ReferenciaDte rows and target fixtures), so it uses a per-test
   transaction: setup() begins, cleanup() rolls back (rollback takes String, Throwable). Mirrors
   contracts/FtdSiiActionDeadlineContractTests.groovy (login john.doe/moqui; disableAuthz; clearAll).

   Sequence bases unique to this class (free bands; existing bases avoid 90000/95000/96000/97000/98000):
     mchile.dte.ReferenciaDte           -> 64000
     mchile.dte.FiscalTaxDocument       -> 64100
     mantle.account.invoice.Invoice     -> 64200
     mantle.party.Party                 -> 64300
     mantle.shipment.Shipment           -> 64400
     mantle.order.OrderHeader           -> 64500
   Valid RUTs unique to this class (verified in src/test/groovy/General/RutTests.groovy):
     13252311-8, 76514104-4

   Covers the contract invariants:
   - refdte-discriminator-enumtype   -> discriminatorResolvesUnderReferenciaDteType
   - refdte-fk-matches-discriminator -> populatedFkMatchesDiscriminator
   - refdte-writers-set-discriminator -> writersSetCorrectDiscriminator */

class ReferenciaDteTypeContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(ReferenciaDteTypeContractTests.class)
    @Shared ExecutionContext ec

    static final String ADD_INVOICE = "mchile.sii.dte.DteReferenceServices.add#InvoiceReference"
    static final String ADD_NOTADEBITO = "mchile.sii.dte.DteReferenceServices.add#NotaDebitoReference"
    static final String ADD_SHIPMENT = "mchile.sii.dte.DteReferenceServices.add#ShipmentReference"
    static final String ADD_ORDER = "mchile.sii.dte.DteReferenceServices.add#OrderReference"

    static final String VALID_RUT = "13252311-8"

    static final List<String> PERSISTED_ENUMS = [
            'RefDteTypeInvoice', 'RefDteTypeFiscalTaxDocument', 'RefDteTypeShipment', 'RefDteTypeOrder']

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()

        ec.entity.tempSetSequencedIdPrimary("mchile.dte.ReferenciaDte", 64000, 100)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 64100, 100)
        ec.entity.tempSetSequencedIdPrimary("mantle.account.invoice.Invoice", 64200, 100)
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 64300, 100)
        ec.entity.tempSetSequencedIdPrimary("mantle.shipment.Shipment", 64400, 100)
        ec.entity.tempSetSequencedIdPrimary("mantle.order.OrderHeader", 64500, 100)
    }

    def cleanupSpec() {
        ec.entity.tempResetSequencedIdPrimary("mchile.dte.ReferenciaDte")
        ec.entity.tempResetSequencedIdPrimary("mchile.dte.FiscalTaxDocument")
        ec.entity.tempResetSequencedIdPrimary("mantle.account.invoice.Invoice")
        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")
        ec.entity.tempResetSequencedIdPrimary("mantle.shipment.Shipment")
        ec.entity.tempResetSequencedIdPrimary("mantle.order.OrderHeader")
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.transaction.rollback("test cleanup", null)
    }

    // ---- fixture helpers --------------------------------------------------------------------

    /** A throwaway organization party to anchor invoices/orders. */
    private String createParty() {
        Map r = ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyTypeEnumId: 'PtyOrganization']).disableAuthz().call()
        assert !ec.message.hasError() : "create#mantle.party.Party raised: ${ec.message.errorsString}"
        return r.partyId as String
    }

    /** A minimal sales Invoice whose row exists (so add#InvoiceReference's entity-find-one passes). */
    private String createInvoice() {
        String fromP = createParty()
        String toP = createParty()
        Map r = ec.service.sync().name("mantle.account.InvoiceServices.create#Invoice")
                .parameters([fromPartyId: fromP, toPartyId: toP,
                             invoiceTypeEnumId: 'InvoiceSales', currencyUomId: 'CLP']).disableAuthz().call()
        assert !ec.message.hasError() : "create#Invoice raised: ${ec.message.errorsString}"
        return r.invoiceId as String
    }

    /** A minimal FiscalTaxDocument (the not-null fields only). EECA disabled for the create to keep
     *  it self-contained (mirrors FtdSiiActionDeadlineContractTests). issuerPartyIdValue is a valid RUT. */
    private String createFtd() {
        ec.artifactExecution.disableEntityEca()
        Map r = ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                .parameters([issuerPartyId: 'TEST-REFDTE-ISSUER',
                             issuerPartyIdTypeEnumId: 'PtidNationalTaxId',
                             issuerPartyIdValue: '11111111-1',
                             fiscalTaxDocumentTypeEnumId: 'Ftdt-33',
                             fiscalTaxDocumentNumber: 1]).disableAuthz().call()
        ec.artifactExecution.enableEntityEca()
        assert !ec.message.hasError() : "create#FiscalTaxDocument raised: ${ec.message.errorsString}"
        return r.fiscalTaxDocumentId as String
    }

    /** A minimal Shipment whose row exists (so add#ShipmentReference's entity-find-one passes). */
    private String createShipment() {
        Map r = ec.service.sync().name("create#mantle.shipment.Shipment")
                .parameters([shipmentTypeEnumId: 'ShpTpSales']).disableAuthz().call()
        assert !ec.message.hasError() : "create#Shipment raised: ${ec.message.errorsString}"
        return r.shipmentId as String
    }

    /** A minimal OrderHeader + OrderPart (so add#OrderReference's entity-find-one on OrderPart passes). */
    private Map createOrderPart() {
        Map oh = ec.service.sync().name("create#mantle.order.OrderHeader")
                .parameters([statusId: 'OrderOpen']).disableAuthz().call()
        assert !ec.message.hasError() : "create#OrderHeader raised: ${ec.message.errorsString}"
        String orderId = oh.orderId as String
        ec.service.sync().name("create#mantle.order.OrderPart")
                .parameters([orderId: orderId, orderPartSeqId: '01']).disableAuthz().call()
        assert !ec.message.hasError() : "create#OrderPart raised: ${ec.message.errorsString}"
        return [orderId: orderId, orderPartSeqId: '01']
    }

    /** Reload a persisted ReferenciaDte row by referenciaId. */
    private EntityValue loadRef(String referenciaId) {
        return ec.entity.find("mchile.dte.ReferenciaDte").condition("referenciaId", referenciaId).one()
    }

    // ---- writer invocations -----------------------------------------------------------------

    private String addInvoiceRef() {
        Map r = ec.service.sync().name(ADD_INVOICE)
                .parameters([invoiceId: createInvoice(), folio: '1001', rutEmisorFolio: VALID_RUT,
                             fiscalTaxDocumentTypeEnumId: 'Ftdt-33', fecha: Date.valueOf('2026-04-01')])
                .disableAuthz().call()
        assert !ec.message.hasError() : "add#InvoiceReference raised: ${ec.message.errorsString}"
        return r.referenciaId as String
    }

    private String addNotaDebitoRef() {
        Map r = ec.service.sync().name(ADD_NOTADEBITO)
                .parameters([fiscalTaxDocumentId: createFtd(), folio: '1002', rutEmisorFolio: VALID_RUT,
                             fiscalTaxDocumentTypeEnumId: 'Ftdt-33', fecha: Date.valueOf('2026-04-02')])
                .disableAuthz().call()
        assert !ec.message.hasError() : "add#NotaDebitoReference raised: ${ec.message.errorsString}"
        return r.referenciaId as String
    }

    private String addShipmentRef() {
        Map r = ec.service.sync().name(ADD_SHIPMENT)
                .parameters([shipmentId: createShipment(), folio: '1003', rutEmisorFolio: VALID_RUT,
                             fiscalTaxDocumentTypeEnumId: 'Ftdt-52', fecha: Date.valueOf('2026-04-03'),
                             codigoReferenciaEnumId: 'MCHRefDteCodeAnula'])
                .disableAuthz().call()
        assert !ec.message.hasError() : "add#ShipmentReference raised: ${ec.message.errorsString}"
        return r.referenciaId as String
    }

    private String addOrderRef() {
        Map op = createOrderPart()
        Map r = ec.service.sync().name(ADD_ORDER)
                .parameters([orderId: op.orderId, orderPartSeqId: op.orderPartSeqId, folio: '1004',
                             fiscalTaxDocumentTypeEnumId: 'Ftdt-33', fecha: Date.valueOf('2026-04-04')])
                .disableAuthz().call()
        assert !ec.message.hasError() : "add#OrderReference raised: ${ec.message.errorsString}"
        return r.referenciaId as String
    }

    // ---- tests ------------------------------------------------------------------------------

    def "discriminatorResolvesUnderReferenciaDteType"() {
        given: "the four persisted discriminator enumIds exist under enumTypeId ReferenciaDteType"
        // Gives the test teeth: the seeded set the persisted invariant relies on really is present.
        for (String enumId in PERSISTED_ENUMS) {
            EntityValue en = ec.entity.find("moqui.basic.Enumeration").condition("enumId", enumId).one()
            assert en != null : "Enumeration ${enumId} is not seeded"
            assert en.enumTypeId == 'ReferenciaDteType' : "${enumId} is not under ReferenciaDteType"
        }

        when: "a ReferenciaDte is created via the add#InvoiceReference writer"
        String referenciaId = addInvoiceRef()

        then: "the persisted row's discriminator resolves to a ReferenciaDteType Enumeration, not RefDteTypeFactura"
        !ec.message.hasError()
        EntityValue ref = loadRef(referenciaId)
        ref != null
        ref.referenciaTypeEnumId != null
        ref.referenciaTypeEnumId != 'RefDteTypeFactura'
        EntityValue refEnum = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumId", ref.referenciaTypeEnumId).one()
        refEnum != null
        refEnum.enumTypeId == 'ReferenciaDteType'
    }

    def "populatedFkMatchesDiscriminator"() {
        when: "an Invoice reference is created"
        EntityValue invRef = loadRef(addInvoiceRef())

        then: "invoiceId is the only populated target FK"
        invRef.referenciaTypeEnumId == 'RefDteTypeInvoice'
        invRef.invoiceId != null
        invRef.fiscalTaxDocumentId == null
        invRef.shipmentId == null
        invRef.orderId == null

        when: "a NotaDebito (FiscalTaxDocument) reference is created"
        EntityValue ftdRef = loadRef(addNotaDebitoRef())

        then: "fiscalTaxDocumentId is the populated target FK under RefDteTypeFiscalTaxDocument"
        // (fiscalTaxDocumentId is overloaded owner/target on this entity; for this writer it is the target.)
        ftdRef.referenciaTypeEnumId == 'RefDteTypeFiscalTaxDocument'
        ftdRef.fiscalTaxDocumentId != null
        ftdRef.invoiceId == null
        ftdRef.shipmentId == null
        ftdRef.orderId == null

        when: "a Shipment reference is created"
        EntityValue shpRef = loadRef(addShipmentRef())

        then: "shipmentId is the only populated target document FK"
        shpRef.referenciaTypeEnumId == 'RefDteTypeShipment'
        shpRef.shipmentId != null
        shpRef.invoiceId == null
        shpRef.orderId == null

        when: "an Order reference is created"
        EntityValue ordRef = loadRef(addOrderRef())

        then: "orderId (+orderPartSeqId) is the populated target FK and the others are null"
        ordRef.referenciaTypeEnumId == 'RefDteTypeOrder'
        ordRef.orderId != null
        ordRef.orderPartSeqId != null
        ordRef.invoiceId == null
        ordRef.fiscalTaxDocumentId == null
        ordRef.shipmentId == null
    }

    def "writersSetCorrectDiscriminator"() {
        when: "each of the four add#*Reference writers creates a row"
        Map<String, String> created = [
                'RefDteTypeInvoice'          : addInvoiceRef(),
                'RefDteTypeFiscalTaxDocument': addNotaDebitoRef(),
                'RefDteTypeShipment'         : addShipmentRef(),
                'RefDteTypeOrder'            : addOrderRef()]

        then: "every created row carries a non-null discriminator equal to its writer's expected value"
        !ec.message.hasError()
        created.every { String expectedEnumId, String referenciaId ->
            EntityValue ref = loadRef(referenciaId)
            ref != null && ref.referenciaTypeEnumId != null && ref.referenciaTypeEnumId == expectedEnumId
        }
    }

    def "shipmentReferenceAllowsNullCodigoReferenciaForInformationalNotes"() {
        // Regression test for #107535: create#ShipmentMemo (moit-erp) calls add#ShipmentReference
        // for purely informational traslado notes (chofer/patente/transportista) with no RUT emisor
        // and no codigoReferenciaEnumId -- the real call shape used by that caller, which the other
        // addShipmentRef() fixture (always passing codigoReferenciaEnumId + a valid RUT) never exercised.
        // codigoReferenciaEnumId must stay optional (not required="true") and rutEmisorFolio-less calls
        // must not blow up on verify#Rut -- see dte-codigo-referencia.yml forbidden_writes.

        given: "a shipment to attach an informational traslado reference to"
        String shipmentId = createShipment()

        when: "add#ShipmentReference is called the way create#ShipmentMemo does: folio, Ftdt-803, no rutEmisorFolio, no codigoReferenciaEnumId"
        Map r = ec.service.sync().name(ADD_SHIPMENT)
                .parameters([shipmentId: shipmentId, folio: 1, fiscalTaxDocumentTypeEnumId: 'Ftdt-803',
                             fecha: Date.valueOf('2026-04-05'), razonReferencia: 'Transporta Juan Perez'])
                .disableAuthz().call()

        then: "it succeeds and persists a RefDteTypeShipment row with codigoReferenciaEnumId left null"
        !ec.message.hasError()
        EntityValue ref = loadRef(r.referenciaId as String)
        ref != null
        ref.referenciaTypeEnumId == 'RefDteTypeShipment'
        ref.shipmentId == shipmentId
        ref.codigoReferenciaEnumId == null

        and: "the generation-side mapping (MoquiDTEUtils.prepareReferences) omits the codigo key entirely, so CodRef is never emitted (SII DTE_v10 Referencia/CodRef minOccurs=0)"
        Map prepared = cl.moit.dte.MoquiDTEUtils.prepareReferences(ec, [ref], '11111111-1', '52')
        List preparedReferencias = prepared.referenciaList as List
        preparedReferencias.size() == 1
        !((Map) preparedReferencias[0]).containsKey('codigo')
    }
}
