/*
 * Data-contract test: chile-currency-exchange-rate (kind: payload)
 * Contract: MoquiChile/.agent-os/contracts/chile-currency-exchange-rate.yml
 *
 * Pins the LOCAL persisted-shape of the canonical CLP conversion factor:
 * mchile.currency.Exchangerate rows (fromCurrencyUomId -> CLP,
 * exchangerateTypeEnumId=MchXrtDefault, fromDate/thruDate window, factor not-null),
 * written by mchile.CurrencyServices.set#ExchangerateValue and read back by
 * mchile.CurrencyServices.get#ExchangeRate. The get#ExchangerateValues rate-range
 * payload is exercised only on its early CLP-target rejection path.
 *
 * NOT covered here (external HTTP boundary, per the contract findings):
 *   get#ExchangerateValues -> fetch#ExchangerateValuesFromMoit (GET https://moqui.moit.cl/...)
 *   -> set#ExchangerateValue. Only the LOCAL set -> get round-trip is unit-testable.
 *
 * Invariants asserted (names MUST match the YAML test refs):
 *   factor-not-null   -> factorIsNotNull
 *   clp-target-only   -> onlyClpTargetSupported
 *   default-rate-type -> defaultRateTypeStored
 *   payload-roundtrip -> payloadRoundTrips
 *
 * Fixture: currency USD (daily series; no CLF day-10 snap, no CLM month snap),
 * date = ec.user.nowTimestamp (current period). A current-period date is REQUIRED:
 * get#ExchangeRate (CurrencyServices.xml:57-58) computes lastPeriod from "now" and
 * rejects any date later than lastPeriod.thruDate, so a future (e.g. 2099) date would
 * fail the read. set#ExchangerateValue writes a today-dated single-day row, which does NOT
 * overwrite a differently-dated seeded row (e.g. the broad 2020-2035 USD->CLP demo rate loaded
 * by moit-demo in CI) — both would then be valid at "now" and get#ExchangeRate returns an
 * arbitrary one (no order-by). setup() deletes any pre-existing from->CLP rows first (reverted
 * on rollback) so each round-trip sees only what the test wrote.
 *
 * MUTATES the Exchangerate entity: per-test transaction begin/rollback isolation.
 */
package contracts

import org.moqui.context.ExecutionContext
import org.moqui.Moqui

import spock.lang.Shared
import spock.lang.Specification

class ExchangerateContractTests extends Specification {
    @Shared ExecutionContext ec

