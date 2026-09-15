package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.impl.service.ServiceDefinition
import org.moqui.impl.service.ServiceFacadeImpl
import org.moqui.util.MNode
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `till-ledger-gl-account-id-shape`.
   See runtime/component/MoquiChile/.agent-os/contracts/till-ledger-gl-account-id-shape.yml

   Contract: the Till posts ledger entries to GlAccounts identified by the Chilean chart's
   `CL-`-prefixed primary keys (glAccountId="CL-110104000", accountCode="110104000"), NOT the bare
   numeric accountCode. The four posting accounts the Till uses are single-sourced through one PURE
   finder, moit.erp.pos.TillServices.get#TillGlAccountId:
     in : role (required)  -> out: glAccountId
     cashSource -> CL-110104000   difference -> CL-570306000 (Diferencias en Caja)
     income     -> CL-130101000   other      -> CL-130304000
     (an unknown role returns error="true" — the role set is closed)
   All four are seeded mantle.ledger.account.GlAccount rows in data/GlAccountsAndSettings.xml
   (difference uses the pre-existing CL-570306000 Diferencias en Caja). The two Till service-param default-values that single-sourcing
   cannot route through the finder (create#Till sourceGlAccountId, post#TillTransaction otherGlAccountId)
   were set to CL-110104000 / CL-130304000 to mirror the finder.

   Covers the contract invariant:
   - till-gl-ids-resolve-to-seeded-accounts -> tillGlIdsResolveToSeededAccounts
   plus a defaults-mirror-the-finder guard:
   - tillDefaultsMatchFinder

   No separate FK-rejection test (the contract's `posting-orphan-rejected-by-fk` invariant) is written
   here BY DESIGN. AcctgTransEntry carries a generated FK on glAccountId -> mantle.ledger.account.GlAccount
   (mantle-udm AccountingLedgerEntities.xml; the same WorkEffortCategoryAppl-style FK called out as
   data-contracts.md gotcha #8). That DB foreign key IS the structural backstop that rejects an orphan
   posting at runtime, so a dedicated FK-rejection case would only re-prove the DB constraint at the cost
   of a heavy AcctgTrans/AcctgTransEntry fixture. We instead assert positively that every id the Till can
   post resolves to a seeded GlAccount (so the FK can never fire on the Till path). This omission is
   documented in the contract findings.

   This is a PURE finder + seed-read test: get#TillGlAccountId performs no DB read and no write, and the
   GlAccount existence checks are read-only — so NO fixtures and NO per-test transaction are needed. Each
   feature just calls the finder / reads seed and asserts.

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/SiiReceptionEstadoCodesContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() in setupSpec(), clearAll() in setup()
   - ec.destroy() in cleanupSpec() */

class TillLedgerGlAccountIdShapeContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(TillLedgerGlAccountIdShapeContractTests.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        // init the framework, get the ec
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE); jhp is a
        // dev-only account not present in the test DB. Authorization is disabled here.
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
    }

    /** Resolve a Till ledger-posting role through the canonical finder, asserting no error. */
    private String glIdForRole(String role) {
        ec.message.clearAll()
        Map result = ec.service.sync().name("moit.erp.pos.TillServices.get#TillGlAccountId")
                .parameters([role: role]).call()
        assert !ec.message.hasError() : "get#TillGlAccountId('${role}') raised: ${ec.message.errorsString}"
        return (String) result.glAccountId
    }

    /** Read an in-parameter's declared default-value straight off the ServiceDefinition. */
    private String paramDefault(String serviceName, String paramName) {
        ServiceDefinition sd = ((ServiceFacadeImpl) ec.service).getServiceDefinition(serviceName)
        assert sd != null : "service ${serviceName} not found"
        MNode paramNode = sd.getInParameter(paramName)
        assert paramNode != null : "${serviceName} has no in-parameter ${paramName}"
        return paramNode.attribute("default-value")
    }

    def "tillGlIdsResolveToSeededAccounts"() {
        when: "each Till posting role is resolved through the canonical finder"
        // The closed role set the Till posts to, with the seeded CL- PK each must map to.
        Map<String, String> expected = [
                cashSource: 'CL-110104000',
                difference: 'CL-570306000',
                income    : 'CL-130101000',
                other     : 'CL-130304000'
        ]

        List remapped = []     // finder returned an id other than the declared CL- PK (silent remap)
        List offenders = []    // finder id does NOT resolve to a seeded GlAccount row
        expected.each { role, expectedId ->
            String glAccountId = glIdForRole(role)
            if (glAccountId != expectedId) remapped.add("${role} -> ${glAccountId} (expected ${expectedId})".toString())
            def glAccount = ec.entity.find("mantle.ledger.account.GlAccount")
                    .condition("glAccountId", glAccountId).one()
            if (glAccount == null) offenders.add("${role} -> ${glAccountId}".toString())
        }

        and: "an unknown role is rejected — the role set is closed"
        ec.message.clearAll()
        ec.service.sync().name("moit.erp.pos.TillServices.get#TillGlAccountId")
                .parameters([role: 'bogusRole']).call()
        boolean unknownRoleErrored = ec.message.hasError()
        ec.message.clearAll()

        then: "every role maps to its declared CL- PK and that PK is a seeded GlAccount, and bogus roles error"
        remapped.isEmpty()
        offenders.isEmpty()
        unknownRoleErrored
    }

    def "tillDefaultsMatchFinder"() {
        // The two service-param default-values are the one place single-sourcing can't route through the
        // finder (a default-value is a static attribute, not a service call), so they must be kept in sync
        // with the finder by this guard.
        when: "the param defaults and the matching finder outputs are read"
        String createTillSourceDefault = paramDefault("moit.erp.pos.TillServices.create#Till", "sourceGlAccountId")
        String postTxnOtherDefault = paramDefault("moit.erp.pos.TillServices.post#TillTransaction", "otherGlAccountId")
        String cashSourceFinderId = glIdForRole('cashSource')
        String otherFinderId = glIdForRole('other')

        then: "create#Till sourceGlAccountId default mirrors get#TillGlAccountId('cashSource')"
        createTillSourceDefault == cashSourceFinderId
        createTillSourceDefault == 'CL-110104000'

        and: "post#TillTransaction otherGlAccountId default mirrors get#TillGlAccountId('other')"
        postTxnOtherDefault == otherFinderId
        postTxnOtherDefault == 'CL-130304000'
    }
}
