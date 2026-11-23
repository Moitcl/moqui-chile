package DTE

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/**
 * Regression guard for ticket 107969: generaBoleta.groovy must propagate get#Folio's "no
 * folios available" error cleanly instead of NullPointerException-ing on folioResult.cafFragment.
 *
 * Uses a dedicated, uniquely-named issuer with a single-folio CAF (own party, own CAF range) so
 * exhausting it cannot affect any other test class's folio availability. The one placeholder
 * folio is marked Ftd-Issued directly (not via a real signed emission, which would also need a
 * certificate — irrelevant to the bug under test, which fires before signing is reached).
 */
class GeneraBoletaFolioExhaustedTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(GeneraBoletaFolioExhaustedTests.class)
    @Shared ExecutionContext ec
    @Shared String issuerPartyId

    /** Chilean RUT check digit (mod-11), so a timestamp-derived test RUT is always unique and valid. */
    static String rutCheckDigit(long rutNumber) {
        int sum = 0
        int mul = 2
        String digits = Long.toString(rutNumber)
        for (int i = digits.length() - 1; i >= 0; i--) {
            sum += (digits.charAt(i) - ('0' as char)) * mul
            mul = (mul == 7) ? 2 : mul + 1
        }
        int res = 11 - (sum % 11)
        if (res == 11) return "0"
        if (res == 10) return "K"
        return res as String
    }

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()

        long ts = System.currentTimeMillis()
        issuerPartyId = "TEST_107969_ORG_${ts}"
        long rutNumber = 10000000 + (ts % 80000000)
        String issuerRut = "${rutNumber}-${rutCheckDigit(rutNumber)}"

        ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: issuerPartyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
        ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: issuerPartyId, organizationName: "Test 107969 Org"]).call()
        ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: issuerPartyId, roleTypeId: "OrgInternal"]).call()
        ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: issuerPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: issuerRut]).call()
        ec.service.sync().name("create#mchile.dte.PartyDteParams")
                .parameters([
                        partyId: issuerPartyId,
                        razonSocialOrganizacion: "Test 107969 Org",
                        direccionOrigen: "Av. Test 107969",
                        comunaOrigen: "Santiago",
                        ciudadOrigen: "Santiago",
                        numeroResolucionSii: "999",
                        fechaResolucionSii: "2024-01-01",
                        oficinaSII: "SANTIAGO CENTRO",
                        codigosActividadEconomica: "999999"
                ]).call()
        ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([giroId: issuerPartyId + "-GIRO", partyId: issuerPartyId, isPrimary: "Y", description: "Giro Prueba 107969"]).call()

        if (ec.message.hasError()) {
            logger.error("Issuer setup failed: ${ec.message.getErrorsString()}")
            ec.message.clearErrors()
        }

        String cafId = TestCafHelper.ensureTestCaf(ec, issuerPartyId, "Ftdt-39", 1)
        if (!cafId) throw new IllegalStateException("Could not provision single-folio test CAF for ${issuerPartyId}")

        // Mark the CAF's one placeholder folio as already issued, simulating exhaustion
        // without needing a full signed emission (which would also require a certificate).
        EntityValue placeholder = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("issuerPartyId", issuerPartyId)
                .condition("fiscalTaxDocumentTypeEnumId", "Ftdt-39")
                .condition("statusId", "Ftd-NotIssued")
                .one()
        if (!placeholder) throw new IllegalStateException("Expected one Ftd-NotIssued placeholder for ${issuerPartyId}")
        placeholder.statusId = "Ftd-Issued"
        placeholder.update()
    }

    def cleanupSpec() {
        ec.artifactExecution.enableAuthz()
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
    }

    def "generate#Boleta propagates the folio-exhausted error cleanly, without NPE, when the CAF has no folios left"() {
        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteGenerationServices.generate#Boleta")
                .parameters([
                        issuerPartyId      : issuerPartyId,
                        rutReceptor        : "11111111-1",
                        receiverPartyId    : "ANONCUST",
                        razonSocialReceptor: "Cliente de Prueba",
                        detailList         : [[description: "Test Item 107969", quantity: 1, amount: 10000],
                                               [itemTypeEnumId: 'ItemVatTax', quantity: 1, amount: 1900]]
                ]).call()

        then: "no exception is thrown (the NPE regression) and a clean business error is raised instead"
        noExceptionThrown()
        ec.message.hasError()
        ec.message.getErrorsString().contains("folio")
        !result.fiscalTaxDocumentId
    }
}