    // Fixture: USD (simple daily currency) + current-period date.
    @Shared String fromCurrency = 'USD'
    @Shared String toCurrency = 'CLP'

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
        // Isolate the round-trip from any pre-existing from->CLP rate (e.g. the broad 2020-2035
        // demo rate loaded by moit-demo in CI). set# writes a today-dated row that does not
        // overwrite a differently-dated seeded row, so get#ExchangeRate's date-filter would
        // otherwise match both and return an arbitrary one. Reverted on rollback (cleanup).
        ec.entity.find("mchile.currency.Exchangerate")
                .condition("fromCurrencyUomId", fromCurrency)
                .condition("toCurrencyUomId", toCurrency)
                .deleteAll()
    }

    def cleanup() {
        ec.transaction.rollback("test cleanup", null)
    }

    def "factorIsNotNull"() {
        given: "the entity declares factor not-null and a stored row carries one"
        def date = ec.user.nowTimestamp
        def factorIn = 950 as BigDecimal

        when: "set#ExchangerateValue stores a rate"
        ec.service.sync().name("mchile.CurrencyServices.set#ExchangerateValue")
                .parameters([fromCurrencyUomId: fromCurrency, toCurrencyUomId: toCurrency,
                             value: factorIn, date: date]).call()

        then: "no error and the stored Exchangerate row has a non-null factor"
        !ec.message.hasError()

        when: "reading back the stored row for the snapped period"
        def stored = ec.entity.find("mchile.currency.Exchangerate")
                .condition("fromCurrencyUomId", fromCurrency)
                .condition("toCurrencyUomId", toCurrency)
                .condition("exchangerateTypeEnumId", "MchXrtDefault")
                .list()

        then: "at least one row exists and every stored factor is non-null"
        stored != null
        !stored.isEmpty()
        stored.every { it.factor != null }
    }

    def "onlyClpTargetSupported"() {
        given: "a non-CLP target currency"
        def now = ec.user.nowTimestamp
        def fromTs = new java.sql.Timestamp(now.time)
        def thruTs = new java.sql.Timestamp(now.time)

        when: "get#ExchangerateValues is called with toCurrencyUomId != CLP"
        // Early rejection at CurrencyServices.xml:312 — returns before any remote fetch.
        ec.service.sync().name("mchile.CurrencyServices.get#ExchangerateValues")
                .parameters([fromCurrencyUomId: fromCurrency, toCurrencyUomId: 'USD',
                             fromDate: fromTs, thruDate: thruTs]).call()

        then: "the service reports an error (only CLP supported as target)"
        ec.message.hasError()

        cleanup:
        ec.message.clearAll()
    }

    def "defaultRateTypeStored"() {
        given: "a rate stored via set#ExchangerateValue"
        def date = ec.user.nowTimestamp
        def factorIn = 951 as BigDecimal

        when: "set#ExchangerateValue stores the rate"
        ec.service.sync().name("mchile.CurrencyServices.set#ExchangerateValue")
                .parameters([fromCurrencyUomId: fromCurrency, toCurrencyUomId: toCurrency,
                             value: factorIn, date: date]).call()

        then: "the stored row carries the default rate type"
        !ec.message.hasError()
        def stored = ec.entity.find("mchile.currency.Exchangerate")
                .condition("fromCurrencyUomId", fromCurrency)
                .condition("toCurrencyUomId", toCurrency)
                .condition("exchangerateTypeEnumId", "MchXrtDefault")
                .list()
        !stored.isEmpty()
        stored.every { it.exchangerateTypeEnumId == "MchXrtDefault" }

        when: "get#ExchangeRate resolves the value without specifying a rate type"
        // No exchangerateTypeEnumId passed: the date-filter must find the MchXrtDefault row.
        def result = ec.service.sync().name("mchile.CurrencyServices.get#ExchangeRate")
                .parameters([fromCurrencyUomId: fromCurrency, toCurrencyUomId: toCurrency,
                             date: date]).call()

        then: "the MchXrtDefault row is resolved and a value returned"
        !ec.message.hasError()
        result.value != null
        result.exchangerateTypeEnumId == "MchXrtDefault"
    }

    def "payloadRoundTrips"() {
        given: "a known factor stored for the current period"
        // LOCAL round-trip only: set -> get. The remote leg (fetch#...FromMoit) is an
        // external HTTP boundary and is intentionally NOT exercised here.
        def date = ec.user.nowTimestamp
        def factorIn = 952 as BigDecimal

        when: "set#ExchangerateValue persists the factor"
        ec.service.sync().name("mchile.CurrencyServices.set#ExchangerateValue")
                .parameters([fromCurrencyUomId: fromCurrency, toCurrencyUomId: toCurrency,
                             value: factorIn, date: date]).call()

        then: "stored without error"
        !ec.message.hasError()

        when: "get#ExchangeRate reads the same currency/date back"
        def result = ec.service.sync().name("mchile.CurrencyServices.get#ExchangeRate")
                .parameters([fromCurrencyUomId: fromCurrency, toCurrencyUomId: toCurrency,
                             date: date]).call()

        then: "the persisted shape round-trips with the same factor (no field loss)"
        !ec.message.hasError()
        result.value != null
        (result.value as BigDecimal) == factorIn
    }

    def "overlapResolvesByMostRecentFromDate"() {
        given: "two rows valid at the same date — a broad window and a daily row with a different factor"
        // Deterministic tie-break invariant (ticket 103681): get#ExchangeRate applies order-by -fromDate,
        // so when a broad overlapping window (e.g. the demo USD->CLP=950 2020-2035 rate) and a daily row
        // are both valid at the queried date, the row with the GREATEST fromDate (most recent effective
        // rate) wins — repeatably, regardless of DB row order. setup() already deleted pre-existing rows.
        def date = ec.user.nowTimestamp
        def broadFactor = 950 as BigDecimal
        def dailyFactor = 999 as BigDecimal

        def cal = Calendar.instance
        cal.set(2020, Calendar.JANUARY, 1, 0, 0, 0); cal.set(Calendar.MILLISECOND, 0)
        def broadFrom = new java.sql.Timestamp(cal.time.time)
        cal.set(2035, Calendar.DECEMBER, 31, 23, 59, 59); cal.set(Calendar.MILLISECOND, 0)
        def broadThru = new java.sql.Timestamp(cal.time.time)
        ec.entity.makeValue("mchile.currency.Exchangerate")
                .setAll([fromCurrencyUomId: fromCurrency, toCurrencyUomId: toCurrency,
                         exchangerateTypeEnumId: "MchXrtDefault", fromDate: broadFrom,
                         thruDate: broadThru, factor: broadFactor]).create()

        when: "a daily row for today (a LATER fromDate) is stored with a different factor"
        ec.service.sync().name("mchile.CurrencyServices.set#ExchangerateValue")
                .parameters([fromCurrencyUomId: fromCurrency, toCurrencyUomId: toCurrency,
                             value: dailyFactor, date: date]).call()

        then: "stored without error (both rows now valid at the queried date)"
        !ec.message.hasError()

        when: "get#ExchangeRate resolves the rate for that date without a rate type"
        def result = ec.service.sync().name("mchile.CurrencyServices.get#ExchangeRate")
                .parameters([fromCurrencyUomId: fromCurrency, toCurrencyUomId: toCurrency,
                             date: date]).call()

        then: "the row with the greatest fromDate (most recent effective rate) wins, deterministically"
        !ec.message.hasError()
        result.value != null
        (result.value as BigDecimal) == dailyFactor
        result.fromDate != null
        result.fromDate.time > broadFrom.time
    }
}
