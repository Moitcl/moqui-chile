package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `dte-doc-type-business-classification-lists`.
   See runtime/component/MoquiChile/.agent-os/contracts/dte-doc-type-business-classification-lists.yml

   Domain-invariant: every FiscalTaxDocumentType (Ftdt-NN) leaf Enumeration has parentEnumId in exactly
   one of {Ftdt-DTE, Ftdt-DT, Ftdt-Ref} (entity/DteEntities.xml:161-227). The parentEnumId-derived
   groups (electronic/paper/referenced) and the boleta sub-list (['Ftdt-39','Ftdt-41']) are
   single-sourced by the canonical read mchile.sii.dte.DteInternalServices.get#DteTypeClassification
   (out: classification).

   Covers the contract invariants:
   - everyTypeHasGroupingParent       -> every numeric-code type has a grouping parentEnumId
   - classificationMatchesSeedGroupings -> finder electronic/paper/referenced == seed parentEnumId query
   - boletaSublistIsCanonical         -> classification.boleta == ['Ftdt-39','Ftdt-41'] children of Ftdt-DTE

   These tests are read-only (no entity writes), so no transaction wrapping is needed.

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/DteEnvioStatusContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class DteDocTypeClassificationContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteDocTypeClassificationContractTests.class)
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

    def "everyTypeHasGroupingParent"() {
        given: "the grouping parents that every leaf FiscalTaxDocumentType must hang under"
        Set groupingParents = ['Ftdt-DTE', 'Ftdt-DT', 'Ftdt-Ref'] as Set

        when: "all FiscalTaxDocumentType enumerations are loaded"
        List allTypes = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumTypeId", "FiscalTaxDocumentType").list()
        // Leaf types carry a purely numeric enumCode; the parents (Ftdt-DTE/DT/Ref) do not.
        List leafTypes = allTypes.findAll { it.enumCode ==~ /\d+/ }

        then: "every numeric-code type has a parentEnumId in the grouping set"
        !ec.message.hasError()
        leafTypes.size() > 0
        // Surface offenders on failure.
        List offenders = leafTypes.findAll { !(it.parentEnumId in groupingParents) }*.enumId
        offenders.isEmpty()
        leafTypes.every { it.parentEnumId in groupingParents }
    }

    def "classificationMatchesSeedGroupings"() {
        given: "the parent->group mapping the canonical read derives from parentEnumId"
        Map parentToGroup = ['Ftdt-DTE': 'electronic', 'Ftdt-DT': 'paper', 'Ftdt-Ref': 'referenced']

        when: "the canonical classification read is called"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#DteTypeClassification")
                .call()
        Map classification = result.classification as Map

        then: "each parent-derived group equals the direct seed query by parentEnumId"
        !ec.message.hasError()
        classification != null
        parentToGroup.every { parent, group ->
            List seedQuery = ec.entity.find("moqui.basic.Enumeration")
                    .condition("enumTypeId", "FiscalTaxDocumentType")
                    .condition("parentEnumId", parent).list()*.enumId
            (classification[group] as Set) == (seedQuery as Set)
        }
    }

    def "boletaSublistIsCanonical"() {
        when: "the canonical classification read is called"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#DteTypeClassification")
                .call()
        Map classification = result.classification as Map

        then: "classification.boleta is exactly ['Ftdt-39','Ftdt-41']"
        !ec.message.hasError()
        (classification.boleta as Set) == (['Ftdt-39', 'Ftdt-41'] as Set)

        and: "each boleta type exists as a FiscalTaxDocumentType child of Ftdt-DTE"
        ['Ftdt-39', 'Ftdt-41'].every { enumId ->
            def enumValue = ec.entity.find("moqui.basic.Enumeration")
                    .condition("enumId", enumId)
                    .condition("enumTypeId", "FiscalTaxDocumentType").one()
            enumValue != null && enumValue.parentEnumId == 'Ftdt-DTE'
        }
    }

    def "assertElectronicDteRejectsPaperAllowsElectronic"() {
        given: "an electronic (Ftdt-33) and a paper (Ftdt-30) FiscalTaxDocument in a rolled-back tx"
        // EECA disabled for the FTD creates only (mirrors FtdSiiActionDeadlineContractTests). The guard is
        // the server-side enforcement of the paper-read-only rule: it errors when the document's type is
        // NOT in classification.electronic (parentEnumId != 'Ftdt-DTE').
        ec.transaction.begin(null)
        ec.artifactExecution.disableEntityEca()
        ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                .parameters([fiscalTaxDocumentId: 'TEST-FTD-ELEC-GUARD', issuerPartyId: 'TEST-ISSUER-GUARD',
                             issuerPartyIdTypeEnumId: 'PtidNationalTaxId', issuerPartyIdValue: '11111111-1',
                             fiscalTaxDocumentTypeEnumId: 'Ftdt-33', fiscalTaxDocumentNumber: 1]).disableAuthz().call()
        ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                .parameters([fiscalTaxDocumentId: 'TEST-FTD-PAPER-GUARD', issuerPartyId: 'TEST-ISSUER-GUARD',
                             issuerPartyIdTypeEnumId: 'PtidNationalTaxId', issuerPartyIdValue: '11111111-1',
                             fiscalTaxDocumentTypeEnumId: 'Ftdt-30', fiscalTaxDocumentNumber: 2]).disableAuthz().call()
        ec.artifactExecution.enableEntityEca()
        assert !ec.message.hasError() : "FiscalTaxDocument create raised: ${ec.message.errorsString}"

        when: "the guard runs on the ELECTRONIC document (checked first so its tx stays clean)"
        ec.message.clearAll()
        ec.service.sync().name("mchile.sii.dte.DteInternalServices.assert#ElectronicDte")
                .parameters([fiscalTaxDocumentId: 'TEST-FTD-ELEC-GUARD']).disableAuthz().call()

        then: "it passes — electronic documents are unaffected"
        !ec.message.hasError()

        when: "the guard runs on the PAPER document"
        ec.message.clearAll()
        ec.service.sync().name("mchile.sii.dte.DteInternalServices.assert#ElectronicDte")
                .parameters([fiscalTaxDocumentId: 'TEST-FTD-PAPER-GUARD']).disableAuthz().call()

        then: "it errors — a paper document cannot be sent to the SII / has no XML"
        ec.message.hasError()

        cleanup:
        ec.transaction.rollback("test cleanup", null)
    }
}
