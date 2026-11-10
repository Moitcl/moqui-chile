package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import spock.lang.Shared
import spock.lang.Specification

/**
 * Pre-flight / local-logic unit tests for anular#Folios
 * (service/mchile/sii/dte/DteFolioServices.xml:1202-1474).
 *
 * SCOPE — WHAT THIS FILE DOES AND DOES NOT COVER
 * -----------------------------------------------
 * This is a plain Spock unit test, NOT a data-contract test (no matching .agent-os/contracts/*.yml —
 * the `fiscal-tax-document-issued-status` contract already owns the statusId-transition-validity half
 * of this service's behavior; see FiscalTaxDocumentIssuedStatusContractTests).
 *
 * anular#Folios does all of its input validation and a LOCAL FiscalTaxDocument.statusId pre-flight gate
 * BEFORE it ever contacts SII (DteFolioServices.xml:1231-1321). Everything from that point onward —
 * the actual af_anular3/af_anular HTTP round-trip via SiiAuthenticator/RestClient, the HTML scraping,
 * and classifyResponse's success/ambiguous/rejected classification — requires a live SII session and is
 * NOT unit-testable here, for the same reason documented for request#NewCaf / reobtain#Caf in
 * CafAutoRequestConfigContractTests (see that file's header, and its "everyAttemptLogged" test comment):
 * there is no mocking seam for SiiAuthenticator.createRestClient() / the live HTTP call in this codebase,
 * and no test anywhere attempts to fake one. This file therefore deliberately stays on the pre-flight
 * side of the service and never supplies a fixture that would let execution fall through to the
 * SiiAuthenticator block (DteFolioServices.xml:1324+).
 *
 * COVERAGE
 * --------
 *  1. motivoValidation            — missing/blank motivo and >100-char motivo are rejected; a valid
 *                                    short motivo passes this gate (and is caught by the next one).
 *  2. rangeValidation             — folioInicial > folioFinal, and a requested sub-range outside
 *                                    cafRangeFields' folioIni/folioFin, are both rejected.
 *  3. rutEmpMismatch               — cafRangeFields.rutEmp not matching the resolved issuer RUT is
 *                                    rejected (requires a real PartyDteParams-backed fixture, since this
 *                                    gate sits after load#DteConfig).
 *  4. localStatusAbortsWithZeroSideEffects — THE main safety property: one folio in range outside
 *                                    {Ftd-NotIssued, Ftd-Cancelled} aborts the WHOLE call, and NONE of
 *                                    the fixture rows' statusId changes.
 *  5. idempotentShortCircuitNoSiiContact — every folio in range already Ftd-Cancelled short-circuits
 *                                    at DteFolioServices.xml:1315-1321 (the `<return/>` sits BEFORE
 *                                    siiAccessLogMap is even set and before SiiAuthenticator is touched),
 *                                    so zero SiiAccessLog rows are written for the call — a real,
 *                                    structurally-guaranteed assertion, not a brittle one.
 *  6. missingFolioDoesNotBlock    — a folio with no local FiscalTaxDocument row at all does not abort
 *                                    the call (treated the same as Ftd-NotIssued); a folio that IS
 *                                    locally registered but in an invalid status still aborts the whole
 *                                    call, in the same range.
 *
 * FIXTURE NOTE
 * ------------
 * Each scenario that needs a real issuer uses its OWN partyId + a distinct valid mod-11 RUT (DV computed
 * at runtime via calculate#DigitoVerificador, never hand-computed) so tests cannot collide. Mirrors the
 * Party/Organization/PartyIdentification/PartyDteParams fixture shape in DTE/EnvioChunkingTests.groovy
 * (dummy certData so load#DteConfig's RUT/config resolution succeeds without a real certificate) and the
 * FiscalTaxDocument fixture shape in contracts/CafAutoRequestConfigContractTests.groovy.
 */
class AnularFoliosPreflightTests extends Specification {
    @Shared ExecutionContext ec
    @Shared org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(AnularFoliosPreflightTests.class)
    @Shared String testUsername = "john.doe"
    @Shared String DUMMY_CERT_B64 = 'QUJDREVGMTIzNDU2'

