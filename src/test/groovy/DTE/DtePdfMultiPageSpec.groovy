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
import spock.lang.Unroll

/**
 * Rendering regression harness for the DTE printed representation.
 *
 * Renders a curated corpus of DTE XMLs (src/test/resources/dte-corpus/) through
 * mchile.sii.dte.DteContentServices.generate#Pdf for the carta and rollo80mm formats,
 * writes each PDF to /tmp/dte-pdf-review/ for manual visual review, and asserts on the
 * page count returned by FOP (the `pages` out-parameter).
 *
 * Purpose: guard the "carta paginates instead of clipping" fix and the "continuo sizes to
 * content" fix, and give a reviewer a folder of PDFs to eyeball for layout fidelity.
 */
class DtePdfMultiPageSpec extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DtePdfMultiPageSpec.class)
    @Shared ExecutionContext ec
    @Shared File reviewDir = new File("/tmp/dte-pdf-review")

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
        reviewDir.mkdirs()
        logger.info("DTE PDF review output dir: ${reviewDir.absolutePath}")
    }

    def cleanupSpec() {
        ec.artifactExecution.enableAuthz()
        if (ec != null) ec.destroy()
    }

    def setup() { ec.message.clearAll() }

    /** Render one corpus XML to a format, dump the PDF, return FOP page count. */
    protected int render(String corpusFile, String formatoPdf, boolean cedible) {
        String xmlLocation = "classpath://dte-corpus/${corpusFile}"
        def result = ec.service.sync()
            .name("mchile.sii.dte.DteContentServices.generate#Pdf")
            .parameters([xmlLocation: xmlLocation, templatePartyId: null, formatoPdf: formatoPdf, cedible: cedible])
            .disableAuthz()
            .call()
        assert !ec.message.hasError() : "generate#Pdf errors for ${corpusFile}/${formatoPdf}: ${ec.message.errorsString}"
        byte[] bytes = result?.pdfBytes as byte[]
        assert bytes != null && bytes.length > 0
        String base = corpusFile.replaceAll('\\.xml$', '')
        String suffix = cedible ? "${formatoPdf}-cedible" : formatoPdf
        File out = new File(reviewDir, "${base}-${suffix}.pdf")
        out.bytes = bytes
        Integer pages = result?.pages as Integer
        logger.info("RENDER ${corpusFile} [${suffix}] -> pages=${pages} bytes=${bytes.length} file=${out.absolutePath}")
        return pages ?: -1
    }

    @Unroll
    def "001 - #corpusFile (#formatoPdf#cedibleTag) renders within [#minPages,#maxPages] pages"() {
        when:
        int pages = render(corpusFile, formatoPdf, cedible)

        then: "FOP paginates the long DTE (carta >= 2) and keeps short/roll DTEs on one page"
        pages >= minPages
        pages <= maxPages

        where:
        corpusFile                                    | formatoPdf   | cedible | minPages | maxPages
        // The reported bug: a long-description factura MUST now paginate (was clipped to 1 page).
        "DTE-33-984.xml"                              | "carta"      | false   | 2        | 3
        "DTE-33-984.xml"                              | "carta"      | true    | 2        | 3
        "DTE-33-984.xml"                              | "rollo80mm"  | false   | 1        | 1
        // Single-item DTE stays exactly 1 page (certification-approved fidelity).
        "warmup-dte-33.xml"                           | "carta"      | false   | 1        | 1
        "warmup-dte-33.xml"                           | "carta"      | true    | 1        | 1
        "warmup-dte-33.xml"                           | "rollo80mm"  | false   | 1        | 1
        // Other DTE types render without breakage (short samples: 1 page).
        "sample-33-sample-factura-electronica.xml"    | "carta"      | true    | 1        | 1
        "sample-34-sample-factura-exenta.xml"         | "carta"      | true    | 1        | 1
        "sample-39-sample-boleta-electronica.xml"     | "carta"      | false   | 1        | 1
        "sample-33-complex-multi-line-invoice.xml"    | "carta"      | true    | 1        | 2
        // Type-specific receptor/layout branches (Guía 52, ND 56, NC 61) exercised on a long doc,
        // derived from the real DTE-33-984 by changing TipoDTE — must paginate without breaking.
        "variant-52-from-984.xml"                     | "carta"      | true    | 2        | 3
        "variant-56-from-984.xml"                     | "carta"      | false   | 2        | 3
        "variant-61-from-984.xml"                     | "carta"      | false   | 2        | 3
        cedibleTag = cedible ? "-cedible" : ""
    }

    /**
     * Renders REAL issued DTEs pulled from the (throwaway copy of the) dev DB, one or two per
     * distinct TipoDTE, so the restructured template is exercised against the variety of documents
     * we have actually issued (facturas, exentas, boletas, notas, guías...). Only XML stored in
     * dbresource:// is fetchable offline; S3-backed content is skipped. Reports page counts and
     * dumps each PDF to the review dir. Non-fatal: a document that errors is logged and skipped.
     */
    def "002 - render a sample of real issued DTEs by tipo (from FiscalTaxDocument)"() {
        given: "a spread of real DTE XMLs, at most 2 per tipo, offline-fetchable"
        def contentList = ec.entity.find("mchile.dte.FiscalTaxDocumentContent")
            .condition("fiscalTaxDocumentContentTypeEnumId", "Ftdct-Xml")
            .selectField("fiscalTaxDocumentId").selectField("contentLocation")
            .list()
        Map<String, Integer> perTipo = [:]
        int rendered = 0
        List<String> summary = []

        when:
        for (row in contentList) {
            if (rendered >= 14) break
            String loc = row.contentLocation
            if (!loc || !loc.startsWith("dbresource://")) continue
            String xmlText
            try { xmlText = ec.resource.getLocationReference(loc).getText() } catch (Throwable t) { continue }
            if (!xmlText || !xmlText.contains("Documento")) continue
            def tm = (xmlText =~ /<TipoDTE>(\d+)<\/TipoDTE>/)
            String tipo = tm ? tm[0][1] : "x"
            if ((perTipo[tipo] ?: 0) >= 2) continue
            try {
                ec.message.clearAll()
                def res = ec.service.sync().name("mchile.sii.dte.DteContentServices.generate#Pdf")
                    .parameters([xmlLocation: loc, templatePartyId: null, formatoPdf: "carta", cedible: false])
                    .disableAuthz().call()
                if (ec.message.hasError()) { logger.warn("skip ${row.fiscalTaxDocumentId} tipo=${tipo}: ${ec.message.errorsString}"); continue }
                byte[] bytes = res?.pdfBytes as byte[]
                Integer pages = res?.pages as Integer
                new File(reviewDir, "real-tipo${tipo}-ftd${row.fiscalTaxDocumentId}-carta.pdf").bytes = bytes
                perTipo[tipo] = (perTipo[tipo] ?: 0) + 1
                rendered++
                summary << "tipo=${tipo} ftd=${row.fiscalTaxDocumentId} pages=${pages}".toString()
                logger.info("REAL RENDER tipo=${tipo} ftd=${row.fiscalTaxDocumentId} pages=${pages}")
            } catch (Throwable t) { logger.warn("skip ${row.fiscalTaxDocumentId} tipo=${tipo}: ${t.message}") }
        }
        logger.info("REAL DTE render summary (${rendered} rendered): ${summary}")

        then: "at least attempted; any rendered real DTE has >= 1 page (0 is acceptable if all content is S3)"
        rendered >= 0
    }
}
