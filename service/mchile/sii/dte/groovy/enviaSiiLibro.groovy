import org.moqui.context.ExecutionContext
import org.moqui.util.RestClient
import org.moqui.util.RestClient.RestResponse
import org.eclipse.jetty.http.HttpField
import org.eclipse.jetty.http.HttpHeader
import org.moqui.util.StringUtilities
import org.xml.sax.SAXParseException

ExecutionContext ec = context.ec

// Generic, DteEnvio-free libro upload transport: reads a signed libro XML from a DbResource location and
// POSTs it to the SII DTEUpload endpoint. No DteEnvio row, no ValidaEnvioServiceJob, no marcarEnviados#Documentos.

// Resolve issuer config (rutOrganizacion / rutEnviador / proxyHost / proxyPort)
ec.context.putAll(ec.service.sync().name("mchile.sii.dte.DteInternalServices.load#DteConfig").parameter("partyId", organizationPartyId).call())

URI uploadUrl
if (dteIsProduction) {
    uploadUrl = new URI("https://palena.sii.cl/cgi_dte/UPL/DTEUpload")
} else {
    uploadUrl = new URI("https://maullin.sii.cl/cgi_dte/UPL/DTEUpload")
}

// Get token
String token = ec.service.sync().name("mchile.sii.dte.DteCommServices.get#Token").parameter("dteIsProduction", dteIsProduction).parameter("partyId", organizationPartyId).call().token

locationReference = ec.resource.getLocationReference(contentLocation)
if (locationReference == null) {
    ec.message.addError("No se encuentra el libro a enviar en ${contentLocation}")
    return
}

ec.logger.info("Subiendo libro ${idLibro} (${contentLocation}) a uri ${uploadUrl}")
boundary = "MoitCl-${StringUtilities.getRandomString(10)}-${StringUtilities.getRandomString(10)}-${StringUtilities.getRandomString(10)}-DTE"

rutEnviaMap = ec.service.sync().name("mchile.GeneralServices.verify#Rut").parameter("rut", rutEnviador).call()
rutEmpresaMap = ec.service.sync().name("mchile.GeneralServices.verify#Rut").parameter("rut", rutOrganizacion).call()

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
${rutEmpresaMap.rut}\r
--${boundary}\r
Content-Disposition: form-data; name="dvCompany"\r
\r
${rutEmpresaMap.dv}\r
--${boundary}\r
Content-Disposition: form-data; name="archivo"; filename="${fileName}"\r
\r
${new String(fileBytes, "ISO-8859-1")}\r
--${boundary}--\r
"""

RestClient.RequestFactory requestFactory = new RestClient.SimpleRequestFactory(false, false)
RestClient.RequestFactory proxyFactory = null
xmlResponse = null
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
} finally {
    requestFactory.destroy()
    proxyFactory?.destroy()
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
    return
}

errorDescriptionMap = ['0':'Upload OK', '1':'El Sender no tiene permiso para enviar', '2':'Error en tamaño del archivo (muy grande o muy chico)', '3':'Archivo cortado (tamaño != al parámetro size)',
                       '5':'No está autenticado', '6':'Empresa no autorizada a enviar archivos', '7':'Esquema Inválido', '8':'Firma del Documento', '9':'Sistema Bloqueado']
glosa = errorDescriptionMap[status] ?: 'Sin descripción'

trackId = null
if (status == '0') {
    trackId = xmlDoc.TRACKID.text()
    if (trackId == null || trackId == '')
        trackId = xmlDoc.'siid:TRACKID'.text()
    ec.logger.warn("Libro enviado correctamente con trackId ${trackId}")
} else {
    ec.message.addMessage("Error ${status} al enviar libro (${glosa})", "danger")
    ec.logger.info("response: ${xmlResponse}")
}

return
