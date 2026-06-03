package DTE

import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Single source of truth for synthetic CAF setup in DTE tests.
 *
 * Delegates to the service mchile.sii.dte.DteFolioTestServices.generate#TestCaf,
 * which generates a real RSA keypair, registers FiscalTaxDocument placeholders for
 * the entire folio range, and activates the CAF. Any regression in that path now
 * surfaces uniformly across the whole DTE test suite instead of hiding behind the
 * old per-test hand-rolled PKCS#1 PEM blobs.
 */
class TestCafHelper {
    private final static Logger logger = LoggerFactory.getLogger(TestCafHelper.class)

    /** Threshold for considering an existing CAF "fresh enough" to reuse (~5 months). */
    private static final long REUSE_AGE_MILLIS = 150L * 24L * 60L * 60L * 1000L

    /**
     * Ensure an active, fresh CAF exists for the given party + DTE type.
     * Reuses an existing active CAF whose fechaAutorizacion is within ~5 months;
     * otherwise calls generate#TestCaf to create a new one (the service auto-picks
     * the next folio range above any existing CAFs).
     *
     * @return cafId on success, null on failure (errors logged + cleared).
     */
    static String ensureTestCaf(ExecutionContext ec, String partyId,
                                String fiscalTaxDocumentTypeEnumId,
                                int folioAmount = 1000) {
        long threshold = System.currentTimeMillis() - REUSE_AGE_MILLIS
        EntityValue existing = ec.entity.find("mchile.dte.Caf")
                .condition("issuerPartyId", partyId)
                .condition("fiscalTaxDocumentTypeEnumId", fiscalTaxDocumentTypeEnumId)
                .condition("activo", "true")
                .orderBy("-fechaAutorizacion")
                .disableAuthz().list().find { it.fechaAutorizacion?.time > threshold }
        if (existing) {
            logger.info("Reusing active CAF ${existing.cafId} (${partyId}/${fiscalTaxDocumentTypeEnumId}, FA=${existing.fechaAutorizacion})")
            return existing.cafId
        }

        // Pick `desde` so the resulting FiscalTaxDocument IDs (format: TIPO-RUT-FOLIO)
        // don't collide across test classes that share a RUT. generate#TestCaf scopes its
        // auto-pick by partyId, but FTD IDs are scoped by RUT — so without this step the
        // second test class's load#CafInternal would skip-as-existing on the first class's
        // FTDs and the new CAF would have zero usable folios.
        //
        // Assumes the DB is in a clean+loaded state (the standard ./gradlew cleanDb load
        // workflow before tests); we don't try to compensate for stale rows from aborted
        // runs.
        Integer desde = null
        Map rutMap = ec.service.sync().name("mchile.GeneralServices.get#RutForParty")
                .parameters([partyId: partyId, failIfNotFound: false]).call()
        String rutSinFormato = rutMap?.rutSinFormato
        if (rutSinFormato) {
            int maxHasta = ec.entity.find("mchile.dte.Caf")
                    .condition("rut", rutSinFormato)
                    .condition("fiscalTaxDocumentTypeEnumId", fiscalTaxDocumentTypeEnumId)
                    .disableAuthz().list()
                    .collect { ((it.hasta ?: "0") as String).toInteger() }.max() ?: 0
            if (maxHasta > 0) desde = maxHasta + 1
        }

        Map result = ec.service.sync()
                .name("mchile.sii.dte.DteFolioTestServices.generate#TestCaf")
                .parameters([
                        partyId: partyId,
                        fiscalTaxDocumentTypeEnumId: fiscalTaxDocumentTypeEnumId,
                        folioAmount: folioAmount,
                        desde: desde,
                        activateCaf: true
                ]).call()
        if (ec.message.hasError()) {
            logger.warn("generate#TestCaf failed for ${partyId}/${fiscalTaxDocumentTypeEnumId}: ${ec.message.errorsString}")
            ec.message.clearErrors()
            return null
        }
        logger.info("Created test CAF ${result?.cafId} for ${partyId}/${fiscalTaxDocumentTypeEnumId} (${folioAmount} folios)")
        return result?.cafId as String
    }
}
