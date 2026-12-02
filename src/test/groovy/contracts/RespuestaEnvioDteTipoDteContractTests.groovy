package contracts

import spock.lang.Specification

/* Regression guard for ticket 108292: a DTE whose tipo isn't accepted by
   RespuestaEnvioDTE_v10.xsd's TipoDTE enum (e.g. 43, Liquidación-Factura) must never be emitted
   as a RecepcionDTE entry in processEnvioDte.groovy's acknowledgment XML — doing so fails
   MoquiDTEUtils.validateDocumentSii(), which leaves the whole process#EnvioDte transaction
   marked rollback-only while the script still returns processed:true, silently discarding the
   envío's DTE association (see .../memory/reference_rollback_only_stale_outparam_dte_envio_processed.md).

   This test pins processEnvioDte.groovy's RESPUESTA_ENVIO_DTE_TIPO_DTE_VALIDOS literal against
   SiiTypes_v10.xsd's DTEType enumeration (the actual constraint), so the two can't silently
   drift apart — mirrors the established pattern in contracts/DteEnvioStatusContractTests.groovy
   (literal-list-vs-defined-set), chosen over a live round-trip because this invariant is about a
   static XSD/code match, not an entity data contract. */
class RespuestaEnvioDteTipoDteContractTests extends Specification {

    /** Walk upward from the JVM's working directory until a MoquiChile checkout is found,
     *  rather than guessing gradle's per-subproject test workingDir convention. */
    private static File findMoquiChileRoot() {
        File dir = new File(".").absoluteFile
        while (dir != null) {
            File candidate = new File(dir, "runtime/component/MoquiChile/resource/dte/schemas/SiiTypes_v10.xsd")
            if (candidate.exists()) return new File(dir, "runtime/component/MoquiChile")
            candidate = new File(dir, "resource/dte/schemas/SiiTypes_v10.xsd")
            if (candidate.exists()) return dir
            dir = dir.parentFile
        }
        throw new IllegalStateException("Could not locate MoquiChile checkout from working dir " + new File(".").absolutePath)
    }

    def "RESPUESTA_ENVIO_DTE_TIPO_DTE_VALIDOS matches SiiTypes_v10.xsd's DTEType enumeration exactly"() {
        given: "the DTEType enumeration as defined in the bundled SII schema"
        File moquiChileRoot = findMoquiChileRoot()
        File xsdFile = new File(moquiChileRoot, "resource/dte/schemas/SiiTypes_v10.xsd")
        String xsdText = xsdFile.getText("ISO-8859-1")
        int startIdx = xsdText.indexOf('name="DTEType"')
        int endIdx = xsdText.indexOf("</xs:simpleType>", startIdx)
        String dteTypeBlock = xsdText.substring(startIdx, endIdx)
        Set<String> xsdValues = (dteTypeBlock =~ /value="(\d+)"/).collect { it[1] } as Set

        and: "the literal list in processEnvioDte.groovy"
        File groovyFile = new File(moquiChileRoot, "service/mchile/sii/dte/groovy/processEnvioDte.groovy")
        String groovyText = groovyFile.text
        int listIdx = groovyText.indexOf("RESPUESTA_ENVIO_DTE_TIPO_DTE_VALIDOS = [")
        int listEndIdx = groovyText.indexOf("]", listIdx)
        String listLiteral = groovyText.substring(listIdx, listEndIdx)
        Set<String> codeValues = (listLiteral =~ /'(\d+)'/).collect { it[0].replaceAll("'", "") } as Set

        expect: "no drift between the schema's accepted types and the code's literal list"
        xsdValues.size() > 0
        codeValues.size() > 0
        codeValues == xsdValues

        and: "the problematic types from ticket 108292 are confirmed excluded"
        !('43' in codeValues)
        !('39' in codeValues)
        !('41' in codeValues)
        !('110' in codeValues)
        !('111' in codeValues)
        !('112' in codeValues)
    }
}
