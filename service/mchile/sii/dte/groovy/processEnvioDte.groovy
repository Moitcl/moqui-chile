import javax.xml.xpath.XPath
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathExpression
import javax.xml.xpath.XPathFactory
import groovy.xml.MarkupBuilder
import groovy.json.JsonSlurper

import org.w3c.dom.Document
import cl.moit.dte.MoquiDTEUtils

// SiiTypes_v10.xsd DTEType: the only values RespuestaEnvioDTE_v10.xsd's TipoDTE element accepts.
// Boletas (39/41), Liquidación-Factura (43) and Exportación (110/111/112) are valid DTE types but
// are not acknowledged through this classic RecepcionDTE detail; a document of one of those types
// must still be counted in the envío but without its own RecepcionDTE entry (ticket 108292).
final List<String> RESPUESTA_ENVIO_DTE_TIPO_DTE_VALIDOS = ['33', '34', '46', '52', '56', '61']

Integer estadoRecepEnv = 0
dteEnvioEv = ec.entity.find("mchile.dte.DteEnvio").condition("envioId", envioId).forUpdate(true).one()
if (dteEnvioEv.statusId != 'Ftde-Received') {
    ec.logger.error("Estado inválido para procesar envío ${envioId}: ${dteEnvioEv.statusId}")
    return
}

inputStream = ec.resource.getLocationReference(dteEnvioEv.documentLocation).openStream()
Map processingParameters = [:]
if (dteEnvioEv.processingParameters != null && dteEnvioEv.processingParameters != '')
    processingParameters = new JsonSlurper().parseText(dteEnvioEv.processingParameters)

Boolean createUnknownIssuer = processingParameters.createUnknownIssuer ?: true
Boolean requireIssuerInternalOrg = processingParameters.requireIssuerInternalOrg ?: false
Boolean createUnknownReceiver = processingParameters.createUnknownReceiver ?: true
Boolean requireReceiverInternalOrg = processingParameters.requireReceiverInternalOrg ?: true
String sentAuthStatusId = processingParameters.sentAuthStatusId ?: 'Ftd-NotSentAuth'
organizationPartyIdAsOwnerWhenCreating = processingParameters.organizationPartyIdAsOwnerWhenCreating
withResponse = false
ackValidationFailed = false

Document doc
try {
    doc = MoquiDTEUtils.parseDocument(inputStream)
} catch (Exception e) {
    ec.logger.error("Parsing document: ${e.toString()}")
    estadoRecepEnv = 91
} finally {
    inputStream?.close()
}

if (estadoRecepEnv == 0 && !MoquiDTEUtils.verifySignature(doc, "/sii:EnvioDTE/sii:SetDTE", "./sii:Caratula/sii:TmstFirmaEnv/text()")) {
    ec.logger.error("Firma del envío inválida")
    estadoRecepEnv = 2
}

processedItems = 0

groovy.util.Node envioDte = MoquiDTEUtils.dom2GroovyNode(doc)
setDte = envioDte.SetDTE

groovy.util.NodeList dteList = setDte.DTE

if (dteList.size() < 1) {
    ec.logger.error("Documento no contiene DTEs")
    estadoRecepEnv = 2
    return
}

// Caratula
caratula = setDte.Caratula
String issuerPartyId = null
String issuerTaxName = null

rutEmisorCaratula = caratula.RutEmisor.text()
rutReceptorCaratula = caratula.RutReceptor.text()
fechaFirmaEnvio = ec.l10n.parseTimestamp(caratula.TmstFirmaEnv.text(), "yyyy-MM-dd'T'HH:mm:ss")
// Documento|Liquidacion|Exportaciones: same fallback chain parseDte.groovy already uses, needed
// here too since the first DTE in the envío may be a Liquidación (tipo 43) or Exportación.
groovy.util.NodeList documentoInterno = setDte.DTE[0].Documento
if (documentoInterno.size() == 0)
    documentoInterno = setDte.DTE[0].Liquidacion
