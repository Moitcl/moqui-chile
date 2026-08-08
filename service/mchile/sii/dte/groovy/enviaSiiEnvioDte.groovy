import org.moqui.context.ExecutionContext
import org.moqui.util.RestClient
import org.moqui.util.RestClient.RestResponse
import org.eclipse.jetty.http.HttpField
import org.eclipse.jetty.http.HttpHeader
import org.moqui.util.StringUtilities
import org.xml.sax.SAXParseException

ExecutionContext ec = context.ec
wafBlocked = false

envio = ec.entity.find("mchile.dte.DteEnvio").condition("envioId", envioId).one()
if (envio == null) {
    ec.message.addMessage("No se encuentra envío ${envioId}", "warning")
    return
}
rutEmisorEnvio = envio.rutEmisor
if (envio.rutReceptor != '60803000-K') {
    ec.message.addError("Envío ${envioId} tiene Rut de Receptor distinto al SII: ${envio.rutReceptor}, no se puede enviar")
    return
}
// Prefer the issuer stored on the envío; fall back to RUT lookup only for legacy rows without issuerPartyId
// (a RUT can be shared by more than one party, so the lookup alone can resolve the wrong org).
partyIdEmisor = envio.issuerPartyId ?: ec.entity.find("mantle.party.PartyIdentification").condition([partyIdTypeEnumId:'PtidNationalTaxId', idValue:rutEmisorEnvio]).list().first?.partyId
// Validación rut -->
ec.context.putAll(ec.service.sync().name("mchile.sii.dte.DteInternalServices.load#DteConfig").parameter("partyId", partyIdEmisor).call())
if (rutEmisorEnvio != rutOrganizacion) {
    ec.message.addError("Rut Emisor del envío (${rutEmisorEnvio}) no coincide con Rut de organización que envía (${rutOrganizacion})")
    return
}

URI uploadUrl
if (dteIsProduction) {
    uploadUrl = new URI("https://palena.sii.cl/cgi_dte/UPL/DTEUpload")
} else {
    uploadUrl = new URI("https://maullin.sii.cl/cgi_dte/UPL/DTEUpload")
}

// Get token
String token = ec.service.sync().name("mchile.sii.dte.DteCommServices.get#Token").parameter("dteIsProduction", dteIsProduction).parameter("partyId", partyIdEmisor).call().token

locationReference = ec.resource.getLocationReference(envio.documentLocation)

// Prepare restClient
ec.logger.info("Subiendo envío ${envioId} a uri ${uploadUrl}")
boundary = "MoitCl-${StringUtilities.getRandomString(10)}-${StringUtilities.getRandomString(10)}-${StringUtilities.getRandomString(10)}-DTE"

rutEnviaMap = ec.service.sync().name("mchile.GeneralServices.verify#Rut").parameter("rut", rutEnviador).call()
rutEmisorMap = ec.service.sync().name("mchile.GeneralServices.verify#Rut").parameter("rut", rutOrganizacion).call()
def fileStream = locationReference.openStream()
try {
    fileBytes = fileStream.readAllBytes()
} finally {
    fileStream?.close()
}
fileName = locationReference.getFileName()
body = """--${boundary}\r
Content-Disposition: form-data; name="rutSender"\r
\r
${rutEnviaMap.rut}\r
--${boundary}\r
Content-Disposition: form-data; name="dvSender"\r
\r
${rutEnviaMap.dv}\r
--${boundary}\r
Content-Disposition: form-data; name="rutCompany"\r
\r
${rutEmisorMap.rut}\r
--${boundary}\r
Content-Disposition: form-data; name="dvCompany"\r
\r
${rutEmisorMap.dv}\r
--${boundary}\r
Content-Disposition: form-data; name="archivo"; filename="${fileName}"\r
\r
${new String(fileBytes, "ISO-8859-1")}\r
--${boundary}--\r
"""

RestClient.RequestFactory requestFactory = new RestClient.SimpleRequestFactory(false, false)
RestClient.RequestFactory proxyFactory = null
try {
    requestFactory.getHttpClient().setUserAgentField(new HttpField(HttpHeader.USER_AGENT, "Mozilla/4.0 (compatible; PROG 1.0; Windows NT 5.0; YComp 5.0.2.4)"))
    RestClient restClient = new RestClient().uri(uploadUrl).method("POST").withRequestFactory(requestFactory)
    restClient.addHeader("Host", uploadUrl.getHost())
    if (proxyHost != null && proxyPort != 0) {
        proxyFactory = new cl.moit.net.ProxyRequestFactory(proxyHost, proxyPort)
        restClient.withRequestFactory(proxyFactory)
    }
    restClient.addHeader("Cookie", "TOKEN=${token}").acceptContentType("*/*").contentType("multipart/form-data; boundary=${boundary}")
    restClient.text(body).encoding("ISO-8859-1")

    RestResponse response = restClient.call()
    xmlResponse = response.text()
    httpStatus = response.statusCode
} finally {
    requestFactory.destroy()
    proxyFactory?.destroy()
}

