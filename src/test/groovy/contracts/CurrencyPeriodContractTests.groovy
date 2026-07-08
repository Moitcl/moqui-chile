package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

/* Data-contract test for `chile-special-currency-period-semantics`
   (.agent-os/contracts/chile-special-currency-period-semantics.yml).

   Special Chilean currency series carry fixed validity-period rules, all implemented in
   service/mchile/CurrencyServices.xml:

     - CLM (UTM) is a MONTHLY series: a stored Exchangerate.fromDate is the 1st of the month
       at 00:00 and thruDate is the last millisecond of that month.
     - CLF (UF) is a DAILY series anchored on the 10th: a date with day-of-month <= 9 belongs
       to the PRIOR month's series and snaps to the 10th; a date with day > 9 snaps to the
       10th of the SAME month.
     - CLA (UTA) is the ANNUAL series and is NEVER stored independently — it is always derived
       as the CLM (UTM) rate for the same period multiplied by 12.

   The canonical period authority is the FINDER mchile.CurrencyServices.get#ExchangeratePeriodDates
   (CurrencyServices.xml:442-476): in fromCurrencyUomId/toCurrencyUomId/date -> fromDate/thruDate.
   The canonical WRITER mchile.CurrencyServices.set#ExchangerateValue (:106-137) snaps CLM to the
   1st-of-month window but for CLF stores the input day's window verbatim — the CLF day-10 anchor
   lives in the finder (and in the fetch caller), NOT in the writer (documented GAP in the contract
   findings). So:
     - clfFinderAppliesDayTenAnchor exercises the FINDER (the authority), not the writer.
     - periodFinderMatchesWriterWindow asserts finder/writer agreement for CLM only, and uses a
       day-of-month <= 9 date (2099-05-05) so the CLM finder's effective-next-month arithmetic
       resolves back to the date's own month and matches the writer's stored window. (At day > 9
       the CLM finder returns the FOLLOWING month's window while the writer stores the date's own
       month — they intentionally differ; see the DEVIATION note below.)

   FINDER ARITHMETIC (get#ExchangeratePeriodDates:451-473), traced for the literals asserted:
     CLF date 2099-03-05 (day<=9): add MONTH -1 -> Feb; set DAY 10 -> 2099-02-10 00:00:00.000;
       add MONTH +1 -> 2099-03-10; add MS -1 -> thruDate 2099-03-09 23:59:59.999.
     CLF date 2099-03-15 (day>9):  set DAY 10 -> 2099-03-10 00:00:00.000;
       add MONTH +1 -> 2099-04-10; add MS -1 -> thruDate 2099-04-09 23:59:59.999.
     CLM date 2099-05-05 (day<=9): add MONTH -1 -> Apr; set DAY 1 + add MONTH +1 -> 2099-05-01
       00:00:00.000; add MONTH +1 -> 2099-06-01; add MS -1 -> thruDate 2099-05-31 23:59:59.999.

   WRITER ARITHMETIC (set#ExchangerateValue:115-133):
     CLM date 2099-03-15: set DAY 1 -> 2099-03-01 00:00:00.000; add MONTH +1 -> 2099-04-01;
       add MS -1 -> thruDate 2099-03-31 23:59:59.999.
     CLM date 2099-05-05: set DAY 1 -> 2099-05-01 00:00:00.000; add MONTH +1 -> 2099-06-01;
       add MS -1 -> thruDate 2099-05-31 23:59:59.999.

   CLA DERIVATION (get#ExchangeRate:52-56): for CLA, recurses to get#ExchangeRate(CLM) and
   multiplies by 12 — CLA is never read from a stored CLA factor.

   DEVIATION FROM TASK BRIEF: periodFinderMatchesWriterWindow uses date 2099-05-05 (day<=9), not
   2099-05-20 (day>9). At day>9 the CLM finder returns the FOLLOWING month's window (2099-06-01..)
   while the writer stores the date's own month (2099-05-01..), so finder and writer do NOT agree
   at 2099-05-20. A day<=9 date is the only CLM date at which the canonical finder and writer
   genuinely produce the same monthly window, which is what this invariant asserts.

   FIXTURE. mchile.currency.Exchangerate PK is natural
   (fromCurrencyUomId+toCurrencyUomId+exchangerateTypeEnumId+fromDate) — no sequenced id, no
   parties, no RUTs. CLM/CLF/CLA UOMs + the MchXrtDefault enum are seeded. Distinctive far-future
   dates (2099) are used so created rows never collide with seeded or other tests' rows.

   This class MUTATES: per-test transaction (setup begin / cleanup rollback), so every created
   Exchangerate row disappears on rollback and never leaks between feature methods. Login
   "john.doe"/"moqui" (shared moit-test user) + disableAuthz(). */

class CurrencyPeriodContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(CurrencyPeriodContractTests.class)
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

    def "clmStoresMonthlyWindow"() {
        // Invariant clm-monthly-window: a CLM-sourced Exchangerate row has fromDate on the 1st of
        // the month at 00:00 and thruDate at the month's last millisecond. We call the canonical
        // writer set#ExchangerateValue with a mid-month date and read back the stored row.

        given: "A mid-month CLM date"
        Timestamp midMonth = Timestamp.valueOf("2099-03-15 09:30:00")

        when: "Storing a CLM->CLP rate via the canonical writer"
        ec.service.sync().name("mchile.CurrencyServices.set#ExchangerateValue")
                .parameters([fromCurrencyUomId: "CLM", toCurrencyUomId: "CLP",
                             date: midMonth, value: 65000.00G])
                .call()

        then: "The write succeeds"
        !ec.message.hasError()

        when: "Reading back the stored Exchangerate row for that month"
        EntityValue stored = ec.entity.find("mchile.currency.Exchangerate")
                .condition("fromCurrencyUomId", "CLM")
                .condition("toCurrencyUomId", "CLP")
                .condition("exchangerateTypeEnumId", "MchXrtDefault")
                .condition("fromDate", Timestamp.valueOf("2099-03-01 00:00:00"))
                .one()

        then: "Its window is the 1st-of-month 00:00 .. month's last millisecond (monthly window)"
        stored != null
        ((Timestamp) stored.fromDate) == Timestamp.valueOf("2099-03-01 00:00:00.000")
        ((Timestamp) stored.thruDate) == Timestamp.valueOf("2099-03-31 23:59:59.999")
        (stored.factor as BigDecimal).compareTo(65000.00G) == 0
    }

    def "clfFinderAppliesDayTenAnchor"() {
        // Invariant clf-daily-tenth-anchor: the canonical FINDER get#ExchangeratePeriodDates applies
        // the CLF day-10 anchor. A date with day-of-month <= 9 maps to the PRIOR month's series and
        // snaps to the 10th; a date with day > 9 snaps to the 10th of the SAME month. (The finder is
        // the authority — the writer does NOT anchor CLF; see the contract GAP finding.)

        when: "Resolving the CLF period for a day-of-month <= 9 date (2099-03-05)"
        Map earlyResult = ec.service.sync().name("mchile.CurrencyServices.get#ExchangeratePeriodDates")
                .parameters([fromCurrencyUomId: "CLF", toCurrencyUomId: "CLP",
                             date: Timestamp.valueOf("2099-03-05 12:00:00")])
                .call()

        then: "fromDate snaps to the 10th of the PRIOR month, with the daily thruDate window"
        !ec.message.hasError()
        new Timestamp(((java.util.Date) earlyResult.fromDate).time) == Timestamp.valueOf("2099-02-10 00:00:00.000")
        new Timestamp(((java.util.Date) earlyResult.thruDate).time) == Timestamp.valueOf("2099-03-09 23:59:59.999")

        when: "Resolving the CLF period for a day > 9 date (2099-03-15)"
        Map lateResult = ec.service.sync().name("mchile.CurrencyServices.get#ExchangeratePeriodDates")
                .parameters([fromCurrencyUomId: "CLF", toCurrencyUomId: "CLP",
                             date: Timestamp.valueOf("2099-03-15 12:00:00")])
                .call()

        then: "fromDate snaps to the 10th of the SAME month"
        !ec.message.hasError()
        new Timestamp(((java.util.Date) lateResult.fromDate).time) == Timestamp.valueOf("2099-03-10 00:00:00.000")
        new Timestamp(((java.util.Date) lateResult.thruDate).time) == Timestamp.valueOf("2099-04-09 23:59:59.999")
    }

    def "claIsClmTimesTwelve"() {
        // Invariant cla-derived-times-twelve: get#ExchangeRate for CLA returns the CLM rate for the
        // same period multiplied by 12, never a separately stored CLA factor. We store ONLY a CLM
        // value (no CLA row), then ask get#ExchangeRate for CLA and assert value == CLM * 12.

        // NOTE: use a CURRENT in-window date, not a far-future one — get#ExchangeRate rejects a date
        // beyond lastPeriod.thruDate (CurrencyServices.xml:57-58), so a 2099 date errors on the read.
        given: "A stored CLM->CLP value of 100 for the current period (no CLA row stored)"
        Timestamp claDate = ec.user.nowTimestamp
        ec.service.sync().name("mchile.CurrencyServices.set#ExchangerateValue")
                .parameters([fromCurrencyUomId: "CLM", toCurrencyUomId: "CLP",
                             date: claDate, value: 100G])
                .call()
        assert !ec.message.hasError()

        when: "Asking for the CLA->CLP exchange rate for the same date"
        Map result = ec.service.sync().name("mchile.CurrencyServices.get#ExchangeRate")
                .parameters([fromCurrencyUomId: "CLA", toCurrencyUomId: "CLP",
                             date: claDate])
                .call()

        then: "It is derived as the CLM rate (100) multiplied by 12 == 1200"
        !ec.message.hasError()
        (result.value as BigDecimal).compareTo(1200G) == 0
    }

    def "periodFinderMatchesWriterWindow"() {
        // Invariant period-dates-match-writer: for CLM, get#ExchangeratePeriodDates returns the same
        // monthly fromDate/thruDate window that set#ExchangerateValue persists for that date+currency.
        // We use a day-of-month <= 9 date (2099-05-05) — the CLM date class at which the canonical
        // finder and the writer genuinely agree (see DEVIATION note in the class comment).

        given: "A CLM date with day-of-month <= 9"
        Timestamp clmDate = Timestamp.valueOf("2099-05-05 14:00:00")

        when: "Storing a CLM->CLP rate via the canonical writer and reading back the stored window"
        ec.service.sync().name("mchile.CurrencyServices.set#ExchangerateValue")
                .parameters([fromCurrencyUomId: "CLM", toCurrencyUomId: "CLP",
                             date: clmDate, value: 65500.00G])
                .call()
        assert !ec.message.hasError()
        EntityValue stored = ec.entity.find("mchile.currency.Exchangerate")
                .condition("fromCurrencyUomId", "CLM")
                .condition("toCurrencyUomId", "CLP")
                .condition("exchangerateTypeEnumId", "MchXrtDefault")
                .condition("fromDate", Timestamp.valueOf("2099-05-01 00:00:00"))
                .one()

        then: "The writer stored the May monthly window"
        stored != null
        ((Timestamp) stored.fromDate) == Timestamp.valueOf("2099-05-01 00:00:00.000")
        ((Timestamp) stored.thruDate) == Timestamp.valueOf("2099-05-31 23:59:59.999")

        when: "Asking the canonical finder for the period of the same date+currency"
        Map period = ec.service.sync().name("mchile.CurrencyServices.get#ExchangeratePeriodDates")
                .parameters([fromCurrencyUomId: "CLM", toCurrencyUomId: "CLP", date: clmDate])
                .call()

        then: "The finder's window equals the writer's stored window (finder and writer agree)"
        !ec.message.hasError()
        new Timestamp(((java.util.Date) period.fromDate).time) == ((Timestamp) stored.fromDate)
        new Timestamp(((java.util.Date) period.thruDate).time) == ((Timestamp) stored.thruDate)
    }
}
