package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import spock.lang.Shared
import spock.lang.Specification
import java.util.UUID
import jakarta.transaction.Status

/**
 * Data-contract enforcement test for the `caf-auto-request-config` contract
 * (.agent-os/contracts/caf-auto-request-config.yml).
 *
 * CONTRACT SUMMARY
 * ----------------
 * The per-(partyId, fiscalTaxDocumentTypeEnumId) policy in mchile.dte.CafAutoRequest
 * (minimumThreshold / fetchQuantity / minimumHoursBetweenFetches / lastAutoFetchDate / isActive)
 * drives automatic CAF (folio) replenishment, and mchile.dte.CafAutoRequestLog is its
 * append-only audit trail.
 *   - run#CafAutoRequest scans ONLY isActive == 'Y' configs, honors the
 *     minimumHoursBetweenFetches rate limit against lastAutoFetchDate, and triggers a fetch
 *     when available folios < minimumThreshold.
 *   - process#CafAutoRequest performs the actual fetch, LOGS every attempt (success OR
 *     failure) to CafAutoRequestLog, and advances lastAutoFetchDate ONLY on success.
 *   - get#CafAutoRequestConfig is the canonical programmatic single-config read.
 *
 * INVARIANTS COVERED (method name == the contract `test:` ref)
 * -----------------------------------------------------------
 *  1. onlyActiveConfigsScanned  — only isActive == 'Y' configs are processed by run#CafAutoRequest
 *                                 (also exercises the canonical read get#CafAutoRequestConfig).
 *  2. rateLimitHonored          — a config whose lastAutoFetchDate is inside the rate-limit window
 *                                 is RATE_LIMITED (canFetch == false) and triggers no fetch.
 *  3. thresholdTriggersFetch    — fetch is triggered iff available folios < minimumThreshold
 *                                 (FETCH_TRIGGERED) and skipped otherwise (NO_ACTION_NEEDED).
 *  4. everyAttemptLogged        — THE GAP: a real (non-dry-run) process#CafAutoRequest call creates
 *                                 exactly ONE CafAutoRequestLog row with requestStartTime /
 *                                 availableFoliosBefore / thresholdAtRequest. In the test
 *                                 environment the real SII fetch (request#NewCaf) FAILS, which is the
 *                                 expected failure path: it still logs and does NOT advance
 *                                 lastAutoFetchDate.
 *
 * FIXTURE NOTE
 * ------------
 * Helpers mirror DTE/CafAutoRequestTests.groovy (the model). This class uses its OWN unique
 * party id + a valid mod-11 RUT, distinct from CafAutoRequestTests' issuer (TEST-CAF-AUTO-ORG)
 * and from the other contract tests' RUTs (77777777-7 / 78901234-2).
 *
 * CLEANUP NOTE (CRITICAL)
 * -----------------------
 * process#CafAutoRequest writes CafAutoRequestLog with transaction="force-new", so those log
 * rows COMMIT independently and SURVIVE the per-test transaction rollback. cleanup()/cleanupSpec()
 * therefore EXPLICITLY delete CafAutoRequestLog (and the config/CAF/FiscalTaxDocument rows) for the
 * test party — a rollback alone will not remove the committed force-new log rows, and leftovers
 * would break the "exactly one log" assertion in everyAttemptLogged on re-runs.
 */
class CafAutoRequestConfigContractTests extends Specification {
    @Shared ExecutionContext ec
    // Unique party id + valid mod-11 RUT for THIS class (DV computed: 16982944 -> 6).
    @Shared String testIssuerPartyId = "TEST-CAF-CONTRACT-ORG"
    @Shared String testIssuerRut = "16982944-6"
    @Shared String testDocumentType = "Ftdt-33" // Electronic Invoice
    @Shared String testUsername = "john.doe"
    @Shared org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(CafAutoRequestConfigContractTests.class)

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser(testUsername, "moqui")

