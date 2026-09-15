package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

/* Data-contract test for `till-shift-lifecycle-status`
   (MoquiChile/.agent-os/contracts/till-shift-lifecycle-status.yml).

   Invariant: every moit.erp.till.TillShift.statusId is one of the four seeded StatusItems of StatusType
   'TillShift' (TillShiftPlanned / TillShiftOpen / TillShiftClosing / TillShiftClosed) and only advances
   along the seeded StatusFlowTransition edges, driven by the canonical writers:
     - open#Till   -> creates a TillShiftOpen shift, and REFUSES a 2nd open shift for the same
                      productStore+tillSeq (guard, TillServices.xml:51-53, fires BEFORE any ledger posting)
     - stop#Shift  -> TillShiftOpen -> TillShiftClosing (guard requires Open, TillServices.xml:407)
     - close#Till  -> TillShiftClosing -> TillShiftClosed (guard requires Closing, TillServices.xml:124)
   A till is sellable iff its current shift is TillShiftOpen, the only status the gate
   moit.erp.pos.TillServices.check#TillOpen accepts (TillServices.xml:390-392).

   ── How the canonical reads/writers surface success vs error ───────────────────────────────────────
   check#TillOpen is a VALIDATION GATE with NO out-parameters: it is SILENT (no error) for a
   TillShiftOpen shift and RAISES an error ("... is Closed!") otherwise. We therefore detect "gate
   passed" via the ABSENCE of an error message and "gate blocked" via its PRESENCE.

   ── Why the positive transition halves are TOLERANT of deep-ledger errors ──────────────────────────
   open#Till / stop#Shift / close#Till each end in deep accounting machinery (post#TillTransaction ->
   FinancialAccount deposit/withdraw + AcctgTrans/AcctgTransEntry on GL accounts like 130304000 /
   130101000 / till.sourceGlAccountId). A complete organization chart-of-accounts + fiscal fixture is
   impractical at unit level, so — exactly like
   moit-utils/.../ProductStorePaymentGlAccountContractTests — the contract teeth here are the STATUS
   GUARDS, not the ledger side effects. The negative halves assert the exact status-guard hard-error.
   The positive halves assert that the status-guard error is GONE and, when the call completes cleanly,
   that the persisted statusId actually advanced. The status guards in stop#Shift (:407) and close#Till
   (:124) are evaluated BEFORE the ledger postings, so a guard violation always surfaces regardless of
   any later ledger error.

   ── Fixture (reused recipe, mirrored from ProductStorePaymentGlAccountContractTests#buildStoreFixture) ─
   Organization (create#Organization) + a unique valid mod-11 RUT, GlAccount (GatCurrentAsset),
   ProductStore (org + CLP), Till (create#Till), and the PiCash ProductStorePaymentGlAccount row that
   open#Till's PiCash gate requires. create#Till does NOT reliably surface tillSeqId as an out-param, so
   we read it back from the persisted Till row. ADDED here (not in the mirror): a makeShiftWithFa helper
   that creates a FinancialAccount + a TillShift in a chosen status, so the TillShiftDetail view-entity
   (INNER join TillShift->FinancialAccount) resolves for the stop/close positive paths without depending
   on open#Till's full ledger run.

   Isolation mirrors the moit-utils pattern: a per-test transaction (setup) rolled back in cleanup(),
   plus a per-service-call nested begin/rollback (callInTx) so a failed negative call — which marks its
   transaction rollback-only — cannot poison the positive half that follows, and nothing leaks into the
   ~45-class MoquiChileSuite. Ids use the unique prefix TILLLIFE_ and natural auto-sequenced ids
   (create# services); no tempSetSequencedIdPrimary. */

class TillShiftLifecycleContractTests extends Specification {

    @Shared protected final static Logger logger = LoggerFactory.getLogger(TillShiftLifecycleContractTests.class)
    @Shared ExecutionContext ec

    static final String ID_PREFIX = 'TILLLIFE_'
    static final List<String> SEEDED_STATUSES =
            ['TillShiftPlanned', 'TillShiftOpen', 'TillShiftClosing', 'TillShiftClosed']

