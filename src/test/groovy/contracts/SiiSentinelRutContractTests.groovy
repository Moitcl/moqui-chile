package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

/* Data-contract test for `sii-sentinel-rut`.

   Invariant (from .agent-os/contracts/sii-sentinel-rut.yml):
   '60803000-K' ALWAYS denotes the SII and maps to party CL_SII. A DteEnvio whose rutReceptor is
   '60803000-K' is SII-bound (receiverPartyId=CL_SII); a DteEnvio whose rutEmisor is '60803000-K'
   was issued by the SII (issuerPartyId=CL_SII). The generic reserved RUTs '55555555-5' and
   '66666666-6' are members of the SII reserved-RUT set (get#RutEspeciales.rutList) and, when they
   appear as a DTE receiver, suppress unknown-receiver creation (and '66666666-6' is importable only
   on Ftdt-39/41 boletas). The sentinel RUT MUST equal the PtidNationalTaxId idValue seeded on
   party CL_SII, and comparisons against it MUST be case-insensitive on the check-digit 'K'.

   Canonical read driven here:
     mchile.sii.dte.DteEnvioServices.get#SiiSentinel
       in:  checkRut (optional)
       out: siiPartyId='CL_SII'
            sentinelRut             (from PartyIdentification CL_SII PtidNationalTaxId idValue '60803000-K')
            reservedRutList         (from get#RutEspeciales)
            isSiiRut                (checkRut.equalsIgnoreCase(sentinelRut))
            isReservedReceiverRut   (reservedRutList.contains(checkRut))

   ROUTING-DECISION-VIA-FINDER NOTE
   The contract's canonical read is this finder, so every routing invariant below is driven THROUGH
   get#SiiSentinel's predicates. The ~22 hard-coded '60803000-K'/'55555555-5'/'66666666-6' literal
   call sites in DteCommServices / DteEnvioProcessingServices / generaEnvioDte.groovy /
   generaEnvioBoleta.groovy / loadDteFromDom.groovy are an UN-ROUTED-CONSUMER drift (the consumers
   should call the finder rather than re-deriving the literal) and are intentionally NOT exercised
   here. Two deeper writers were inspected for a cheap direct assertion and rejected as heavy:

   - process#ResultadoEnvio (DteEnvioProcessingServices.xml:448) and
     process#ResultadoConsumoFolios (:549) DO encode the rutEmisor=='60803000-K' -> issuerPartyId=CL_SII
     rule, but both immediately entity-find-one a persisted mchile.dte.DteEnvio (for-update) by envioId
     AND dereference envio.documentLocation to open + XML-parse a stored resultado resource. Calling
     either requires a live DteEnvio row plus a stored SII resultado XML document (live-ish, heavy
     fixture), so siiIssuerStamped asserts the rutEmisor->CL_SII DECISION via get#SiiSentinel.isSiiRut
     instead (see that method's comment).

   - genera#EnvioDte (:371) / genera#EnvioBoleta (:387) default rutReceptor='60803000-K' and
     generaEnvioDte.groovy:24 sets receiverPartyId = rutReceptor=='60803000-K' ? 'CL_SII' : null, but
     full envio generation is heavy, so siiRutRoutesToSii asserts the rutReceptor->CL_SII DECISION via
     get#SiiSentinel.isSiiRut.

   - loadDteFromDom.groovy's reserved-RUT receiver gate (suppress unknown-receiver creation;
     '66666666-6' importable only on Ftdt-39/41) is a very heavy full-import fixture, so
     genericReceiverRutGate asserts the gate DECISION via get#SiiSentinel.isReservedReceiverRut.

   This suite is read-only: get#SiiSentinel reads seed (PartyIdentification CL_SII + get#RutEspeciales)
   and computes predicates from its input. No fixtures are crafted; the setup/cleanup transaction
   simply isolates any incidental reads.

   Mirrors contracts/NationalTaxIdentifierLookupContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared moit-test user)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class SiiSentinelRutContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(SiiSentinelRutContractTests.class)
    @Shared ExecutionContext ec

    static final String SII_PARTY = 'CL_SII'
    static final String SENTINEL_RUT = '60803000-K'
    static final String SENTINEL_RUT_LOWER = '60803000-k'
    static final String RESERVED_EXTRANJERO = '55555555-5'
    static final String RESERVED_DESCONOCIDO = '66666666-6'
    // Verified valid mod-11 RUTs, reused from NationalTaxIdentifierLookupContractTests fixtures.
    static final String NORMAL_RUT_A = '90100200-2'
    static final String NORMAL_RUT_B = '15200300-5'

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.artifactExecution.disableAuthz()
        ec.message.clearAll()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.transaction.rollback("Test isolation rollback", null)
        ec.artifactExecution.enableAuthz()
    }

    private Map sentinel(String checkRut = null) {
        def call = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.get#SiiSentinel")
        if (checkRut != null) call.parameters([checkRut: checkRut])
        return call.disableAuthz().call()
    }

    @Unroll
    def "sentinelRutMatchesSeededClSii"() {
        when: "the finder reports the sentinel RUT and SII party, alongside a direct entity read of the seeded PartyIdentification"
        Map result = sentinel()
        def seedIdent = ec.entity.find("mantle.party.PartyIdentification")
                .condition("partyId", SII_PARTY)
                .condition("partyIdTypeEnumId", "PtidNationalTaxId")
                .disableAuthz().one()

        then: "the finder's sentinelRut equals '60803000-K', equals the seeded idValue, and siiPartyId is CL_SII"
        !ec.message.hasError()
        result.sentinelRut == SENTINEL_RUT
        seedIdent != null
        seedIdent.idValue == SENTINEL_RUT
        result.sentinelRut == seedIdent.idValue
        result.siiPartyId == SII_PARTY
    }

    @Unroll
    def "siiRutRoutesToSii"() {
        // Routing predicate the genera/comm consumers SHOULD use instead of the '60803000-K' literal.
        // generaEnvioDte.groovy:24 sets receiverPartyId=CL_SII iff rutReceptor=='60803000-K'; full
        // genera#EnvioDte generation is heavy, so the SII-bound vs receiver-bound decision is asserted
        // through get#SiiSentinel.isSiiRut.
        expect: "the sentinel rutReceptor is SII-bound, while a normal rutReceptor routes to the receiver"
        sentinel(checkRut).isSiiRut == expected
        !ec.message.hasError()

        where:
        checkRut       || expected
        SENTINEL_RUT   || true
        NORMAL_RUT_A   || false
    }

    @Unroll
    def "siiIssuerStamped"() {
        // process#ResultadoEnvio (:453) / process#ResultadoConsumoFolios (:554) stamp
        // issuerPartyId=CL_SII iff envio.rutEmisor=='60803000-K' and otherwise `return error`. Both
        // require a persisted DteEnvio + a stored resultado XML document to reach that branch (heavy
        // fixture, see header note), so the issuer rule is asserted as the rutEmisor->CL_SII DECISION
        // via the finder: a sentinel rutEmisor stamps CL_SII (isSiiRut==true), a non-sentinel rutEmisor
        // does not (isSiiRut==false, which is the `return error` path in the real services).
        expect: "a sentinel rutEmisor is the SII issuer; a non-sentinel rutEmisor is not"
        sentinel(checkRut).isSiiRut == expected
        !ec.message.hasError()

        where:
        checkRut       || expected
        SENTINEL_RUT   || true
        NORMAL_RUT_B   || false
    }

    @Unroll
    def "genericReceiverRutGate"() {
        // loadDteFromDom.groovy gates inbound import: a reserved receiver RUT suppresses unknown-receiver
        // creation and (for '66666666-6') is importable only on Ftdt-39/41 boletas. Full import is a very
        // heavy fixture (see header note), so the gate is asserted as the membership DECISION via
        // get#SiiSentinel.isReservedReceiverRut. The sentinel itself is NOT a generic receiver RUT, and a
        // normal RUT is not reserved.
        expect: "reserved generic RUTs are flagged; the sentinel and a normal RUT are not"
        sentinel(checkRut).isReservedReceiverRut == expected
        !ec.message.hasError()

        where:
        checkRut             || expected
        RESERVED_EXTRANJERO  || true
        RESERVED_DESCONOCIDO || true
        SENTINEL_RUT         || false
        NORMAL_RUT_A         || false
    }

    @Unroll
    def "sentinelCaseInsensitive"() {
        // processEnvioDte.groovy:95 accepts rutReceptorCaratula in ['60803000-K','60803000-k']; the
        // finder's isSiiRut must equalsIgnoreCase the check-digit 'K'.
        expect: "the sentinel comparison accepts both check-digit casings"
        sentinel(checkRut).isSiiRut == true
        !ec.message.hasError()

        where:
        checkRut << [SENTINEL_RUT, SENTINEL_RUT_LOWER]
    }
}