if (documentoInterno.size() == 0)
    documentoInterno = setDte.DTE[0].Exportaciones
emisor = documentoInterno.Encabezado.Emisor
if (rutEmisorCaratula != emisor.RUTEmisor.text()) {
    ec.logger.error("Rut emisor de carátula (${rutEmisorCaratula} y DTE (${emisor.RUTEmisor.text()}) no coinciden")
    estadoRecepEnv = 2
}
if (rutEmisorCaratula != dteEnvioEv.rutEmisor)
    ec.message.addError("Mismatch rutEmisor, en BD DteEnvio: ${dteEnvioEv.rutEmisor}, en Carátula de Envío: ${rutEmisorCaratula}")
if (rutReceptorCaratula != dteEnvioEv.rutReceptor)
    ec.message.addError("Mismatch rutReceptor, en BD DteEnvio: ${dteEnvioEv.rutReceptor}, en Carátula de Envío: ${rutReceptorCaratula}")

processingMessages = []
if (ec.message.hasError()) {
    ec.message.errors.each { processingMessages.add(it) }
    return
}

partyIdProcessingDetailMap = ec.service.sync().name("mchile.sii.dte.DteEnvioProcessingServices.get#PartyIdProcessingDetailForEnvio").parameters([envioId:envioId]).call()
issuerPartyId = partyIdProcessingDetailMap.issuerPartyId
receiverPartyId = partyIdProcessingDetailMap.receiverPartyId
organizationPartyIdAsOwnerWhenCreating = partyIdProcessingDetailMap.organizationPartyIdAsOwnerWhenCreating
additionalAllowedOwnerPartyIdList = ['_NA_', organizationPartyIdAsOwnerWhenCreating]
if (createUnknownIssuer && receiverPartyId != organizationPartyIdAsOwnerWhenCreating)
    additionalAllowedOwnerPartyIdList.add(receiverPartyId)
if (createUnknownReceiver && issuerPartyId != organizationPartyIdAsOwnerWhenCreating)
    additionalAllowedOwnerPartyIdList.add(issuerPartyId)

receptor = documentoInterno.Encabezado.Receptor
if (rutReceptorCaratula != receptor.RUTRecep.text()) {
    if (rutReceptorCaratula in ['60803000-K', '60803000-k']) {
        ec.logger.warn("Rut receptor de carátula es del SII en lugar del receptor")
        receiverRutResult = ec.service.sync().name("mchile.GeneralServices.get#PartyIdByRut").parameters([idValue:receptor.RUTRecep.text(), createUnknown:false, roleTypeId:'OrgInternal']).call()
        receiverPartyId = receiverRutResult.partyId
        // get#PartyIdProcessingDetailForEnvio computed organizationPartyIdAsOwnerWhenCreating from the carátula's RutReceptor
        // (the SII), so the owner ended up null. Recompute from the real receiver so loadDteFromDom can scope its
        // get#PartyIdByRut lookups by ownerPartyId instead of seeing every globally-duplicate party.
        if (receiverPartyId) {
            topAncestorMap = ec.service.sync().name("mchile.org.OrgContextServices.get#TopAncestor").parameters([partyIdList:[receiverPartyId]]).call()
            organizationPartyIdAsOwnerWhenCreating = topAncestorMap.parentPartyId ?: receiverPartyId
            additionalAllowedOwnerPartyIdList = ['_NA_', organizationPartyIdAsOwnerWhenCreating]
            if (createUnknownIssuer && receiverPartyId != organizationPartyIdAsOwnerWhenCreating)
                additionalAllowedOwnerPartyIdList.add(receiverPartyId)
            if (createUnknownReceiver && issuerPartyId != null && issuerPartyId != organizationPartyIdAsOwnerWhenCreating)
                additionalAllowedOwnerPartyIdList.add(issuerPartyId)
        }
    } else {
        ec.logger.error("Rut receptor de carátula (${rutReceptorCaratula} y DTE (${receptor.RUTRecep.text()}) no coinciden")
        estadoRecepEnv = 2
    }
}
if (!receiverPartyId) {
    resultMessage = "No receiverPartyId identified for envio ${envioId}, rutEmisor: ${rutEmisorCaratula}, rutReceptor: ${rutReceptorCaratula}"
    processed = true
    newEnvioStatusId = 'Ftde-ReceiverUnknown'
    processingMessages.add(resultMessage)
    ec.logger.warn(resultMessage)
    return
}

