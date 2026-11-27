package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Behaviour test for mchile.sii.dte.DteCommServices.verifica#EnvioEnSii's issuer-party resolution.

   Background: ticket soporte 108141 / dev ticket 108152. verifica#EnvioEnSii used to resolve the
   envío's issuer Party by matching envio.rutEmisor against mantle.party.PartyIdentification and
   taking idList.first, ignoring the envío's OWN issuerPartyId field. In production this resolved
   USACH's RUT to a duplicate Party (173283) owned by a DIFFERENT, unrelated tenant (El Bosque) -- a
   known consequence of the get#PartyIdByRut owner-scope-is-ancestors-only gap -- while the correctly
   configured Party for the same RUT sat unused (envío 512519, attemptCount climbing past 2,400 without
   ever resolving).

   DteEnvio.issuerPartyId is set authoritatively at creation time by every outbound envío generator
   (generaEnvioDte/generaEnvioBoleta/generaRCOF, which all reject mixing issuers within one envío), the
   exact same way verifica#EnvioBoletaEnSii already reads it with zero RUT matching. The fix replaces
   the RUT-matching/disambiguation detour (and the now-dead resolve#IssuerPartyIdForRut service it
   called) with a direct read of envio.issuerPartyId -- so a RUT shared with an unrelated tenant's
   duplicate Party can no longer substitute a different party's configuration.

   Fixture (prefixed TEST_VEI_ so it cannot collide with seed or other suites): two independent,
   unrelated Party records sharing the same RUT -- REAL (has PartyDteParams, owned by itself) and DUP
   (does not, owned by a SEPARATE, unrelated tenant DUP_OWNER) -- mirroring the production USACH/El
   Bosque shape (distinct, unrelated ownerPartyId values, no org-rollup between them -- see
   PartyIdByRutHierarchyResolutionTests / check#Rut's owner-scoped duplicate guard for why this exact
   shape is what lets the duplicate RUT exist at all).

   Run: gradle cleanAll load runtime/component/MoquiChile:test */

class VerificaEnvioEnSiiIssuerPartyIdTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(VerificaEnvioEnSiiIssuerPartyIdTests.class)
    @Shared ExecutionContext ec

    @Shared final static String REAL      = 'TEST_VEI_REAL'      // owns full PartyDteParams
    @Shared final static String DUP       = 'TEST_VEI_DUP'       // duplicate, no PartyDteParams, shares REAL's RUT
    @Shared final static String DUP_OWNER = 'TEST_VEI_DUP_OWNER' // DUP's owner -- a tenant unrelated to REAL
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

    @Shared final static String RUT_BODY = '64000000'
    @Shared String sharedRut // "64000000-<dv>", shared by REAL and DUP

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        sharedRut = "${RUT_BODY}-${rutDv(RUT_BODY)}".toString()

        boolean authzDisabled = ec.artifactExecution.disableAuthz()
        boolean beganTx = ec.transaction.begin(null)
        try {
            ec.entity.makeValue("mantle.party.Party")
                    .setAll([partyId: DUP_OWNER, partyTypeEnumId: 'PtyOrganization', ownerPartyId: DUP_OWNER]).create()
            ec.entity.makeValue("mantle.party.Organization")
                    .setAll([partyId: DUP_OWNER, organizationName: "Test VEI Org ${DUP_OWNER}".toString()]).create()

            // REAL: self-owned tenant root (mirrors USACH's own tenant), holds DTE config.
            ec.entity.makeValue("mantle.party.Party")
                    .setAll([partyId: REAL, partyTypeEnumId: 'PtyOrganization', ownerPartyId: REAL]).create()
            ec.entity.makeValue("mantle.party.Organization")
                    .setAll([partyId: REAL, organizationName: "Test VEI Org ${REAL}".toString()]).create()
            ec.entity.makeValue("mantle.party.PartyIdentification")
                    .setAll([partyId: REAL, partyIdTypeEnumId: 'PtidNationalTaxId', idValue: sharedRut]).create()
            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: REAL, certData: 'TEST_CERT_DATA', passCert: 'TEST_PASS']).create()

            // DUP: owned by a SEPARATE, unrelated tenant, shares REAL's RUT, has NO DTE config --
            // mirrors Party 173283 (ownerPartyId=ELBOSQUE) coexisting with USACH's real Party in prod.
            ec.entity.makeValue("mantle.party.Party")
                    .setAll([partyId: DUP, partyTypeEnumId: 'PtyOrganization', ownerPartyId: DUP_OWNER]).create()
            ec.entity.makeValue("mantle.party.Organization")
                    .setAll([partyId: DUP, organizationName: "Test VEI Org ${DUP}".toString()]).create()
            ec.entity.makeValue("mantle.party.PartyIdentification")
                    .setAll([partyId: DUP, partyIdTypeEnumId: 'PtidNationalTaxId', idValue: sharedRut]).create()
        } catch (Throwable t) {
            logger.error("Error building VerificaEnvioEnSiiIssuerPartyIdTests fixture", t)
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
            logger.error("Error cleaning up VerificaEnvioEnSiiIssuerPartyIdTests fixture", t)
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

    private String makeEnvio(String issuerPartyId, String trackId) {
        String envioId
        boolean beganTx = ec.transaction.begin(null)
        try {
            Map created = ec.service.sync().name("create#mchile.dte.DteEnvio").parameters([
                    envioTypeEnumId: 'Ftde-EnvioDte', statusId: 'Ftde-Sent',
                    issuerPartyId: issuerPartyId, rutEmisor: sharedRut, rutReceptor: '60803000-K',
                    trackId: trackId]).call()
            envioId = created.envioId
        } finally {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.commit(beganTx)
        }
        envioId
    }

    private void deleteEnvio(String envioId) {
        tryDelete { ec.entity.find("mchile.dte.DteEnvio").condition("envioId", envioId).deleteAll() }
    }

    def "usesTheEnvioOwnIssuerPartyIdNotARutMatchAcrossTenants"() {
        given: "an envío whose stored issuerPartyId is the UNCONFIGURED duplicate (DUP), even though the"
        "same RUT also matches a configured, unrelated Party (REAL) -- exactly the 173283/ELBOSQUE shape"
        String envioId = makeEnvio(DUP, 'TEST-TRACK-1')

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteCommServices.verifica#EnvioEnSii")
                .parameters([envioId: envioId]).call()

        then: "it fails on DUP's own missing config -- it must NOT silently fall back to REAL's config via a RUT match"
        ec.message.hasError() || result?.hasError
        ec.message.getErrorsString()?.contains(DUP) || result?.errorCode

        cleanup:
        deleteEnvio(envioId)
    }

    def "failsClearlyWhenIssuerPartyIdIsMissing"() {
        given: "an envío with a trackId but no issuerPartyId at all (should never happen for an outbound envío, but must fail loudly rather than guess)"
        String envioId = makeEnvio(null, 'TEST-TRACK-2')

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteCommServices.verifica#EnvioEnSii")
                .parameters([envioId: envioId]).call()

        then:
        ec.message.hasError()
        ec.message.getErrorsString().contains('issuerPartyId')

        cleanup:
        deleteEnvio(envioId)
    }
}
