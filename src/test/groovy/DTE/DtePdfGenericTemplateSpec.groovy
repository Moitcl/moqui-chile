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
 * Regression tests for received-DTE PDF generation.
 *
 * Background:
 * - download#Document is called for both issued and received DTEs.
 * - For received DTEs the external issuer has no PartyDteParams row, so
 *   templatePartyId is null when generate#Pdf is invoked.
 * - PDF must still render, using neutral generic XSL templates whose paths
 *   come from get#GenericPdfTemplateLocations.
 *
 * These tests guard against two regressions seen in production:
 *   1. load#DteConfig rejecting null partyId at input validation
 *      ("El campo no puede estar vacío" on field partyId).
 *   2. NPE on transformParameters inside generate#Pdf because the helper
 *      service returned only the two template paths and not a Map.
 */
class DtePdfGenericTemplateSpec extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DtePdfGenericTemplateSpec.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.artifactExecution.enableAuthz()
        if (ec != null) ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
    }

    def "get#GenericPdfTemplateLocations returns both template paths and an initialized transformParameters map"() {
        when:
        def result = ec.service.sync()
            .name("mchile.sii.dte.DteInternalServices.get#GenericPdfTemplateLocations")
            .disableAuthz()
            .call()

        then:
        !ec.message.hasError()
        result?.pdfTemplatePaginaLocation == "component://MoquiChile/resource/dte/templates/plantilla_pagina.xsl"
        result?.pdfTemplateContinuoLocation == "component://MoquiChile/resource/dte/templates/plantilla_continuo.xsl"

        and: "transformParameters must be a non-null Map — generate#Pdf writes keys onto it"
        result.transformParameters instanceof Map
    }

    def "generate#Pdf with null templatePartyId renders a PDF using generic templates"() {
        // Direct regression test for received-DTE PDF download. Replicates the
        // call shape produced by download#Document for received DTEs after the
        // fix that drops the "N/A" sentinel and leaves templatePartyId null.
        given:
        def xmlLocation = "component://MoquiChile/resource/dte/warmup/warmup-dte-33.xml"

        when:
        def result = ec.service.sync()
            .name("mchile.sii.dte.DteContentServices.generate#Pdf")
            .parameters([xmlLocation: xmlLocation, templatePartyId: null, formatoPdf: "carta"])
            .disableAuthz()
            .call()

        then:
        !ec.message.hasError()
        result?.pdfBytes != null
        (result.pdfBytes as byte[]).length > 0
    }

    def "generate#Pdf with null templatePartyId also works for continuous formats"() {
        // The continuous (rollo) format path uses pdfTemplateContinuoLocation,
        // a different field from the carta format. Ensures both branches of
        // the format selector resolve a template when templatePartyId is null.
        given:
        def xmlLocation = "component://MoquiChile/resource/dte/warmup/warmup-dte-33.xml"

        when:
        def result = ec.service.sync()
            .name("mchile.sii.dte.DteContentServices.generate#Pdf")
            .parameters([xmlLocation: xmlLocation, templatePartyId: null, formatoPdf: "rollo80mm"])
            .disableAuthz()
            .call()

        then:
        !ec.message.hasError()
        result?.pdfBytes != null
        (result.pdfBytes as byte[]).length > 0
    }
}
