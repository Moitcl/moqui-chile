import org.moqui.context.ExecutionContext
import org.moqui.resource.ResourceReference
import org.w3c.dom.Document
import groovy.xml.MarkupBuilder

import cl.moit.dte.MoquiDTEUtils

ExecutionContext ec = context.ec

// Recuperacion de parametros de la organizacion
ec.context.putAll(ec.service.sync().name("mchile.sii.dte.DteInternalServices.load#DteConfig").parameters([partyId:organizationPartyId]).call())

// Get date-based storage path for EnvioDTE (uses year/month/day hierarchy)
envioPathOut = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#DateBasedStoragePath")
    .parameters([partyId:organizationPartyId, documentDate:ec.user.nowTimestamp, documentType:'envio']).call()
envioStoragePath = envioPathOut.storagePath

ResourceReference[] DTEList = new ResourceReference[documentIdList.size()]

docNumberByType = [:]
dteEvList = ec.entity.find("mchile.dte.FiscalTaxDocument").condition("fiscalTaxDocumentId", "in", documentIdList).list()

// Preserve the caller's documentIdList order: an IN-query .list() returns DB/PK order, discarding the
// order the caller passed. The certification send passes the SET/caso delivery order, and the SII Set
// de Pruebas rule requires the documents "en el mismo orden en que le fueron entregados" — so honor it.
dteEvList = documentIdList.collect { id -> dteEvList.find { it.fiscalTaxDocumentId == id } }.findAll { it != null }

// Order DTEs referenced-first: whenever a DTE in this envío references another DTE in the same
// envío, the referenced document must be emitted before the referencing one (SII processes a
// SetDTE in document order; otherwise REF-3-750 "DTE Referenciado no recibido"). Stable Kahn's
// algorithm seeded in the caller's order so an already-in-order envío (caso order) is left untouched.
if (dteEvList.size() > 1) {
    dteByKey = [:]
    dteEvList.each { dte ->
        dteByKey["${dte.fiscalTaxDocumentTypeEnumId}:${dte.fiscalTaxDocumentNumber}".toString()] = dte
    }
    // dependencies[thisDocId] = set of in-envío docIds it references (must precede it)
    dependencies = [:]
    dteEvList.each { dte ->
        deps = [] as Set
        refRows = ec.entity.find("mchile.dte.ReferenciaDte")
            .condition("fiscalTaxDocumentId", dte.fiscalTaxDocumentId)
            .condition("referenciaTypeEnumId", "RefDteTypeFiscalTaxDocument").list()
        refRows.each { ref ->
            refKey = "${ref.fiscalTaxDocumentTypeEnumId}:${ref.folio}".toString()
            refDte = dteByKey[refKey]
            if (refDte != null && refDte.fiscalTaxDocumentId != dte.fiscalTaxDocumentId)
                deps.add(refDte.fiscalTaxDocumentId)
        }
        dependencies[dte.fiscalTaxDocumentId] = deps
    }
    remaining = new ArrayList(dteEvList)
    ordered = []
    emittedIds = [] as Set
    while (!remaining.isEmpty()) {
        // First remaining node whose in-envío dependencies are all already emitted (stable).
        pick = remaining.find { d -> dependencies[d.fiscalTaxDocumentId].every { emittedIds.contains(it) } }
        if (pick == null) {
            // Cycle among the remaining nodes: keep them in their original order, do not loop forever.
            ec.logger.warn("Ciclo de referencias detectado entre DTEs del envío; se mantiene el orden original para los restantes: ${remaining.collect { it.fiscalTaxDocumentId }}")
            ordered.addAll(remaining)
            break
        }
        ordered.add(pick)
        emittedIds.add(pick.fiscalTaxDocumentId)
        remaining.remove(pick)
    }
    dteEvList = ordered
}

dteList = []
issuerPartyId = null
receiverPartyId = (rutReceptor == '60803000-K' ? 'CL_SII' : null)
dteEvList.each { dte ->
    if (issuerPartyId != null && issuerPartyId != dte.issuerPartyId)
        ec.message.addError("No se pueden incluir documentos de diferentes emisores (${issuerPartyId} y ${dte.issuerPartyId})")
    else
        issuerPartyId = dte.issuerPartyId
    if (receiverPartyId != 'CL_SII' && receiverPartyId != null && receiverPartyId != dte.receiverPartyId)
        ec.message.addError("No se pueden incluir documentos para diferentes receptores si envío es hacia el receptor (${receiverPartyId} y ${dte.receiverPartyId})")
    else if (receiverPartyId == null)
        receiverPartyId = dte.receiverPartyId
    siiCodeResult = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#SiiCode").parameter("fiscalTaxDocumentTypeEnumId", dte.fiscalTaxDocumentTypeEnumId).call()
    if (siiCodeResult == null) {
        ec.message.addError("Could not get SII code for fiscalTaxDocumentTypeEnumId ${dte.fiscalTaxDocumentTypeEnumId} (fiscalTaxDocumentId ${dte.fiscalTaxDocumentId})")
        return
    }
    tipoDte = siiCodeResult.siiCode
    contentLocation = ec.entity.find("mchile.dte.FiscalTaxDocumentContent").condition([fiscalTaxDocumentId:dte.fiscalTaxDocumentId, fiscalTaxDocumentContentTypeEnumId:"Ftdct-Xml"]).one()?.contentLocation
    if (contentLocation == null) {
        ec.message.addError("Did not find XML content for FiscalTaxDocument with id ${dte.fiscalTaxDocumentId}")
        return
    }
    docNumberByType[tipoDte] = (docNumberByType[tipoDte]?:0) + 1
    InputStream is = null
    try {
        is = ec.resource.getLocationReference(contentLocation).openStream()
        if (is == null) {
            ec.message.addError("Could not read DTE content at ${contentLocation}: resource not found")
            return
        }
        xmlString = new String(is.readAllBytes(), "ISO-8859-1").replaceAll("<\\?xml[^>]*\\?>\n*","")
        dteList.add(xmlString)
    } catch (IOException|NullPointerException e) {
        ec.message.addError("Could not read DTE content at ${contentLocation}: ${e.toString()}")
    } finally {
        is?.close()
    }
    ec.logger.warn("Agregado: " + dte.fiscalTaxDocumentId)
}

