package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

/* Data-contract test for `payment-instrument-chile-enum`.
   See runtime/component/MoquiChile/.agent-os/contracts/payment-instrument-chile-enum.yml

   Contract: every PaymentInstrument enumId reaching a Chile POS/DTE Payment is one of the closed,
   seeded PaymentInstrument enumIds, and every such instrument maps to a deterministic
   (medioPago, formaPago) pair so the DTE forma-de-pago line is never emitted from an unmapped
   instrument. The three DTE-specific extensions (PiLetra, PiPersonalCheckDate, PiCompanyCheckDate,
   enumTypeId=PaymentInstrument) MUST exist in seed (data/ACADteData.xml:52-54).

   The single mapper is the pure finder mchile.sii.dte.DteGenerationServices.get#PaymentMethodInfoForInstrument
   (DteGenerationServices.xml:1202-1253; in: paymentInstrumentEnumId nullable -> out: medioPago, formaPago).
   It defaults to the generic OT/3 fallback for a present-but-unmapped (or null) instrument; known
   instruments override. get#PaymentMethodInfo(invoiceId) delegates to it.

   Instrument -> (medioPago, formaPago) mapping enforced here:
     PiCash             -> EF / 1
     PiCreditCard       -> TC / 2
     PiPersonalCheck    -> CH / 1
     PiCompanyCheck     -> CH / 1
     PiPersonalCheckDate-> CF / 2
     PiCompanyCheckDate -> CF / 2
     PiLetra            -> LT / 2
     PiBillingAccount   -> PE / 1
     PiDebitCard        -> OT / 3   (documented unmapped fallback; debit card has no dedicated branch)

   Covers the contract invariants:
   - dte-extension-enums-seeded         -> dteExtensionEnumsAreSeeded
       (PiLetra, PiPersonalCheckDate, PiCompanyCheckDate exist as Enumeration rows,
        enumTypeId=PaymentInstrument)
   - every-instrument-maps-to-sii-forma-pago -> everyInstrumentMapsToFormaPago
       (get#PaymentMethodInfoForInstrument returns the expected non-null (medioPago, formaPago)
        pair for each seeded POS instrument, plus the OT/3 fallback for an unmapped one)

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors contracts/FtdSiiActionDeadlineContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() in setupSpec() / clearAll() in setup()
   - ec.destroy() in cleanupSpec()
   This class is READ-ONLY (seed check + pure service calls): no transaction mutation, no fixtures. */

class PaymentInstrumentChileEnumContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(PaymentInstrumentChileEnumContractTests.class)
    @Shared ExecutionContext ec

    static final String MAP = "mchile.sii.dte.DteGenerationServices.get#PaymentMethodInfoForInstrument"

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
    }

    def "dteExtensionEnumsAreSeeded"() {
        expect: "each DTE-specific PaymentInstrument extension enum exists with enumTypeId=PaymentInstrument"
        EntityValue letra = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumId", "PiLetra").one()
        letra != null
        letra.enumTypeId == "PaymentInstrument"

        EntityValue personalCheckDate = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumId", "PiPersonalCheckDate").one()
        personalCheckDate != null
        personalCheckDate.enumTypeId == "PaymentInstrument"

        EntityValue companyCheckDate = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumId", "PiCompanyCheckDate").one()
        companyCheckDate != null
        companyCheckDate.enumTypeId == "PaymentInstrument"
    }

    @Unroll
    def "everyInstrumentMapsToFormaPago"() {
        when: "the canonical instrument mapper is called for the instrument"
        Map result = ec.service.sync().name(MAP)
                .parameters([paymentInstrumentEnumId: instrument]).call()

        then: "no error and the deterministic (medioPago, formaPago) pair is returned"
        !ec.message.hasError()
        result != null
        result.medioPago == medioPago
        result.formaPago == formaPago

        where:
        instrument            | medioPago | formaPago
        "PiCash"              | "EF"      | "1"
        "PiCreditCard"        | "TC"      | "2"
        "PiPersonalCheck"     | "CH"      | "1"
        "PiCompanyCheck"      | "CH"      | "1"
        "PiPersonalCheckDate" | "CF"      | "2"
        "PiCompanyCheckDate"  | "CF"      | "2"
        "PiLetra"             | "LT"      | "2"
        "PiBillingAccount"    | "PE"      | "1"
        "PiDebitCard"         | "OT"      | "3"
    }
}
