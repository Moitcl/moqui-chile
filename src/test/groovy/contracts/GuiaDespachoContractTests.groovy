package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityList
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `guia-despacho-fiscal-document-extension`.
   See runtime/component/MoquiChile/.agent-os/contracts/guia-despacho-fiscal-document-extension.yml

   Contract: mchile.dte.GuiaDespacho is a 1:1 extension of mchile.dte.FiscalTaxDocument (shared PK
   fiscalTaxDocumentId) that adds the SII guia-de-despacho fields:
   - indTrasladoEnumId resolves to an Enumeration of enumTypeId 'IndTraslado' (seeded -1..-9 in
     entity/EntityExtensions.xml)
   - anulacionEnumId resolves to an Enumeration of enumTypeId 'AnulacionGuiaDespachoType'
     (seeded Agdt* in entity/DteEntities.xml seed-data)
   - a "sale" guia (indTraslado 1 = operación constituye venta, 9 = venta para exportación) carries
     facturaFiscalTaxDocumentId (the invoice DTE that the sale generates)
   - every GuiaDespacho row extends a FiscalTaxDocument of a guia type (Ftdt-52 / Ftdt-50)

   READ-ONLY over seeds + loaded rows — no per-test transaction needed. The seed-domain assertions
   are concrete; the per-row assertions are vacuous-safe (collect violations, assert empty) so the
   contract holds whether or not the test DB contains GuiaDespacho rows.

   NOTE on the FiscalTaxDocument type field: verified against entity/DteEntities.xml — the field is
   `fiscalTaxDocumentTypeEnumId` (alias-all'd into GuiaDespachoDetails as DTE), NOT `typeEnumId`.

   Covers the contract invariants:
   - ind-traslado-enum-domain -> indTrasladoEnumIdIsIndTrasladoEnum
   - anulacion-enum-domain     -> anulacionEnumIdIsAnulacionType
   - sale-guia-requires-invoice -> saleGuiaRequiresInvoiceId
   - one-to-one-with-ftd        -> guiaDespachoExtendsFiscalTaxDocument

   Mirrors contracts/SiiReceptionEstadoCodesContractTests.groovy:
   - extends spock.lang.Specification; login "john.doe"/"moqui"; disableAuthz(); clearAll() in setup() */

class GuiaDespachoContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(GuiaDespachoContractTests.class)
    @Shared ExecutionContext ec

    static final List GUIA_TYPES = ['Ftdt-52', 'Ftdt-50']
    static final List SALE_IND_TRASLADO = ['IndTraslado-1', 'IndTraslado-9']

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
    }

    private EntityValue enumeration(String enumId) {
        return ec.entity.find("moqui.basic.Enumeration").condition("enumId", enumId).one()
    }

    def "indTrasladoEnumIdIsIndTrasladoEnum"() {
        when: "the IndTraslado domain endpoints are read"
        EntityValue ind1 = enumeration('IndTraslado-1')
        EntityValue ind9 = enumeration('IndTraslado-9')

        then: "both are seeded Enumerations of enumTypeId 'IndTraslado'"
        ind1 != null
        ind1.enumTypeId == 'IndTraslado'
        ind9 != null
        ind9.enumTypeId == 'IndTraslado'

        when: "every GuiaDespacho.indTrasladoEnumId is resolved against the Enumeration table"
        EntityList rows = ec.entity.find("mchile.dte.GuiaDespacho")
                .condition("indTrasladoEnumId", "is-not-null", null).list()
        List violations = []
        rows.each { EntityValue gd ->
            EntityValue en = enumeration(gd.indTrasladoEnumId as String)
            if (en == null || en.enumTypeId != 'IndTraslado') {
                violations.add("GuiaDespacho ${gd.fiscalTaxDocumentId} indTrasladoEnumId=${gd.indTrasladoEnumId} is not an IndTraslado Enumeration".toString())
            }
        }

        then: "no row references a non-IndTraslado enum (vacuous if no rows)"
        violations.isEmpty()
    }

    def "anulacionEnumIdIsAnulacionType"() {
        when: "the AnulacionGuiaDespachoType domain endpoints are read"
        EntityValue pre = enumeration('AgdtAnuladoPreEnvioSii')
        EntityValue post = enumeration('AgdtAnuladoPostEnvioSii')
        EntityValue parcial = enumeration('AgdtRecepcionParcial')

        then: "all three are seeded Enumerations of enumTypeId 'AnulacionGuiaDespachoType'"
        pre != null
        pre.enumTypeId == 'AnulacionGuiaDespachoType'
        post != null
        post.enumTypeId == 'AnulacionGuiaDespachoType'
        parcial != null
        parcial.enumTypeId == 'AnulacionGuiaDespachoType'

        when: "every GuiaDespacho.anulacionEnumId is resolved against the Enumeration table"
        EntityList rows = ec.entity.find("mchile.dte.GuiaDespacho")
                .condition("anulacionEnumId", "is-not-null", null).list()
        List violations = []
        rows.each { EntityValue gd ->
            EntityValue en = enumeration(gd.anulacionEnumId as String)
            if (en == null || en.enumTypeId != 'AnulacionGuiaDespachoType') {
                violations.add("GuiaDespacho ${gd.fiscalTaxDocumentId} anulacionEnumId=${gd.anulacionEnumId} is not an AnulacionGuiaDespachoType Enumeration".toString())
            }
        }

        then: "no row references a non-Anulacion enum (vacuous if no rows)"
        violations.isEmpty()
    }

    def "saleGuiaRequiresInvoiceId"() {
        when: "every sale GuiaDespacho (indTraslado 1 or 9) is examined for its generated invoice DTE"
        EntityList rows = ec.entity.find("mchile.dte.GuiaDespacho")
                .condition("indTrasladoEnumId", "in", SALE_IND_TRASLADO).list()
        List violations = []
        rows.each { EntityValue gd ->
            if (gd.facturaFiscalTaxDocumentId == null) {
                violations.add("Sale GuiaDespacho ${gd.fiscalTaxDocumentId} (indTraslado=${gd.indTrasladoEnumId}) has no facturaFiscalTaxDocumentId".toString())
            }
        }

        then: "every sale guia carries its invoice DTE id (vacuous if none)"
        violations.isEmpty()
    }

    def "saleGuiaTrasladoGuardRejectsAndAccepts"() {
        // F9: the extracted validate#GuiaDespachoTraslado makes the sale-requires-invoice rule
        // independently unit-testable (no CAF/cert DTE-generation fixtures needed). A guía with no
        // indTraslado, or a SALE traslado (IndTraslado-1 / IndTraslado-9) without an invoiceId, is
        // rejected; a sale traslado WITH an invoice and a non-sale traslado are accepted.
        // (Data-driven so each combination runs isolated — a rejected case's rollback can't poison the
        // next; the validator has no out-params, so the .call() lives in a when: block, not an assertion.)
        when: "the guard validates a traslado/invoice combination"
        ec.message.clearAll()
        ec.service.sync().name("mchile.sii.dte.DteInternalServices.validate#GuiaDespachoTraslado")
            .parameters([indTrasladoEnumId: ind, invoiceId: inv]).call()
        boolean errored = ec.message.hasError()
        ec.message.clearAll()

        then: "it errors iff the combination is invalid"
        errored == expectError

        where:
        ind             | inv          || expectError
        null            | null         || true
        'IndTraslado-1' | null         || true
        'IndTraslado-9' | null         || true
        'IndTraslado-1' | 'INV_TEST_1' || false
        'IndTraslado-2' | null         || false
    }

    def "guiaDespachoExtendsFiscalTaxDocument"() {
        when: "the canonical GuiaDespachoDetails read view is queried for present-guia rows"
        // GuiaDespachoDetails LEFT-joins GuiaDespacho onto FiscalTaxDocument; filter to rows where
        // the GuiaDespacho member is actually present (PK alias-all'd from GUIADESPACHO).
        EntityList details = ec.entity.find("mchile.dte.GuiaDespachoDetails")
                .condition("fiscalTaxDocumentId", "is-not-null", null).list()

        and: "and, independently, every GuiaDespacho row is resolved to its FiscalTaxDocument"
        EntityList guias = ec.entity.find("mchile.dte.GuiaDespacho").list()
        List violations = []
        guias.each { EntityValue gd ->
            EntityValue ftd = ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("fiscalTaxDocumentId", gd.fiscalTaxDocumentId).one()
            if (ftd == null) {
                violations.add("GuiaDespacho ${gd.fiscalTaxDocumentId} has no FiscalTaxDocument".toString())
            } else if (!(ftd.fiscalTaxDocumentTypeEnumId in GUIA_TYPES)) {
                violations.add("GuiaDespacho ${gd.fiscalTaxDocumentId} extends FiscalTaxDocument of type ${ftd.fiscalTaxDocumentTypeEnumId} (expected one of ${GUIA_TYPES})".toString())
            }
        }

        then: "the canonical read view is queryable and every guia extends a guia-type FiscalTaxDocument"
        details != null
        violations.isEmpty()
    }
}
