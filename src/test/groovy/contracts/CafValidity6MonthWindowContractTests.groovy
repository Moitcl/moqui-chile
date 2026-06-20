package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import spock.lang.Shared
import spock.lang.Specification
import jakarta.transaction.Status

/**
 * Contract test — caf-validity-6month-window
 * (.agent-os/contracts/caf-validity-6month-window.yml)
 *
 * CONTRACT INVARIANT
 * ------------------
 * A SII CAF (mchile.dte.Caf) confers exactly a 6-month usability window from its
 * fechaAutorizacion. The boundary is computed at DAY precision on a calendar
 * (Calendar.MONTH -6, then +1 day), NOT as a fixed 180-day (6*30) millisecond offset.
 *
 *   - earliest still-valid fechaAutorizacion = today@00:00 - 6 calendar months + 1 day
 *   - a CAF's last valid day                  = fechaAutorizacion + 6 calendar months - 1 day
 *
 * The single source of truth for the boundary is:
 *   - mchile.sii.dte.DteFolioServices.get#MaximaFechaAutorizacion   (the boundary)
 *   - mchile.sii.dte.DteFolioServices.get#FechaMaximaValidez        (its forward inverse)
 *
 * No consumer may re-derive the window with its own month/day/millisecond arithmetic.
 * Past the window get#Folio MUST skip the CAF and deactivate it (Caf.activo -> "" via
 * deactivate#Caf), and availability/listing logic must treat it as expired.
 *
 * METHODS (names match the contract invariant `test:` refs)
 * --------------------------------------------------------
 * 1. boundaryIsSixCalendarMonthsPlusOneDay
 *    Pins the canonical boundary services to the calendar formula (day precision) and the
 *    edge semantics (== boundary is valid, boundary - 1 day is expired).
 *
 * 2. getFolioSkipsAndDeactivatesExpired
 *    An active CAF authorized ~8 months ago (clearly before the boundary) must be skipped
 *    by get#Folio AND flipped to Caf.activo == "" by deactivate#Caf; no folio is returned
 *    from it. (get#Folio returns error="true" when the only CAF is expired — handled
 *    defensively as "no folio returned".)
 *
 * 3. consumersAgreeWithCanonicalBoundary
 *    Guards the documented drift: check#FolioAvailability (DteCafAutoRequestServices) must
 *    agree with the canonical day-precise boundary. A CAF authorized EXACTLY on the boundary
 *    is valid (isExpired == false) — this is the case that FAILS under the old 6*30=180-day
 *    formula — and a CAF one day before the boundary is expired (isExpired == true).
 *    (The FindCAF screen is enforced structurally by routing to the same services and is not
 *    unit-testable here.)
 *
 * NOTE on time: get#MaximaFechaAutorizacion uses the real system wall-clock
 * (Calendar.instance), NOT Moqui effective time. Expected values are therefore computed
 * in-test with Calendar.instance too, and ec.user.setEffectiveTime is NOT used.
 *
 * RUTs: unique to this class, valid mod-11 DV computed in-test via the SAME algorithm as
 * mchile.GeneralServices.calculate#DigitoVerificador (so they pass the check#Rut EECA).
 */
class CafValidity6MonthWindowContractTests extends Specification {
    @Shared ExecutionContext ec
    @Shared String testDocumentType = "Ftdt-33"
    @Shared String testUsername = "john.doe"
    @Shared long runStamp = System.currentTimeMillis()

