/*
 * This software is in the public domain under CC0 1.0 Universal plus a
 * Grant of Patent License.
 *
 * To the extent possible under law, the author(s) have dedicated all
 * copyright and related and neighboring rights to this software to the
 * public domain worldwide. This software is distributed without any
 * warranty.
 *
 * You should have received a copy of the CC0 Public Domain Dedication
 * along with this software (see the LICENSE.md file). If not, see
 * <http://creativecommons.org/publicdomain/zero/1.0/>.
 */
package mchile.sii.dte

import org.moqui.context.ExecutionContextFactory
import org.moqui.context.ToolFactory
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * ToolFactory that triggers DTE generation warm-up at application startup.
 *
 * When MoitDteWarmUpEnabled PartySettingType is set to "true" for any party,
 * this factory will execute the warmUp#DteGeneration service to pre-load:
 * - Phase 1-2: PDF generation pipeline (Apache FOP, XSL-FO templates, Okapibarcode PDF417)
 * - Phase 3: XML digital signature pipeline (XMLSignatureFactory, RSA-SHA1, PKCS12 keystore)
 * - Phase 4: XSD schema compilation and signature verification (DTE_v10.xsd, XPathFactory)
 * - Phase 5: Groovy script pre-compilation (generaBoleta, generaFactura, loadDteFromDom, etc.)
 * - Phase 6: XML actions pre-compilation for inline services in the DTE issuance chain
 * - Phase 7: REST API resource pre-loading (avoids lazy scan of component directories)
 * - Phase 8: Entity SQL cache and DB connection pool warming
 *
 * This reduces first-DTE generation latency by pre-warming JIT compilation paths,
 * eliminating Groovy runtime compilation, and warming caches on first request.
 */
class DteWarmUpToolFactory implements ToolFactory<Object> {
    protected final static Logger logger = LoggerFactory.getLogger(DteWarmUpToolFactory.class)
    final static String TOOL_NAME = "DteWarmUp"

    @Override
    String getName() { return TOOL_NAME }

    @Override
    void init(ExecutionContextFactory ecf) {
        // Check if warm-up is enabled for any party
        def enabledCount = ecf.entity.find("mantle.party.PartySettingType")
            .condition("partySettingTypeId", "MoitDteWarmUpEnabled")
            .condition("defaultValue", "true")
            .disableAuthz().count()

        if (enabledCount > 0) {
            logger.info("DTE warm-up enabled for {} site(s), initializing PDF generation pipeline...", enabledCount)
            try {
                ecf.service.sync()
                    .name("mchile.sii.dte.DteWarmUpServices.warmUp#DteGeneration")
                    .disableAuthz().call()
                logger.info("DTE warm-up completed successfully")
            } catch (Exception e) {
                logger.warn("DTE warm-up failed (non-fatal): {}", e.message)
                if (logger.isDebugEnabled()) {
                    logger.debug("DTE warm-up exception details:", e)
                }
            }
        } else {
            logger.debug("DTE warm-up not enabled for any site (set MoitDteWarmUpEnabled=true in PartySettingValue to enable)")
        }
    }

    @Override
    void preFacadeInit(ExecutionContextFactory ecf) { }

    @Override
    Object getInstance(Object... parameters) { return null }

    @Override
    void destroy() { }
}