    // Distinct per-scenario fixtures so tests cannot collide.
    @Shared String RUTMM_PARTY = "TEST_ANF_RUTMM"   // rutEmpMismatch
    @Shared String ABORT_PARTY = "TEST_ANF_ABORT"   // localStatusAbortsWithZeroSideEffects
    @Shared String IDEMP_PARTY = "TEST_ANF_IDEMP"   // idempotentShortCircuitNoSiiContact
    @Shared String MISSING_PARTY = "TEST_ANF_MISSING"   // missingFolioNoLongerBlocks
    @Shared List<String> ALL_TEST_PARTY_IDS = [RUTMM_PARTY, ABORT_PARTY, IDEMP_PARTY, MISSING_PARTY]

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser(testUsername, "moqui")
        ec.artifactExecution.disableAuthz()
        cleanupTestData() // start from a clean slate
    }

    def cleanupSpec() {
        ec.artifactExecution.disableAuthz()
        cleanupTestData()
        ec.message.clearAll()
        ec.user.logoutUser()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        // Handle transaction state FIRST, then cleanup in a NEW transaction (prevents cascade failures).
        // Always roll back (never commit) the per-test transaction: nothing in this file needs its
        // fixtures to survive past the test, and committing them (e.g. test 008's no-error happy path)
        // would risk leftover rows surviving a half-failed cleanupTestData() and poisoning the next run
        // with a duplicate-PK error in createIssuer().
        ec.artifactExecution.enableAuthz()

        if (ec.transaction.isTransactionInPlace()) {
            ec.transaction.rollback("AnularFoliosPreflightTests cleanup", null)
        }

        ec.message.clearAll()

        ec.transaction.begin(null)
        try {
            ec.artifactExecution.disableAuthz()
            cleanupTestData()
            ec.artifactExecution.enableAuthz()
            ec.transaction.commit()
        } catch (Exception e) {
            logger.warn("Error during cleanup: ${e.message}")
            if (ec.transaction.isTransactionInPlace()) {
                ec.transaction.rollback("Cleanup error", null)
            }
        }

        ec.message.clearAll()
    }

    // ========================================
    // Fixture helpers
    // ========================================

    private void tryDelete(Closure c) {
        try { c.call() } catch (Throwable t) { logger.warn("cleanup delete skipped: ${t.message}") }
    }

    private void cleanupTestData() {
        tryDelete { ec.entity.find("mchile.sii.SiiAccessLog").condition("partyId", "in", ALL_TEST_PARTY_IDS).deleteAll() }
        tryDelete { ec.entity.find("mchile.dte.FiscalTaxDocument").condition("issuerPartyId", "in", ALL_TEST_PARTY_IDS).deleteAll() }
        tryDelete { ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", "in", ALL_TEST_PARTY_IDS).deleteAll() }
        tryDelete { ec.entity.find("mantle.party.PartyIdentification").condition("partyId", "in", ALL_TEST_PARTY_IDS).deleteAll() }
        tryDelete { ec.entity.find("mantle.party.Organization").condition("partyId", "in", ALL_TEST_PARTY_IDS).deleteAll() }
        tryDelete { ec.entity.find("mantle.party.Party").condition("partyId", "in", ALL_TEST_PARTY_IDS).deleteAll() }
    }

    /** Creates a minimal DTE-capable issuer (Party/Organization/PartyIdentification/PartyDteParams) and
     *  returns [fullRut, rutEmp, dvEmp] matching exactly how anular#Folios derives rutEmp/dvEmp
     *  (DteFolioServices.xml:1255-1256: substring-based split of rutOrganizacion). The DV is computed at
     *  runtime (never hand-computed) so a wrong DV can never silently kill the fixture via the check#Rut
     *  EECA on PartyIdentification. */
    private Map createIssuer(String partyId, String rutDigits) {
        def dvResult = ec.service.sync().name("mchile.GeneralServices.calculate#DigitoVerificador")
                .parameters([rut: Integer.parseInt(rutDigits)]).call()
        String dv = dvResult.dv as String
        String fullRut = "${rutDigits}-${dv}"

        ec.entity.makeValue("mantle.party.Party")
                .setAll([partyId: partyId, partyTypeEnumId: 'PtyOrganization', disabled: 'N']).create()
        ec.entity.makeValue("mantle.party.Organization")
                .setAll([partyId: partyId, organizationName: "Test Anular Folios ${partyId}"]).create()
        ec.entity.makeValue("mantle.party.PartyIdentification")
                .setAll([partyId: partyId, partyIdTypeEnumId: 'PtidNationalTaxId', idValue: fullRut]).create()
        ec.entity.makeValue("mchile.dte.PartyDteParams")
                .setAll([partyId: partyId, razonSocialOrganizacion: "Test Anular Folios ${partyId}",
                         certData: DUMMY_CERT_B64, passCert: 'x']).create()

        return [fullRut: fullRut, rutEmp: rutDigits, dvEmp: dv]
    }

    private void storeFtd(String partyId, String issuerRutFull, int folioNumber, String statusId) {
        String ftdId = "33-${partyId.replace('_', '')}-${folioNumber}"
        ec.service.sync().name("store#mchile.dte.FiscalTaxDocument")
                .parameters([
                        fiscalTaxDocumentId: ftdId,
                        issuerPartyId: partyId,
                        fiscalTaxDocumentTypeEnumId: 'Ftdt-33',
                        fiscalTaxDocumentNumber: folioNumber,
                        statusId: statusId,
                        issuerPartyIdValue: issuerRutFull,
                        sentAuthStatusId: 'Ftd-NotSentAuth',
                        sentRecStatusId: 'Ftd-NotSentRec',
                        issuerPartyIdTypeEnumId: 'PtidNationalTaxId'
                ]).call()
    }

    private Map cafRangeFields(Map issuer, int cafFolioIni, int cafFolioFin, String rutEmpOverride = null) {
        [
                rutEmp: rutEmpOverride ?: issuer.rutEmp,
                dvEmp: issuer.dvEmp,
                dia: '1', ano: '2026', mes: '1',
                codDocto: '33',
                folioIni: cafFolioIni,
                folioFin: cafFolioFin,
                cantDoctos: (cafFolioFin - cafFolioIni + 1).toString()
        ]
    }

    // ========================================
    // 1 — motivoValidation
    // ========================================

    def "001 - missing or blank motivo is rejected before any entity work"() {
        given: "a syntactically valid range/CAF shape, but no partyId lookup is ever reached"
        def dummyCaf = [rutEmp: '1', dvEmp: '1', dia: '1', ano: '2026', mes: '1', codDocto: '33', folioIni: 1, folioFin: 100, cantDoctos: '100']

        when: "motivo is omitted entirely"
        ec.service.sync().name("mchile.sii.dte.DteFolioServices.anular#Folios")
                .parameters([partyId: 'TEST_ANF_NOOP', cafRangeFields: dummyCaf,
                             folioInicial: 1, folioFinal: 5]).call()

        then: "rejected by the framework's required-parameter validation (never reaches the service's own actions)"
        ec.message.hasError()

        cleanup:
        ec.message.clearAll()
    }

    def "001b - blank motivo is rejected by the service's own trim check"() {
        given: "a syntactically valid range/CAF shape, but no partyId lookup is ever reached"
        def dummyCaf = [rutEmp: '1', dvEmp: '1', dia: '1', ano: '2026', mes: '1', codDocto: '33', folioIni: 1, folioFin: 100, cantDoctos: '100']

        when: "motivo is blank (non-null, so it passes required-parameter validation and reaches the action)"
        ec.service.sync().name("mchile.sii.dte.DteFolioServices.anular#Folios")
                .parameters([partyId: 'TEST_ANF_NOOP', cafRangeFields: dummyCaf,
                             folioInicial: 1, folioFinal: 5, motivo: '   ']).call()

        then: "the service rejects it with the motivo-specific message"
        ec.message.hasError()
        ec.message.getErrorsString().contains('Debe especificar un motivo')

        cleanup:
        ec.message.clearAll()
    }

    def "002 - motivo over 100 characters is rejected"() {
        given: "a syntactically valid range/CAF shape"
        def dummyCaf = [rutEmp: '1', dvEmp: '1', dia: '1', ano: '2026', mes: '1', codDocto: '33', folioIni: 1, folioFin: 100, cantDoctos: '100']
        String longMotivo = 'X' * 101

        when:
        ec.service.sync().name("mchile.sii.dte.DteFolioServices.anular#Folios")
                .parameters([partyId: 'TEST_ANF_NOOP', cafRangeFields: dummyCaf,
                             folioInicial: 1, folioFinal: 5, motivo: longMotivo]).call()

        then:
        ec.message.hasError()
        ec.message.getErrorsString().contains('no puede exceder los 100 caracteres')

        cleanup:
        ec.message.clearAll()
    }

    def "003 - a valid short motivo passes the motivo gate (next gate fires instead)"() {
        given: "a valid motivo, but folioInicial > folioFinal (fails the NEXT gate, not this one)"
        def dummyCaf = [rutEmp: '1', dvEmp: '1', dia: '1', ano: '2026', mes: '1', codDocto: '33', folioIni: 1, folioFin: 100, cantDoctos: '100']

        when:
        ec.service.sync().name("mchile.sii.dte.DteFolioServices.anular#Folios")
                .parameters([partyId: 'TEST_ANF_NOOP', cafRangeFields: dummyCaf,
                             folioInicial: 10, folioFinal: 5, motivo: 'Error de digitación']).call()

        then: "the error is the RANGE message, not the motivo message -- proves the motivo gate was passed"
        ec.message.hasError()
        !ec.message.getErrorsString().contains('motivo')
        ec.message.getErrorsString().contains('Rango de folios inválido')

        cleanup:
        ec.message.clearAll()
    }

    // ========================================
    // 2 — rangeValidation
    // ========================================

    def "004 - folioInicial greater than folioFinal is rejected"() {
        given:
        def dummyCaf = [rutEmp: '1', dvEmp: '1', dia: '1', ano: '2026', mes: '1', codDocto: '33', folioIni: 1, folioFin: 100, cantDoctos: '100']

        when:
        ec.service.sync().name("mchile.sii.dte.DteFolioServices.anular#Folios")
                .parameters([partyId: 'TEST_ANF_NOOP', cafRangeFields: dummyCaf,
                             folioInicial: 50, folioFinal: 20, motivo: 'Error de digitación']).call()

        then:
        ec.message.hasError()
        ec.message.getErrorsString().contains('Rango de folios inválido')

        cleanup:
        ec.message.clearAll()
    }

    def "005 - requested sub-range outside the CAF's authorized range is rejected"() {
        given: "a CAF authorized only for 100-200, but the caller asks to void 1-5"
        def dummyCaf = [rutEmp: '1', dvEmp: '1', dia: '1', ano: '2026', mes: '1', codDocto: '33', folioIni: 100, folioFin: 200, cantDoctos: '100']

        when:
        ec.service.sync().name("mchile.sii.dte.DteFolioServices.anular#Folios")
                .parameters([partyId: 'TEST_ANF_NOOP', cafRangeFields: dummyCaf,
                             folioInicial: 1, folioFinal: 5, motivo: 'Error de digitación']).call()

        then:
        ec.message.hasError()
        ec.message.getErrorsString().contains('no está contenido en el CAF seleccionado')

        cleanup:
        ec.message.clearAll()
    }

    // ========================================
    // 3 — rutEmpMismatch (needs a real issuer fixture; this gate sits after load#DteConfig)
    // ========================================

    def "006 - cafRangeFields.rutEmp not matching the resolved issuer RUT is rejected"() {
        given: "a real issuer fixture, valid motivo and range, but a CAF rutEmp belonging to someone else"
        def issuer = createIssuer(RUTMM_PARTY, '81234567')
        def caf = cafRangeFields(issuer, 1, 100, '99999999') // mismatched rutEmp
        // Commit the fixture and start a fresh transaction: anular#Folios' expected rejection marks the
        // ambient transaction rollback-only (standard Moqui service-error behavior), which would make the
        // "then:" verification read below fail with "Cannot get connection, transaction not in operable
        // status" if it shared that transaction. Mirrors CafAutoRequestConfigContractTests#everyAttemptLogged.
        ec.transaction.commit()
        ec.transaction.begin(null)

        when:
        ec.service.sync().name("mchile.sii.dte.DteFolioServices.anular#Folios")
                .parameters([partyId: RUTMM_PARTY, cafRangeFields: caf,
                             folioInicial: 1, folioFinal: 5, motivo: 'Error de digitación']).call()
        // The expected rejection just marked THIS transaction rollback-only too; start a fresh one for
        // the verification read below (ec.message state is session-scoped and survives this).
        ec.transaction.rollback("expected anular#Folios rejection", null)
        ec.transaction.begin(null)

        then: "rejected specifically on the RUT-mismatch message (proves load#DteConfig + prior gates passed)"
        ec.message.hasError()
        ec.message.getErrorsString().contains('no corresponde al emisor')

        and: "no FiscalTaxDocument work was ever attempted (this gate is before the FTD lookup)"
        ec.entity.find("mchile.dte.FiscalTaxDocument").condition("issuerPartyId", RUTMM_PARTY).count() == 0
    }

    // ========================================
    // 4 — localStatusAbortsWithZeroSideEffects (THE main safety property)
    // ========================================

    def "007 - a folio outside Ftd-NotIssued/Ftd-Cancelled aborts the whole call with zero side effects"() {
        given: "3 fixture folios, one of them NOT voidable locally (Ftd-Issued)"
        def issuer = createIssuer(ABORT_PARTY, '82345678')
        storeFtd(ABORT_PARTY, issuer.fullRut as String, 101, 'Ftd-NotIssued')
        storeFtd(ABORT_PARTY, issuer.fullRut as String, 102, 'Ftd-Issued')   // must block the whole call
        storeFtd(ABORT_PARTY, issuer.fullRut as String, 103, 'Ftd-NotIssued')
        def caf = cafRangeFields(issuer, 101, 103)
        // Commit the fixture and start a fresh transaction: anular#Folios' expected abort marks the
        // ambient transaction rollback-only (standard Moqui service-error behavior), which would make the
        // "and:" verification reads below fail with "Cannot get connection, transaction not in operable
        // status" if they shared that transaction. Mirrors CafAutoRequestConfigContractTests#everyAttemptLogged.
        ec.transaction.commit()
        ec.transaction.begin(null)

        when: "anular#Folios is called for the full 101-103 range with a valid motivo"
        ec.service.sync().name("mchile.sii.dte.DteFolioServices.anular#Folios")
                .parameters([partyId: ABORT_PARTY, cafRangeFields: caf,
                             folioInicial: 101, folioFinal: 103, motivo: 'Error de digitación']).call()
        // The expected abort just marked THIS transaction rollback-only too; start a fresh one for the
        // verification reads below (ec.message state is session-scoped and survives this).
        ec.transaction.rollback("expected anular#Folios abort", null)
        ec.transaction.begin(null)

        then: "the call aborts with the invalid-status message, naming the offending folio"
        ec.message.hasError()
        ec.message.getErrorsString().contains('en un estado distinto a Ftd-NotIssued/Ftd-Cancelled')
        ec.message.getErrorsString().contains('102')

        and: "NONE of the fixture rows' statusId changed -- zero side effects"
        def after101 = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("issuerPartyId", ABORT_PARTY).condition("fiscalTaxDocumentNumber", 101).one()
        def after102 = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("issuerPartyId", ABORT_PARTY).condition("fiscalTaxDocumentNumber", 102).one()
        def after103 = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("issuerPartyId", ABORT_PARTY).condition("fiscalTaxDocumentNumber", 103).one()
        after101.statusId == 'Ftd-NotIssued'
        after102.statusId == 'Ftd-Issued'
        after103.statusId == 'Ftd-NotIssued'
    }

    // ========================================
    // 5 — idempotentShortCircuitNoSiiContact (THE other main case)
    // ========================================

    def "008 - a range already fully Ftd-Cancelled short-circuits with zero SII contact"() {
        given: "3 fixture folios, ALL already Ftd-Cancelled (e.g. from an earlier, completed anular#Folios run)"
        // Not '99999999': that matches TEST-DTE-ORG's own seeded RUT (99999999-9, TestDteData.xml),
        // so createIssuer's PartyIdentification create collides with the check#Rut EECA's duplicate-RUT
        // guard and leaves the transaction rollback-only -- same root cause as the sibling fix in
        // FiscalTaxDocumentIssuedStatusContractTests (107763).
        def issuer = createIssuer(IDEMP_PARTY, '84567890')
        storeFtd(IDEMP_PARTY, issuer.fullRut as String, 201, 'Ftd-Cancelled')
        storeFtd(IDEMP_PARTY, issuer.fullRut as String, 202, 'Ftd-Cancelled')
        storeFtd(IDEMP_PARTY, issuer.fullRut as String, 203, 'Ftd-Cancelled')
        def caf = cafRangeFields(issuer, 201, 203)

        and: "no SiiAccessLog rows exist yet for this party"
        long logCountBefore = ec.entity.find("mchile.sii.SiiAccessLog").condition("partyId", IDEMP_PARTY).count()
        assert logCountBefore == 0

        when: "anular#Folios is called for the exact already-cancelled range with a valid motivo"
        def result = ec.service.sync().name("mchile.sii.dte.DteFolioServices.anular#Folios")
                .parameters([partyId: IDEMP_PARTY, cafRangeFields: caf,
                             folioInicial: 201, folioFinal: 203, motivo: 'Re-run idempotente']).call()

        then: "the call succeeds, reporting every folio Anulado, without ever contacting SII"
        !ec.message.hasError()
        result.folioResultList.size() == 3
        result.folioResultList.every { it.resultado == 'Anulado' }
        result.totalAnulados == 3
        result.totalYaUtilizados == 0

        and: "zero SiiAccessLog rows were written: proof of zero SII contact. The short-circuit <return/> at DteFolioServices.xml:1315-1321 sits BEFORE siiAccessLogMap is even set and before SiiAuthenticator is touched, so this is a structural guarantee, not a best-effort check"
        ec.entity.find("mchile.sii.SiiAccessLog").condition("partyId", IDEMP_PARTY).count() == logCountBefore

        and: "the fixture rows remain Ftd-Cancelled (idempotent: no-op on an already-voided folio)"
        [201, 202, 203].each { int folioNum ->
            def ftd = ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("issuerPartyId", IDEMP_PARTY).condition("fiscalTaxDocumentNumber", folioNum).one()
            assert ftd.statusId == 'Ftd-Cancelled'
        }
    }

    // ========================================
    // 6 — missingFolioDoesNotBlock
    // ========================================

    def "009 - a folio with no local record does not block the call; an invalid-status folio still does"() {
        given: "3 fixture folios: one Ftd-NotIssued, one genuinely invalid (Ftd-Issued), one with no local row at all"
        def issuer = createIssuer(MISSING_PARTY, '83456789')
        storeFtd(MISSING_PARTY, issuer.fullRut as String, 301, 'Ftd-NotIssued')
        storeFtd(MISSING_PARTY, issuer.fullRut as String, 302, 'Ftd-Issued')   // must still block the whole call
        // folio 303 deliberately has no FiscalTaxDocument row at all -- "no local record"
        def caf = cafRangeFields(issuer, 301, 303)
        // Commit the fixture and start a fresh transaction: anular#Folios' expected abort marks the
        // ambient transaction rollback-only (standard Moqui service-error behavior), which would make the
        // "and:" verification reads below fail with "Cannot get connection, transaction not in operable
        // status" if they shared that transaction. Mirrors test 007.
        ec.transaction.commit()
        ec.transaction.begin(null)

        when: "anular#Folios is called for the full 301-303 range with a valid motivo"
        ec.service.sync().name("mchile.sii.dte.DteFolioServices.anular#Folios")
                .parameters([partyId: MISSING_PARTY, cafRangeFields: caf,
                             folioInicial: 301, folioFinal: 303, motivo: 'Error de digitación']).call()
        // The expected abort just marked THIS transaction rollback-only too; start a fresh one for the
        // verification reads below (ec.message state is session-scoped and survives this).
        ec.transaction.rollback("expected anular#Folios abort", null)
        ec.transaction.begin(null)

        then: "the call aborts with the invalid-status message, naming the genuinely invalid folio only"
        ec.message.hasError()
        ec.message.getErrorsString().contains('en un estado distinto a Ftd-NotIssued/Ftd-Cancelled')
        ec.message.getErrorsString().contains('302')
        !ec.message.getErrorsString().contains('303')

        and: "a folio with no local record does not trigger a 'sin registro local' rejection"
        !ec.message.getErrorsString().contains('sin registro local')

        and: "NONE of the fixture rows' statusId changed, and no placeholder row was created for the missing folio"
        def after301 = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("issuerPartyId", MISSING_PARTY).condition("fiscalTaxDocumentNumber", 301).one()
        def after302 = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("issuerPartyId", MISSING_PARTY).condition("fiscalTaxDocumentNumber", 302).one()
        def after303 = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("issuerPartyId", MISSING_PARTY).condition("fiscalTaxDocumentNumber", 303).one()
        after301.statusId == 'Ftd-NotIssued'
        after302.statusId == 'Ftd-Issued'
        after303 == null
    }
}