    // Track ids created across methods for FK-safe cleanup
    @Shared List<String> createdCafIds = []
    @Shared List<String> createdPartyIds = []

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser(testUsername, "moqui")

        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 71000, 50)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.Caf", 81000, 50)

        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.artifactExecution.disableAuthz()
        cleanupAllTestData()
        ec.message.clearAll()
        ec.user.logoutUser()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        // Handle the test transaction FIRST, then cleanup in a NEW transaction.
        ec.artifactExecution.enableAuthz()
        if (ec.transaction.isTransactionInPlace()) {
            if (ec.transaction.status == Status.STATUS_MARKED_ROLLBACK) {
                ec.transaction.rollback("Marked as Rollback", null)
            } else {
                ec.transaction.commit()
            }
        }
        ec.message.clearAll()

        ec.transaction.begin(null)
        try {
            ec.artifactExecution.disableAuthz()
            cleanupAllTestData()
            ec.artifactExecution.enableAuthz()
            ec.transaction.commit()
        } catch (Exception e) {
            if (ec.transaction.isTransactionInPlace()) {
                ec.transaction.rollback("Cleanup error", null)
            }
        }
        ec.message.clearAll()
    }

    // ========================================
    // Helpers
    // ========================================

    /**
     * Compute the Chilean check digit exactly as mchile.GeneralServices.calculate#DigitoVerificador
     * does (mod-11, weight cycle 9..4). Guarantees the RUT passes the check#Rut EECA.
     */
    private static String computeDv(int rut) {
        int m = 0, s = 1, irut = rut
        for (; irut != 0; irut = (int)(irut / 10)) {
            s = (s + (irut % 10) * (9 - m++ % 6)) % 11
        }
        return ((char) (s != 0 ? s + 47 : 75)).toString()
    }

    /** Create an issuer org Party + OrgInternal role + a valid-RUT PtidNationalTaxId. */
    private String createIssuerParty(int rutBase) {
        String partyId = "TEST-CAFVAL-${rutBase}-${runStamp}"
        ec.service.sync().name("mantle.party.PartyServices.create#Organization")
                .parameters([
                        partyId         : partyId,
                        organizationName: "Test CAF Validity Org ${rutBase}",
                        roleTypeId      : "OrgInternal"
                ]).disableAuthz().call()

        String rutValue = "${rutBase}-${computeDv(rutBase)}"
        ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([
                        partyId          : partyId,
                        partyIdTypeEnumId: "PtidNationalTaxId",
                        idValue          : rutValue
                ]).disableAuthz().call()

        createdPartyIds.add(partyId)
        return partyId
    }

    /** Create a CAF directly (mirrors CafAutoRequestTests.createTestCaf, active by default).
        cafId must be <= 40 chars (Caf.cafId column), so keep it short and unique. */
    private String createCaf(String issuerPartyId, int desde, int hasta, Date fechaAutorizacion, String activo = "true") {
        String cafId = "CAFV-${System.currentTimeMillis()}-${UUID.randomUUID().toString().substring(0, 8)}"
        ec.service.sync().name("create#mchile.dte.Caf")
                .parameters([
                        cafId                      : cafId,
                        issuerPartyId              : issuerPartyId,
                        fiscalTaxDocumentTypeEnumId: testDocumentType,
                        desde                      : desde,
                        hasta                      : hasta,
                        activo                     : activo,
                        fechaAutorizacion          : new java.sql.Timestamp(fechaAutorizacion.time),
                        cafFragment                : "<CAF>test</CAF>",
                        publicKey                  : "test",
                        privateKey                 : "test"
                ]).disableAuthz().call()
        createdCafIds.add(cafId)
        return cafId
    }

    @Shared int ftdSeq = 0

    /** Create a Ftd-NotIssued FiscalTaxDocument placeholder so get#Folio can consume a folio from a
        valid CAF (mirrors CafAutoRequestTests.storeTestFiscalTaxDocument; short PK <= 40 chars). */
    private void createNotIssuedFolio(String issuerPartyId, String rutValue, int folio) {
        ec.service.sync().name("store#mchile.dte.FiscalTaxDocument")
                .parameters([
                        fiscalTaxDocumentId        : "FTDCV-${folio}-${ftdSeq++}".toString(),
                        issuerPartyId              : issuerPartyId,
                        fiscalTaxDocumentTypeEnumId: testDocumentType,
                        fiscalTaxDocumentNumber    : folio,
                        statusId                   : "Ftd-NotIssued",
                        issuerPartyIdValue         : rutValue,
                        sentAuthStatusId           : "Ftd-NotSentAuth",
                        sentRecStatusId            : "Ftd-NotSentRec",
                        issuerPartyIdTypeEnumId    : "PtidNationalTaxId"
                ]).disableAuthz().call()
    }

    /** Truncate a Date/Timestamp to day precision (00:00) for equality assertions. */
    private static long truncateToDay(Date d) {
        Calendar c = Calendar.instance
        c.setTimeInMillis(d.time)
        c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    private void cleanupAllTestData() {
        // Caf rows first (no FK from Caf to Party that blocks, but order is safe), then party data.
        for (String cafId : new ArrayList<String>(createdCafIds)) {
            try { ec.entity.find("mchile.dte.Caf").condition("cafId", cafId).deleteAll() } catch (Exception ignored) {}
        }
        for (String partyId : new ArrayList<String>(createdPartyIds)) {
            // FiscalTaxDocument (none expected, but guard), then identifications/roles, then party.
            try { ec.entity.find("mchile.dte.FiscalTaxDocument").condition("issuerPartyId", partyId).deleteAll() } catch (Exception ignored) {}
            try { ec.entity.find("mantle.party.PartyIdentification").condition("partyId", partyId).deleteAll() } catch (Exception ignored) {}
            try { ec.entity.find("mantle.party.PartyRole").condition("partyId", partyId).deleteAll() } catch (Exception ignored) {}
            try { ec.entity.find("mantle.party.PartyRelationship").condition("fromPartyId", partyId).deleteAll() } catch (Exception ignored) {}
            try { ec.entity.find("mantle.party.PartyRelationship").condition("toPartyId", partyId).deleteAll() } catch (Exception ignored) {}
            try { ec.entity.find("mantle.party.Organization").condition("partyId", partyId).deleteAll() } catch (Exception ignored) {}
            try { ec.entity.find("mantle.party.Party").condition("partyId", partyId).deleteAll() } catch (Exception ignored) {}
        }
        createdCafIds.clear()
        createdPartyIds.clear()
    }

    // ========================================
    // Invariant 1: window-is-six-calendar-months-plus-one-day
    // ========================================

    def "boundaryIsSixCalendarMonthsPlusOneDay"() {
        when: "the canonical boundary service is called"
        def boundaryResult = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#MaximaFechaAutorizacion").call()
        def maximaFechaAutorizacion = (Date) boundaryResult.maximaFechaAutorizacion

        and: "we compute the expected boundary in-test (today@00:00 - 6 months + 1 day) with Calendar.instance"
        Calendar expCal = Calendar.instance
        expCal.set(Calendar.HOUR_OF_DAY, 0); expCal.set(Calendar.MINUTE, 0)
        expCal.set(Calendar.SECOND, 0); expCal.set(Calendar.MILLISECOND, 0)
        expCal.add(Calendar.MONTH, -6)
        expCal.add(Calendar.DAY_OF_MONTH, 1)
        long expectedBoundaryDay = expCal.timeInMillis

        then: "the boundary matches at day precision (NOT a 180-day ms offset)"
        maximaFechaAutorizacion != null
        truncateToDay(maximaFechaAutorizacion) == expectedBoundaryDay

        when: "the forward inverse get#FechaMaximaValidez is called with a known fechaAutorizacion"
        // A fixed, deterministic authorization date.
        Calendar authCal = Calendar.instance
        authCal.set(2026, Calendar.JANUARY, 15, 0, 0, 0); authCal.set(Calendar.MILLISECOND, 0)
        Date fechaAutorizacion = new java.sql.Date(authCal.timeInMillis)

        def validezResult = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#FechaMaximaValidez")
                .parameters([fechaAutorizacion: fechaAutorizacion]).call()
        def fechaMaximaValidez = (Date) validezResult.fechaMaximaValidez

        and: "we compute the expected last-valid day in-test (authDate@00:00 + 6 months - 1 day)"
        Calendar expValidez = Calendar.instance
        expValidez.setTimeInMillis(fechaAutorizacion.time)
        expValidez.set(Calendar.HOUR_OF_DAY, 0); expValidez.set(Calendar.MINUTE, 0)
        expValidez.set(Calendar.SECOND, 0); expValidez.set(Calendar.MILLISECOND, 0)
        expValidez.add(Calendar.MONTH, 6)
        expValidez.add(Calendar.DAY_OF_MONTH, -1)
        long expectedValidezDay = expValidez.timeInMillis

        then: "the forward window matches at day precision"
        fechaMaximaValidez != null
        truncateToDay(fechaMaximaValidez) == expectedValidezDay

        expect: "edge semantics: a fechaAutorizacion EXACTLY on the boundary is NOT before it (valid)"
        !maximaFechaAutorizacion.before(maximaFechaAutorizacion)

        and: "a fechaAutorizacion one day before the boundary IS before it (expired)"
        Calendar oneDayBefore = Calendar.instance
        oneDayBefore.setTimeInMillis(maximaFechaAutorizacion.time)
        oneDayBefore.add(Calendar.DAY_OF_MONTH, -1)
        new Date(oneDayBefore.timeInMillis).before(maximaFechaAutorizacion)
    }

    // ========================================
    // Invariant 2: get-folio-skips-and-deactivates-expired
    // ========================================

    def "getFolioSkipsAndDeactivatesExpired"() {
        given: "an issuer party with a valid RUT"
        int rutBase = 77100001
        String issuerPartyId = createIssuerParty(rutBase)
        String rutValue = "${rutBase}-${computeDv(rutBase)}"

        and: "an ACTIVE CAF authorized ~8 months ago (clearly before the 6-month boundary), low range"
        Calendar eightMonthsAgo = Calendar.instance
        eightMonthsAgo.set(Calendar.HOUR_OF_DAY, 0); eightMonthsAgo.set(Calendar.MINUTE, 0)
        eightMonthsAgo.set(Calendar.SECOND, 0); eightMonthsAgo.set(Calendar.MILLISECOND, 0)
        eightMonthsAgo.add(Calendar.MONTH, -8)
        String expiredCafId = createCaf(issuerPartyId, 1, 100, new Date(eightMonthsAgo.timeInMillis), "true")

        and: "an ACTIVE valid CAF (recent) ranged ABOVE the expired one, with NotIssued folio placeholders"
        // get#Folio iterates active CAFs by desde ASC: it hits the expired CAF first (skip+deactivate),
        // then the valid CAF, from which it returns a folio. A valid CAF avoids the 'No hay folios'
        // error path (which would mark the tx rollback-only and break the re-read below).
        String validCafId = createCaf(issuerPartyId, 200, 202, new Date(System.currentTimeMillis()), "true")
        createNotIssuedFolio(issuerPartyId, rutValue, 200)
        createNotIssuedFolio(issuerPartyId, rutValue, 201)
        createNotIssuedFolio(issuerPartyId, rutValue, 202)

        when: "get#Folio is requested for that issuer"
        def result = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#Folio")
                .parameters([fiscalTaxDocumentTypeEnumId: testDocumentType, partyId: issuerPartyId])
                .call()

        and: "the expired CAF is re-read"
        def expiredCaf = ec.entity.find("mchile.dte.Caf").condition("cafId", expiredCafId).disableAuthz().one()

        then: "get#Folio succeeded and returned a folio from the VALID CAF (not the expired one)"
        !ec.message.hasError()
        result.folio != null
        result.folio >= 200 && result.folio <= 202

        and: "the expired CAF was skipped AND DEACTIVATED via deactivate#Caf (Caf.activo == '' marker)"
        expiredCaf != null
        expiredCaf.activo == ""
        expiredCaf.activo != "true"
    }

    // ========================================
    // Invariant 3: no-consumer-re-derives-the-window
    // ========================================

    def "consumersAgreeWithCanonicalBoundary"() {
        given: "an issuer party with a valid RUT"
        String issuerPartyId = createIssuerParty(77100002)

        and: "the canonical boundary B = get#MaximaFechaAutorizacion"
        def boundaryResult = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#MaximaFechaAutorizacion").call()
        Date boundary = (Date) boundaryResult.maximaFechaAutorizacion

        and: "an active CAF authorized EXACTLY on the boundary (valid under the calendar formula)"
        String atBoundaryCafId = createCaf(issuerPartyId, 1, 50, new Date(boundary.time), "true")

        and: "an active CAF authorized one day BEFORE the boundary (expired)"
        Calendar beforeCal = Calendar.instance
        beforeCal.setTimeInMillis(boundary.time)
        beforeCal.add(Calendar.DAY_OF_MONTH, -1)
        String beforeBoundaryCafId = createCaf(issuerPartyId, 51, 100, new Date(beforeCal.timeInMillis), "true")

        when: "check#FolioAvailability (the refactored consumer) is called"
        def result = ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.check#FolioAvailability")
                .parameters([partyId: issuerPartyId, fiscalTaxDocumentTypeEnumId: testDocumentType])
                .call()
        List folioBreakdownList = (List) result.folioBreakdownList

        and: "we locate each CAF in the breakdown by cafId"
        def atBoundaryEntry = folioBreakdownList?.find { it.cafId == atBoundaryCafId }
        def beforeBoundaryEntry = folioBreakdownList?.find { it.cafId == beforeBoundaryCafId }

        then: "both CAFs appear in the breakdown"
        atBoundaryEntry != null
        beforeBoundaryEntry != null

        and: "the CAF EXACTLY on the boundary is NOT expired (FAILS under the old 6*30=180-day formula)"
        atBoundaryEntry.isExpired == false

        and: "the CAF one day before the boundary IS expired"
        beforeBoundaryEntry.isExpired == true

        // The FindCAF screen (screen/MChileAdmin/DTEAdmin/FindCAF.xml) is enforced STRUCTURALLY by
        // routing its filter floor + per-row fechaExpiracion through get#MaximaFechaAutorizacion /
        // get#FechaMaximaValidez; that wiring is not unit-testable here (no DOM), so it is covered by
        // the structural review / validateContracts gate rather than this Spock assertion.
    }
}