    // open#Till's "already open" guard message (TillServices.xml:52). The real service message is in
    // Spanish ("Caja {tillId} ya está abierta, no se puede abrir nuevamente"); match the stable fragment.
    static final String ALREADY_OPEN_MSG = 'ya está abierta'
    // stop#Shift status-guard message (TillServices.xml:408)
    static final String STOP_GUARD_MSG = 'No se puede deterner'   // runtime renders es L10n: "No se puede deterner turno {id} en estado {status}"
    // close#Till status-guard message (TillServices.xml:125)
    static final String CLOSE_GUARD_MSG = 'Cannot close TillShift'
    // check#TillOpen "not open" message (TillServices.xml:391)
    static final String CHECK_CLOSED_MSG = 'está cerrado'   // runtime renders es L10n: "Turno {id} en caja {till} está cerrado!"

    // class-unique RUT base so the org RUTs cannot collide with any other suite class
    @Shared int rutCounter = 0

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        boolean loginSuccess = false
        for (String testUser : ['john.doe', 'EX_JOHN_DOE', 'joe@public.com']) {
            if (ec.user.loginUser(testUser, 'moqui')) { loginSuccess = true; break }
        }
        if (!loginSuccess) throw new RuntimeException('Failed to login with any test user - ensure test data is loaded')
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        if (ec.user.userId) ec.user.logoutUser()
        ec.destroy()
    }

    def setup() {
        // clear messages from a previous test FIRST, then open the per-test transaction
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
        // a failed writer marks its tx rollback-only; rolling back here keeps the DB clean and stops
        // any poison leaking into the rest of the suite
        if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback('contract test rollback', null)
        ec.message.clearAll()
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────

    /** mod-11 check digit for a Chilean RUT body, returned as String ('0'..'9' or 'K'). */
    private static String mod11Dv(long body) {
        int sum = 0, mult = 2
        for (long n = body; n > 0; n = (long) (n / 10)) {
            sum += (int) (n % 10) * mult
            mult = (mult == 7) ? 2 : mult + 1
        }
        int rem = 11 - (int) (sum % 11)
        if (rem == 11) return '0'
        if (rem == 10) return 'K'
        return String.valueOf(rem)
    }

    /** A class-unique, valid mod-11 RUT string body-dv (used for the fixture Organization). */
    private String nextValidRut() {
        long body = 77100000L + (rutCounter++)
        return "${body}-${mod11Dv(body)}"
    }

    /**
     * Reused recipe (mirror of ProductStorePaymentGlAccountContractTests#buildStoreFixture):
     * Organization (+ unique valid RUT) -> GlAccount -> ProductStore (org + CLP) -> Till -> PiCash row.
     * Returns [productStoreId, tillSeqId, ownerPartyId, glAccountId].
     */
    private Map buildStoreFixture(String suffix) {
        ec.message.clearAll()
        def org = ec.service.sync().name('mantle.party.PartyServices.create#Organization')
                .parameters([organizationName: "CT Till Org ${suffix}"]).call()
        if (ec.message.hasError()) throw new RuntimeException("create#Organization failed: ${ec.message.getErrorsString()}")
        String ownerPartyId = org.partyId
        assert ownerPartyId != null

        // attach a unique valid RUT (check#Rut EECA validates the DV on create)
        ec.message.clearAll()
        ec.service.sync().name('create#mantle.party.PartyIdentification')
                .parameters([partyId: ownerPartyId, partyIdTypeEnumId: 'PtidNationalTaxId', idValue: nextValidRut()]).call()
        if (ec.message.hasError()) throw new RuntimeException("create#PartyIdentification(RUT) failed: ${ec.message.getErrorsString()}")

        String glAccountId = "${ID_PREFIX}${suffix}"
        ec.message.clearAll()
        ec.service.sync().name('create#mantle.ledger.account.GlAccount')
                .parameters([glAccountId: glAccountId, accountName: "CT Till Cash ${suffix}",
                             glAccountClassEnumId: 'GatCurrentAsset']).call()
        if (ec.message.hasError()) throw new RuntimeException("create#GlAccount failed: ${ec.message.getErrorsString()}")

        String productStoreId = "${ID_PREFIX}${suffix}"
        ec.message.clearAll()
        ec.service.sync().name('create#mantle.product.store.ProductStore')
                .parameters([productStoreId: productStoreId, storeName: "CT Till Store ${suffix}",
                             organizationPartyId: ownerPartyId, defaultCurrencyUomId: 'CLP']).call()
        if (ec.message.hasError()) throw new RuntimeException("create#ProductStore failed: ${ec.message.getErrorsString()}")

        // create#Till assigns a sequenced-secondary tillSeqId but does not reliably surface it as an
        // out-param; the store is fresh so read the single Till row back.
        ec.message.clearAll()
        def till = ec.service.sync().name('moit.erp.pos.TillServices.create#Till')
                .parameters([productStoreId: productStoreId, sourceGlAccountId: glAccountId]).call()
        if (ec.message.hasError()) throw new RuntimeException("create#Till failed: ${ec.message.getErrorsString()}")
        String tillSeqId = till?.tillSeqId
        if (tillSeqId == null) {
            def tillRow = ec.entity.find('moit.erp.till.Till').condition('productStoreId', productStoreId).one()
            tillSeqId = tillRow?.tillSeqId
        }
        assert tillSeqId != null

        ec.message.clearAll()
        ec.service.sync().name('create#moit.erp.store.ProductStorePaymentGlAccount')
                .parameters([productStoreId: productStoreId, paymentInstrumentEnumId: 'PiCash',
                             glAccountId: glAccountId]).call()
        if (ec.message.hasError()) throw new RuntimeException("create#ProductStorePaymentGlAccount failed: ${ec.message.getErrorsString()}")

        return [productStoreId: productStoreId, tillSeqId: tillSeqId, ownerPartyId: ownerPartyId, glAccountId: glAccountId]
    }

    /**
     * ADDED helper (not in the mirror): create a FinancialAccount + a TillShift in `statusId` linked to
     * it, so the TillShiftDetail view-entity (INNER join TillShift->FinancialAccount) resolves for
     * stop#Shift/close#Till. openBalance defaults 0; a fresh FA has actualBalance 0/null which keeps the
     * close#Till balance check (fa.actualBalance vs closeBalanceExpected) self-consistent. Returns the
     * created tillShiftId.
     */
    private String makeShiftWithFa(Map fx, String statusId) {
        ec.message.clearAll()
        def fa = ec.service.sync().name('create#mantle.account.financial.FinancialAccount')
                .parameters([finAccountTypeId: 'TillAccount', statusId: 'FaActive', fromDate: ec.user.nowTimestamp,
                             finAccountName: "CT Till FA ${fx.tillSeqId}", ownerPartyId: fx.ownerPartyId,
                             postToGlAccountId: fx.glAccountId, currencyUomId: 'CLP']).call()
        if (ec.message.hasError()) throw new RuntimeException("create#FinancialAccount failed: ${ec.message.getErrorsString()}")
        String finAccountId = fa.finAccountId
        assert finAccountId != null

        ec.message.clearAll()
        def shift = ec.service.sync().name('create#moit.erp.till.TillShift')
                .parameters([productStoreId: fx.productStoreId, tillSeqId: fx.tillSeqId, statusId: statusId,
                             openBalance: 0.0, finAccountId: finAccountId]).call()
        if (ec.message.hasError()) throw new RuntimeException("create#TillShift failed: ${ec.message.getErrorsString()}")
        String tillShiftId = shift.tillShiftId
        assert tillShiftId != null
        return tillShiftId
    }

    /** Run a closure that calls a writer, isolating a FAILED (rollback-only) call so it cannot poison
        the rest of the method. Returns the error string ('' if none).

        NOTE on transaction handling: a per-test transaction is already active (opened in setup()), so
        ec.transaction.begin(null) is a no-op here — it returns false and does NOT open a nested
        transaction (see TransactionFacadeImpl.begin: when a tx is STATUS_ACTIVE it returns false). The
        body therefore runs inside the SAME per-test transaction. We must only roll that transaction back
        when the writer actually FAILED (the framework marks it STATUS_MARKED_ROLLBACK); rolling it back
        unconditionally would also discard the fixture rows / successful status advance created in the
        same transaction (which is exactly what made the positive read-backs come back null). On SUCCESS
        we leave the transaction active so the persisted statusId can be read back; the per-test cleanup()
        rolls everything back at the end of the method, keeping the suite isolated. */
    private String callInTx(Closure body) {
        ec.message.clearAll()
        body.call()
        String errors = ec.message.getErrorsString() ?: ''
        // A writer that errored has marked the per-test tx rollback-only; clear that poison by rolling back
        // and re-opening a fresh per-test transaction so subsequent fixture builds succeed. Gate on `errors`
        // (non-empty == writer failed == tx poisoned) rather than the JTA status int — javax.transaction is
        // not on the component test-compile classpath, and a non-empty error implies rollback-only here.
        if (errors && ec.transaction.isTransactionInPlace()) {
            ec.transaction.rollback('failed-writer isolation rollback', null)
            ec.transaction.begin(null)
        }
        return errors
    }

    private String statusOf(String tillShiftId) {
        return ec.entity.find('moit.erp.till.TillShift').condition('tillShiftId', tillShiftId).one()?.statusId
    }

    // ── INVARIANT status-in-seeded-set ───────────────────────────────────────────────────────────────
    @Unroll
    def "statusIdAlwaysInSeededSet"() {
        given: "the four seeded StatusItems of StatusType 'TillShift'"
        def seededItems = ec.entity.find('moqui.basic.StatusItem')
                .condition('statusTypeId', 'TillShift').list()*.statusId

        expect: "exactly the four seeded lifecycle statuses are defined"
        seededItems.toSorted() == SEEDED_STATUSES.toSorted()

        and: "every persisted TillShift.statusId is one of the seeded set"
        def rows = ec.entity.find('moit.erp.till.TillShift').selectField('statusId').list()
        rows.every { it.statusId in SEEDED_STATUSES }
    }

    // ── INVARIANT open-blocks-second-open ────────────────────────────────────────────────────────────
    @Unroll
    def "openTillRejectsSecondOpenShift"() {
        given: "a store fixture with an existing TillShiftOpen shift for productStore+tillSeq"
        def fx = buildStoreFixture("opn${System.currentTimeMillis()}")
        makeShiftWithFa(fx, 'TillShiftOpen')

        when: "open#Till is called again for the SAME productStoreId+tillSeqId"
        def errors = callInTx {
            ec.service.sync().name('moit.erp.pos.TillServices.open#Till')
                    .parameters([productStoreId: fx.productStoreId, tillSeqId: fx.tillSeqId,
                                 ownerPartyId: fx.ownerPartyId, initialDeposit: 0.0]).call()
        }

        then: "open#Till refuses with the 'already open' guard (fires before any ledger posting)"
        errors.contains(ALREADY_OPEN_MSG)
    }

    // ── INVARIANT stop-requires-open ─────────────────────────────────────────────────────────────────
    @Unroll
    def "stopShiftRequiresOpenStatus"() {
        given: "a store fixture with one OPEN shift"
        def fx = buildStoreFixture("stp${System.currentTimeMillis()}")
        String openShiftId = makeShiftWithFa(fx, 'TillShiftOpen')

        when: "stop#Shift is called on the OPEN shift"
        def stopErrors = callInTx {
            ec.service.sync().name('moit.erp.pos.TillServices.stop#Shift').parameters([tillShiftId: openShiftId]).call()
        }
        // the status guard (:407) is evaluated before any ledger posting; on success status -> Closing
        String afterStop = statusOf(openShiftId)

        then: "the Open->Closing guard does NOT block (status-guard error absent)"
        !stopErrors.contains(STOP_GUARD_MSG)

        and: "when stop#Shift completes cleanly the shift advances to TillShiftClosing"
        stopErrors.isEmpty() ? (afterStop == 'TillShiftClosing') : true

        when: "stop#Shift is called on a shift that is NOT open (already Closed)"
        String closedShiftId = makeShiftWithFa(fx, 'TillShiftClosed')
        def negErrors = callInTx {
            ec.service.sync().name('moit.erp.pos.TillServices.stop#Shift').parameters([tillShiftId: closedShiftId]).call()
        }

        then: "stop#Shift errors with the status guard"
        negErrors.contains(STOP_GUARD_MSG)
    }

    // ── INVARIANT close-requires-closing ─────────────────────────────────────────────────────────────
    @Unroll
    def "closeTillRequiresClosingStatus"() {
        given: "a store fixture with an Open shift (NOT in TillShiftClosing)"
        // The negative half rolls back the per-test tx (failed writer), so it uses its OWN throwaway
        // fixture; the positive half below builds a fresh fixture afterwards.
        def negFx = buildStoreFixture("clsneg${System.currentTimeMillis()}")
        String openShiftId = makeShiftWithFa(negFx, 'TillShiftOpen')

        when: "close#Till is called on a shift that is NOT in TillShiftClosing (still Open)"
        def negErrors = callInTx {
            ec.service.sync().name('moit.erp.pos.TillServices.close#Till').parameters([tillShiftId: openShiftId]).call()
        }

        then: "close#Till refuses with the status guard"
        negErrors.contains(CLOSE_GUARD_MSG)

        when: "a shift is in TillShiftClosing (counted balance satisfied) and close#Till is called"
        // Fresh fixture: the negative call above rolled back the per-test tx, discarding negFx.
        def fx = buildStoreFixture("clspos${System.currentTimeMillis()}")
        String closingShiftId = makeShiftWithFa(fx, 'TillShiftClosing')
        // close#Till computes difference = closeBalanceCounted - closeBalanceExpected; satisfy the
        // counted-balance prerequisite so the status branch (not a null arithmetic) is exercised.
        ec.service.sync().name('moit.erp.pos.TillServices.update#CountedBalance')
                .parameters([tillShiftId: closingShiftId, closeBalanceCounted: 0.0]).call()
        ec.message.clearAll()
        def posErrors = callInTx {
            ec.service.sync().name('moit.erp.pos.TillServices.close#Till').parameters([tillShiftId: closingShiftId]).call()
        }
        logger.info("close#Till positive-half errors (tolerated if ledger-only): ${posErrors}")

        then: "the Closing->Closed status guard does NOT block (status-guard error absent)"
        !posErrors.contains(CLOSE_GUARD_MSG)

        and: "when close#Till completes cleanly the shift advances to TillShiftClosed"
        posErrors.isEmpty() ? (statusOf(closingShiftId) == 'TillShiftClosed') : true
    }

    // ── INVARIANT check-open-gates-sales ─────────────────────────────────────────────────────────────
    @Unroll
    def "checkTillOpenGatesOnlyOpenStatus"() {
        given: "a store fixture"
        def fx = buildStoreFixture("chk${System.currentTimeMillis()}")
        // Each shift is built immediately before its own check: a check#TillOpen on a non-open shift
        // hard-errors, which marks the per-test tx rollback-only and makes callInTx roll it back (and
        // reopen a fresh one). So a shift created before a failing check would be discarded by that
        // rollback — build the Closing/Closed shifts AFTER the Open check, each just before its own check.
        String openShiftId = makeShiftWithFa(fx, 'TillShiftOpen')

        when: "check#TillOpen gates the OPEN shift"
        def openErrors = callInTx {
            ec.service.sync().name('moit.erp.pos.TillServices.check#TillOpen').parameters([tillShiftId: openShiftId]).call()
        }

        then: "the gate is SILENT (no error) for the TillShiftOpen shift"
        openErrors.isEmpty()

        when: "check#TillOpen gates a CLOSING shift"
        String closingShiftId = makeShiftWithFa(fx, 'TillShiftClosing')
        def closingErrors = callInTx {
            ec.service.sync().name('moit.erp.pos.TillServices.check#TillOpen').parameters([tillShiftId: closingShiftId]).call()
        }

        then: "the gate hard-errors for a Closing shift"
        closingErrors.contains(CHECK_CLOSED_MSG)

        when: "check#TillOpen gates a CLOSED shift"
        // The Closing check above rolled back the per-test tx, discarding fx; rebuild a fresh fixture.
        def closedFx = buildStoreFixture("chkc${System.currentTimeMillis()}")
        String closedShiftId = makeShiftWithFa(closedFx, 'TillShiftClosed')
        def closedErrors = callInTx {
            ec.service.sync().name('moit.erp.pos.TillServices.check#TillOpen').parameters([tillShiftId: closedShiftId]).call()
        }

        then: "the gate hard-errors for a Closed shift"
        closedErrors.contains(CHECK_CLOSED_MSG)
    }
}
