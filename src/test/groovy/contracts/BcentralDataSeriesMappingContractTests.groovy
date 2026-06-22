package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

import java.sql.Timestamp

/* Data-contract test for `bcentral-dataseries-mapping`
   (.agent-os/contracts/bcentral-dataseries-mapping.yml).

   The Banco Central de Chile (BCentral) feed maps each supported currency-to-CLP exchange
   rate to a BCentral originSeriesId (F073.*) under originPartyId='CHLBCENTRAL'. Observations
   land as DataSeriesValue rows keyed by (dataSeriesId, date). Two coupled facts are pinned:

     1. The currency -> F073.* mapping. It is a hardcoded groovy literal inside the canonical
        read mchile.CurrencyServices.get#ExchangerateDataSeriesDetail (CurrencyServices.xml:249-250):
            CLF -> F073.UFF.PRE.Z.D   (Unidad de Fomento, daily)
            CLM -> F073.UTR.PRE.Z.M   (UTM, monthly)
            USD -> F073.TCO.PRE.Z.D   (dolar observado, daily)
        The finder maps the currency to the F073.* id, then entity-find-one's the DataSeries by
        (originSeriesId, originPartyId='CHLBCENTRAL') and ERRORS if absent. The contract enforces
        the mapping by CALLING the finder and asserting the resolved DataSeries' (originSeriesId,
        originPartyId) — the mapping is pinned at the finder boundary, not by reading a row.

     2. The observation shape. DataSeriesValue is uniquely keyed by (dataSeriesId, date)
        (DataCollectionEntities.xml:81-87, both PK fields), value is the BigDecimal observation.

   Three runtime invariants are pinned here:

     - seriesIdResolvesForSupportedCurrencies -> get#ExchangerateDataSeriesDetail resolves CLF/CLM/USD
                                                 (toCurrencyUomId=CLP) to the expected F073.* DataSeries
                                                 under CHLBCENTRAL.
     - originPartyIsCentralBank               -> the CHLBCENTRAL Party is seeded and BCentral DataSeries
                                                 carry originPartyId='CHLBCENTRAL'.
     - observationsKeyedBySeriesAndDate       -> a DataSeriesValue reads back by (dataSeriesId, date) and
                                                 a duplicate (dataSeriesId, date) create fails (PK unique).

   FIXTURE. F073.* DataSeries rows are NOT seeded — they are created at runtime by
   BancoCentralChile.register#Series from the BCentral SOAP feed (BancoCentralChile.xml:165-191),
   which is an external integration boundary and is NOT unit-tested here. So each test that needs a
   DataSeries CREATES its own fixture, mirroring the fields register#Series sets: description,
   frequencyEnumId (MchDsfDaily/MchDsfMonthly), originPartyId='CHLBCENTRAL', originSeriesId. The
   Party CHLBCENTRAL is already seeded (data/DataBase.xml:268). No RUTs/orgs/certs are created.

   DataSeries.dataSeriesId is a sequenced-id PK -> base 86000 (free band; siblings use
   60000-98000 elsewhere). DataSeriesValue PK is natural (dataSeriesId+date) — no sequence.
   This class MUTATES: per-test transaction (setup begin / cleanup rollback), so every created
   DataSeries + DataSeriesValue (and the rollback-only tx left by the duplicate-create assert in
   observationsKeyedBySeriesAndDate) disappears on rollback and never leaks between features.
   Login "john.doe"/"moqui" (shared moit-test user) + disableAuthz(). */

class BcentralDataSeriesMappingContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(BcentralDataSeriesMappingContractTests.class)
    @Shared ExecutionContext ec

    @Shared String CENTRAL_BANK_PARTY_ID = "CHLBCENTRAL"

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()

        ec.entity.tempSetSequencedIdPrimary("mchile.datacollect.DataSeries", 86000, 10)
    }

    def cleanupSpec() {
        ec.entity.tempResetSequencedIdPrimary("mchile.datacollect.DataSeries")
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

    // ==================== Helpers ====================

    /* Create a BCentral DataSeries fixture under CHLBCENTRAL, mirroring the fields
       register#Series sets (BancoCentralChile.xml:174-190). Returns the dataSeriesId. */
    private String createBcentralDataSeries(String originSeriesId, String frequencyEnumId) {
        Map result = ec.service.sync().name("create#mchile.datacollect.DataSeries")
                .parameters([description    : "BCentral test series ${originSeriesId}".toString(),
                             frequencyEnumId : frequencyEnumId,
                             originPartyId   : CENTRAL_BANK_PARTY_ID,
                             originSeriesId  : originSeriesId])
                .call()
        assert !ec.message.hasError()
        return result.dataSeriesId
    }

    // ==================== Contract invariants ====================

    @Unroll
    def "seriesIdResolvesForSupportedCurrencies"() {
        // Invariant bcentral-series-resolves: for toCurrencyUomId=CLP and fromCurrencyUomId in
        // [CLF,CLM,USD], get#ExchangerateDataSeriesDetail resolves the canonical F073.* DataSeries
        // under CHLBCENTRAL. The F073.* rows are not seeded, so we create the fixture first (in the
        // per-test tx — same tx, so the finder's entity-find-one sees it).

        given: "A BCentral DataSeries fixture for the expected F073.* series id"
        String dataSeriesId = createBcentralDataSeries(expectedSeriesId, frequencyEnumId)

        when: "Resolving the data series detail for the currency (to CLP)"
        Map result = ec.service.sync().name("mchile.CurrencyServices.get#ExchangerateDataSeriesDetail")
                .parameters([fromCurrencyUomId: fromCurrencyUomId, toCurrencyUomId: "CLP"])
                .call()

        then: "It resolves without error to the expected F073.* series under CHLBCENTRAL"
        !ec.message.hasError()
        result.dataSeries != null
        result.dataSeries.originSeriesId == expectedSeriesId
        result.dataSeries.originPartyId == CENTRAL_BANK_PARTY_ID
        result.dataSeriesId == dataSeriesId

        where:
        fromCurrencyUomId | expectedSeriesId    | frequencyEnumId
        "CLF"             | "F073.UFF.PRE.Z.D"  | "MchDsfDaily"
        "CLM"             | "F073.UTR.PRE.Z.M"  | "MchDsfMonthly"
        "USD"             | "F073.TCO.PRE.Z.D"  | "MchDsfDaily"
    }

    def "originPartyIsCentralBank"() {
        // Invariant bcentral-origin-party-constant: the CHLBCENTRAL party is seeded and every
        // BCentral-sourced DataSeries carries originPartyId='CHLBCENTRAL'.

        when: "Looking up the seeded central bank party"
        EntityValue party = ec.entity.find("mantle.party.Party")
                .condition("partyId", CENTRAL_BANK_PARTY_ID).one()

        then: "The CHLBCENTRAL party exists"
        party != null

        when: "Creating a BCentral DataSeries fixture and reading it back"
        String dataSeriesId = createBcentralDataSeries("F073.TCO.PRE.Z.D", "MchDsfDaily")
        EntityValue dataSeries = ec.entity.find("mchile.datacollect.DataSeries")
                .condition("dataSeriesId", dataSeriesId).one()

        then: "It carries originPartyId='CHLBCENTRAL'"
        dataSeries != null
        dataSeries.originPartyId == CENTRAL_BANK_PARTY_ID
    }

    def "observationsKeyedBySeriesAndDate"() {
        // Invariant dataseriesvalue-keyed-by-series-and-date: observations are DataSeriesValue rows
        // uniquely keyed by (dataSeriesId, date). We assert the row reads back, then that a second
        // create with the same (dataSeriesId, date) fails (PK uniqueness). The failing create marks
        // the tx rollback-only, so it runs LAST in this isolated feature method (its own per-test tx
        // is rolled back in cleanup) and cannot poison the read-back assert above it.

        given: "A BCentral DataSeries fixture and an observation date"
        String dataSeriesId = createBcentralDataSeries("F073.TCO.PRE.Z.D", "MchDsfDaily")
        Timestamp obsDate = Timestamp.valueOf("2026-01-15 00:00:00")

        when: "Creating a DataSeriesValue observation"
        ec.service.sync().name("create#mchile.datacollect.DataSeriesValue")
                .parameters([dataSeriesId: dataSeriesId, date: obsDate, value: 950.50G])
                .call()

        then: "It reads back by (dataSeriesId, date)"
        !ec.message.hasError()
        EntityValue value = ec.entity.find("mchile.datacollect.DataSeriesValue")
                .condition("dataSeriesId", dataSeriesId).condition("date", obsDate).one()
        value != null
        (value.value as BigDecimal).compareTo(950.50G) == 0

        when: "Creating a duplicate observation with the same (dataSeriesId, date)"
        ec.message.clearAll()
        ec.service.sync().name("create#mchile.datacollect.DataSeriesValue")
                .parameters([dataSeriesId: dataSeriesId, date: obsDate, value: 951.00G])
                .call()

        then: "The duplicate create fails (PK uniqueness on dataSeriesId+date) — Moqui surfaces the constraint violation via ec.message, not a thrown exception"
        ec.message.hasError()
    }
}
