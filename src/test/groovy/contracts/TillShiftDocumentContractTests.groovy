package contracts

import spock.lang.Specification
import spock.lang.Shared
import spock.lang.Unroll
import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Enforcement Spock class for the `till-shift-document-status-type` data contract
 * (MoquiChile/.agent-os/contracts/till-shift-document-status-type.yml).
 *
 * Contract: a POS TillShiftDocument (moit.erp.till.TillShiftDocument) is the composite
 * (statusId x documentTypeEnumId):
 *   statusId          in {TsdCollectedAtTill, TsdDelivered, TsdPending, TsdMissing}  (StatusType  TillShiftDocument)
 *   documentTypeEnumId in {TsdtCheck, TsdtCardVoucher}                               (EnumerationType TillShiftDocumentType)
 * The 8-cell composite drives the till-closing counts and the tillReadyToClose predicate
 * computed by the canonical reader moit.erp.pos.TillServices.get#TillClosingInfo
 * (../MoquiChile/service/mchile/TillServices.xml:166-246).
 *
 * Both PK columns are FK-to-seed (statusId -> StatusItem, documentTypeEnumId -> Enumeration), so a row
 * with an UNKNOWN pair CANNOT be persisted — the DB FK blocks it. The exhaustiveness invariant is
 * therefore proven POSITIVELY: all 8 VALID cells are created and each is counted into exactly its bucket
 * (nothing falls through the switch default). We do NOT try to inject an invalid pair (DB-enforced).
 *
 * Fixture strategy: get#TillClosingInfo only needs a moit.erp.till.TillShift row (PK tillShiftId, auto-seq)
 * plus moit.erp.till.TillShiftDocument rows pointing at it. We create#moit.erp.till.TillShift DIRECTLY with the
 * desired statusId / closeBalanceCounted — far cleaner than open#Till, which would require the full
 * ledger/chart-of-accounts fixture (GlAccount, ProductStore, Till, FinancialAccount, AcctgTrans). For
 * tillReadyToClose to be meaningful the reader requires (TillServices.xml:238-241):
 *   tillActive         = statusId == 'TillShiftOpen'
 *   tillWaitingToClose = statusId == 'TillShiftClosing'
 *   tillReadyToClose   = (no TsdCollectedAtTill doc present) && tillWaitingToClose && closeBalanceCounted != null
 * i.e. ANY TsdCollectedAtTill doc forces tillReadyToClose=false.
 *
 * Isolation: natural auto-sequenced ids + a per-test begin/rollback (setup/cleanup). NO
 * tempSetSequencedIdPrimary. Everything is rolled back so nothing leaks into the ~45-class suite.
 *
 * validateContracts matches these four method names against the contract invariants:
 *   statusDomainIsValid, documentTypeDomainIsValid, collectedAtTillBlocksClose, compositeSwitchIsExhaustive.
 */
class TillShiftDocumentContractTests extends Specification {

    @Shared ExecutionContext ec
    @Shared Logger logger = LoggerFactory.getLogger(TillShiftDocumentContractTests.class)

    // Unique-to-this-class id prefix for any minted entities.
    static final String ID_PREFIX = "TILLDOC_"
    // Valid mod-11 RUT reserved for this class (base 77123456, DV computed = 9). Not strictly required by
    // the org-only fixture but kept unique per the contract conventions in case a PartyIdentification is added.
    static final String CLASS_RUT = "77123456-9"

    // Contract domains (mirrors moit-utils/entity/POSEntities.xml:91-109 seed)
    static final List<String> STATUS_DOMAIN = ["TsdCollectedAtTill", "TsdDelivered", "TsdPending", "TsdMissing"]
    static final List<String> TYPE_DOMAIN   = ["TsdtCheck", "TsdtCardVoucher"]

