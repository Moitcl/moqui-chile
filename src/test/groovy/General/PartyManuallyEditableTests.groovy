package General

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Ticket 103510: mchile.PartyServices.assert#PartyManuallyEditable guards the shared-reference-party
   contract. A party carrying PartyRole roleTypeId="CHLReferenceEntity" is a reusable _NA_-owned reference
   subject (banco, mutual, aseguradora, etc.) shared across tenants, so it must never be edited manually
   from the UI. The guard:
     - returns immediately (no error) when ec.web == null  -> the DTE-import/system path is exempt so
       documents keep updating razón social, giro and dirección as they arrive;
     - otherwise, when the party carries CHLReferenceEntity, returns error="true".

   The interactive block path (ec.web != null) requires a real web request, which the Spock harness runs
   without (ec.web is null in a direct service call). We therefore assert the import/system-exemption path
   here (a reference party is NOT blocked when there is no web request) plus the reference-role detection
   the guard keys on. The interactive block itself is covered by QA / e2e, not this unit test — and the
   guard is deliberately NOT weakened to make the block path reachable from Spock. */

class PartyManuallyEditableTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(PartyManuallyEditableTests.class)
    @Shared ExecutionContext ec

    static final String plainPartyId = 'TEST103510_PLAIN'
    static final String refPartyId = 'TEST103510_REF'
    static final String serviceName = 'mchile.PartyServices.assert#PartyManuallyEditable'

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        boolean loginSuccess = ec.user.loginUser("john.doe", "moqui")
        if (!loginSuccess) throw new RuntimeException("Failed to login john.doe - ensure test data is loaded (run: ./gradlew cleanDb load)")
    }

    def cleanupSpec() {
        ec.user.logoutUser()
        // no ec.destroy(): MoquiChileSuite owns the ECF lifecycle
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
        if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("test cleanup", null)
        ec.message.clearAll()
    }

    // ---------- fixture helpers (rolled back per test) ----------

    private void createPlainOrg(String partyId, String name) {
        ec.service.sync().name("mantle.party.PartyServices.create#Organization")
                .parameters([partyId: partyId, organizationName: name, ownerPartyId: '_NA_']).call()
    }

    private void createReferenceOrg(String partyId, String name) {
        createPlainOrg(partyId, name)
        ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: partyId, roleTypeId: 'CHLReferenceEntity']).call()
    }

    private boolean hasReferenceRole(String partyId) {
        return ec.entity.find("mantle.party.PartyRole")
                .condition("partyId", partyId).condition("roleTypeId", "CHLReferenceEntity")
                .disableAuthz().count() > 0
    }

    // ---------- feature methods ----------

    def "001 - a party without CHLReferenceEntity is editable (no error)"() {
        given: "a plain organization with no reference role"
        createPlainOrg(plainPartyId, 'Organización Editable 103510')
        assert !hasReferenceRole(plainPartyId)
        ec.message.clearAll()

        when: "asserting it is manually editable"
        ec.service.sync().name(serviceName).parameters([partyId: plainPartyId]).call()

        then: "no error is raised"
        !ec.message.hasError()
    }

    def "002 - a CHLReferenceEntity party is NOT blocked on the no-web-request path (import/system exemption)"() {
        given: "a reference-entity party (carries CHLReferenceEntity) and no web request (Spock default: ec.web == null)"
        createReferenceOrg(refPartyId, 'Banco de Referencia 103510')
        assert ec.web == null : "precondition: Spock direct call must have no web request"
        assert hasReferenceRole(refPartyId) : "fixture must carry the CHLReferenceEntity role the guard keys on"
        ec.message.clearAll()

        when: "asserting editability with no web request (the import/system path)"
        ec.service.sync().name(serviceName).parameters([partyId: refPartyId]).call()

        then: "the exemption fires: no error even though the party is a shared reference subject"
        !ec.message.hasError()
    }
}