if (receiverPartyId == issuerPartyId && receiverPartyId != null) {
    processed = true
    resultMessage = "issuerPartyId and receiverPartyId are the same, finishing"
    processingMessages.add(resultMessage)
    ec.logger.warn(resultMessage)
    return
}

EntityValue issuer = ec.entity.find("mantle.party.PartyDetail").condition("partyId", issuerPartyId).one()
issuerTaxName = issuer?.taxOrganizationName
if (issuerTaxName == null || issuerTaxName.size() == 0)
    issuerTaxName = ec.resource.expand("PartyNameOnlyTemplate", null, issuer)

processingMessage = "Emisor según carátula: ${rutEmisorCaratula}, issuerPartyId: ${issuerPartyId}, issuerTaxName: ${issuerTaxName}"
ec.logger.warn(processingMessage)

digestValue = envioDte.Signature.SignedInfo.Reference.DigestValue.text()

/*
glosaEstadoRecepcionMap = [0:'Envío Recibido Conforme.', 1:'Envío Rechazado – Error de Schema', 2:'Envío Rechazado - Error de Firma', 3:'Envío Rechazado - RUT Receptor No Corresponde',
                           90:'Envío Rechazado - Archivo Repetido', 91:'Envío Rechazado - Archivo Ilegible', 99:'Envío Rechazado - Otros']
 */

XPath xpath = XPathFactory.newInstance().newXPath()
xpath.setNamespaceContext(new MoquiDTEUtils.DefaultNamespaceContext().addNamespace("sii", "http://www.sii.cl/SiiDte"))

XPathExpression expression = xpath.compile("/sii:EnvioDTE/sii:SetDTE/sii:DTE")
org.w3c.dom.NodeList dteNodeList = (org.w3c.dom.NodeList) expression.evaluate(doc.getDocumentElement(), XPathConstants.NODESET)

totalItems = dteNodeList.length
recepcionList = []
rejectionCount = 0
discrepancyCount = 0
allDuplicated = (dteNodeList.length > 0)
dteNodeList.each { org.w3c.dom.Node domNode ->
    recepcion = ec.service.sync().name("mchile.sii.dte.DteLoadServices.load#DteFromDom").parameters(context+[domNode:domNode]).call()
    if (recepcion.issuerPartyId != null) {
        if (issuerPartyId == null)
            issuerPartyId = recepcion.issuerPartyId
        else if (issuerPartyId != recepcion.issuerPartyId) {
            processingMessage = "No se soporta EnvíoDTE con varios emisores: ${issuerPartyId}, ${recepcion.issuerPartyId}"
            ec.message.addError(processingMessage)
        }
    }
    if (recepcion.receiverPartyId != null) {
        if (receiverPartyId == null)
            receiverPartyId = recepcion.receiverPartyId
        else if (receiverPartyId != recepcion.receiverPartyId) {
            processingMessage = "No se soporta EnvíoDTE con varios receptores"
            ec.message.addError(processingMessage)
        }
    }

    if (!recepcion.isDuplicated)
        allDuplicated = false
    recepcionList.add(recepcion)
    def reclCls = ec.service.sync().name("mchile.sii.dte.DteLoadServices.classify#EstadoRecepDte")
            .parameters([estadoRecepDte: recepcion.estadoRecepDte]).call()
    if (reclCls.isRejected) rejectionCount++
    if (reclCls.isDiscrepancy) discrepancyCount++
    if (recepcion.internalErrors == null || recepcion.internalErrors.size() == 0)
        processedItems++
}

