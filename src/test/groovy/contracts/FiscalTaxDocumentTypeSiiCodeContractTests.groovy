package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `fiscal-tax-document-type-sii-code`.
   See runtime/component/MoquiChile/.agent-os/contracts/fiscal-tax-document-type-sii-code.yml

   Payload contract: the FiscalTaxDocumentType Enumeration.enumCode IS the SII numeric document-type
   code. get#SiiCode (enumId->code) and get#MoquiCode (code->enumId) are the bidirectional mapping
   (DteInternalServices.xml:356-392), both pure moqui.basic.Enumeration lookups.

   Covers the contract invariants:
   - siiCodeMoquiCodeAreInverses   -> get#MoquiCode(get#SiiCode(enumId)) == enumId for every numeric type
   - boletaTypeSetIsCanonical      -> Ftdt-39/Ftdt-41 exist with parentEnumId=='Ftdt-DTE'
   - emittableTypesAreValidDteTypes -> FindDTE.xml:73 emittable ids resolve to Ftdt-DTE/Ftdt-DT types

   These tests are read-only (no entity writes), so no transaction wrapping is needed.

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/DteEnvioStatusContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class FiscalTaxDocumentTypeSiiCodeContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(FiscalTaxDocumentTypeSiiCodeContractTests.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        // init the framework, get the ec
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE); jhp is a
        // dev-only account not present in the test DB. Authorization is disabled in setup().
        ec.user.loginUser("john.doe", "moqui")
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.artifactExecution.disableAuthz()
        ec.message.clearAll()
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
    }

    def "siiCodeMoquiCodeAreInverses"() {
        when: "every numeric-code FiscalTaxDocumentType is round-tripped enumId -> siiCode -> enumId"
        List allTypes = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumTypeId", "FiscalTaxDocumentType").list()
        List numericTypes = allTypes.findAll { it.enumCode ==~ /\d+/ }
        List mismatches = []
        boolean anyError = false
        numericTypes.each { typeValue ->
            String enumId = typeValue.enumId
            ec.message.clearAll()
            Map siiResult = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#SiiCode")
                    .parameters([fiscalTaxDocumentTypeEnumId: enumId]).call()
            if (ec.message.hasError()) anyError = true
            def siiCode = siiResult.siiCode
            ec.message.clearAll()
            Map moquiResult = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#MoquiCode")
                    .parameters([siiCode: siiCode]).call()
            if (ec.message.hasError()) anyError = true
            if (moquiResult.enumId != enumId) mismatches.add("${enumId} -> ${siiCode} -> ${moquiResult.enumId}".toString())
        }

        then: "every round-trip returns the original enumId with no service errors"
        numericTypes.size() > 0
        mismatches.isEmpty()
        !anyError
    }

    def "boletaTypeSetIsCanonical"() {
        expect: "each boleta type exists as a FiscalTaxDocumentType child of Ftdt-DTE"
        ['Ftdt-39', 'Ftdt-41'].every { enumId ->
            def enumValue = ec.entity.find("moqui.basic.Enumeration")
                    .condition("enumId", enumId)
                    .condition("enumTypeId", "FiscalTaxDocumentType").one()
            enumValue != null && enumValue.parentEnumId == 'Ftdt-DTE'
        }
    }

    def "emittableTypesAreValidDteTypes"() {
        given: "the FindDTE emittable-DTE filter set (FindDTE.xml:73)"
        List emittable = ['Ftdt-33', 'Ftdt-34', 'Ftdt-61', 'Ftdt-56', 'Ftdt-52', 'Ftdt-110', 'Ftdt-112']
        Set validParents = ['Ftdt-DTE', 'Ftdt-DT'] as Set

        expect: "every emittable id resolves to a FiscalTaxDocumentType with parentEnumId in Ftdt-DTE/Ftdt-DT"
        emittable.every { enumId ->
            def enumValue = ec.entity.find("moqui.basic.Enumeration")
                    .condition("enumId", enumId)
                    .condition("enumTypeId", "FiscalTaxDocumentType").one()
            enumValue != null && enumValue.parentEnumId in validParents
        }
    }
}
