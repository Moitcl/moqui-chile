package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `shipment-traslado-despacho-sii-indicator`.
   See runtime/component/MoquiChile/.agent-os/contracts/shipment-traslado-despacho-sii-indicator.yml

   Contract: a Shipment's Guía-de-Despacho transport classification is carried by indTrasladoEnumId
   (enumTypeId IndTraslado, seeded IndTraslado-1..9 with enumCode "1".."9") and tipoDespachoEnumId
   (enumTypeId TipoDespacho, seeded TpoDespacho-1..3 with enumCode "1".."3"). The seed lives in
   MoquiChile/entity/EntityExtensions.xml and is the single source of the enumId<->SII-number map.
   The SII numeric meaning lives ONLY in the seeded enumCode column; every writer must reference a
   seeded enumId (never the raw SII number), and the Guía de Despacho emits enumCode through the seed.

   Canonical read: mchile.sii.dte.DteInternalServices.get#SiiCode is the EXISTING generic finder that
   single-sources the enumId -> SII enumCode lookup for ANY SII-coded enumType:
     in : fiscalTaxDocumentTypeEnumId (the enumId), enumTypeId
     out: siiCode (= the Enumeration.enumCode)
   This contract is the IndTraslado / TipoDespacho slice of that finder. (The same finder is also the
   canonical read of the `fiscal-tax-document-type-sii-code` contract for the FiscalTaxDocumentType
   slice — it is intentionally generic over enumTypeId.)

   Covers the contract invariants:
   - written-indicators-are-seeded-enums -> writtenIndicatorsAreSeededEnums
   - guia-emits-seeded-enumcode          -> guiaEmitsSeededEnumCode

   These tests are seed-invariant + pure-finder reads (no entity writes), so no transaction wrapping
   and no fixtures are needed.

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/SiiReceptionEstadoCodesContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() in setupSpec(); clearAll() in setup(); ec.destroy() in cleanupSpec() */

class ShipmentTrasladoDespachoSiiIndicatorContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(ShipmentTrasladoDespachoSiiIndicatorContractTests.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        // init the framework, get the ec
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE); jhp is a
        // dev-only account not present in the test DB. Authorization is disabled below.
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
    }

    private Map siiCode(String enumId, String enumTypeId) {
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#SiiCode")
                .parameters([fiscalTaxDocumentTypeEnumId: enumId, enumTypeId: enumTypeId]).call()
        assert !ec.message.hasError() : "get#SiiCode('${enumId}','${enumTypeId}') raised: ${ec.message.errorsString}"
        return result
    }

    def "writtenIndicatorsAreSeededEnums"() {
        given: "the enumIds writer code assigns onto a Shipment (cross-component moit-erp WMSServices/CRMServices + MoquiChile DteLoadServices defaults)"
        // Derived from the contract YAML (writers hand-type these magic strings with no shared constant):
        //   IndTraslado writer-assigned: 1 (constituye venta), 5 (traslados internos), 6 (otros no venta)
        //   TipoDespacho writer-assigned: 1 (cuenta receptor), 3 (cuenta emisor a otras instalaciones)
        // The generic IndTraslado vocabulary the dropdowns expose is the full 1..9 seeded set.
        Set indTrasladoWriterAssigned = ['IndTraslado-1', 'IndTraslado-5', 'IndTraslado-6'] as Set
        Set tipoDespachoWriterAssigned = ['TpoDespacho-1', 'TpoDespacho-3'] as Set

        when: "the seeded Enumeration ids for each enumType are loaded"
        Set seededIndTraslado = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumTypeId", "IndTraslado").list().collect { it.enumId } as Set
        Set seededTipoDespacho = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumTypeId", "TipoDespacho").list().collect { it.enumId } as Set

        and: "every Shipment row in the DB with a non-null indicator is collected by enumType"
        List<EntityValue> shipments = ec.entity.find("mantle.shipment.Shipment")
                .selectField("shipmentId").selectField("indTrasladoEnumId").selectField("tipoDespachoEnumId")
                .list()
        // Offender-collecting: name the bad value so a failure is self-describing.
        List indOffenders = shipments.findAll { it.indTrasladoEnumId != null && !(it.indTrasladoEnumId in seededIndTraslado) }
                .collect { "shipmentId=${it.shipmentId} indTrasladoEnumId=${it.indTrasladoEnumId}".toString() }
        List tipoOffenders = shipments.findAll { it.tipoDespachoEnumId != null && !(it.tipoDespachoEnumId in seededTipoDespacho) }
                .collect { "shipmentId=${it.shipmentId} tipoDespachoEnumId=${it.tipoDespachoEnumId}".toString() }

        then: "the writer-assigned enumIds are all seeded Enumerations of the matching enumType"
        Set indWriterOffenders = indTrasladoWriterAssigned - seededIndTraslado
        Set tipoWriterOffenders = tipoDespachoWriterAssigned - seededTipoDespacho
        indWriterOffenders.isEmpty()
        tipoWriterOffenders.isEmpty()

        and: "the writer-assigned enumIds each exist as a moqui.basic.Enumeration with the right enumTypeId"
        indTrasladoWriterAssigned.every { String enumId ->
            ec.entity.find("moqui.basic.Enumeration")
                    .condition("enumId", enumId).condition("enumTypeId", "IndTraslado").one() != null
        }
        tipoDespachoWriterAssigned.every { String enumId ->
            ec.entity.find("moqui.basic.Enumeration")
                    .condition("enumId", enumId).condition("enumTypeId", "TipoDespacho").one() != null
        }

        and: "every non-null indicator on a persisted Shipment resolves to a seeded Enumeration of the right type"
        indOffenders.isEmpty()
        tipoOffenders.isEmpty()
    }

    def "guiaEmitsSeededEnumCode"() {
        given: "the seeded Enumeration rows for each transport-indicator enumType"
        List<EntityValue> indTrasladoRows = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumTypeId", "IndTraslado").list()
        List<EntityValue> tipoDespachoRows = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumTypeId", "TipoDespacho").list()

        when: "get#SiiCode is called for every seeded IndTraslado-N and TpoDespacho-N"
        // The emitted SII number MUST be the seeded enumCode (sourced from the seed, never re-derived).
        List mismatches = []
        indTrasladoRows.each { EntityValue row ->
            Map m = siiCode((String) row.enumId, "IndTraslado")
            if (m.siiCode != row.enumCode) mismatches.add("IndTraslado ${row.enumId} siiCode=${m.siiCode} (expected enumCode ${row.enumCode})".toString())
        }
        tipoDespachoRows.each { EntityValue row ->
            Map m = siiCode((String) row.enumId, "TipoDespacho")
            if (m.siiCode != row.enumCode) mismatches.add("TipoDespacho ${row.enumId} siiCode=${m.siiCode} (expected enumCode ${row.enumCode})".toString())
        }

        then: "every seeded enumId emits exactly its seeded enumCode and the expected seed counts exist"
        mismatches.isEmpty()
        indTrasladoRows.size() >= 9
        tipoDespachoRows.size() >= 3
    }
}
