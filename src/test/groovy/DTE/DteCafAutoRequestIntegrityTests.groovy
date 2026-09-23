package DTE

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

/**
 * Ticket 103953 — CAF folio-availability rollup + integrity guard.
 *
 * Pins the behavior added to mchile.sii.dte.DteCafAutoRequestServices.check#FolioAvailability
 * and run#CafAutoRequest:
 *
 *   1. Availability is measured by counting Ftd-NotIssued placeholders under the CAF owner
 *      (rebind-robust), NOT range-minus-used. This must stay correct after get#Folio rebinds
 *      consumed placeholders to a rollup descendant, and the integrity check must NOT
 *      false-fail on legitimately rebound/consumed folios.
 *   2. INTEGRITY invariant: totalPlaceholderCount (by shared RUT) == totalAmount (hasta-desde+1).
 *      A phantom/partial CAF (fewer placeholder rows than its range) sets hasIntegrityError=true
 *      and records the offending CAF in integrityErrorList.
 *   3. run#CafAutoRequest refuses to auto-request (actionTaken=INTEGRITY_ERROR, errorList non-empty,
 *      no fetch) when availability is untrustworthy.
 *   4. The fetch trigger is now `currentAvailable <= threshold` (equality triggers), where it was
 *      strict `<`.
 *
 * Scenarios 1-4 live here; the load#CafInternal range-consistency guard (scenario 5) lives in
 * contracts/CafFolioReservationKeyContractTests.groovy.
 */
