package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Behaviour test for mchile.sii.dte.DteInternalServices.resolve#IssuerPartyIdForRut.

   Background: ticket soporte 108141 / dev ticket 108152. verifica#EnvioEnSii resolved issuerPartyId by
   matching mantle.party.PartyIdentification on the envío's rutEmisor and taking idList.first, with no
   disambiguation. In production this resolved USACH's RUT to a duplicate Party owned by a DIFFERENT
   tenant (El Bosque) — a known consequence of the get#PartyIdByRut owner-scope-is-ancestors-only gap,
   where a tenant outside the real owner's org-rollup can't see the existing Party and creates a new
   "unknown organization" one instead. That duplicate had no mchile.dte.PartyDteParams row, so
   load#DteConfig failed every cycle ("Organización X no tiene datos para DTE") while the REAL,
   correctly-configured Party for the same RUT sat unused.

   resolve#IssuerPartyIdForRut now disambiguates: when more than one Party shares a RUT, it prefers the
   candidate that actually has DTE config over blindly taking the first match.

   Fixture (prefixed TEST_DRP_ so it cannot collide with seed or other suites): two independent,
   unrelated Party records sharing the same RUT — REAL (has PartyDteParams, owned by itself) and DUP
   (does not, owned by a SEPARATE, unrelated tenant DUP_OWNER) — mirroring the production USACH/El
   Bosque shape exactly: distinct, unrelated ownerPartyId values with no org-rollup between them.
   This distinct-owner shape matters mechanically, not just narratively: mchile.GeneralServices.
   check#Rut (the run-before EECA on PartyIdentification) only rejects a duplicate RUT when both
   candidates' owners fall in the SAME expand#ParentOrganizationList/expand#ChildOrganizationList
   scope (service/mchile/GeneralServices.xml:34-54) — confirmed live while building this fixture: an
   earlier attempt left both parties at the ownerPartyId default (_NA_) and check#Rut correctly
   rejected it as "Duplicated Rut ... owner _NA_, existing: ..., owner _NA_". Giving REAL and DUP
   distinct, unrelated owners is what lets the duplicate actually get created — exactly the gap that
   let Party 173283 (owner ELBOSQUE) coexist with USACH's real Party in production.

   Run: gradle cleanAll load runtime/component/MoquiChile:test */

