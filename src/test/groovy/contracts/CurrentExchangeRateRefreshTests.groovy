/*
 * Test for mchile.CurrencyServices.ensure#CurrentExchangeRates (ticket #107154).
 *
 * Context: dev/QA environments do not run any automated Banco Central sync (no ServiceJob
 * exists; the only refresh paths are the lazy fetch inside get#ExchangeRate, which reaches out
 * to the real Banco Central WS or https://moqui.moit.cl/..., both unavailable from an isolated
 * test/QA box). When nobody has opened the app in a while, the last stored Exchangerate row for
 * CLF/USD falls behind "today" and manual browser QA of any currency-conversion flow is blocked.
 *
 * ensure#CurrentExchangeRates is a manual refresh step a QA session runs first: it carries the
 * most recent known factor forward to the requested date (default today) via the canonical
 * writer set#ExchangerateValue, without ever calling an external API and without overwriting a
 * rate that already covers the date.
 *
 * MUTATES the Exchangerate entity: per-test transaction begin/rollback isolation.
 */
package contracts

import org.moqui.context.ExecutionContext
import org.moqui.Moqui

import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

class CurrentExchangeRateRefreshTests extends Specification {
    @Shared ExecutionContext ec

    @Shared String fromCurrency = 'CLF'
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
        // Isolate from any pre-existing from->CLP rows so each test sees only its own fixture.
        ec.entity.find("mchile.currency.Exchangerate")
                .condition("fromCurrencyUomId", fromCurrency)
                .condition("toCurrencyUomId", toCurrency)
                .deleteAll()
    }

    def cleanup() {
        ec.transaction.rollback("test cleanup", null)
    }

    def "carries the most recent factor forward to today when no current rate exists"() {
        given: "only a stale rate from a few days ago (simulating a dev/QA server nobody has refreshed)"
        Timestamp now = ec.user.nowTimestamp
        Timestamp staleDate = new Timestamp(now.time - 5L * 24 * 60 * 60 * 1000)
        BigDecimal staleFactor = 37000.1234G

        ec.service.sync().name("mchile.CurrencyServices.set#ExchangerateValue")
                .parameters([fromCurrencyUomId: fromCurrency, toCurrencyUomId: toCurrency,
                             value: staleFactor, date: staleDate]).call()
        assert !ec.message.hasError()

        // Confirm the "before" state via a direct entity query (NOT get#ExchangeRate, which on a
        // miss triggers the real upstream fetch attempt).
        Timestamp nowTs = new Timestamp(now.time)
        List before = ec.entity.find("mchile.currency.Exchangerate")
                .condition("fromCurrencyUomId", fromCurrency)
                .condition("toCurrencyUomId", toCurrency)
                .conditionDate("fromDate", "thruDate", nowTs)
                .list()
        assert before.isEmpty() : "today should NOT already have a current rate before the refresh"

        when: "ensure#CurrentExchangeRates runs for today"
        Map result = ec.service.sync().name("mchile.CurrencyServices.ensure#CurrentExchangeRates")
                .parameters([currencyUomIds: [fromCurrency]]).call()

        then: "it reports carrying the stale factor forward"
        !ec.message.hasError()
        List ensured = result.ensuredList as List
        ensured.size() == 1
        ensured[0].currencyUomId == fromCurrency
        ensured[0].status == 'carried-forward'
        (ensured[0].factor as BigDecimal).compareTo(staleFactor) == 0

        and: "a row now covers today with the carried-forward factor"
        List after = ec.entity.find("mchile.currency.Exchangerate")
                .condition("fromCurrencyUomId", fromCurrency)
                .condition("toCurrencyUomId", toCurrency)
                .conditionDate("fromDate", "thruDate", nowTs)
                .list()
        !after.isEmpty()
        after.every { (it.factor as BigDecimal).compareTo(staleFactor) == 0 }

        and: "get#ExchangeRate now resolves today's rate without reaching upstream"
        Map rate = ec.service.sync().name("mchile.CurrencyServices.get#ExchangeRate")
                .parameters([fromCurrencyUomId: fromCurrency, toCurrencyUomId: toCurrency, date: now]).call()
        !ec.message.hasError()
        (rate.value as BigDecimal).compareTo(staleFactor) == 0
    }

    def "leaves an existing current-day rate untouched"() {
        given: "a rate already stored for today"
        Timestamp now = ec.user.nowTimestamp
        BigDecimal todaysFactor = 960.5G
        ec.service.sync().name("mchile.CurrencyServices.set#ExchangerateValue")
                .parameters([fromCurrencyUomId: fromCurrency, toCurrencyUomId: toCurrency,
                             value: todaysFactor, date: now]).call()
        assert !ec.message.hasError()

        when: "ensure#CurrentExchangeRates runs for today"
        Map result = ec.service.sync().name("mchile.CurrencyServices.ensure#CurrentExchangeRates")
                .parameters([currencyUomIds: [fromCurrency]]).call()

        then: "it reports the existing rate as already current and does not change the factor"
        !ec.message.hasError()
        List ensured = result.ensuredList as List
        ensured[0].status == 'already-current'
        (ensured[0].factor as BigDecimal).compareTo(todaysFactor) == 0

        Timestamp nowTs = new Timestamp(now.time)
        List rows = ec.entity.find("mchile.currency.Exchangerate")
                .condition("fromCurrencyUomId", fromCurrency)
                .condition("toCurrencyUomId", toCurrency)
                .conditionDate("fromDate", "thruDate", nowTs)
                .list()
        rows.size() == 1
        (rows[0].factor as BigDecimal).compareTo(todaysFactor) == 0
    }

    def "does nothing and reports no-prior-rate when no rate has ever been stored"() {
        given: "no Exchangerate row at all for this currency (setup() already deleted any)"

        when: "ensure#CurrentExchangeRates runs for today"
        Map result = ec.service.sync().name("mchile.CurrencyServices.ensure#CurrentExchangeRates")
                .parameters([currencyUomIds: [fromCurrency]]).call()

        then: "no error, and it reports there was nothing to carry forward"
        !ec.message.hasError()
        List ensured = result.ensuredList as List
        ensured[0].status == 'no-prior-rate'
        ensured[0].factor == null

        and: "no row was created"
        List rows = ec.entity.find("mchile.currency.Exchangerate")
                .condition("fromCurrencyUomId", fromCurrency)
                .condition("toCurrencyUomId", toCurrency)
                .list()
        rows.isEmpty()
    }
}
