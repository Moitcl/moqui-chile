package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.util.regex.Matcher

/* Data-contract test for `chile-holiday-workeffort`.
   See runtime/component/MoquiChile/.agent-os/contracts/chile-holiday-workeffort.yml

   Contract (kind: domain-invariant): a Chilean holiday is persisted as a WorkEffort row keyed by
   workEffortId='CHL_<year>_<enumId>', purposeEnumId='WepHoliday', workEffortTypeEnumId='WetEvent',
   allDayStart=the holiday date, categorized via WorkEffortCategoryAppl rows; business-calendar
   reads resolve "is <date> a holiday?" via the canonical finder over
   mantle.work.effort.WorkEffortAndCategoryAppl (purposeEnumId='WepHoliday' + allDayStart).

   Writers under test (service/mchile/HolidayServices.xml):
     - mchile.HolidayServices.calculate#Holidays   in: year (Integer, required); out: none.
         Iterates the HolidasChile EnumerationType members (~23), calls the per-holiday
         calculate#<enumId> service for the month/day, and store#WorkEffort with
         workEffortId='CHL_<year>_<enumId>', purposeEnumId='WepHoliday',
         workEffortTypeEnumId='WetEvent', visibilityEnumId='WevAllUsers',
         allDayStart=cal.time (a midnight-of-day java.util.Date -> stored Timestamp),
         plus a WorkEffortCategoryAppl per category. Skips a row if the WorkEffort already exists.
     - mchile.HolidayServices.create#YearHolidays  in: year (defaults to current year if null);
         out: none. Idempotent backfill: finds CHL_<year>_% / WepHoliday / WetEvent rows and,
         only if none exist, delegates to calculate#Holidays. A no-op when the year is present.

   Canonical read under test:
     - mchile.HolidayServices.find#HolidaysOnDate  in: holidayDate (type="Date", required)
         [+ optional workEffortCategoryId, ownerPartyId]; out: holidayList (List), isHoliday
         (Boolean). Conditions WorkEffortAndCategoryAppl on purposeEnumId='WepHoliday' AND
         allDayStart=holidayDate; isHoliday = list non-empty.

   Holiday date asserted: CHL_2026_HChlINDE (Independencia) -> 2026-09-18. The per-holiday
   service calculate#HChlINDE sets month=9 day=18 for any year >= 1916 (a stable fixed-date
   holiday). allDayStart is stored as a Timestamp at midnight-of-day (Calendar was cleared then
   only YEAR/MONTH/DAY_OF_MONTH set in calculate#Holidays), so the finder is queried with a
   java.sql.Date for that day. Negative-case date: 2026-06-16 (a Tuesday; the only June 2026
   holidays are 2026-06-21 HChlPUEI and the Ley-19668-shifted San Pedro y San Pablo, neither
   on the 16th).

   This class MUTATES: each test creates the year's ~23 holiday WorkEffort rows inside its own
   per-test transaction and rolls back, so the fixture is created and discarded per test and the
   tests are independent. WorkEffort.workEffortId is the natural id 'CHL_<year>_<enumId>' (NOT
   sequenced), so no tempSetSequencedIdPrimary is needed. Base holidays carry no ownerPartyId,
   so no party fixtures are required.

   Conventions: extends spock.lang.Specification; login "john.doe"/"moqui"; disableAuthz();
   clearAll() in setup(); per-test transaction begin()/rollback("test cleanup", null). */

class ChileHolidayWorkEffortContractTests extends Specification {
    @Shared protected final static Logger logger =
            LoggerFactory.getLogger(ChileHolidayWorkEffortContractTests.class)
    @Shared ExecutionContext ec

    static final String CALCULATE = "mchile.HolidayServices.calculate#Holidays"
    static final String CREATE_YEAR = "mchile.HolidayServices.create#YearHolidays"
    static final String FIND_ON_DATE = "mchile.HolidayServices.find#HolidaysOnDate"

