package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityList
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

/* Data-contract test for `party-business-activity-giro`.
   See runtime/component/MoquiChile/.agent-os/contracts/party-business-activity-giro.yml

   Contract: a party's primary giro is held in mchile.dte.PartyGiro (PK giroId; fields partyId,
   isPrimary [text-short], description). The canonical token is now 'Primario' (primary) /
   'Secundario' (non-primary) — the legacy 'Y'/'N' writers and seeds were migrated. The canonical
   primary-giro read mchile.sii.dte.DteInternalServices.get#GiroPrimario (DteInternalServices.xml:473)
   resolves the single isPrimary='Primario' row and, when none exists, falls back deterministically
   via an explicit order-by giroId.

   The coded economic-activity association lives in mchile.dte.PartyBusinessActivities
   (PK activityId, partyId, fromDate; field thruDate; FK activityId -> mchile.dte.BusinessActivities),
   a timed association: readers MUST honor the fromDate..thruDate active window.

   Covers the contract invariants:
   - single-primary-giro-token         -> primaryGiroTokenIsCanonical
   - primary-giro-deterministic        -> primaryGiroResolvesDeterministically
   - business-activity-window-honored  -> expiredBusinessActivityIsNotActive

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors contracts/SiiReceptionEstadoCodesContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() in setupSpec() / clearAll() in setup()
   - ec.destroy() in cleanupSpec()
   Tests that CREATE rows wrap a per-feature transaction (begin in setup / rollback in cleanup). */

class PartyBusinessActivityGiroContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(PartyBusinessActivityGiroContractTests.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        // init the framework, get the ec
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE); jhp is a
        // dev-only account not present in the test DB. Authorization is disabled below.
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        // Per-feature transaction: every test in this class creates throwaway fixtures
        // (Party / PartyGiro / PartyBusinessActivities) and rolls them back in cleanup().
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.transaction.rollback("test cleanup", null)
    }

    private String createParty() {
        Map r = ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyTypeEnumId: 'PtyOrganization']).call()
        assert !ec.message.hasError(): "create#Party raised: ${ec.message.errorsString}"
        return (String) r.partyId
    }

    private Map giroPrimario(String partyId, Boolean failIfNotFound) {
        ec.message.clearAll()
        Map params = [partyId: partyId]
        if (failIfNotFound != null) params.failIfNotFound = failIfNotFound
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#GiroPrimario")
                .parameters(params).call()
        assert !ec.message.hasError(): "get#GiroPrimario('${partyId}') raised: ${ec.message.errorsString}"
        return result
    }

    def "primaryGiroTokenIsCanonical"() {
        when: "the production writer create#UnknownOrganization creates an org with a giro"
        // create#UnknownOrganization (service/mchile/GeneralServices.xml) creates an Organization +
        // PartyIdentification + PartyGiro. Required in-params: ownerPartyId, organizationName,
        // taxOrganizationName, idValue (a RUT, formatted rut-dv); optional giro. The check#Rut EECA
        // validates the mod-11 DV on the PartyIdentification, so a VALID RUT is passed. '77123456-9'
        // is a fresh valid RUT (DV computed via the calculate#DigitoVerificador algorithm) not used by
        // any other contract test. semaphoreParameter/semaphorePartyId drive the TOCTOU lock; the lock
        // is taken on the seeded '_NA_' party. Out-param: partyId. setupSpec already disabled authz.
        Map createResult = ec.service.sync().name("mchile.GeneralServices.create#UnknownOrganization")
                .parameters([ownerPartyId      : '_NA_',
                             organizationName  : 'Org Giro Canonico Test',
                             taxOrganizationName: 'Org Giro Canonico Test',
                             idValue           : '77123456-9',
                             giro              : 'Giro Canonico Test',
                             semaphorePartyId  : '_NA_',
                             semaphoreParameter: '_NA_-77123456-9']).call()
        assert !ec.message.hasError(): "create#UnknownOrganization raised: ${ec.message.errorsString}"
        String newPartyId = (String) createResult.partyId

        and: "its primary PartyGiro is read back"
        // NOTE: do NOT use EntityList.find { it.isPrimary } — Moqui's EntityListImpl.find(Closure) casts the
        // closure result to Boolean, and isPrimary is the String 'Primario' (ClassCastException). Query by econdition.
        EntityValue writtenGiro = ec.entity.find("mchile.dte.PartyGiro")
                .condition("partyId", newPartyId).condition("isPrimary", "Primario").disableAuthz().one()

        then: "the production writer used the canonical 'Primario' token"
        writtenGiro != null
        writtenGiro.isPrimary == 'Primario'

        when: "a party with a 'Primario' giro is resolved through the canonical finder"
        String p = createParty()
        Map created = ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([partyId: p, isPrimary: 'Primario', description: 'Primario test']).call()
        assert !ec.message.hasError(): "create#PartyGiro raised: ${ec.message.errorsString}"
        Map giroResult = giroPrimario(p, null)

        then: "get#GiroPrimario resolves the 'Primario' row (canonical-read uses 'Primario')"
        giroResult.giroId == created.giroId
        giroResult.description == 'Primario test'
    }

    def "primaryGiroResolvesDeterministically"() {
        when: "a party has a single 'Primario' giro"
        String p1 = createParty()
        Map prim = ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([partyId: p1, isPrimary: 'Primario', description: 'Primary giro']).call()
        assert !ec.message.hasError(): "create#PartyGiro(p1) raised: ${ec.message.errorsString}"
        Map outPrim = giroPrimario(p1, null)

        then: "get#GiroPrimario returns that primary row"
        outPrim.giroId == prim.giroId

        when: "a party has only non-primary giros (no 'Primario'); resolve twice with failIfNotFound=false"
        String p2 = createParty()
        // explicit giroIds so 'lowest' is predictable: TESTGIRO-A < TESTGIRO-B
        ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([giroId: 'TESTGIRO-A', partyId: p2, isPrimary: 'Secundario', description: 'Secondary A']).call()
        assert !ec.message.hasError(): "create#PartyGiro(TESTGIRO-A) raised: ${ec.message.errorsString}"
        ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([giroId: 'TESTGIRO-B', partyId: p2, isPrimary: 'Secundario', description: 'Secondary B']).call()
        assert !ec.message.hasError(): "create#PartyGiro(TESTGIRO-B) raised: ${ec.message.errorsString}"
        Map firstCall = giroPrimario(p2, false)
        Map secondCall = giroPrimario(p2, false)

        then: "the fallback is deterministic (same row both calls) and is the lowest giroId"
        firstCall.giroId == secondCall.giroId
        firstCall.giroId == 'TESTGIRO-A'
    }

    def "expiredBusinessActivityIsNotActive"() {
        when: "a party has a PartyBusinessActivities row whose window is entirely in the past"
        String partyId = createParty()
        // Minimal parent BusinessActivities (FK activityId -> mchile.dte.BusinessActivities; description not-null).
        Map act = ec.service.sync().name("create#mchile.dte.BusinessActivities")
                .parameters([description: 'Test activity (expired window)']).call()
        assert !ec.message.hasError(): "create#BusinessActivities raised: ${ec.message.errorsString}"
        String activityId = (String) act.activityId
        // PartyBusinessActivities fields used: activityId (PK, FK), partyId (PK), fromDate (PK), thruDate.
        ec.service.sync().name("create#mchile.dte.PartyBusinessActivities")
                .parameters([activityId: activityId, partyId: partyId,
                             fromDate  : Timestamp.valueOf('2019-01-01 00:00:00'),
                             thruDate  : Timestamp.valueOf('2020-01-01 00:00:00')]).call()
        assert !ec.message.hasError(): "create#PartyBusinessActivities raised: ${ec.message.errorsString}"

        and: "the standard Moqui active-window (date-filtered) query is run for that party"
        EntityList active = ec.entity.find("mchile.dte.PartyBusinessActivities")
                .condition("partyId", partyId)
                .conditionDate("fromDate", "thruDate", ec.user.nowTimestamp)
                .disableAuthz().list()

        then: "the expired row is NOT in the active result"
        active.isEmpty()
    }
}
