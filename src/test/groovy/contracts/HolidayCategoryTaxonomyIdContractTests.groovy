package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `holiday-category-taxonomy-id`.
   See runtime/component/MoquiChile/.agent-os/contracts/holiday-category-taxonomy-id.yml

   Contract (kind: domain-invariant): every Chilean holiday is tagged with WorkEffortCategory ids
   drawn ONLY from the seeded HolidayChl* taxonomy. The taxonomy is seeded in data/AABAdministrative.xml
   as eight mantle.work.effort.WorkEffortCategory rows: HolidayChl, HolidayChlReligioso,
   HolidayChlIrrenunciable, HolidayChlCivil, HolidayChlBancario, HolidayChlElections,
   HolidayChlAricaParinacota, HolidayChlChillan.

   Writer under test (service/mchile/HolidayServices.xml):
     - mchile.HolidayServices.calculate#Holidays   in: year (Integer, required); out: none.
         Iterates the HolidaysChile EnumerationType members, calls the per-holiday
         calculate#HChl* service which returns a categoryList of WorkEffortCategory ids, then for
         each holiday WorkEffort (workEffortId='CHL_<year>_<enumId>') persists one
         create#mantle.work.effort.WorkEffortCategoryAppl row per category id.

   Canonical read under test:
     - mchile.HolidayServices.find#HolidaysOnDate  in: holidayDate (type="Date", required)
         [+ optional workEffortCategoryId, ownerPartyId]; out: holidayList (List), isHoliday
         (Boolean). When workEffortCategoryId is supplied it narrows the match to that category.

   THE BUG THIS GUARDS AGAINST: a typo where producers wrote the ENGLISH 'HolidayChlReligious'
   instead of the SEEDED SPANISH 'HolidayChlReligioso' (just fixed across 12 sites). Because
   WorkEffortCategoryAppl has NO foreign key to WorkEffortCategory, an unseeded category id is
   written as a SILENT ORPHAN -- no constraint violation, no error. The only way to catch it is to
   compare every written workEffortCategoryId against the seeded WorkEffortCategory set, which the
   first test does. The second test proves the producer's category id and the finder's filter id
   are the SAME seeded value end-to-end: if the typo returned, religious holidays would be tagged
   'HolidayChlReligious' while find#HolidaysOnDate filters on 'HolidayChlReligioso', so the lookup
   would return isHoliday=false.

   Generator behavior verified (service/mchile/HolidayServices.xml):
     - calculate#HChlNAVI (Navidad) => month=12 day=25, categoryList=['HolidayChl',
       'HolidayChlReligioso', ...] for year >= 2004 (so YEAR=2026 tags it HolidayChlReligioso).
       Fixed date, no Ley-19668 shifting -- the simplest religious anchor.
     - calculate#HChlICON (Inmaculada Concepción) => month=12 day=8, also HolidayChlReligioso.

   This class MUTATES: each test calls calculate#Holidays(YEAR) inside its own per-test
   transaction and rolls back, so the year's holiday WorkEffort + WorkEffortCategoryAppl rows are
   created and discarded per test and the tests are independent.

   Conventions: extends spock.lang.Specification; login "john.doe"/"moqui"; disableAuthz();
   clearAll() in setup(); per-test transaction begin()/rollback("test cleanup", null). */

class HolidayCategoryTaxonomyIdContractTests extends Specification {
    @Shared protected final static Logger logger =
            LoggerFactory.getLogger(HolidayCategoryTaxonomyIdContractTests.class)
    @Shared ExecutionContext ec

    static final String CALCULATE = "mchile.HolidayServices.calculate#Holidays"
    static final String FIND_ON_DATE = "mchile.HolidayServices.find#HolidaysOnDate"

    static final int YEAR = 2026
    static final String RELIGIOUS_CATEGORY = "HolidayChlReligioso"
    // Navidad: fixed Dec 25, tagged HolidayChlReligioso for any year >= 2004 (calculate#HChlNAVI).
    static final java.sql.Date NAVIDAD_DATE = java.sql.Date.valueOf("${YEAR}-12-25")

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

    def "writtenCategoriesAreSeeded"() {
        given: "the seeded HolidayChl* WorkEffortCategory id set"
        Set<String> seededCategoryIds = ec.entity.find("mantle.work.effort.WorkEffortCategory")
                .condition("workEffortCategoryId", "like", "HolidayChl%")
                .list()
                .collect { it.workEffortCategoryId as String } as Set
        // sanity: the taxonomy is seeded
        assert seededCategoryIds.contains("HolidayChl")
        assert seededCategoryIds.contains(RELIGIOUS_CATEGORY)

        when: "calculate#Holidays creates the year's holiday WorkEfforts and their category appls"
        ec.service.sync().name(CALCULATE).parameters([year: YEAR]).call()

        then: "no service error"
        !ec.message.hasError()

        when: "every WorkEffortCategoryAppl row for this year's holidays is collected"
        List<EntityValue> holidayWes = ec.entity.find("mantle.work.effort.WorkEffort")
                .condition("workEffortId", "like", "CHL_${YEAR}_%")
                .condition("purposeEnumId", "WepHoliday")
                .list()
        List<String> holidayWeIds = holidayWes.collect { it.workEffortId as String }
        List<EntityValue> categoryAppls = holidayWeIds.isEmpty() ? [] :
                ec.entity.find("mantle.work.effort.WorkEffortCategoryAppl")
                        .condition("workEffortId", "in", holidayWeIds)
                        .list()

        then: "at least one category appl was written (sanity)"
        !categoryAppls.isEmpty()

        and: "EVERY written workEffortCategoryId is a seeded HolidayChl* id (no silent orphans)"
        // Collect offenders WITH their owning workEffortId so a failure pinpoints the bad row.
        // This is what catches the 'HolidayChlReligious' (English) typo: it is not seeded, so it
        // would appear here as an orphan.
        List<String> offenders = categoryAppls
                .findAll { !seededCategoryIds.contains(it.workEffortCategoryId as String) }
                .collect { "${it.workEffortId}=>${it.workEffortCategoryId}" as String }
        offenders == []

        and: "the religious category specifically appears, proving religious holidays are tagged with the seeded id"
        categoryAppls.any { (it.workEffortCategoryId as String) == RELIGIOUS_CATEGORY }
    }

    def "religiousHolidaysClassifiedAndFindable"() {
        given: "the year's holidays (and their category appls) are created"
        ec.service.sync().name(CALCULATE).parameters([year: YEAR]).call()
        assert !ec.message.hasError()

        when: "the canonical finder is asked about Navidad (2026-12-25) narrowed to the seeded religious category"
        Map result = ec.service.sync().name(FIND_ON_DATE)
                .parameters([holidayDate: NAVIDAD_DATE, workEffortCategoryId: RELIGIOUS_CATEGORY]).call()

        then: "it resolves as a holiday with a non-empty list"
        // End-to-end proof that the producer's category id and the finder's filter id are the SAME
        // seeded value. If the 'HolidayChlReligious' typo returned, the producer would tag Navidad
        // with the English id, this filter (Spanish) would match nothing, and isHoliday would be false.
        result.isHoliday == true
        result.holidayList != null
        !((List) result.holidayList).isEmpty()
    }
}