        // Unique sequence ranges (offset from CafAutoRequestTests' ranges to avoid collisions).
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 71000, 50)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.Caf", 81000, 50)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 91000, 50)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.CafAutoRequest", 95500, 50)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.CafAutoRequestLog", 96500, 50)

        ec.artifactExecution.disableAuthz()
        createTestOrganization()
        cleanupTestData() // start from a clean slate (also removes committed force-new logs from prior runs)
    }

    def cleanupSpec() {
        ec.artifactExecution.disableAuthz()
        cleanupTestData()
        ec.message.clearErrors()
        ec.user.logoutUser()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        // Handle transaction state FIRST, then cleanup in a NEW transaction (prevents cascade failures).
        ec.artifactExecution.enableAuthz()

        if (ec.transaction.isTransactionInPlace()) {
            if (ec.transaction.status == Status.STATUS_MARKED_ROLLBACK) {
                ec.transaction.rollback("Marked as Rollback", null)
            } else {
                ec.transaction.commit()
            }
        }

        ec.message.clearAll()

        // Cleanup in a NEW transaction. This ALSO removes any CafAutoRequestLog rows that were
        // committed via force-new inside process#CafAutoRequest (rollback alone won't delete them).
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
    // Test Helper Methods (mirror DTE/CafAutoRequestTests.groovy)
    // ========================================

    private void createTestOrganization() {
        def existingParty = ec.entity.find("mantle.party.Party").condition("partyId", testIssuerPartyId).one()
        if (!existingParty) {
            ec.service.sync().name("mantle.party.PartyServices.create#Organization")
                    .parameters([
                            partyId: testIssuerPartyId,
                            organizationName: "Test CAF Auto Request Contract Organization",
                            roleTypeId: "OrgInternal"
                    ]).call()
        }
    }

    private void cleanupTestData() {
        // Append-only audit log committed via force-new — MUST be deleted explicitly.
        ec.entity.find("mchile.dte.CafAutoRequestLog")
                .condition("partyId", testIssuerPartyId)
                .deleteAll()

        ec.entity.find("mchile.dte.CafAutoRequest")
                .condition("partyId", testIssuerPartyId)
                .deleteAll()

        ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("issuerPartyId", testIssuerPartyId)
                .deleteAll()

        ec.entity.find("mchile.dte.Caf")
                .condition("issuerPartyId", testIssuerPartyId)
                .deleteAll()
    }

    private String createTestCaf(int desde, int hasta, boolean activo = true, Date fechaAutorizacion = null) {
        def cafId = "TEST-CAF-C-${System.currentTimeMillis()}-${UUID.randomUUID().toString().substring(0, 8)}"

        ec.service.sync().name("create#mchile.dte.Caf")
                .parameters([
                        cafId: cafId,
                        issuerPartyId: testIssuerPartyId,
                        fiscalTaxDocumentTypeEnumId: testDocumentType,
                        desde: desde,
                        hasta: hasta,
                        activo: activo,
                        fechaAutorizacion: fechaAutorizacion ?: new java.sql.Timestamp(System.currentTimeMillis()),
                        cafFragment: "<CAF>test</CAF>",
                        publicKey: "test-public-key",
                        privateKey: "test-private-key"
                ]).call()
        for (int i = desde; i <= hasta; i++) {
            storeTestFiscalTaxDocument(i)
        }

        return cafId
    }

    private void updateTestFiscalTaxDocument(int folioNumber, String statusId = "Ftd-NotIssued") {
        def documentId = "${testDocumentType.split('-')[1]}-${testIssuerPartyId.replace('-', '')}-${folioNumber}"
        ec.service.sync().name("store#mchile.dte.FiscalTaxDocument")
                .parameters([
                        fiscalTaxDocumentId: documentId,
                        statusId: statusId
                ]).call()
    }

    private void storeTestFiscalTaxDocument(int folioNumber, String statusId = "Ftd-NotIssued") {
        def documentId = "${testDocumentType.split('-')[1]}-${testIssuerPartyId.replace('-', '')}-${folioNumber}"

        ec.service.sync().name("store#mchile.dte.FiscalTaxDocument")
                .parameters([
                        fiscalTaxDocumentId: documentId,
                        issuerPartyId: testIssuerPartyId,
                        fiscalTaxDocumentTypeEnumId: testDocumentType,
                        fiscalTaxDocumentNumber: folioNumber,
                        statusId: statusId,
                        issuerPartyIdValue: testIssuerRut,
                        sentAuthStatusId: "Ftd-NotSentAuth",
                        sentRecStatusId: "Ftd-NotSentRec",
                        issuerPartyIdTypeEnumId: "PtidNationalTaxId"
                ]).call()
    }

    private String createTestAutoRequestConfig(int threshold = 10, int fetchQuantity = 50, int minimumHours = 6) {
        ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.create#CafAutoRequestConfig")
                .parameters([
                        partyId: testIssuerPartyId,
                        fiscalTaxDocumentTypeEnumId: testDocumentType,
                        minimumThreshold: threshold,
                        fetchQuantity: fetchQuantity,
                        minimumHoursBetweenFetches: minimumHours
                ]).call()

        return "${testIssuerPartyId}-${testDocumentType}"
    }

    // ========================================
    // Invariant 1 — only-active-configs-scanned
    // ========================================

    def "onlyActiveConfigsScanned"() {
        given: "an active config for the test party"
        createTestCaf(1, 100, true)
        createTestAutoRequestConfig(10, 50, 6)

        when: "the config is deactivated (isActive = 'N') via the canonical update writer"
        ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.update#CafAutoRequestConfig")
                .parameters([
                        partyId: testIssuerPartyId,
                        fiscalTaxDocumentTypeEnumId: testDocumentType,
                        isActive: "N"
                ]).call()

        and: "the scanner runs (dry run, scoped to the test party)"
        def inactiveRun = ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.run#CafAutoRequest")
                .parameters([specificPartyId: testIssuerPartyId, dryRun: true]).call()

        then: "the inactive config is NOT scanned (mirrors model test 015)"
        inactiveRun.processedConfigs == 0
        inactiveRun.configResultList.size() == 0

        and: "the canonical read reflects the deactivated state"
        def inactiveRead = ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.get#CafAutoRequestConfig")
                .parameters([partyId: testIssuerPartyId, fiscalTaxDocumentTypeEnumId: testDocumentType]).call()
        inactiveRead.found == true
        inactiveRead.config.isActive == "N"

        when: "the config is reactivated (isActive = 'Y')"
        ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.update#CafAutoRequestConfig")
                .parameters([
                        partyId: testIssuerPartyId,
                        fiscalTaxDocumentTypeEnumId: testDocumentType,
                        isActive: "Y"
                ]).call()

        and: "the scanner runs again"
        def activeRun = ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.run#CafAutoRequest")
                .parameters([specificPartyId: testIssuerPartyId, dryRun: true]).call()

        then: "the now-active config IS scanned"
        activeRun.processedConfigs == 1
        activeRun.configResultList.size() == 1
        activeRun.configResultList.get(0).fiscalTaxDocumentTypeEnumId == testDocumentType

        and: "the canonical read reflects the reactivated state"
        def activeRead = ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.get#CafAutoRequestConfig")
                .parameters([partyId: testIssuerPartyId, fiscalTaxDocumentTypeEnumId: testDocumentType]).call()
        activeRead.found == true
        activeRead.config.isActive == "Y"
    }

    // ========================================
    // Invariant 2 — rate-limit-honored
    // ========================================

    def "rateLimitHonored"() {
        given: "a CAF with most folios used so the threshold WOULD otherwise be breached"
        createTestCaf(1, 100, true)
        (1..95).each { folioNum -> updateTestFiscalTaxDocument(folioNum, "Ftd-Issued") }

        and: "an active config with a 6-hour rate limit"
        createTestAutoRequestConfig(10, 50, 6)

        and: "lastAutoFetchDate set to ~2 hours ago (inside the 6-hour window)"
        // update#CafAutoRequest writes lastAutoFetchDate directly (the config-wrapper update does NOT
        // accept lastAutoFetchDate as an in-parameter); mirrors model test 014.
        def twoHoursAgo = new java.sql.Timestamp(System.currentTimeMillis() - (2L * 60L * 60L * 1000L))
        ec.service.sync().name("update#mchile.dte.CafAutoRequest")
                .parameters([
                        partyId: testIssuerPartyId,
                        fiscalTaxDocumentTypeEnumId: testDocumentType,
                        lastAutoFetchDate: twoHoursAgo
                ]).call()

        when: "the scanner runs (dry run)"
        def result = ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.run#CafAutoRequest")
                .parameters([specificPartyId: testIssuerPartyId, dryRun: true]).call()

        then: "the config is RATE_LIMITED and no fetch is triggered (mirrors model test 014)"
        result.processedConfigs == 1
        result.requestsTriggered == 0
        result.configResultList.size() == 1
        result.configResultList.get(0).actionTaken == "RATE_LIMITED"
        result.configResultList.get(0).canFetch == false
        result.configResultList.get(0).rateLimitReason != null
    }

    // ========================================
    // Invariant 3 — threshold-triggers-fetch
    // ========================================

    def "thresholdTriggersFetch"() {
        given: "a CAF with a known number of available folios"
        createTestCaf(1, 100, true)

        when: "available (5) is BELOW the threshold (10)"
        (1..95).each { folioNum -> updateTestFiscalTaxDocument(folioNum, "Ftd-Issued") } // leaves 5 available
        createTestAutoRequestConfig(10, 50, 6)

        and: "the scanner runs (dry run so no real SII fetch)"
        def triggered = ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.run#CafAutoRequest")
                .parameters([specificPartyId: testIssuerPartyId, dryRun: true]).call()

        then: "a fetch is triggered (mirrors model test 019, trigger branch)"
        triggered.processedConfigs == 1
        triggered.configResultList.size() == 1
        triggered.configResultList.get(0).currentAvailable == 5
        triggered.configResultList.get(0).actionTaken == "FETCH_TRIGGERED"

        when: "the threshold is lowered below the available count (available 5 >= threshold 3)"
        ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.update#CafAutoRequestConfig")
                .parameters([
                        partyId: testIssuerPartyId,
                        fiscalTaxDocumentTypeEnumId: testDocumentType,
                        minimumThreshold: 3
                ]).call()

        and: "the scanner runs again (dry run)"
        def noAction = ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.run#CafAutoRequest")
                .parameters([specificPartyId: testIssuerPartyId, dryRun: true]).call()

        then: "no action is taken (mirrors model test 019, no-action branch)"
        noAction.processedConfigs == 1
        noAction.configResultList.size() == 1
        noAction.configResultList.get(0).currentAvailable == 5
        noAction.configResultList.get(0).actionTaken == "NO_ACTION_NEEDED"
    }

    // ========================================
    // Invariant 4 — every-attempt-logged (THE GAP)
    // ========================================

    def "everyAttemptLogged"() {
        given: "a fresh start with zero pre-existing log rows for this party"
        // process#CafAutoRequest commits its CafAutoRequestLog via force-new, so we proactively
        // delete any leftover committed log rows before asserting "exactly one".
        ec.entity.find("mchile.dte.CafAutoRequestLog").condition("partyId", testIssuerPartyId).deleteAll()

        and: "a CAF + config so a fetch would be triggered (available 5 < threshold 10)"
        createTestCaf(1, 100, true)
        (1..95).each { folioNum -> updateTestFiscalTaxDocument(folioNum, "Ftd-Issued") } // leaves 5 available
        createTestAutoRequestConfig(10, 50, 6)
        // COMMIT the fixtures: process#CafAutoRequest writes CafAutoRequestLog via transaction="force-new",
        // and that log has an FK to CafAutoRequest. The force-new insert runs in a SEPARATE transaction, so
        // it cannot see an uncommitted config (FK violation -> poisons the outer tx). Committing here mirrors
        // production, where the scanner always runs against already-committed configs. cleanupTestData()
        // (in cleanup()/cleanupSpec, by partyId) removes these committed rows afterwards.
        ec.transaction.commit()
        ec.transaction.begin(null)

        and: "the config currently has no lastAutoFetchDate"
        def configBefore = ec.entity.find("mchile.dte.CafAutoRequest")
                .condition("partyId", testIssuerPartyId)
                .condition("fiscalTaxDocumentTypeEnumId", testDocumentType).one()
        configBefore.lastAutoFetchDate == null

        when: "process#CafAutoRequest is called DIRECTLY (NOT dry run) with the known availability"
        // The audit log is created (transaction=force-new) BEFORE the SII fetch is attempted, so the
        // "every attempt is logged" invariant holds even when the fetch cannot complete. In this test
        // environment the fetch hard-fails: request#NewCaf -> load#DteConfig returns error="true"
        // ("no tiene datos para DTE", since the test org has no PartyDteParams), which marks the OUTER
        // transaction rollback-only. So we (a) expect an error from the call, and (b) read the
        // committed log/config in a FRESH transaction via runRequireNew (testing-guide Pitfall 6).
        // in-params per DteCafAutoRequestServices.xml:252-258.
        def passedAvailable = 5
        def passedThreshold = 10
        def passedFetchQty = 50
        boolean attemptFailed = false
        try {
            ec.service.sync().name("mchile.sii.dte.DteCafAutoRequestServices.process#CafAutoRequest")
                    .parameters([
                            partyId: testIssuerPartyId,
                            fiscalTaxDocumentTypeEnumId: testDocumentType,
                            fetchQuantity: passedFetchQty,
                            currentAvailable: passedAvailable,
                            threshold: passedThreshold
                    ]).call()
            attemptFailed = ec.message.hasError()
        } catch (Exception e) {
            attemptFailed = true
        }
        ec.message.clearAll()

        // Read the force-new-committed log + the config in a FRESH tx (the outer one is rollback-only).
        List logs = (List) ec.transaction.runRequireNew(60, "read caf-auto logs", {
            ec.entity.find("mchile.dte.CafAutoRequestLog")
                    .condition("partyId", testIssuerPartyId)
                    .condition("fiscalTaxDocumentTypeEnumId", testDocumentType)
                    .disableAuthz().list()
        })
        def lastFetchAfter = ec.transaction.runRequireNew(60, "read caf-auto config", {
            ec.entity.find("mchile.dte.CafAutoRequest")
                    .condition("partyId", testIssuerPartyId)
                    .condition("fiscalTaxDocumentTypeEnumId", testDocumentType)
                    .disableAuthz().one()?.lastAutoFetchDate
        })

        then: "the fetch could not complete in this environment (expected — no SII / DTE config)"
        attemptFailed

        and: "EXACTLY ONE CafAutoRequestLog row was written up-front for the attempt"
        logs.size() == 1

        and: "the log row records the attempt details passed into process#CafAutoRequest"
        logs.get(0).requestStartTime != null
        logs.get(0).availableFoliosBefore == passedAvailable
        logs.get(0).thresholdAtRequest == passedThreshold

        and: "the config's lastAutoFetchDate was NOT advanced (only a SUCCESSFUL fetch advances it)"
        lastFetchAfter == null

        // NOTE: the SUCCESS-advances-lastAutoFetchDate half of the every-attempt-logged invariant is
        // structurally guaranteed — the update#mchile.dte.CafAutoRequest that sets lastAutoFetchDate sits
        // inside process#CafAutoRequest's success branch (DteCafAutoRequestServices.xml:288-289). It is
        // NOT unit-testable here without a working SII fetch (request#NewCaf), so this test pins the
        // up-front-logging + no-advance-on-failure halves directly.

        cleanup: "remove the force-new-committed log row (rollback won't) so re-runs still see exactly one"
        ec.transaction.runRequireNew(60, "cleanup caf-auto logs", {
            ec.entity.find("mchile.dte.CafAutoRequestLog").condition("partyId", testIssuerPartyId).disableAuthz().deleteAll()
        })
    }
}
