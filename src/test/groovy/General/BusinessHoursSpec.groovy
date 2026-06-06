package General

import spock.lang.Specification
import spock.lang.Shared
import spock.lang.Unroll
import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.sql.Time
import java.sql.Timestamp
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Unit tests for mchile.BusinessHoursServices.
 *
 * Calendar: Mon-Fri 09:00-18:00 America/Santiago, Chilean holidays excluded.
 * Tests do not rely on persisted holiday WorkEffort rows (holidayCategoryId
 * left null) — holiday handling is covered separately when HolidayServices
 * has populated WorkEffort rows.
 */
class BusinessHoursSpec extends Specification {

    private static final Logger logger = LoggerFactory.getLogger(BusinessHoursSpec.class)

    @Shared ExecutionContext ec

    static final ZoneId CL = ZoneId.of('America/Santiago')
    static final Time WIN_START = Time.valueOf('09:00:00')
    static final Time WIN_END   = Time.valueOf('18:00:00')
    static final String MASK    = 'NYYYYYN'

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        if (!ec.user.userId) {
            boolean ok = ec.user.loginUser('john.doe', 'moqui')
            if (!ok) throw new RuntimeException('Login failed; ensure base test data loaded')
        }
    }

    def cleanupSpec() {
        ec.user.logoutUser()
        ec.destroy()
    }

    /** Build a Timestamp at the given local Chilean date/time. */
    static Timestamp ts(String iso) {
        return Timestamp.from(ZonedDateTime.parse(iso + '[America/Santiago]').toInstant())
    }

    def "isBusinessTime returns true mid-window on a weekday"() {
        when:
        Map r = ec.service.sync().name('mchile.BusinessHoursServices.is#BusinessTime')
                .parameters([checkDate: ts('2026-06-08T14:00:00'),  // Monday
                             businessHourStart: WIN_START, businessHourEnd: WIN_END,
                             businessDayMask: MASK, timeZone: 'America/Santiago']).call()
        then:
        r.inBusiness == true
    }

    def "isBusinessTime returns false at 18:00 (window closed)"() {
        when:
        Map r = ec.service.sync().name('mchile.BusinessHoursServices.is#BusinessTime')
                .parameters([checkDate: ts('2026-06-08T18:00:00'),
                             businessHourStart: WIN_START, businessHourEnd: WIN_END,
                             businessDayMask: MASK, timeZone: 'America/Santiago']).call()
        then:
        r.inBusiness == false
        // Next opening = Tuesday 09:00
        r.nextOpening != null
    }

    def "isBusinessTime returns false on Saturday"() {
        when:
        Map r = ec.service.sync().name('mchile.BusinessHoursServices.is#BusinessTime')
                .parameters([checkDate: ts('2026-06-13T11:00:00'),  // Saturday
                             businessHourStart: WIN_START, businessHourEnd: WIN_END,
                             businessDayMask: MASK, timeZone: 'America/Santiago']).call()
        then:
        r.inBusiness == false
    }

    def "addBusinessHours: 1h within same business day"() {
        when:
        Map r = ec.service.sync().name('mchile.BusinessHoursServices.add#BusinessHours')
                .parameters([startDate: ts('2026-06-08T10:00:00'), hours: 1.0G,
                             businessHourStart: WIN_START, businessHourEnd: WIN_END,
                             businessDayMask: MASK, timeZone: 'America/Santiago']).call()
        then:
        r.dueDate == ts('2026-06-08T11:00:00')
    }

    def "addBusinessHours: 4h Crítica workaround from 09:00 Mon = 13:00 Mon"() {
        when:
        Map r = ec.service.sync().name('mchile.BusinessHoursServices.add#BusinessHours')
                .parameters([startDate: ts('2026-06-08T09:00:00'), hours: 4.0G,
                             businessHourStart: WIN_START, businessHourEnd: WIN_END,
                             businessDayMask: MASK, timeZone: 'America/Santiago']).call()
        then:
        r.dueDate == ts('2026-06-08T13:00:00')
    }

    def "addBusinessHours: 24h Crítica resolution rolls over 3 business days"() {
        // 24 business hours = 9h Mon + 9h Tue + 6h Wed = ends Wed 15:00
        when:
        Map r = ec.service.sync().name('mchile.BusinessHoursServices.add#BusinessHours')
                .parameters([startDate: ts('2026-06-08T09:00:00'), hours: 24.0G,
                             businessHourStart: WIN_START, businessHourEnd: WIN_END,
                             businessDayMask: MASK, timeZone: 'America/Santiago']).call()
        then:
        r.dueDate == ts('2026-06-10T15:00:00')
    }

    def "addBusinessHours: outside-hours start snaps to next opening"() {
        // Start Friday 19:00 → snap to Monday 09:00; add 1h → Monday 10:00
        when:
        Map r = ec.service.sync().name('mchile.BusinessHoursServices.add#BusinessHours')
                .parameters([startDate: ts('2026-06-12T19:00:00'), hours: 1.0G,
                             businessHourStart: WIN_START, businessHourEnd: WIN_END,
                             businessDayMask: MASK, timeZone: 'America/Santiago']).call()
        then:
        r.dueDate == ts('2026-06-15T10:00:00')  // Monday 10:00
    }

    def "getBusinessMinutesBetween: full workday = 540"() {
        when:
        Map r = ec.service.sync().name('mchile.BusinessHoursServices.get#BusinessMinutesBetween')
                .parameters([fromDate: ts('2026-06-08T09:00:00'),
                             toDate:   ts('2026-06-08T18:00:00'),
                             businessHourStart: WIN_START, businessHourEnd: WIN_END,
                             businessDayMask: MASK, timeZone: 'America/Santiago']).call()
        then:
        r.businessMinutes == 540L
    }

    def "getBusinessMinutesBetween: weekend in middle counts only weekday window"() {
        // Fri 17:00 → Mon 10:00:  Fri 17-18 = 60 + Mon 9-10 = 60  -> 120
        when:
        Map r = ec.service.sync().name('mchile.BusinessHoursServices.get#BusinessMinutesBetween')
                .parameters([fromDate: ts('2026-06-12T17:00:00'),
                             toDate:   ts('2026-06-15T10:00:00'),
                             businessHourStart: WIN_START, businessHourEnd: WIN_END,
                             businessDayMask: MASK, timeZone: 'America/Santiago']).call()
        then:
        r.businessMinutes == 120L
    }
}