// Detect the SII F5 WAF block page (HTML, not the normal <RECEPCIONDTE> XML). This is a transient
// infrastructure block under rate/reputation throttling; parsing it as XML fails on <br>, so
// intercept it here and keep the envío retryable instead of misreporting a schema failure.
wafBlocked = false
boolean isWafBlock = xmlResponse != null && (xmlResponse =~ /(?i)Solicitud Bloqueada|URL fue Bloqueada/)
if (isWafBlock) {
    def sm = (xmlResponse =~ /(?i)ID de soporte[^0-9]*([0-9]+)/)
    String supportId = sm ? sm[0][1] : 'N/D'
    wafBlocked = true
    ec.logger.warn("WAF block al enviar envío ${envioId}: supportId=${supportId} httpStatus=${httpStatus} body=${xmlResponse}")
    ec.message.addMessage("El SII bloqueó temporalmente el envío ${envioId} (WAF: URL Bloqueada, HTTP ${httpStatus}). ID de soporte SII: ${supportId}. Es un bloqueo transitorio de infraestructura del SII, no un problema del DTE; se reintentará espaciando los envíos.", "warning")
    attemptCount = (envio.attemptCount?:0) + 1
    ec.service.sync().name("update#mchile.dte.DteEnvio").requireNewTransaction(true).parameters([envioId:envioId, attemptCount:attemptCount, lastAttempt:ec.user.nowTimestamp]).call()
    return
}

groovy.xml.XmlParser parser = new groovy.xml.XmlParser(false, true)
xmlDoc = null
status = null
try {
    xmlDoc = parser.parseText(xmlResponse)
    status = xmlDoc.STATUS.text()
    if (status == null || status == '')
        status = xmlDoc.'siid:STATUS'.text()
} catch (SAXParseException e) {
    ec.message.addError("Error parsing response: ${e.toString()}")
    ec.message.addMessage("Response was: ${xmlResponse}")
}

trackId = null
attemptCount = (envio.attemptCount?:0) + 1
if (status == '0') {
    trackId = xmlDoc.TRACKID.text()
    if (trackId == null || trackId == '')
        trackId = xmlDoc.'siid:TRACKID'.text()
    ec.logger.warn("DTE Enviada correctamente con trackId " + trackId)
    ec.service.sync().name("update#mchile.dte.DteEnvio").parameters([envioId:envioId, trackId:trackId, statusId:'Ftde-Sent', attemptCount:attemptCount, lastAttempt:ec.user.nowTimestamp]).call()
    ec.service.special().name("mchile.sii.dte.DteCommServices.start#ValidaEnvioServiceJob").parameters([envioId: envioId, initialDelaySeconds:5, checkDelaySeconds:30, checkAttempts:4, minSecondsBetweenAttempts: 0]).registerOnCommit()
    envioFtdList = ec.entity.find("mchile.dte.DteEnvioFiscalTaxDocument").condition("envioId", envioId).list()
    if (envioFtdList)
        ec.service.sync().name("mchile.sii.dte.DteCommServices.marcarEnviados#Documentos").parameters([trackId:trackId, documentIdList:envioFtdList.fiscalTaxDocumentId]).call()
} else {
    errorDescriptionMap = ['0':'Upload OK', '1':'El Sender no tiene permiso para enviar', '2':'Error en tamaño del archivo (muy grande o muy chico)', '3':'Archivo cortado (tamaño != al parámetro size)',
                           '5':'No está autenticado', '6':'Empresa no autorizada a enviar archivos', '7':'Esquema Inválido', '8':'Firma del Documento', '9':'Sistema Bloqueado', '0':'Error Interno']
    ec.message.addMessage("Error "+ status + " al enviar DTE (${errorDescriptionMap[status]?:'Sin descripción'})", "danger")
    ec.logger.info("response: ${xmlResponse}")
    if (attemptCount < maxFail)
        statusId = envio.statusId
    else
        statusId = 'Ftde-Failed'
    ec.service.sync().name("update#mchile.dte.DteEnvio").requireNewTransaction(true).parameters([envioId:envioId, statusId:statusId, attemptCount:attemptCount, lastAttempt:ec.user.nowTimestamp]).call()
}

return
