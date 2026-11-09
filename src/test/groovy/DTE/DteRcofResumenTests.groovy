package DTE

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

/**
 * Regression tests for ticket 107743 — mchile.sii.dte.DteRcofServices.get#ResumenRcof computes
 * its Resumen amounts at the AGGREGATE, per SII's RVD rule "MntIva = MntNeto x TasaIVA":
 *
 *   totalAfecto     = sum(total - exento) over issued (non-cancelled) docs in range
 *   totalMontoNeto  = round(totalAfecto / 1.19)
 *   totalMontoIva   = totalAfecto - totalMontoNeto
 *   totalMontoTotal = totalMontoNeto + totalMontoIva + totalMontoExento
 *
 * Fixture is the real SII "Set de Pruebas" 5-boleta sample (Ftdt-39, folios 146-150) with the
 * per-document ROUNDED amounts exactly as the boleta generator produces them. The aggregate rule
 * gives totalMontoNeto/totalMontoIva == 43832/8328; summing the per-document amounts instead
 * would give 43831/8329, so asserting the aggregate values discriminates the two.
 *
 * Mirrors contracts/FtdModificationStatusContractTests.groovy and
 * contracts/FiscalTaxDocumentIssuedStatusContractTests.groovy conventions:
 * package-level login "john.doe"/"moqui", disableAuthz() for fixture writes, per-test
 * transaction begin()/rollback() for isolation, a fresh RUT to avoid collisions with other
 * suites' fixtures.
 *
 * Service under test: mchile.sii.dte.DteRcofServices.get#ResumenRcof
 * Entity queried by the service: mchile.dte.FiscalTaxDocumentAndAttributes
 *   (FiscalTaxDocument fields: issuerPartyId, fiscalTaxDocumentTypeEnumId, fiscalTaxDocumentNumber,
 *    statusId, sentAuthStatusId, date; FiscalTaxDocumentAttributes fields: amount, montoExento).
 */
class DteRcofResumenTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteRcofResumenTests.class)
    @Shared ExecutionContext ec

    static final String SERVICE = "mchile.sii.dte.DteRcofServices.get#ResumenRcof"

    // Fresh valid mod-11 RUT, distinct from other test classes' fixtures.
    static final String ISSUER_RUT = "68456789-6"

    @Shared String issuerPartyId

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()

        issuerPartyId = createParty("Test RCOF Issuer", ISSUER_RUT)
    }

    def cleanupSpec() {
        cleanupParty()
        ec.destroy()
    }

    private String createParty(String name, String rut) {
        String partyId = ec.service.sync().name("create#mantle.party.Party")
            .parameters([partyTypeEnumId: "PtyOrganization", disabled: "N"])
            .disableAuthz().call()?.partyId
        ec.service.sync().name("create#mantle.party.Organization")
            .parameters([partyId: partyId, organizationName: name]).disableAuthz().call()
        ec.service.sync().name("create#mantle.party.PartyIdentification")
            .parameters([partyId: partyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: rut])
            .disableAuthz().call()
        return partyId
    }

    private void cleanupParty() {
        ec.artifactExecution.disableAuthz()
        try {
            ec.entity.find("mantle.party.PartyIdentification").condition("partyId", issuerPartyId)
                .disableAuthz().deleteAll()
            ec.entity.find("mantle.party.Organization").condition("partyId", issuerPartyId)
                .disableAuthz().deleteAll()
            ec.entity.find("mantle.party.Party").condition("partyId", issuerPartyId)
                .disableAuthz().deleteAll()
        } catch (Exception e) {
            logger.warn("Cleanup warning for party ${issuerPartyId}: ${e.message}")
        }
    }

    def setup() {
        ec.message.clearAll()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.transaction.rollback("test cleanup", null)
    }

    /** Create a FiscalTaxDocument + FiscalTaxDocumentAttributes fixture row for the RCOF query. */
    private String createDoc(String dteType, Integer folio, BigDecimal total, BigDecimal montoExento,
                              BigDecimal montoNeto, BigDecimal montoIva, Timestamp date,
                              String statusId = "Ftd-Issued") {
        def dteResult = ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
            .parameters([
                issuerPartyId: issuerPartyId,
                issuerPartyIdValue: ISSUER_RUT,
                issuerPartyIdTypeEnumId: "PtidNationalTaxId",
                fiscalTaxDocumentTypeEnumId: dteType,
                fiscalTaxDocumentNumber: folio,
                statusId: statusId,
                sentAuthStatusId: "Ftd-SentAuthAccepted",
                date: date
            ]).disableAuthz().call()
        String fiscalTaxDocumentId = dteResult?.fiscalTaxDocumentId
        assert fiscalTaxDocumentId != null

        ec.service.sync().name("create#mchile.dte.FiscalTaxDocumentAttributes")
            .parameters([
                fiscalTaxDocumentId: fiscalTaxDocumentId,
                amount: total,
                montoExento: montoExento,
                montoNeto: montoNeto,
                montoIVARecuperable: montoIva
            ]).disableAuthz().call()
        return fiscalTaxDocumentId
    }

    // ---- feature 1: SII "Set de Pruebas" 5-boleta sample (Ftdt-39, folios 146-150) ----

    def "001 - aggregate RVD rule on the SII Set de Pruebas 5-boleta sample"() {
        given: "the 5 real SII Set de Pruebas boletas, per-document rounded amounts as generated"
        Timestamp fechaInicio = Timestamp.valueOf("2026-01-10 00:00:00")
        Timestamp fechaFin = Timestamp.valueOf("2026-01-10 00:00:00")
        Timestamp docDate = Timestamp.valueOf("2026-01-10 12:00:00")

        createDoc("Ftdt-39", 146, 29800.0, 0.0, 25042.0, 4758.0, docDate)
        createDoc("Ftdt-39", 147, 2040.0, 0.0, 1714.0, 326.0, docDate)
        createDoc("Ftdt-39", 148, 4100.0, 0.0, 3445.0, 655.0, docDate)
        createDoc("Ftdt-39", 149, 14720.0, 2000.0, 10689.0, 2031.0, docDate)
        createDoc("Ftdt-39", 150, 3500.0, 0.0, 2941.0, 559.0, docDate)

        when: "the canonical read computes the Resumen"
        Map result = ec.service.sync().name(SERVICE)
            .parameters([
                organizationPartyId: issuerPartyId,
                fiscalTaxDocumentTypeEnumId: "Ftdt-39",
                fechaInicio: fechaInicio,
                fechaFin: fechaFin
            ]).call()

        then: "amounts match the AGGREGATE rule (43832/8328); summing per-document amounts gives 43831/8329"
        !ec.message.hasError()
        (result.totalMontoNeto as BigDecimal).longValue() == 43832L
        (result.totalMontoIva as BigDecimal).longValue() == 8328L
        (result.totalMontoExento as BigDecimal).longValue() == 2000L
        (result.totalMontoTotal as BigDecimal).longValue() == 54160L
        (result.cantDocEmitidos as Integer) == 5
        (result.cantFoliosAnulados as Integer) == 0
        (result.cantDocUtilizados as Integer) == 5
        (result.rangosFoliosUtilizados as List) == [[146, 150]]
        (result.rangosFoliosAnulados as List) == []
    }

    // ---- feature 2: all-exento type-41 set (no IVA) ----

    def "002 - all-exento Ftdt-41 set yields zero neto/IVA and total == exento"() {
        given: "two Ftdt-41 (boleta exenta) documents, exento only"
        Timestamp fechaInicio = Timestamp.valueOf("2026-02-10 00:00:00")
        Timestamp fechaFin = Timestamp.valueOf("2026-02-10 00:00:00")
        Timestamp docDate = Timestamp.valueOf("2026-02-10 12:00:00")

        createDoc("Ftdt-41", 201, 5000.0, 5000.0, 0.0, 0.0, docDate)
        createDoc("Ftdt-41", 202, 3000.0, 3000.0, 0.0, 0.0, docDate)

        when: "the canonical read computes the Resumen"
        Map result = ec.service.sync().name(SERVICE)
            .parameters([
                organizationPartyId: issuerPartyId,
                fiscalTaxDocumentTypeEnumId: "Ftdt-41",
                fechaInicio: fechaInicio,
                fechaFin: fechaFin
            ]).call()

        then: "neto and IVA are zero; total equals the exento sum"
        !ec.message.hasError()
        (result.totalMontoNeto as BigDecimal).longValue() == 0L
        (result.totalMontoIva as BigDecimal).longValue() == 0L
        (result.totalMontoExento as BigDecimal).longValue() == 8000L
        (result.totalMontoTotal as BigDecimal).longValue() == 8000L
        (result.cantDocEmitidos as Integer) == 2
        (result.cantFoliosAnulados as Integer) == 0
        (result.rangosFoliosUtilizados as List) == [[201, 202]]
        (result.rangosFoliosAnulados as List) == []
    }

    // ---- feature 3: a cancelled folio in the middle of the range ----

    def "003 - a cancelled folio in the middle is excluded from amounts and splits the folio ranges"() {
        given: "the same 5-boleta sample but folio 148 is Ftd-Cancelled"
        Timestamp fechaInicio = Timestamp.valueOf("2026-03-10 00:00:00")
        Timestamp fechaFin = Timestamp.valueOf("2026-03-10 00:00:00")
        Timestamp docDate = Timestamp.valueOf("2026-03-10 12:00:00")

        createDoc("Ftdt-39", 146, 29800.0, 0.0, 25042.0, 4758.0, docDate)
        createDoc("Ftdt-39", 147, 2040.0, 0.0, 1714.0, 326.0, docDate)
        createDoc("Ftdt-39", 148, 4100.0, 0.0, 3445.0, 655.0, docDate, "Ftd-Cancelled")
        createDoc("Ftdt-39", 149, 14720.0, 2000.0, 10689.0, 2031.0, docDate)
        createDoc("Ftdt-39", 150, 3500.0, 0.0, 2941.0, 559.0, docDate)

        when: "the canonical read computes the Resumen"
        Map result = ec.service.sync().name(SERVICE)
            .parameters([
                organizationPartyId: issuerPartyId,
                fiscalTaxDocumentTypeEnumId: "Ftdt-39",
                fechaInicio: fechaInicio,
                fechaFin: fechaFin
            ]).call()

        then: "the cancelled folio is counted as anulado, excluded from amounts, and splits the ranges"
        !ec.message.hasError()
        (result.cantFoliosAnulados as Integer) == 1
        (result.cantDocEmitidos as Integer) == 4
        (result.cantDocUtilizados as Integer) == 5
        (result.rangosFoliosUtilizados as List) == [[146, 147], [149, 150]]
        (result.rangosFoliosAnulados as List) == [[148, 148]]
        // Aggregate over the issued (non-cancelled) docs only (146,147,149,150): afecto = 48060,
        // neto = round(48060 / 1.19) = 40387, IVA = 48060 - 40387 = 7673, exento = 2000.
        (result.totalMontoExento as BigDecimal).longValue() == 2000L
        (result.totalMontoNeto as BigDecimal).longValue() == 40387L
        (result.totalMontoIva as BigDecimal).longValue() == 7673L
        (result.totalMontoTotal as BigDecimal).longValue() == 50060L
    }
}