    def setupSpec() {
        ec = Moqui.getExecutionContext()

        boolean loginSuccess = false
        def testUsers = ["john.doe", "EX_JOHN_DOE", "joe@public.com"]
        for (String testUser : testUsers) {
            if (ec.user.loginUser(testUser, "moqui")) {
                loginSuccess = true
                logger.info("Successfully logged in with user: ${testUser}")
                break
            }
        }
        if (!loginSuccess) {
            throw new RuntimeException("Failed to login with any test user - ensure test data is loaded")
        }
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        if (ec.user.userId) {
            ec.user.logoutUser()
        }
        ec.destroy()
    }

    def setup() {
        // Clear messages from previous tests first, then open the per-test transaction.
        ec.message.clearAll()
        ec.transaction.begin(null)
    }

    def cleanup() {
        if (ec.transaction.isTransactionInPlace()) {
            ec.transaction.rollback("contract test rollback", null)
        }
        ec.message.clearAll()
    }

    /**
     * Creates a moit.erp.till.TillShift row with the given status / counted balance and returns its tillShiftId.
     * tillShiftId is auto-sequenced (single-pk) so it is returned directly as an out-param.
     */
    private String createTillShift(String statusId, BigDecimal closeBalanceCounted) {
        ec.message.clearAll()
        Map params = [statusId: statusId]
        if (closeBalanceCounted != null) {
            params.closeBalanceCounted = closeBalanceCounted
            params.closeBalanceExpected = closeBalanceCounted
        }
        def res = ec.service.sync().name("create#moit.erp.till.TillShift").parameters(params).call()
        if (ec.message.hasError()) throw new RuntimeException("create#TillShift failed: ${ec.message.getErrorsString()}")
        String tillShiftId = res?.tillShiftId
        assert tillShiftId != null
        return tillShiftId
    }

    // Short, collision-free counter so documentRefNum stays well under the DOCUMENT_REF_NUM
    // CHARACTER VARYING(40) column limit (the long "${ID_PREFIX}${statusId}_${documentTypeEnumId}"
    // value was 42 chars and overflowed the column).
    private int docRefCounter = 0

    /** Creates one moit.erp.till.TillShiftDocument for the given shift / status / type. */
    private void createDoc(String tillShiftId, String statusId, String documentTypeEnumId) {
        ec.message.clearAll()
        ec.service.sync().name("create#moit.erp.till.TillShiftDocument")
                .parameters([tillShiftId: tillShiftId, statusId: statusId,
                             documentTypeEnumId: documentTypeEnumId,
                             documentRefNum: "REF${docRefCounter++}"]).call()
        if (ec.message.hasError()) throw new RuntimeException("create#TillShiftDocument failed: ${ec.message.getErrorsString()}")
    }

    // ── INVARIANT status-domain-valid ────────────────────────────────────────────────────────────────
    // The four TillShiftDocument StatusItems are seeded AND every persisted row's statusId is one of them.
    def "statusDomainIsValid"() {
        when: "the seeded TillShiftDocument StatusItems are read back"
        def seeded = ec.entity.find("moqui.basic.StatusItem")
                .condition("statusTypeId", "TillShiftDocument").list()
        def seededIds = seeded.collect { it.statusId } as Set

        then: "exactly the four contract status values are seeded"
        seededIds == (STATUS_DOMAIN as Set)

        when: "every persisted TillShiftDocument is inspected"
        def offenders = ec.entity.find("moit.erp.till.TillShiftDocument")
                .condition("statusId", "not-in", STATUS_DOMAIN).list()

        then: "no row carries a statusId outside the contract domain"
        offenders.isEmpty()
    }

    // ── INVARIANT type-domain-valid ──────────────────────────────────────────────────────────────────
    // The two TillShiftDocumentType Enumerations are seeded AND every persisted row's type is one of them.
    def "documentTypeDomainIsValid"() {
        when: "the seeded TillShiftDocumentType Enumerations are read back"
        def seeded = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumTypeId", "TillShiftDocumentType").list()
        def seededIds = seeded.collect { it.enumId } as Set

        then: "exactly the two contract document-type values are seeded"
        seededIds == (TYPE_DOMAIN as Set)

        when: "every persisted TillShiftDocument is inspected"
        def offenders = ec.entity.find("moit.erp.till.TillShiftDocument")
                .condition("documentTypeEnumId", "not-in", TYPE_DOMAIN).list()

        then: "no row carries a documentTypeEnumId outside the contract domain"
        offenders.isEmpty()
    }

