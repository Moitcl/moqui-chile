import org.moqui.context.ExecutionContext
import groovy.xml.MarkupBuilder
import cl.moit.dte.MoquiDTEUtils
import org.moqui.util.RestClient
import org.moqui.util.RestClient.RestResponse
import org.eclipse.jetty.http.HttpHeader
import org.eclipse.jetty.http.HttpField

ExecutionContext ec = context.ec

// Environment of THIS request (the urlSolicitud host), captured before load#DteConfig below
// overwrites "boletaIsProduction" in context with the party's own (possibly different) setting.
boolean requestIsProduction = boletaIsProduction as boolean

ec.context.putAll(ec.service.sync().name("mchile.sii.dte.DteInternalServices.load#DteConfig").parameters([partyId:partyId]).call())

boolean cachedTokenIsProduction = tokenBoletaIsProduction == 'Y'
if (tokenBoleta != null && tokenBoletaLastUsage != null && tokenBoletaIsProduction != null
        && cachedTokenIsProduction == requestIsProduction
        && (ec.user.nowTimestamp.time - tokenBoletaLastUsage.time) < 50*60*1000) {
    token = tokenBoleta
    ec.service.sync().name("update#mchile.dte.PartyDteParams").parameters([partyId:partyId, tokenBoletaLastUsage:ec.user.nowTimestamp]).call()
    return
}

String now = "-"+System.nanoTime()

String returnedToken = "0"

//String semilla = getSemilla()
semilla = ec.service.sync().name("mchile.sii.dte.DteCommServices.get#SeedBoleta").parameters([boletaIsProduction:requestIsProduction]).call().semilla

StringWriter xmlWriter = new StringWriter()
MarkupBuilder xmlBuilder = new MarkupBuilder(xmlWriter)
xmlBuilder.getToken(xmlns: 'http://www.sii.cl/SiiDte') {
    item() {
        Semilla(semilla)
    }
}
String xmlString = xmlWriter.toString()
xmlWriter.close()
org.w3c.dom.Document doc = MoquiDTEUtils.parseDocument(xmlString.getBytes())
byte[] signedXmlBytes = MoquiDTEUtils.sign(doc, "", pkey, certificate, "", "")
String signedXml = new String(signedXmlBytes)

URI uploadUrl = new URI(urlSolicitud)
RestClient.RequestFactory requestFactory = new RestClient.SimpleRequestFactory(false, false)
RestClient.RequestFactory proxyFactory = null
try {
    requestFactory.getHttpClient().setUserAgentField(new HttpField(HttpHeader.USER_AGENT, "Mozilla/4.0 (compatible; PROG 1.0; Windows NT 5.0; YComp 5.0.2.4)"))
    RestClient restClient = new RestClient().uri(uploadUrl).method("POST").withRequestFactory(requestFactory).timeout(5)
    restClient.addHeader("Host", uploadUrl.getHost())
    if (proxyHost != null && proxyPort != 0) {
        proxyFactory = new cl.moit.net.ProxyRequestFactory(proxyHost, proxyPort)
        restClient.withRequestFactory(proxyFactory)
    }
    restClient.acceptContentType("*/*").contentType("application/xml")
    restClient.text(signedXml).encoding("ISO-8859-1")

    RestResponse response = restClient.call()
    xmlResponse = response.text()
} finally {
    requestFactory.destroy()
    proxyFactory?.destroy()
}

dom = new groovy.xml.XmlParser(false, false).parse(new ByteArrayInputStream(xmlResponse.bytes))

token = dom.'SII:RESP_BODY'.TOKEN.text()
header = dom.'SII:RESP_HDR'
estado = header.ESTADO.text()
glosa = header.GLOSA.text()
//ec.logger.info("estado: ${estado}")
//ec.logger.info("glosa: ${glosa}")
ec.logger.info("Got new token from ${uploadUrl.host}: ${token}")
if (token != null && token.length() > 0)
    ec.service.sync().name("update#mchile.dte.PartyDteParams").parameters([partyId:partyId, tokenBoleta:token,
            tokenBoletaLastUsage:ec.user.nowTimestamp, tokenBoletaIsProduction:(requestIsProduction ? 'Y' : 'N')]).call()

return