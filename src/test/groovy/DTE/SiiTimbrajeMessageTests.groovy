package DTE

import cl.moit.dte.MoquiDTEUtils
import spock.lang.Specification

/**
 * Ticket 103803 — parse the human-readable SII message from a timbraje page.
 *
 * When of_genera_folio rejects a folio request, the SII returns an HTML page whose reason lives in a
 * <font class="texto"> block. We surface that text (instead of a generic error). The fixtures below are
 * real SII responses (I. Municipalidad de Paine, Nota de Crédito).
 */
class SiiTimbrajeMessageTests extends Specification {

    static final String PASO4_REJECTION = '''<!DOCTYPE html PUBLIC "-//W3C//DTD HTML 4.01 Transitional//EN"><html>
<head><title>Solicitud de Timbraje Electr&oacute;nico de Documentos</title>
<STYLE TYPE="text/css">.texto { font-family: arial; font-size: 10pt; }</STYLE></head>
<body link="#003399">
<center><table border="0"><tr><td width="630">
<script type="text/javascript">mostrar();</script></td></tr></table></center>
<center><table border="0"><tr><td width="630">
<p align="justify">
<font class="texto">
No ha sido posible completar su solicitud. Esto debido a que <b>La cantidad de documentos a timbrar debe ser menor o igual al m&aacute;ximo autorizado.</b>.</font></p></td></tr>
</table></center>
</body></html>'''

    def "extracts the real of_genera_folio rejection message, decoded and tag-stripped"() {
        when:
        String msg = MoquiDTEUtils.extractSiiTextoMessage(PASO4_REJECTION)

        then: "the SII reason is surfaced, entities decoded and inner tags removed"
        msg != null
        msg.contains("La cantidad de documentos a timbrar debe ser menor o igual al máximo autorizado")
        !msg.contains("<b>")
        !msg.contains("&aacute;")
        !msg.contains("mostrar()")   // the <script> block is not a texto message
    }

    def "returns null when there is no texto message"() {
        expect:
        MoquiDTEUtils.extractSiiTextoMessage(html) == null

        where:
        html << [null, "", "<html><body>sin font texto</body></html>",
                 '<STYLE>.texto { color:#000 }</STYLE>']   // the CSS class is not a <font> element
    }
}