    // ── INVARIANT collected-blocks-close ─────────────────────────────────────────────────────────────
    // get#TillClosingInfo returns tillReadyToClose=false whenever any document is TsdCollectedAtTill,
    // and flips true once a closing shift with a counted balance has NO TsdCollectedAtTill docs left.
    def "collectedAtTillBlocksClose"() {
        given: "a closing TillShift with a counted balance and one TsdCollectedAtTill document"
        String tillShiftId = createTillShift("TillShiftClosing", 1000.0)
        createDoc(tillShiftId, "TsdCollectedAtTill", "TsdtCheck")

        when: "the closing info is computed"
        ec.message.clearAll()
        def info = ec.service.sync().name("moit.erp.pos.TillServices.get#TillClosingInfo")
                .parameters([tillShiftId: tillShiftId]).call()

        then: "the till is NOT ready to close while a collected-at-till document is present"
        !ec.message.hasError()
        info.tillReadyToClose == false
        info.tsdCollectedChecks == 1
        info.tillWaitingToClose == true

        when: "the same shift instead has only DELIVERED documents (none collected-at-till)"
        String readyShiftId = createTillShift("TillShiftClosing", 1000.0)
        createDoc(readyShiftId, "TsdDelivered", "TsdtCheck")
        createDoc(readyShiftId, "TsdDelivered", "TsdtCardVoucher")
        ec.message.clearAll()
        def readyInfo = ec.service.sync().name("moit.erp.pos.TillServices.get#TillClosingInfo")
                .parameters([tillShiftId: readyShiftId]).call()

        then: "the till is ready to close (closing status + counted balance + no collected-at-till docs)"
        !ec.message.hasError()
        readyInfo.tillReadyToClose == true
        readyInfo.tsdCollectedChecks == 0
        readyInfo.tsdCollectedVouchers == 0
    }

    // ── INVARIANT composite-exhaustive ───────────────────────────────────────────────────────────────
    // All 8 valid (statusId x documentTypeEnumId) cells are counted into the matching bucket and NO
    // "unknown case" error is raised — proving the switch handles every seeded pair. The invalid-pair
    // default branch is unreachable here because both PK columns are FK-to-seed (DB-blocked).
    def "compositeSwitchIsExhaustive"() {
        given: "one TillShift with exactly one document for each of the 8 valid composite cells"
        String tillShiftId = createTillShift("TillShiftClosing", 1000.0)
        for (String statusId : STATUS_DOMAIN) {
            for (String typeId : TYPE_DOMAIN) {
                createDoc(tillShiftId, statusId, typeId)
            }
        }

        when: "the closing info aggregates the documents"
        ec.message.clearAll()
        def info = ec.service.sync().name("moit.erp.pos.TillServices.get#TillClosingInfo")
                .parameters([tillShiftId: tillShiftId]).call()

        then: "no 'unknown case' (switch default) error was raised — every pair is handled"
        !ec.message.hasError()

        and: "each of the 8 buckets counts exactly the one document created for its cell"
        info.tsdCollectedChecks   == 1
        info.tsdCollectedVouchers == 1
        info.tsdDeliveredChecks   == 1
        info.tsdDeliveredVouchers == 1
        info.tsdPendingChecks     == 1
        info.tsdPendingVouchers   == 1
        info.tsdMissingChecks     == 1
        info.tsdMissingVouchers   == 1

        and: "a TsdCollectedAtTill document is present, so the till is not ready to close"
        info.tillReadyToClose == false
    }
}