    static final int YEAR = 2026
    // Independencia: fixed Sep 18 for any year >= 1916 (calculate#HChlINDE).
    static final String INDEPENDENCIA_ID = "CHL_${YEAR}_HChlINDE"
    static final java.sql.Date INDEPENDENCIA_DATE = java.sql.Date.valueOf("${YEAR}-09-18")
    // Tuesday 2026-06-16; not a holiday (June 2026 holidays are the 21st and ~29th-shifted only).
    static final java.sql.Date NON_HOLIDAY_DATE = java.sql.Date.valueOf("${YEAR}-06-16")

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
        ec.transaction.rollback("test cleanup", null)
    }

    // ==================== Contract invariants ====================

    def "holidayRowsHaveCanonicalShape"() {
        when: "calculate#Holidays creates the year's holiday WorkEffort rows"
        ec.service.sync().name(CALCULATE).parameters([year: YEAR]).call()

        then: "no service error"
        !ec.message.hasError()

        when: "a known created holiday WorkEffort is read back"
        EntityValue we = ec.entity.find("mantle.work.effort.WorkEffort")
                .condition("workEffortId", INDEPENDENCIA_ID).one()

        then: "it has the canonical holiday shape"
        we != null
        we.purposeEnumId == "WepHoliday"
        we.workEffortTypeEnumId == "WetEvent"
        (we.workEffortId as String) ==~ /CHL_${YEAR}_[A-Za-z0-9]+/
        we.allDayStart != null

        and: "allDayStart's calendar date is Independencia (2026-09-18)"
        new java.sql.Date(((java.util.Date) we.allDayStart).time).toString() == INDEPENDENCIA_DATE.toString()
    }

    def "holidayEnumIdIsHolidaysChileMember"() {
        given: "the year's holidays are created"
        ec.service.sync().name(CALCULATE).parameters([year: YEAR]).call()
        assert !ec.message.hasError()

        when: "the CHL_<year>_% WepHoliday WorkEfforts are collected"
        List<EntityValue> holidayWes = ec.entity.find("mantle.work.effort.WorkEffort")
                .condition("workEffortId", "like", "CHL_${YEAR}_%")
                .condition("purposeEnumId", "WepHoliday")
                .list()

        then: "a year's worth of holiday rows was created (count varies: some HolidaysChile members are conditional/year-specific, e.g. elections / the optional Jan 2 — 2026 yields ~17)"
        holidayWes.size() >= 10

        and: "every workEffortId's <enumId> suffix is a HolidaysChile Enumeration member"
        holidayWes.every { EntityValue we ->
            Matcher m = (we.workEffortId as String) =~ /^CHL_${YEAR}_(.+)$/
            assert m.matches()
            String enumId = m.group(1)
            EntityValue en = ec.entity.find("moqui.basic.Enumeration")
                    .condition("enumId", enumId).one()
            en != null && en.enumTypeId == "HolidaysChile"
        }
    }

    def "createYearHolidaysIsIdempotent"() {
        given: "no holiday rows for the year exist yet"
        long before = countHolidayWorkEfforts(YEAR)
        assert before == 0L

        when: "create#YearHolidays seeds the year"
        ec.service.sync().name(CREATE_YEAR).parameters([year: YEAR]).call()
        assert !ec.message.hasError()
        long afterFirst = countHolidayWorkEfforts(YEAR)

        then: "the full set was created"
        afterFirst > 0L

        when: "create#YearHolidays is called AGAIN for the same year"
        ec.service.sync().name(CREATE_YEAR).parameters([year: YEAR]).call()
        assert !ec.message.hasError()
        long afterSecond = countHolidayWorkEfforts(YEAR)

        then: "it is a no-op: the count is unchanged"
        afterSecond == afterFirst
    }

    def "canonicalReadResolvesHolidayByDate"() {
        given: "the year's holidays are seeded"
        ec.service.sync().name(CREATE_YEAR).parameters([year: YEAR]).call()
        assert !ec.message.hasError()

        when: "the canonical finder is asked about Independencia (2026-09-18)"
        Map holidayResult = ec.service.sync().name(FIND_ON_DATE)
                .parameters([holidayDate: INDEPENDENCIA_DATE]).call()

        then: "it resolves as a holiday with a non-empty list"
        holidayResult.isHoliday == true
        holidayResult.holidayList != null
        !((List) holidayResult.holidayList).isEmpty()

        when: "the canonical finder is asked about a non-holiday weekday (2026-06-16)"
        Map nonHolidayResult = ec.service.sync().name(FIND_ON_DATE)
                .parameters([holidayDate: NON_HOLIDAY_DATE]).call()

        then: "it resolves as a non-holiday with an empty list"
        nonHolidayResult.isHoliday == false
        ((List) nonHolidayResult.holidayList).isEmpty()
    }

    // ==================== Helpers ====================

    private long countHolidayWorkEfforts(int year) {
        return ec.entity.find("mantle.work.effort.WorkEffort")
                .condition("workEffortId", "like", "CHL_${year}_%")
                .condition("purposeEnumId", "WepHoliday")
                .condition("workEffortTypeEnumId", "WetEvent")
                .count()
    }
}