if (ec.message.hasError()) {
    processingMessages.addAll(ec.message.errors)
    return
}

if (allDuplicated) {
    newEnvioStatusId = 'Ftde-DuplicateNotProcessed'
}

if (sendResponse) {
    // The acknowledgment is a best-effort courtesy to the issuer, never the envío's own
    // processing result (ticket 108292): ANY failure while building/signing/validating/storing
    // it — not just the known SII-schema-TipoDTE case — must not touch ec.message (which marks
    // the transaction rollback-only and would silently discard the document association work
    // already done earlier in this same script) nor abort before dteEnvioEv.update()/processed
    // below. It's caught here, logged loudly, surfaced via ackValidationFailed, and any
    // already-created RespuestaDte envío row is removed rather than left orphaned with a null
    // documentLocation — send#PendingEnvioDte polls Ftde-Created/Ftde-Failed and would otherwise
    // retry it forever.
    envioRespuestaId = null
    try {
        envioRespuestaId = ec.service.sync().name("create#mchile.dte.DteEnvio").parameters(
                [envioTypeEnumId: 'Ftde-RespuestaDte', statusId: 'Ftde-Created', rutEmisor: rutReceptorCaratula, rutReceptor: rutEmisorCaratula, issuerPartyId: receiverPartyId,
                 receiverPartyId: issuerPartyId, fechaEnvio: ec.user.nowTimestamp, responseToEnvioId: dteEnvioEv.envioId]).call().envioId
        withResponse = envioRespuestaId != null

        estadoGlosaMap = [0 : 'Envio Recibido Conforme', 1: 'Envio Rechazado - Error de Schema', 2: 'Envio Rechazado - Error de Firma', 3: 'Envio Rechazado - RUT Receptor No Corresponde', 90: 'Envio Rechazado - Archivo Repetido',
                          91: 'Envio Rechazado - Archivo Ilegible', 99: 'Envio Rechazado - Otros']
        idAcuseRecibo = "RespuestaDte-" + envioRespuestaId
        StringWriter writer = new StringWriter()
        MarkupBuilder acuseRecibo = new MarkupBuilder(writer)
        String tmstFirmaResp = ec.l10n.format(ec.user.nowTimestamp, "yyyy-MM-dd'T'HH:mm:ss")
        String schemaLocation = 'http://www.sii.cl/SiiDte RespuestaEnvioDTE_v10.xsd'
        acuseRecibo.RespuestaDTE('xmlns': 'http://www.sii.cl/SiiDte', 'xmlns:xsi': 'http://www.w3.org/2001/XMLSchema-instance', version: '1.0', 'xsi:schemaLocation': schemaLocation) {
            Resultado(ID: idAcuseRecibo) {
                Caratula(version: "1.0") {
                    RutResponde(rutReceptorCaratula)
                    RutRecibe(rutEmisorCaratula)
                    IdRespuesta(envioRespuestaId)
                    NroDetalles(processedItems)
                    //NmbContacto("")
                    //FonoContacto("")
                    //MailContacto("")
                    TmstFirmaResp(tmstFirmaResp)
                }
                RecepcionEnvio {
                    NmbEnvio(dteEnvioEv.fileName)
                    FchRecep(ec.l10n.format(dteEnvioEv.registerDate, "yyyy-MM-dd'T'HH:mm:ss"))
                    CodEnvio(envioRespuestaId)
                    EnvioDTEID(dteEnvioEv.internalId)
                    Digest(digestValue)
                    RutEmisor(rutEmisorCaratula)
                    RutReceptor(rutReceptorCaratula)
                    EstadoRecepEnv(estadoRecepEnv)
                    RecepEnvGlosa(estadoGlosaMap[estadoRecepEnv])
                    NroDTE(processedItems)
                    recepcionList.each { Map recepcion ->
                        if (!(recepcion.tipoDte in RESPUESTA_ENVIO_DTE_TIPO_DTE_VALIDOS)) {
                            // Counted in NroDTE above, but RespuestaEnvioDTE_v10.xsd's TipoDTE
                            // enum doesn't accept this type (e.g. 43 Liquidación-Factura): a
                            // RecepcionDTE entry here would fail validateDocumentSii.
                            return
                        }
                        RecepcionDTE {
                            TipoDTE(recepcion.tipoDte)
                            Folio(recepcion.folioDte)
                            FchEmis(ec.l10n.format(recepcion.fechaEmision, 'yyyy-MM-dd'))
                            RUTEmisor(recepcion.rutEmisor)
                            RUTRecep(recepcion.rutReceptor)
                            MntTotal(recepcion.montoTotal)
                            EstadoRecepDTE(recepcion.estadoRecepDte)
                            RecepDTEGlosa(recepcion.recepDteGlosa)
                        }
                    }
                }
            }
        }

        ec.context.putAll(ec.service.sync().name("mchile.sii.dte.DteInternalServices.load#DteConfig").parameters([partyId: receiverPartyId]).call())

        // Get document storage base URL (includes tenant prefix when override is active)
        storageUrlOut = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#DocumentStorageBaseUrl").parameter("partyId", receiverPartyId).call()
        storageBaseUrl = storageUrlOut.baseUrl

        xml = writer.toString()
        Document doc2 = MoquiDTEUtils.parseDocument(xml.getBytes())
        byte[] salida = MoquiDTEUtils.sign(doc2, "#" + idAcuseRecibo, pkey, certificate, "#" + idAcuseRecibo, "Resultado")

        MoquiDTEUtils.validateDocumentSii(ec, salida, schemaLocation)

        doc2 = MoquiDTEUtils.parseDocument(salida)

        if (MoquiDTEUtils.verifySignature(doc2, "/sii:RespuestaDTE/sii:Resultado", "./sii:Caratula/sii:TmstFirmaResp/text()")) {
            xmlContentLocation = "${storageBaseUrl}/respuesta/${rutReceptorCaratula}/${idAcuseRecibo}.xml"
            processingMessage = "Envio generado OK"
            ec.logger.warn(processingMessage)
        } else {
            xmlContentLocation = "${storageBaseUrl}/respuesta/${rutOrganizacion}/${idAcuseRecibo}-mala.xml"
            processingMessage = "Error al generar envio"
            ec.logger.warn(processingMessage)
        }
        xmlContentRr = ec.resource.getLocationReference(xmlContentLocation)
        xmlContentRr.putBytes(salida)
        ec.service.sync().name("update#mchile.dte.DteEnvio").parameters([envioId: envioRespuestaId, documentLocation: xmlContentLocation, internalId: idAcuseRecibo, fileName: xmlContentRr.fileName]).call()
    } catch (Exception e) {
        ackValidationFailed = true
        withResponse = false
        processingMessage = "Failed to generate RespuestaDTE acknowledgment for envío ${envioId}: " + e.getMessage()
        ec.logger.error(processingMessage)
        if (envioRespuestaId) {
            try {
                ec.service.sync().name("delete#mchile.dte.DteEnvio").parameters([envioId: envioRespuestaId]).call()
            } catch (Exception e2) {
                ec.logger.error("Could not delete orphan RespuestaDte envío ${envioRespuestaId}: " + e2.getMessage())
            }
        }
    }
}

dteEnvioEv.receiverPartyId = receiverPartyId
dteEnvioEv.issuerPartyId = issuerPartyId
dteEnvioEv.update()

processed = (processedItems == totalItems)

return