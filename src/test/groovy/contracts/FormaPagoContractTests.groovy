package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityList
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `ftd-forma-pago-enum`.
   See runtime/component/MoquiChile/.agent-os/contracts/ftd-forma-pago-enum.yml

   Contract: FiscalTaxDocument.formaPagoEnumId carries the DTE payment-terms, and its enumCode
   IS the SII FmaPago numeric code: Ftdfp-Contado.enumCode == '1', Ftdfp-Credito.enumCode == '2',
   Ftdfp-Gratuita.enumCode == '3'. Ftdfp-Gratuita drives the libro CV indicadorSinCosto.

   Finder under test: mchile.sii.dte.DteInternalServices.get#FormaPagoEnumIdFromFmaPago
     in : fmaPago
     out: formaPagoEnumId

   These are READ-ONLY seed assertions plus a pure finder exercise: no row mutation, no DTE
   generation, no external systems — so NO fixtures and NO per-test transaction are needed.

   Covers the contract invariants:
   - enumcode-is-fmapago      -> enumCodeMatchesSiiFmaPago
   - gratuita-drives-sincosto -> gratuitaDrivesIndicadorSinCosto
   - enumcode-roundtrip       -> formaPagoRoundTripsThroughFmaPago

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/SiiReceptionEstadoCodesContractTests.groovy. */

class FormaPagoContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(FormaPagoContractTests.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE).
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
    }

    private String resolve(String fmaPago) {
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#FormaPagoEnumIdFromFmaPago")
                .parameters([fmaPago: fmaPago]).call()
        assert !ec.message.hasError() : "get#FormaPagoEnumIdFromFmaPago('${fmaPago}') raised: ${ec.message.errorsString}"
        return (String) result.formaPagoEnumId
    }

    private String enumCodeOf(String enumId) {
        EntityValue ev = ec.entity.find("moqui.basic.Enumeration").condition("enumId", enumId).one()
        assert ev != null : "Enumeration ${enumId} not seeded"
        return (String) ev.enumCode
    }

    def "enumCodeMatchesSiiFmaPago"() {
        expect: "each FiscalTaxDocumentFormaPago enumCode equals its SII FmaPago integer"
        enumCodeOf('Ftdfp-Contado') == '1'
        enumCodeOf('Ftdfp-Credito') == '2'
        enumCodeOf('Ftdfp-Gratuita') == '3'

        and: "the canonical finder resolves each FmaPago code to the matching enumId"
        resolve('1') == 'Ftdfp-Contado'
        resolve('2') == 'Ftdfp-Credito'
        resolve('3') == 'Ftdfp-Gratuita'
    }

    def "gratuitaDrivesIndicadorSinCosto"() {
        when: "all FiscalTaxDocumentFormaPago enums with enumCode '3' are read"
        EntityList code3 = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumTypeId", "FiscalTaxDocumentFormaPago")
                .condition("enumCode", "3").list()

        then: "Ftdfp-Gratuita is the unique enumCode='3' member (the sole sincosto trigger)"
        code3.size() == 1
        code3.first.enumId == 'Ftdfp-Gratuita'

        and: "the finder resolves FmaPago '3' to Ftdfp-Gratuita"
        resolve('3') == 'Ftdfp-Gratuita'
    }

    def "formaPagoRoundTripsThroughFmaPago"() {
        when: "every FiscalTaxDocumentFormaPago enum is round-tripped through the canonical finder"
        EntityList allFormaPago = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumTypeId", "FiscalTaxDocumentFormaPago").list()
        List mismatches = []
        allFormaPago.each { EntityValue ev ->
            String resolved = resolve((String) ev.enumCode)
            if (resolved != ev.enumId) mismatches.add("enumCode=${ev.enumCode} -> ${resolved} (expected ${ev.enumId})".toString())
        }

        then: "the set is non-empty and every enumCode round-trips to its own enumId"
        !allFormaPago.isEmpty()
        mismatches.isEmpty()
    }
}
