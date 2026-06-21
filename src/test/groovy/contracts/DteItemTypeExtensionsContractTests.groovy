package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityList
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `dte-item-type-extensions`.
   See runtime/component/MoquiChile/.agent-os/contracts/dte-item-type-extensions.yml

   Contract: the DTE-specific ItemType enum vocabulary that composes a DTE detail line —
   structural markers (ItemDteRoundingAdjust, ItemDetailedDescription,
   ItemLiquidacionDocumentDetail, ItemVatRetention) plus the TaxCodesChileSales "Otros
   Impuestos" family (parentEnumId='ItemTCChlDte', enumCode = SII Otros-Impuestos numeric code).

   Finder under test: mchile.sii.dte.DteInternalServices.get#DteItemTypeByCode
     in : impuestoCode
     out: enumId, enumCode

   These are READ-ONLY seed assertions plus a pure finder exercise: no row mutation, no DTE
   generation, no external systems — so NO fixtures and NO per-test transaction are needed.

   Covers the contract invariants:
   - marker-enums-seeded         -> markerItemTypesSeeded
   - taxcode-family-has-sii-code -> taxCodeFamilyHasSiiCode
   - inbound-code-resolves-unique -> inboundCodeResolvesUnique

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/SiiReceptionEstadoCodesContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() in setupSpec(), clearAll() in setup(), ec.destroy() in cleanupSpec() */

class DteItemTypeExtensionsContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteItemTypeExtensionsContractTests.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE).
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
    }

    def "markerItemTypesSeeded"() {
        when: "each DTE structural marker ItemType is read from the seed"
        List<String> markers = ['ItemDteRoundingAdjust', 'ItemDetailedDescription',
                                'ItemLiquidacionDocumentDetail', 'ItemVatRetention']
        List missing = []
        markers.each { String enumId ->
            EntityValue enumeration = ec.entity.find("moqui.basic.Enumeration")
                    .condition("enumId", enumId).one()
            if (enumeration == null) missing.add("${enumId} (no Enumeration row)".toString())
            else if (enumeration.enumTypeId != 'ItemType') missing.add("${enumId} enumTypeId=${enumeration.enumTypeId} (expected ItemType)".toString())
        }

        then: "every marker exists as an enumTypeId='ItemType' Enumeration"
        missing.isEmpty()
    }

    def "taxCodeFamilyHasSiiCode"() {
        when: "the TaxCodesChileSales 'Otros Impuestos' family is read"
        EntityList family = ec.entity.find("moqui.basic.Enumeration")
                .condition("parentEnumId", "ItemTCChlDte").list()
        List defects = []
        family.each { EntityValue ev ->
            if (ev.enumTypeId != 'ItemType') defects.add("${ev.enumId} enumTypeId=${ev.enumTypeId} (expected ItemType)".toString())
            if (ev.enumCode == null || ((String) ev.enumCode).isEmpty()) defects.add("${ev.enumId} enumCode is null/empty (expected SII Otros-Impuestos code)".toString())
        }

        then: "the family is non-empty and every member carries an enumCode and enumTypeId='ItemType'"
        !family.isEmpty()
        defects.isEmpty()
    }

    def "inboundCodeResolvesUnique"() {
        when: "the ItemTCChlDte family is grouped by enumCode and one member is resolved through the finder"
        EntityList family = ec.entity.find("moqui.basic.Enumeration")
                .condition("parentEnumId", "ItemTCChlDte").list()
        // No two members may share the same enumCode (an inbound code must resolve to exactly one enum).
        Map<String, Integer> countByCode = [:]
        family.each { EntityValue ev ->
            String code = (String) ev.enumCode
            countByCode[code] = (countByCode[code] ?: 0) + 1
        }
        List duplicates = countByCode.findAll { code, count -> count != 1 }.collect { "${it.key} -> ${it.value} rows".toString() }

        // Exercise the canonical finder against the first family row's enumCode.
        EntityValue sample = family.first
        String sampleCode = (String) sample.enumCode
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#DteItemTypeByCode")
                .parameters([impuestoCode: sampleCode]).call()

        then: "no duplicate enumCode and the finder resolves the sample code to its enumId"
        duplicates.isEmpty()
        !ec.message.hasError()
        result.enumId == sample.enumId
    }
}
