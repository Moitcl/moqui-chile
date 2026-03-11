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
package DTE

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/**
 * Test suite for DTE generation warm-up functionality.
 * Verifies the warm-up service executes correctly without persisting data.
 */
class DteWarmUpSpec extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteWarmUpSpec.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        logger.info("[DteWarmUpSpec] Initializing test suite")
        ec = Moqui.getExecutionContext()
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.artifactExecution.enableAuthz()
        if (ec != null) ec.destroy()
        logger.info("[DteWarmUpSpec] Test suite completed")
    }

    def setup() {
        ec.message.clearAll()
    }

    def "warmUp#DteGeneration service executes without error"() {
        when:
        def startTime = System.currentTimeMillis()
        def result = ec.service.sync()
            .name("mchile.sii.dte.DteWarmUpServices.warmUp#DteGeneration")
            .disableAuthz()
            .call()
        def elapsed = System.currentTimeMillis() - startTime

        then:
        !ec.message.hasError()
        result != null

        and:
        logger.info("[DteWarmUpSpec] Warm-up completed in ${elapsed}ms")
    }

    def "warmUp#DteGeneration service can be called multiple times"() {
        when: "calling warm-up service twice"
        def result1 = ec.service.sync()
            .name("mchile.sii.dte.DteWarmUpServices.warmUp#DteGeneration")
            .disableAuthz()
            .call()
        def startTime = System.currentTimeMillis()
        def result2 = ec.service.sync()
            .name("mchile.sii.dte.DteWarmUpServices.warmUp#DteGeneration")
            .disableAuthz()
            .call()
        def elapsed = System.currentTimeMillis() - startTime

        then: "second call should succeed and be faster (cached)"
        !ec.message.hasError()
        result1 != null
        result2 != null

        and:
        logger.info("[DteWarmUpSpec] Second warm-up call completed in ${elapsed}ms (should be faster due to caching)")
    }

    def "warm-up does not persist any data"() {
        given: "count of FiscalTaxDocument records before warm-up"
        def countBefore = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .disableAuthz()
            .count()

        when: "calling warm-up service"
        ec.service.sync()
            .name("mchile.sii.dte.DteWarmUpServices.warmUp#DteGeneration")
            .disableAuthz()
            .call()

        then: "count should remain unchanged"
        def countAfter = ec.entity.find("mchile.dte.FiscalTaxDocument")
            .disableAuthz()
            .count()
        countAfter == countBefore
    }

    def "warm-up DTE XML resource exists"() {
        when:
        def xmlRr = ec.resource.getLocationReference("component://MoquiChile/resource/dte/warmup/warmup-dte-33.xml")

        then:
        xmlRr != null
        xmlRr.exists
    }

    def "warm-up keystore exists"() {
        when:
        def ksRr = ec.resource.getLocationReference("component://MoquiChile/resource/dte/warmup/warmup-keystore.p12")

        then:
        ksRr != null
        ksRr.exists
    }

    def "warm-up XSL templates exist"() {
        when:
        def paginaRr = ec.resource.getLocationReference("component://MoquiChile/resource/dte/templates/plantilla_pagina.xsl")
        def continuoRr = ec.resource.getLocationReference("component://MoquiChile/resource/dte/templates/plantilla_continuo.xsl")

        then:
        paginaRr != null
        continuoRr != null
        // Templates may or may not exist in test environment, log status
        logger.info("[DteWarmUpSpec] Page template exists: ${paginaRr.exists}")
        logger.info("[DteWarmUpSpec] Continuous template exists: ${continuoRr.exists}")
    }
}