class DteCafAutoRequestIntegrityTests extends Specification {

    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteCafAutoRequestIntegrityTests.class)
    @Shared ExecutionContext ec

    @Shared String testDocumentType = "Ftdt-33"
    @Shared String testUsername = "john.doe"

    // Direct-create integrity fixtures: single org + a self-consistent RUT for the Caf.rut /
    // issuerPartyIdValue coupling that totalPlaceholderCount depends on.
    // 96321470: weights 2,3,4,5,6,7,2,3 from rightmost digit:
    //   0*2 + 7*3 + 4*4 + 1*5 + 2*6 + 3*7 + 6*2 + 9*3 = 0+21+16+5+12+21+12+27 = 114; 114 mod 11 = 4; DV = 11-4 = 7.
    @Shared String integrityPartyId = "TEST-CAF-INTG-ORG"
    @Shared String integrityRut = "96321470-7"

    // Rollup fixture (scenario 1): parent CAF owner + child issuer sharing one RUT.
    // 96543217: weights 2,3,4,5,6,7,2,3 from rightmost digit:
    //   7*2 + 1*3 + 2*4 + 3*5 + 4*6 + 5*7 + 6*2 + 9*3 = 14+3+8+15+24+35+12+27 = 138; 138 mod 11 = 6; DV = 11-6 = 5.
    @Shared String rollupRut = "96543217-5"
    @Shared String rollupParentId = "TEST-CAF-INTG-PARENT-${System.currentTimeMillis()}"
    @Shared String rollupChildId = "TEST-CAF-INTG-CHILD-${System.currentTimeMillis()}"
    @Shared String rollupFtdtEnum = "Ftdt-39" // Boleta Electrónica

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser(testUsername, "moqui")

        // Unique sequence ranges (distinct from CafAutoRequestTests 70000/80000/90000/95000/96000
        // and the parent-child scoping class 70100/70200/70300).
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 71000, 100)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.Caf", 81000, 100)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 91000, 300)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.CafAutoRequest", 97000, 50)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.CafAutoRequestLog", 98000, 50)

        ec.artifactExecution.disableAuthz()

        // Integrity org (direct-create fixtures).
        createOrgWithRut(integrityPartyId, "Test CAF Integrity Org", integrityRut)

        // Rollup topology: parent holds RUT + CAF; child issues via PrtOrgRollup.
        ec.transaction.begin(null)
        try {
            createOrgWithRut(rollupParentId, "Integrity Parent Tenant", rollupRut)
            // Child: no RUT of its own, inherits via rollup.
            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: rollupChildId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.PartyRole")
                    .parameters([partyId: rollupChildId, roleTypeId: "OrgInternal"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                    .parameters([partyId: rollupChildId, organizationName: "Integrity Child Issuer"]).call()
            ec.service.sync().name("create#mantle.party.PartyRelationship").parameters([
                    relationshipTypeEnumId: "PrtOrgRollup",
                    fromPartyId           : rollupChildId, fromRoleTypeId: "OrgInternal",
                    toPartyId             : rollupParentId, toRoleTypeId: "OrgInternal",
                    fromDate              : new Timestamp(System.currentTimeMillis() - 86400000L)
            ]).call()
            if (ec.message.hasError()) {
                String err = ec.message.errorsString
                ec.message.clearErrors()
                ec.transaction.rollback("setup failed", null)
                throw new IllegalStateException("Test setup failed: ${err}")
            }
            ec.transaction.commit()
        } catch (Throwable t) {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("setup exception", t)
            throw t
        }

        cleanupTestData()
    }

    def cleanupSpec() {
        ec.artifactExecution.disableAuthz()
        cleanupTestData()

        // Tear down the rollup topology (created in setupSpec, outside per-test tx).
        ec.transaction.begin(null)
        try {
            ec.entity.find("mantle.party.PartyRelationship").condition("fromPartyId", rollupChildId).deleteAll()
            for (String pid : [rollupChildId, rollupParentId, integrityPartyId]) {
                ec.entity.find("mantle.party.PartyIdentification").condition("partyId", pid).deleteAll()
                ec.entity.find("mantle.party.PartyRole").condition("partyId", pid).deleteAll()
                ec.entity.find("mantle.party.Organization").condition("partyId", pid).deleteAll()
                ec.entity.find("mantle.party.Party").condition("partyId", pid).deleteAll()
            }
            ec.transaction.commit()
        } catch (Throwable t) {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("cleanup exception", t)
        }

        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")
        ec.entity.tempResetSequencedIdPrimary("mchile.dte.Caf")
        ec.entity.tempResetSequencedIdPrimary("mchile.dte.FiscalTaxDocument")
        ec.entity.tempResetSequencedIdPrimary("mchile.dte.CafAutoRequest")
        ec.entity.tempResetSequencedIdPrimary("mchile.dte.CafAutoRequestLog")

        ec.message.clearAll()
        ec.user.logoutUser()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
        if (ec.transaction.isTransactionInPlace()) {
            if (ec.transaction.status == jakarta.transaction.Status.STATUS_MARKED_ROLLBACK) {
                ec.transaction.rollback("Marked as Rollback", null)
            } else {
                ec.transaction.commit()
            }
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
            if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("Cleanup error", null)
        }
        ec.message.clearAll()
    }

    // ========================================
    // Helpers
    // ========================================

    private void createOrgWithRut(String partyId, String name, String rut) {
        def existing = ec.entity.find("mantle.party.Party").condition("partyId", partyId).disableAuthz().one()
        if (!existing) {
            ec.service.sync().name("mantle.party.PartyServices.create#Organization")
                    .parameters([partyId: partyId, organizationName: name, roleTypeId: "OrgInternal"]).call()
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                    .parameters([partyId: partyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: rut]).call()
        }
    }

    /**
     * Direct-create a Caf with an explicit rut plus `placeholderCount` Ftd-NotIssued placeholder
     * rows starting at `desde`. When placeholderCount < (hasta-desde+1) the CAF is left "phantom"
     * (fewer rows than its declared range) to exercise the integrity invariant. Bypasses
     * load#CafInternal on purpose — the new range-consistency guard would block a partial load.
     */
    private String createDirectCaf(String partyId, String rut, int desde, int hasta,
                                   int placeholderCount, boolean activo = true) {
        String cafId = "TEST-CAF-INTG-${System.currentTimeMillis()}-${UUID.randomUUID().toString().substring(0, 8)}"
        ec.service.sync().name("create#mchile.dte.Caf")
                .parameters([
                        cafId: cafId,
                        issuerPartyId: partyId,
                        fiscalTaxDocumentTypeEnumId: testDocumentType,
                        rut: rut,
                        desde: desde,
                        hasta: hasta,
                        activo: activo,
                        fechaAutorizacion: new Timestamp(System.currentTimeMillis()),
                        cafFragment: "<CAF>test</CAF>",
                        publicKey: "test-public-key",
                        privateKey: "test-private-key"
                ]).call()

        String rutNoDv = rut.split('-')[0]
        int limit = desde + placeholderCount - 1
        for (int folio = desde; folio <= limit; folio++) {
            ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                    .parameters([
                            fiscalTaxDocumentId: "${testDocumentType.split('-')[1]}-${rutNoDv}-${folio}".toString(),
                            issuerPartyId: partyId,
                            fiscalTaxDocumentTypeEnumId: testDocumentType,
                            fiscalTaxDocumentNumber: folio,
                            statusId: "Ftd-NotIssued",
                            issuerPartyIdValue: rut,
                            issuerPartyIdTypeEnumId: "PtidNationalTaxId",
                            sentAuthStatusId: "Ftd-NotSentAuth",
                            sentRecStatusId: "Ftd-NotSentRec"
                    ]).call()
        }
        return cafId
    }

    private void createAutoRequestConfig(String partyId, String docType, int threshold, int fetchQuantity, int minimumHours = 6) {
        ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.create#CafAutoRequestConfig")
                .parameters([
                        partyId: partyId,
                        fiscalTaxDocumentTypeEnumId: docType,
                        minimumThreshold: threshold,
                        fetchQuantity: fetchQuantity,
                        minimumHoursBetweenFetches: minimumHours
                ]).call()
    }

    private void cleanupTestData() {
        // Integrity org (direct-create) and its Caf/FTD rows keyed by RUT.
        ec.entity.find("mchile.dte.CafAutoRequest").condition("partyId", integrityPartyId).deleteAll()
        ec.entity.find("mchile.dte.CafAutoRequestLog").condition("partyId", integrityPartyId).deleteAll()
        ec.entity.find("mchile.dte.FiscalTaxDocument").condition("issuerPartyIdValue", integrityRut).deleteAll()
        ec.entity.find("mchile.dte.Caf").condition("rut", integrityRut).deleteAll()

        // Rollup org — config + folios keyed by parent id / shared RUT.
        ec.entity.find("mchile.dte.CafAutoRequest").condition("partyId", rollupParentId).deleteAll()
        ec.entity.find("mchile.dte.CafAutoRequestLog").condition("partyId", rollupParentId).deleteAll()
        ec.entity.find("mchile.dte.FiscalTaxDocument").condition("issuerPartyIdValue", rollupRut).deleteAll()
        ec.entity.find("mchile.dte.Caf").condition("rut", rollupRut).deleteAll()
    }

    // ========================================
    // Scenario 1 — availability is real, not phantom, across rollup consumption
    // ========================================

    def "001 availability stays real and integrity holds after rollup consumption"() {
        given: "an active CAF of 100 folios on the parent, placeholders under the shared RUT"
        String cafId = TestCafHelper.ensureTestCaf(ec, rollupParentId, rollupFtdtEnum, 100)
        assert cafId != null

        and: "the parent-owned NotIssued placeholder range and its start folio"
        List<EntityValue> notIssued = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("issuerPartyIdValue", rollupRut)
                .condition("fiscalTaxDocumentTypeEnumId", rollupFtdtEnum)
                .condition("statusId", "Ftd-NotIssued")
                .orderBy("fiscalTaxDocumentNumber")
                .disableAuthz().list()
        int totalPlaceholders = notIssued.size()
        assert totalPlaceholders == 100

        when: "the child consumes K=7 folios via get#Folio (rebinds them to the child, marks Issued)"
        int K = 7
        K.times {
            Map got = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#Folio")
                    .parameters([fiscalTaxDocumentTypeEnumId: rollupFtdtEnum, partyId: rollupChildId]).call()
            assert !ec.message.hasError()
            // get#Folio only allocates (leaves NotIssued + rebinds); simulate issuance so the
            // folio is truly consumed (drops out of the NotIssued availability count).
            EntityValue ftd = ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("issuerPartyIdValue", rollupRut)
                    .condition("fiscalTaxDocumentTypeEnumId", rollupFtdtEnum)
                    .condition("fiscalTaxDocumentNumber", got.folio as Integer)
                    .disableAuthz().one()
            ftd.statusId = "Ftd-Issued"
            ftd.update()
        }

        and: "we check availability against the CAF-owning parent"
        def result = ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.check#FolioAvailability")
                .parameters([partyId: rollupParentId, fiscalTaxDocumentTypeEnumId: rollupFtdtEnum]).call()

        then: "availability reflects the real remaining NotIssued folios (100 - K)"
        !ec.message.hasError()
        result.totalAvailableFolios == (100 - K)

        and: "the integrity check does NOT false-fail on legitimately rebound/consumed folios"
        result.hasIntegrityError == false
        result.integrityErrorList.size() == 0
    }

    // ========================================
    // Scenario 2 — integrity failure on a phantom CAF
    // ========================================

    def "002 phantom CAF (zero placeholders) flags an integrity error"() {
        given: "an active CAF over 50 folios with NO placeholder rows created"
        String cafId = createDirectCaf(integrityPartyId, integrityRut, 1, 50, 0, true)

        when:
        def result = ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.check#FolioAvailability")
                .parameters([partyId: integrityPartyId, fiscalTaxDocumentTypeEnumId: testDocumentType]).call()

        then: "the integrity invariant fires and the CAF is reported"
        !ec.message.hasError()
        result.hasIntegrityError == true
        result.integrityErrorList.size() == 1
        def entry = result.integrityErrorList.get(0)
        entry.cafId == cafId
        entry.totalAmount == 50
        entry.totalPlaceholderCount == 0

        and: "it still returns totalAvailableFolios (here 0, since no NotIssued rows exist)"
        result.totalAvailableFolios == 0
    }

    def "003 partial CAF (fewer placeholders than range) flags an integrity error"() {
        given: "an active CAF over 50 folios but only 30 placeholder rows created"
        String cafId = createDirectCaf(integrityPartyId, integrityRut, 1, 50, 30, true)

        when:
        def result = ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.check#FolioAvailability")
                .parameters([partyId: integrityPartyId, fiscalTaxDocumentTypeEnumId: testDocumentType]).call()

        then: "the integrity invariant fires with the observed placeholder count"
        !ec.message.hasError()
        result.hasIntegrityError == true
        result.integrityErrorList.size() == 1
        def entry = result.integrityErrorList.get(0)
        entry.cafId == cafId
        entry.totalAmount == 50
        entry.totalPlaceholderCount == 30
        entry.notIssuedCount == 30
    }

    // ========================================
    // Scenario 3 — orchestrator refuses to auto-request on integrity error
    // ========================================

    def "004 run#CafAutoRequest refuses to fetch when the only active CAF is phantom"() {
        given: "a phantom CAF (range 50, zero placeholders) and an active auto-request config"
        createDirectCaf(integrityPartyId, integrityRut, 1, 50, 0, true)
        createAutoRequestConfig(integrityPartyId, testDocumentType, 10, 50, 6)

        when: "the orchestrator runs in dry-run"
        def result = ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.run#CafAutoRequest")
                .parameters([specificPartyId: integrityPartyId, dryRun: true]).call()

        then: "no request is triggered and the integrity branch is taken"
        !ec.message.hasError()
        result.processedConfigs == 1
        result.requestsTriggered == 0
        result.errorList.size() > 0
        result.configResultList.size() == 1
        result.configResultList.get(0).actionTaken == "INTEGRITY_ERROR"

        and: "the error message names the offending party/type (no SII fetch attempted)"
        result.errorList.get(0).contains(integrityPartyId)
    }

    // ========================================
    // Scenario 4 — threshold boundary now triggers at equality
    // ========================================

    def "005 available == threshold now triggers a fetch (was NO_ACTION under strict <)"() {
        given: "a healthy CAF with exactly 10 NotIssued folios and a matching threshold config"
        createDirectCaf(integrityPartyId, integrityRut, 1, 10, 10, true)
        createAutoRequestConfig(integrityPartyId, testDocumentType, 10, 50, 6)

        when:
        def result = ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.run#CafAutoRequest")
                .parameters([specificPartyId: integrityPartyId, dryRun: true]).call()

        then: "equality (10 <= 10) triggers the fetch"
        !ec.message.hasError()
        result.processedConfigs == 1
        result.configResultList.size() == 1
        result.configResultList.get(0).currentAvailable == 10
        result.configResultList.get(0).actionTaken == "FETCH_TRIGGERED"
    }

    def "006 available == threshold+1 yields NO_ACTION_NEEDED"() {
        given: "a healthy CAF with 11 NotIssued folios and a threshold-10 config"
        createDirectCaf(integrityPartyId, integrityRut, 1, 11, 11, true)
        createAutoRequestConfig(integrityPartyId, testDocumentType, 10, 50, 6)

        when:
        def result = ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.run#CafAutoRequest")
                .parameters([specificPartyId: integrityPartyId, dryRun: true]).call()

        then: "11 > 10, so no action is needed"
        !ec.message.hasError()
        result.processedConfigs == 1
        result.configResultList.get(0).currentAvailable == 11
        result.configResultList.get(0).actionTaken == "NO_ACTION_NEEDED"
    }
}
