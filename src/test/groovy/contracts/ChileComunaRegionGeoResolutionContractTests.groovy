package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `chile-comuna-region-geo-resolution`.
   See runtime/component/MoquiChile/.agent-os/contracts/chile-comuna-region-geo-resolution.yml

   Contract: Chilean comuna (GEOT_MUNICIPALITY) and region (GEOT_REGION) addresses resolve by
   NAME against moqui.basic.GeoAssocAndToDetail filtered by geoTypeEnumId + geoAssocTypeEnumId=
   GAT_REGIONS under geoId='CHL', after applying an alternative-name normalization map. The
   resolved Geo.geoId is the value stored in PostalAddress.stateProvinceGeoId, and reverse
   resolution (geoId -> comuna name) reads that same Geo.

   Finders under test (service/mchile/GeoServices.xml):
   - find#Comuna(comunaName, ignoreCase=true, errorWhenNotFound=true) -> geoId
   - find#Region(regionName, ignoreCase=true) -> geoId   (FIXED 2026-06-22: undefined-var NPE + out-param)
   - get#ComunaFromGeoId(stateProvinceGeoId) -> comuna   (reverse: geoId -> name)

   Seeded examples used (data/AACGeoChileData.xml):
   - Santiago   = CHL_13101 (GEOT_MUNICIPALITY)
   - Coihaique  = CHL_11101 (GEOT_MUNICIPALITY; alt name 'coyhaique' -> 'Coihaique')
   - region "Aysén del General Carlos Ibáñez del Campo" = CHL_11 (GEOT_REGION)

   This is a LIGHT, READ-ONLY class: Chilean geo is seeded; no parties, no mutation, no
   transaction wrapper, no fixtures. Mirrors contracts/FtdSiiActionDeadlineContractTests.groovy:
   - extends spock.lang.Specification; login "john.doe"/"moqui"; disableAuthz(); clearAll() in setup().

   Covers the contract invariants:
   - comuna-resolves-via-municipality-triplet  -> comunaResolvesViaMunicipalityTriplet
   - region-resolves-via-region-triplet         -> regionResolvesViaRegionTriplet
   - alternative-names-normalize-consistently   -> alternativeNamesNormalizeConsistently
   - round-trip-comuna-geoid                    -> roundTripComunaGeoId */

class ChileComunaRegionGeoResolutionContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(ChileComunaRegionGeoResolutionContractTests.class)
    @Shared ExecutionContext ec

    static final String FIND_COMUNA = "mchile.GeoServices.find#Comuna"
    static final String FIND_REGION = "mchile.GeoServices.find#Region"
    static final String GET_COMUNA_FROM_GEOID = "mchile.GeoServices.get#ComunaFromGeoId"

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

    def "comunaResolvesViaMunicipalityTriplet"() {
        when: "a known comuna name is resolved via find#Comuna (GEOT_MUNICIPALITY, GAT_REGIONS, CHL)"
        Map result = ec.service.sync().name(FIND_COMUNA)
                .parameters([comunaName: 'Santiago']).call()

        then: "no error and the seeded comuna geoId is returned"
        !ec.message.hasError()
        result.geoId == 'CHL_13101'
    }

    def "regionResolvesViaRegionTriplet"() {
        when: "a known region name is resolved via find#Region (GEOT_REGION, GAT_REGIONS, CHL)"
        Map result = ec.service.sync().name(FIND_REGION)
                .parameters([regionName: 'Aysén del General Carlos Ibáñez del Campo']).call()

        then: "no error and the seeded region geoId is returned"
        !ec.message.hasError()
        result.geoId == 'CHL_11'
    }

    def "alternativeNamesNormalizeConsistently"() {
        when: "the alternative name and its canonical name are both resolved via find#Comuna"
        // 'coyhaique' -> 'Coihaique' via the shared alternative-name normalization map.
        Map altResult = ec.service.sync().name(FIND_COMUNA)
                .parameters([comunaName: 'coyhaique']).call()
        Map canonicalResult = ec.service.sync().name(FIND_COMUNA)
                .parameters([comunaName: 'Coihaique']).call()

        then: "both normalize to the same seeded comuna geoId"
        !ec.message.hasError()
        altResult.geoId == 'CHL_11101'
        canonicalResult.geoId == 'CHL_11101'
        altResult.geoId == canonicalResult.geoId
    }

    def "roundTripComunaGeoId"() {
        when: "a comuna name resolves to a geoId, reverses to a name, and resolves back to the same geoId"
        String geoId = ec.service.sync().name(FIND_COMUNA)
                .parameters([comunaName: 'Santiago']).call().geoId
        String name = ec.service.sync().name(GET_COMUNA_FROM_GEOID)
                .parameters([stateProvinceGeoId: geoId]).call().comuna
        String geoId2 = ec.service.sync().name(FIND_COMUNA)
                .parameters([comunaName: name]).call().geoId

        then: "forward/reverse resolution is consistent"
        !ec.message.hasError()
        geoId == 'CHL_13101'
        geoId2 == geoId
    }
}
