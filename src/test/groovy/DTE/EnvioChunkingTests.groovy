package DTE

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* create#PendingEnvioDteForSii splits each issuer's pending document list into chunks of at most
   maxDocumentsPerEnvio (default 500, the SII limit of documents per EnvioBOLETA) and calls
   genera#EnvioBoleta / genera#EnvioDte once per chunk.

   Deterministic failure path: the fixture boletas have NO Ftdct-Xml FiscalTaxDocumentContent, so
   generaEnvioBoleta.groovy adds "Did not find XML content ..." for every document and returns before
   signing/schema validation (no schemaError, no DteEnvio). create#PendingEnvioDteForSii therefore
   records exactly one non-schema error per chunk:
       "No se pudo generar envío Boleta con documentos: [id, id, ...]"
   and re-adds them to ec.message at the end. Each feature clears ec.message after asserting.

   Fixture (prefix TEST_ECH_): issuer org with a valid módulo-11 RUT (load#DteConfig requires one; the
   check#Rut EECA validates it) and a PartyDteParams row with a dummy (valid-base64, non-PKCS12)
   certData + passCert, so get#DteGeneratorParties includes it and load#DteConfig's keystore failure is
   a caught non-error "danger" message. 5 boletas Ftdt-39, Ftd-Issued, Ftd-NotSentAuth.

   Features call the service WITHOUT an outer test transaction: the service rolls back its own
   transaction when it ends with errors, which would otherwise poison a test-owned transaction. */

class EnvioChunkingTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(EnvioChunkingTests.class)
    @Shared ExecutionContext ec

    @Shared final static String ISSUER = 'TEST_ECH_ISSUER'
    @Shared final static String ISSUER_RUT = '76998877-7'
    @Shared final static String DUMMY_CERT_B64 = 'QUJDREVGMTIzNDU2'
    @Shared final static List<String> FTD_IDS = (1..5).collect { "TEST_ECH_FTD_${it}".toString() }
    @Shared final static String ERROR_PREFIX_REGEX = /^No se pudo generar env.o Boleta con documentos: \[(.*)\]$/

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")

        ec.artifactExecution.disableAuthz()
        deleteFixture()
        boolean beganTx = ec.transaction.begin(null)
        try {
            ec.entity.makeValue("mantle.party.Party")
                    .setAll([partyId: ISSUER, partyTypeEnumId: 'PtyOrganization', disabled: 'N']).create()
            ec.entity.makeValue("mantle.party.Organization")
                    .setAll([partyId: ISSUER, organizationName: 'Test Envio Chunking Issuer']).create()
            ec.entity.makeValue("mantle.party.PartyIdentification")
                    .setAll([partyId: ISSUER, partyIdTypeEnumId: 'PtidNationalTaxId', idValue: ISSUER_RUT]).create()
            ec.entity.makeValue("mchile.dte.PartyDteParams")
                    .setAll([partyId: ISSUER, razonSocialOrganizacion: 'Test Envio Chunking Issuer',
                             certData: DUMMY_CERT_B64, passCert: 'x']).create()

            FTD_IDS.eachWithIndex { String ftdId, int idx ->
                ec.entity.makeValue("mchile.dte.FiscalTaxDocument")
                        .setAll([fiscalTaxDocumentId: ftdId, issuerPartyId: ISSUER,
                                 issuerPartyIdTypeEnumId: 'PtidNationalTaxId', issuerPartyIdValue: ISSUER_RUT,
                                 fiscalTaxDocumentTypeEnumId: 'Ftdt-39', fiscalTaxDocumentNumber: 910001 + idx,
                                 statusId: 'Ftd-Issued', sentAuthStatusId: 'Ftd-NotSentAuth',
                                 date: ec.user.nowTimestamp])
                        .create()
            }
        } catch (Throwable t) {
            logger.error("Error building EnvioChunkingTests fixture", t)
            ec.transaction.rollback(beganTx, "fixture build failed", t)
            throw t
        } finally {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.commit(beganTx)
            ec.artifactExecution.enableAuthz()
        }
    }

    def cleanupSpec() {
        ec.artifactExecution.disableAuthz()
        try {
            deleteFixture()
        } finally {
            ec.artifactExecution.enableAuthz()
        }
        ec.destroy()
    }

    private void deleteFixture() {
        boolean beganTx = ec.transaction.begin(null)
        try {
            List<String> envioIds = ec.entity.find("mchile.dte.DteEnvio").condition("issuerPartyId", ISSUER)
                    .useCache(false).list()*.envioId
            tryDelete { ec.entity.find("mchile.dte.DteEnvioFiscalTaxDocument").condition("fiscalTaxDocumentId", "in", FTD_IDS).deleteAll() }
            if (envioIds) tryDelete { ec.entity.find("mchile.dte.DteEnvioFiscalTaxDocument").condition("envioId", "in", envioIds).deleteAll() }
            tryDelete { ec.entity.find("mchile.dte.DteEnvio").condition("issuerPartyId", ISSUER).deleteAll() }
            tryDelete { ec.entity.find("mchile.dte.FiscalTaxDocumentContent").condition("fiscalTaxDocumentId", "in", FTD_IDS).deleteAll() }
            tryDelete { ec.entity.find("mchile.dte.FiscalTaxDocument").condition("fiscalTaxDocumentId", "in", FTD_IDS).deleteAll() }
            tryDelete { ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", ISSUER).deleteAll() }
            tryDelete { ec.entity.find("mantle.party.PartyIdentification").condition("partyId", ISSUER).deleteAll() }
            tryDelete { ec.entity.find("mantle.party.Organization").condition("partyId", ISSUER).deleteAll() }
            tryDelete { ec.entity.find("mantle.party.Party").condition("partyId", ISSUER).deleteAll() }
        } catch (Throwable t) {
            logger.error("Error cleaning up EnvioChunkingTests fixture", t)
        } finally {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.commit(beganTx)
        }
    }

    private void tryDelete(Closure c) {
        try { c.call() } catch (Throwable t) { logger.warn("cleanup delete skipped: ${t.message}") }
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
        if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("EnvioChunkingTests cleanup", null)
        ec.message.clearAll()
    }

    // Id lists parsed from the per-chunk "No se pudo generar envío Boleta ..." errors.
    private List<List<String>> chunkErrorIdLists() {
        List<List<String>> idLists = []
        for (String err in ec.message.errors) {
            def m = (err =~ ERROR_PREFIX_REGEX)
            if (m.find()) idLists.add(m.group(1).split(/,\s*/).collect { it.trim() }.findAll { it })
        }
        return idLists
    }

    private long envioCountForIssuer() {
        return ec.entity.find("mchile.dte.DteEnvio").condition("issuerPartyId", ISSUER).useCache(false).count()
    }

    def "001 - boletas are split into chunks of at most maxDocumentsPerEnvio"() {
        when: "5 pending boletas are processed with maxDocumentsPerEnvio=2"
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.create#PendingEnvioDteForSii")
                .parameters([fiscalTaxDocumentIdList: FTD_IDS, processDtes: false, processBoletas: true,
                             triggerSend: false, maxDocumentsPerEnvio: 2])
                .call()
        List<List<String>> idLists = chunkErrorIdLists()
        logger.info("Chunk errors: ${ec.message.errorsString}")

        then: "genera#EnvioBoleta ran once per chunk: 3 chunk errors of sizes 2, 2, 1 covering all 5 ids"
        idLists.size() == 3
        idLists*.size().sort() == [1, 2, 2]
        idLists.flatten().size() == 5
        (idLists.flatten() as Set) == (FTD_IDS as Set)

        and: "no envío was persisted for the issuer"
        envioCountForIssuer() == 0

        and: "the per-issuer boleta count is the issuer's total, not a chunk size"
        result?.dteCountByIssuerAndType?.get(ISSUER)?.boleta == 5
    }

    def "002 - default maxDocumentsPerEnvio (500) keeps a small batch in a single envío"() {
        when: "the same 5 boletas are processed without maxDocumentsPerEnvio"
        Map result = ec.service.sync().name("mchile.sii.dte.DteEnvioServices.create#PendingEnvioDteForSii")
                .parameters([fiscalTaxDocumentIdList: FTD_IDS, processDtes: false, processBoletas: true,
                             triggerSend: false])
                .call()
        List<List<String>> idLists = chunkErrorIdLists()

        then: "one generation attempt with all 5 documents"
        idLists.size() == 1
        (idLists[0] as Set) == (FTD_IDS as Set)
        envioCountForIssuer() == 0
        result?.dteCountByIssuerAndType?.get(ISSUER)?.boleta == 5
    }
}
