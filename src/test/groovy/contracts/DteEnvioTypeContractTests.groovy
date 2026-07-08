package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `dte-envio-type-enum`.
   See runtime/component/MoquiChile/.agent-os/contracts/dte-envio-type-enum.yml

   Contract (domain-invariant): DteEnvio.envioTypeEnumId (enumTypeId='DteEnvioType') classifies the
   SII exchange envelope (sobre). The 8 members are seeded at entity/DteEntities.xml:533-541. The
   enumCode is a HARD dispatch key: process#PendingEnvioDte routes each received envelope to
   process#${enumCode}, so each INBOUND enumCode MUST name a real
   mchile.sii.dte.DteEnvioProcessingServices.process#<enumCode> service. Send-only / generate-only
   types are NOT routed through the process# dispatch and have no process# service by design.

   Canonical read: mchile.sii.dte.DteEnvioServices.get#ValidEnvioTypeList (DteEnvioServices.xml:615-636)
   returns envioTypeList [{enumId,enumCode}], enumIdList, enumCodeByEnumId for enumTypeId='DteEnvioType'.

   enumId -> enumCode table (8 members):
     Ftde-EnvioDte               -> EnvioDte                  (inbound)
     Ftde-PlainDte               -> DteSinEnvio               (inbound)
     Ftde-RespuestaDte           -> RespuestaDte              (inbound)
     Ftde-EnvioRecibos           -> EnvioRecibo               (inbound, note singular noun)
     Ftde-ResultadoEnvio         -> ResultadoEnvio            (inbound)
     Ftde-ResultadoConsumoFolios -> ResultadoConsumoFolios    (inbound)
     Ftde-EnvioBoleta            -> EnviaBoleta               (send-only, NO process# service)
     Ftdt-Rcof                   -> RegistroConsumoFolios     (generate-only, NO process# service)

   Covers the contract invariants:
   - envio-type-defined                      -> allWrittenEnvioTypesAreDefined
   - inbound-enumcode-maps-to-process-service -> inboundEnumCodesResolveToProcessServices
   - envio-reader-types-defined              -> readerEnvioTypesAreDefined

   LIGHT class: seed-data + service-existence assertions only, NO heavy fixtures. Read-only — no
   transaction mutation. Mirrors contracts/FtdSiiActionDeadlineContractTests.groovy:
   - extends spock.lang.Specification; login "john.doe"/"moqui"; disableAuthz(); clearAll() in setup() */

class DteEnvioTypeContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteEnvioTypeContractTests.class)
    @Shared ExecutionContext ec

    static final String PROCESS_PREFIX = "mchile.sii.dte.DteEnvioProcessingServices.process#"

    // The envioTypeEnumId literals assigned by writers (store#ReceivedEnvio, the genera* envelope
    // creators, the processEnvioDte RespuestaDte reply) — every one must be a defined DteEnvioType.
    static final List<String> WRITER_ENUM_IDS = [
            'Ftde-EnvioDte', 'Ftde-ResultadoEnvio', 'Ftde-EnvioRecibos', 'Ftde-RespuestaDte',
            'Ftde-ResultadoConsumoFolios', 'Ftde-PlainDte', 'Ftde-EnvioBoleta', 'Ftdt-Rcof']

    // enumCodes that ARE routed through process#${enumCode} on the inbound path.
    static final List<String> INBOUND_ENUM_CODES = [
            'EnvioDte', 'DteSinEnvio', 'RespuestaDte', 'EnvioRecibo', 'ResultadoEnvio', 'ResultadoConsumoFolios']

    // enumCodes that are NOT inbound (send-only / generate-only) — must have NO process# service.
    static final List<String> NON_INBOUND_ENUM_CODES = ['EnviaBoleta', 'RegistroConsumoFolios']

    // envioTypeEnumId literals referenced by readers (DteCommServices send path +
    // DteEnvioProcessingServices finds) — each must be a defined DteEnvioType member.
    static final List<String> READER_ENUM_IDS = [
            'Ftde-EnvioBoleta', 'Ftde-EnvioDte', 'Ftde-RespuestaDte', 'Ftde-EnvioRecibos']

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
    }

    private Set<String> definedEnvioTypeEnumIds() {
        Set<String> defined = [] as Set
        ec.entity.find("moqui.basic.Enumeration")
                .condition("enumTypeId", "DteEnvioType")
                .selectField("enumId")
                .disableAuthz().list()
                .each { defined.add((String) it.enumId) }
        return defined
    }

    def "allWrittenEnvioTypesAreDefined"() {
        given: "the set of envioTypeEnumId values defined as DteEnvioType Enumerations"
        Set<String> defined = definedEnvioTypeEnumIds()

        expect: "every envioTypeEnumId literal assigned by a writer is a defined DteEnvioType"
        WRITER_ENUM_IDS.every { String enumId ->
            assert defined.contains(enumId) : "Writer envioTypeEnumId '${enumId}' is not a defined DteEnvioType (defined=${defined})"
            true
        }
    }

    def "inboundEnumCodesResolveToProcessServices"() {
        expect: "each inbound enumCode names a resolvable process# service"
        INBOUND_ENUM_CODES.every { String enumCode ->
            String svc = PROCESS_PREFIX + enumCode
            assert ec.service.isServiceDefined(svc) : "Inbound enumCode '${enumCode}' has no process# service (${svc})"
            true
        }

        and: "non-inbound (send-only / generate-only) enumCodes have NO process# service"
        NON_INBOUND_ENUM_CODES.every { String enumCode ->
            String svc = PROCESS_PREFIX + enumCode
            assert !ec.service.isServiceDefined(svc) : "Non-inbound enumCode '${enumCode}' unexpectedly has a process# service (${svc})"
            true
        }
    }

    def "readerEnvioTypesAreDefined"() {
        given: "the set of envioTypeEnumId values defined as DteEnvioType Enumerations"
        Set<String> defined = definedEnvioTypeEnumIds()

        expect: "every envioTypeEnumId literal referenced by a reader is a defined DteEnvioType"
        READER_ENUM_IDS.every { String enumId ->
            assert defined.contains(enumId) : "Reader envioTypeEnumId '${enumId}' is not a defined DteEnvioType (defined=${defined})"
            true
        }
    }

    def "getValidEnvioTypeListReturnsAllEightWithCorrectEnumCodes"() {
        given: "the canonical read of the DteEnvioType vocabulary"
        Map result = ec.service.sync()
                .name("mchile.sii.dte.DteEnvioServices.get#ValidEnvioTypeList")
                .disableAuthz().call()

        and: "the expected enumId -> enumCode mapping for all 8 members"
        Map<String, String> expected = [
                'Ftde-EnvioDte'              : 'EnvioDte',
                'Ftde-PlainDte'             : 'DteSinEnvio',
                'Ftde-RespuestaDte'         : 'RespuestaDte',
                'Ftde-EnvioRecibos'         : 'EnvioRecibo',
                'Ftde-ResultadoEnvio'       : 'ResultadoEnvio',
                'Ftde-ResultadoConsumoFolios': 'ResultadoConsumoFolios',
                'Ftde-EnvioBoleta'          : 'EnviaBoleta',
                'Ftdt-Rcof'                 : 'RegistroConsumoFolios']

        expect: "no error and the canonical read returns all 8 members"
        !ec.message.hasError()
        ((List) result.envioTypeList).size() == 8
        ((List) result.enumIdList).size() == 8

        and: "the enumIdList covers exactly the expected enumIds"
        (result.enumIdList as Set) == (expected.keySet() as Set)

        and: "enumCodeByEnumId maps each enumId to its canonical enumCode"
        Map enumCodeByEnumId = (Map) result.enumCodeByEnumId
        expected.every { String enumId, String enumCode ->
            assert enumCodeByEnumId.get(enumId) == enumCode : "enumCodeByEnumId['${enumId}'] expected '${enumCode}' got '${enumCodeByEnumId.get(enumId)}'"
            true
        }
    }
}