if (ec.message.hasError())
    return

// Validación rut
if (rutReceptor) {
    ec.service.sync().name("mchile.GeneralServices.verify#Rut").parameters([rut:rutReceptor]).call()
}

idEnvio = "EnvDte-" + ec.l10n.format(ec.user.nowTimestamp, "yyyyMMddHHmmssSSS")
String tmstFirmaResp = ec.l10n.format(ec.user.nowTimestamp, "yyyy-MM-dd'T'HH:mm:ss")

StringWriter xmlWriter = new StringWriter()
MarkupBuilder xmlBuilder = new MarkupBuilder(xmlWriter)

String schemaLocation = 'http://www.sii.cl/SiiDte EnvioDTE_v10.xsd'
xmlBuilder.EnvioDTE(xmlns: 'http://www.sii.cl/SiiDte', 'xmlns:xsi': 'http://www.w3.org/2001/XMLSchema-instance', version: '1.0', 'xsi:schemaLocation': schemaLocation) {
    SetDTE(ID: idEnvio) {
        Caratula(version: '1.0') {
            RutEmisor(rutOrganizacion)
            RutEnvia(rutEnviador)
            RutReceptor(rutReceptor)
            FchResol(fechaResolucionSii)
            NroResol(numeroResolucionSii)
            TmstFirmaEnv(tmstFirmaResp)
            docNumberByType.each { key, value ->
                SubTotDTE {
                    TpoDTE(key)
                    NroDTE(value)
                }
            }
        }
        dteList.each { dte ->
            xmlBuilder.getMkp().yieldUnescaped("\n"+dte)
        }
    }
}

xml = xmlWriter.toString()

if (saveSinFirma) {
    ResourceReference xmlContentReference = ec.resource.getLocationReference("${envioStoragePath}/${idEnvio}-sinfirma.xml")
    //envioBoletaDocument.save(xmlContentReference.outputStream, opts)
}
Document doc = MoquiDTEUtils.parseDocument(xmlWriter.toString().getBytes())

byte[] salida = MoquiDTEUtils.sign(doc, "#" + idEnvio, pkey, certificate, "#" + idEnvio, "SetDTE")
salida = new String(salida, "ISO-8859-1")
    .replace('<DTE version="1.0" xsi:schemaLocation="http://www.sii.cl/SiiDte DTE_v10.xsd">', '<DTE xmlns="http://www.sii.cl/SiiDte" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" version="1.0" xsi:schemaLocation="http://www.sii.cl/SiiDte DTE_v10.xsd">')
    .replace('<DTE version="1.0">', '<DTE xmlns="http://www.sii.cl/SiiDte" version="1.0">')
    .getBytes("ISO-8859-1")
doc = MoquiDTEUtils.parseDocument(salida)

try {
    MoquiDTEUtils.validateDocumentSii(ec, salida, schemaLocation)
} catch (Exception e) {
    schemaError = "Failed validation: " + e.getMessage()
    ec.message.addError(schemaError)
    return
}

// Early return if skipEnvioCreation=true (validation-only mode)
if (skipEnvioCreation) {
    signedXmlBytes = salida
    ec.logger.info("Validation complete for skipEnvioCreation mode, skipping entity creation")
    return
}

ts = ec.user.nowTimestamp
if (MoquiDTEUtils.verifySignature(doc, "/sii:EnvioDTE/sii:SetDTE", "./sii:Caratula/sii:TmstFirmaEnv/text()")) {
    xmlContentLocation = "${envioStoragePath}/${idEnvio}.xml"
    envioRr = ec.resource.getLocationReference(xmlContentLocation)
    envioRr.putBytes(salida)
    fileName = envioRr.fileName
    ec.logger.warn("Envio generado OK")
} else {
    xmlContentLocation = "${envioStoragePath}/${idEnvio}-mala.xml"
    envioRr = ec.resource.getLocationReference(xmlContentLocation)
    envioRr.putBytes(salida)
    fileName = envioRr.fileName
    ec.logger.warn("Error al generar envio")
}

envioId = ec.service.sync().name("create#mchile.dte.DteEnvio").parameters([envioTypeEnumId:'Ftde-EnvioDte', statusId:'Ftde-Created', internalId:idEnvio, rutEmisor:rutOrganizacion, issuerPartyId:issuerPartyId,
                                                                           rutReceptor:rutReceptor, receiverPartyId:receiverPartyId, registerDate:ec.user.nowTimestamp,
                                                                           documentLocation:xmlContentLocation, fileName:fileName]).call().envioId
documentIdList.each { documentId ->
    ec.service.sync().name("create#mchile.dte.FiscalTaxDocumentContent").parameters([fiscalTaxDocumentId:documentId, fiscalTaxDocumentContentTypeEnumId:'Ftdct-Envio', contentLocation:xmlContentLocation, contentDate:ts]).call()
    ec.service.sync().name("create#mchile.dte.DteEnvioFiscalTaxDocument").parameters([fiscalTaxDocumentId:documentId, envioId:envioId]).call()
}

return