class DteResolveIssuerPartyIdForRutDuplicateTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteResolveIssuerPartyIdForRutDuplicateTests.class)
    @Shared ExecutionContext ec

    @Shared final static String REAL      = 'TEST_DRP_REAL'      // owns full PartyDteParams -> should be preferred
    @Shared final static String DUP       = 'TEST_DRP_DUP'       // duplicate, no PartyDteParams
    @Shared final static String DUP_OWNER = 'TEST_DRP_DUP_OWNER' // DUP's owner -- a tenant unrelated to REAL
    @Shared final static List<String> ALL_ORGS = [REAL, DUP, DUP_OWNER]

    // Standard Chilean RUT módulo-11 check digit for a numeric body.
    private static String rutDv(String body) {
        int sum = 0, weight = 2
        for (int i = body.length() - 1; i >= 0; i--) {
            sum += Character.getNumericValue(body.charAt(i)) * weight
            weight = (weight == 7) ? 2 : weight + 1
        }
        int r = 11 - (sum % 11)
        return r == 11 ? '0' : (r == 10 ? 'K' : String.valueOf(r))
    }

    @Shared final static String RUT_BODY = '62000000'
    @Shared String sharedRut // "62000000-<dv>"

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        sharedRut = "${RUT_BODY}-${rutDv(RUT_BODY)}".toString()

        boolean authzDisabled = ec.artifactExecution.disableAuthz()
        boolean beganTx = ec.transaction.begin(null)
        try {
            // DUP_OWNER first (DUP's owner FK target), self-owned, no RUT of its own.
            ec.entity.makeValue("mantle.party.Party")
                    .setAll([partyId: DUP_OWNER, partyTypeEnumId: 'PtyOrganization', ownerPartyId: DUP_OWNER]).create()
            ec.entity.makeValue("mantle.party.Organization")
                    .setAll([partyId: DUP_OWNER, organizationName: "Test DRP Org ${DUP_OWNER}".toString()]).create()

            // REAL: self-owned tenant root (mirrors USACH's own tenant).
            ec.entity.makeValue("mantle.party.Party")
                    .setAll([partyId: REAL, partyTypeEnumId: 'PtyOrganization', ownerPartyId: REAL]).create()
            ec.entity.makeValue("mantle.party.Organization")
                    .setAll([partyId: REAL, organizationName: "Test DRP Org ${REAL}".toString()]).create()
            ec.entity.makeValue("mantle.party.PartyIdentification")
                    .setAll([partyId: REAL, partyIdTypeEnumId: 'PtidNationalTaxId', idValue: sharedRut]).create()

            // DUP: owned by DUP_OWNER -- a SEPARATE, unrelated tenant (no org-rollup to REAL), mirroring
            // Party 173283's ownerPartyId=ELBOSQUE vs USACH's own ownership in production. Distinct owners
            // are what let check#Rut (service/mchile/GeneralServices.xml:34-54) allow this duplicate RUT
            // through in the first place -- see the class header note.
            ec.entity.makeValue("mantle.party.Party")
                    .setAll([partyId: DUP, partyTypeEnumId: 'PtyOrganization', ownerPartyId: DUP_OWNER]).create()
            ec.entity.makeValue("mantle.party.Organization")
                    .setAll([partyId: DUP, organizationName: "Test DRP Org ${DUP}".toString()]).create()
            ec.entity.makeValue("mantle.party.PartyIdentification")
                    .setAll([partyId: DUP, partyIdTypeEnumId: 'PtidNationalTaxId', idValue: sharedRut]).create()

            // Only REAL holds DTE config; DUP mirrors the unconfigured ELBOSQUE-owned duplicate in prod.
            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: REAL, certData: 'TEST_CERT_DATA', passCert: 'TEST_PASS']).create()
        } catch (Throwable t) {
            logger.error("Error building DteResolveIssuerPartyIdForRutDuplicateTests fixture", t)
            ec.transaction.rollback(beganTx, "fixture build failed", t)
            throw t
        } finally {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.commit(beganTx)
            ec.artifactExecution.enableAuthz()
        }
    }

    def cleanupSpec() {
        boolean authzDisabled = ec.artifactExecution.disableAuthz()
        boolean beganTx = ec.transaction.begin(null)
        try {
            for (String orgId in ALL_ORGS) {
                tryDelete { ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", orgId).deleteAll() }
                tryDelete { ec.entity.find("mantle.party.PartyIdentification").condition("partyId", orgId).deleteAll() }
                tryDelete { ec.entity.find("mantle.party.Organization").condition("partyId", orgId).deleteAll() }
                tryDelete { ec.entity.find("mantle.party.Party").condition("partyId", orgId).deleteAll() }
            }
        } catch (Throwable t) {
            logger.error("Error cleaning up DteResolveIssuerPartyIdForRutDuplicateTests fixture", t)
        } finally {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.commit(beganTx)
            ec.artifactExecution.enableAuthz()
        }
        ec.destroy()
    }

    private void tryDelete(Closure c) {
        try { c.call() } catch (Throwable t) { logger.warn("cleanup delete skipped: ${t.message}") }
    }

    def setup() {
        ec.artifactExecution.disableAuthz()
        ec.message.clearAll()
    }
    def cleanup() { ec.artifactExecution.enableAuthz() }

    def "resolvesToTheConfiguredPartyNotTheFirstMatch"() {
        when: "two Party records share the same RUT and only one has DTE config"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.resolve#IssuerPartyIdForRut")
                .parameters([rutEmisor: sharedRut]).call()

        then: "the configured candidate is returned regardless of PartyIdentification row order"
        !ec.message.hasError()
        result.issuerPartyId == REAL
        result.issuerPartyId != DUP
    }

    def "singleMatchIsReturnedUnchanged"() {
        given: "a RUT with only one Party identification (the common, non-duplicate case)"
        String soleOrg = 'TEST_DRP_SOLE'
        String soleRut
        boolean beganTx = ec.transaction.begin(null)
        try {
            soleRut = "63000000-${rutDv('63000000')}".toString()
            ec.entity.makeValue("mantle.party.Party").setAll([partyId: soleOrg, partyTypeEnumId: 'PtyOrganization']).create()
            ec.entity.makeValue("mantle.party.Organization").setAll([partyId: soleOrg, organizationName: 'Test DRP Sole Org']).create()
            ec.entity.makeValue("mantle.party.PartyIdentification")
                    .setAll([partyId: soleOrg, partyIdTypeEnumId: 'PtidNationalTaxId', idValue: soleRut]).create()
        } finally {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.commit(beganTx)
        }

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.resolve#IssuerPartyIdForRut")
                .parameters([rutEmisor: soleRut]).call()

        then:
        !ec.message.hasError()
        result.issuerPartyId == soleOrg

        cleanup:
        tryDelete { ec.entity.find("mantle.party.PartyIdentification").condition("partyId", soleOrg).deleteAll() }
        tryDelete { ec.entity.find("mantle.party.Organization").condition("partyId", soleOrg).deleteAll() }
        tryDelete { ec.entity.find("mantle.party.Party").condition("partyId", soleOrg).deleteAll() }
    }
}
