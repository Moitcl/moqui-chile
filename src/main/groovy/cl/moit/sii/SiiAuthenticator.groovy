package cl.moit.sii

import org.eclipse.jetty.http.HttpCookieStore
import org.eclipse.jetty.http.HttpField
import org.eclipse.jetty.http.HttpHeader
import org.moqui.BaseArtifactException
import org.moqui.BaseException
import org.moqui.util.RestClient
import cl.moit.net.ClientAuthRequestFactory
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.net.URLEncoder
import java.util.regex.Pattern

class SiiAuthenticator {

    protected final static Logger logger = LoggerFactory.getLogger(SiiAuthenticator.class)

    protected String rutOrganizacion // Usado en PortalMipyme
    protected String rutRepresentado // Usado para representar a otro contribuyente, salvo para Facturación (Consulta DTE, PortalMipyme)
    protected String certData
    protected String certPass
    protected String username
    protected String password
    protected String userAgent
    protected RestClient restClient
    protected RestClient.RequestFactory requestFactory
    protected String proxyHost = null
    protected int proxyPort = 0
    protected boolean portalMipyme = false
    protected boolean trustAll = false
    protected boolean excludeTls13 = false  // Set to true for servers that don't support TLS 1.3 properly (e.g., SII Chile)
    protected boolean irrecoverableFailure = false
    protected String failureEnumId = null
    protected boolean sessionClosed = false
    protected boolean siiCookiesAdded = false

    protected boolean debug = false

    public SiiAuthenticator() {}

    public SiiAuthenticator setRutOrganizacion(String rutOrganizacion) { this.rutOrganizacion = rutOrganizacion; return this }

    public SiiAuthenticator setRutRepresentado(String rutRepresentado) { this.rutRepresentado = rutRepresentado; return this }

    public SiiAuthenticator setCertData(String certData) { this.certData = certData; return this }

    public SiiAuthenticator setCertPass(String certPass) { this.certPass = certPass; return this }

    public SiiAuthenticator setUsername(String username) { this.username = username; return this }

    public SiiAuthenticator setPassword(String password) { this.password = password; return this }

    public SiiAuthenticator setDebug(boolean debug) { this.debug = debug; return this }

    public SiiAuthenticator setProxyHost(String proxyHost) { this.proxyHost = proxyHost; return this }

    public SiiAuthenticator setProxyPort(int proxyPort) { this.proxyPort = proxyPort; return this }

    public SiiAuthenticator setPortalMipyme(boolean portalMipyme) { this.portalMipyme = portalMipyme; return this }

    public SiiAuthenticator setTrustAll(boolean trustAll) { this.trustAll = trustAll; return this }

    public SiiAuthenticator setExcludeTls13(boolean excludeTls13) { this.excludeTls13 = excludeTls13; return this }

    public String getFailureEnumId() {
        return failureEnumId
    }

    public RestClient.RequestFactory getRequestFactory() {
        return requestFactory
    }

    public Boolean getIrrecoverableFailure() {
        return Boolean.valueOf(irrecoverableFailure)
    }

    public RestClient getRestClient() {
        if (restClient == null)
            restClient = createRestClient()
        // Jetty 12 match() has stricter domain matching, so we manually add cookies for .sii.cl domains
        addSiiCookiesToRestClient(restClient)
        return restClient
    }

    /**
     * Adds SII cookies to the RestClient header manually.
     * Jetty 12's HttpCookieStore.match() has stricter domain matching that doesn't match
     * cookies set for domain ".sii.cl" to subdomains like "www1.sii.cl" or "www4.sii.cl".
     * This method manually filters cookies and adds them as a Cookie header.
     * Only adds cookies once to prevent duplicate Cookie headers.
     */
    public void addSiiCookiesToRestClient(RestClient client) {
        if (siiCookiesAdded) {
            logger.info("SII cookies already added to RestClient, skipping")
            return
        }
        if (requestFactory == null) {
            logger.warn("Cannot add SII cookies: requestFactory is null")
            return
        }
        HttpCookieStore cookieStore = requestFactory.getHttpClient().getHttpCookieStore()
        List<String> cookieParts = []
        List<String> cookieNames = []
        int totalCookies = 0
        cookieStore.all().each { cookie ->
            totalCookies++
            String domain = cookie.getDomain()
            if (domain == '.sii.cl' || domain == 'sii.cl' || domain?.endsWith('.sii.cl')) {
                cookieParts.add("${cookie.getName()}=${cookie.getValue()}")
                cookieNames.add(cookie.getName())
            }
        }
        String cookieHeader = cookieParts.join('; ')
        if (cookieHeader) {
            logger.info("Adding ${cookieParts.size()} SII cookies to RestClient (total in store: ${totalCookies}): ${cookieNames}")
            client.addHeader("Cookie", cookieHeader)
            siiCookiesAdded = true
        } else {
            logger.warn("No SII cookies found to add to RestClient (total cookies in store: ${totalCookies})")
            cookieStore.all().each { cookie ->
                logger.warn("  Cookie in store: name=${cookie.getName()}, domain=${cookie.getDomain()}")
            }
        }
    }

    public boolean getSessionClosed() {
        return sessionClosed
    }

    public RestClient.RestResponse closeSession() {
        if (restClient) {
            logger.info("Closing Authenticator Session")
            sessionClosed = true
            RestClient.RestResponse response = restClient.method(RestClient.Method.GET).uri("https://zeusr.sii.cl/cgi_AUT2000/autTermino.cgi").call()
            return response
        }
        return null
    }

    public RestClient createRestClient() {
        RestClient restClient = new RestClient()
        RestClient.RestResponse response
        String responseText = null
        if (certData != null && certData.size() > 0 && certPass != null && certPass.size() > 0) {
            // Certificate authentication requires TLS 1.3 exclusion for SII servers
            // that don't properly support TLS 1.3 signature algorithms
            requestFactory = new ClientAuthRequestFactory(certData, certPass, proxyHost, proxyPort, true)
            if (trustAll) {
                requestFactory.getHttpClient().sslContextFactory.setTrustAll(true)
                requestFactory.getHttpClient().sslContextFactory.setPkixCertPathChecker(null)
            }
            if (userAgent != null) {
                requestFactory.getHttpClient().setUserAgentField(new HttpField(HttpHeader.USER_AGENT, "Mozilla/4.0 ( compatible; PROG 1.0; Windows NT)"))
            }
            //requestFactory = new RestClient.SimpleRequestFactory(false, false)
            HttpCookieStore cookieStore = requestFactory.getHttpClient().getHttpCookieStore()
            restClient.withRequestFactory(requestFactory)
            restClient.uri("https://herculesr.sii.cl/cgi_AUT2000/CAutInicio.cgi?https://www1.sii.cl/cgi-bin/Portal001/mipeSelEmpresa.cgi?DESDE_DONDE_URL=OPCION%3D1%26TIPO%3D4").method("POST").acceptContentType("*/*")
            restClient.text("referencia=https://www1.sii.cl/cgi-bin/Portal001/mipeSelEmpresa.cgi?DESDE_DONDE_URL=OPCION%3D1%26TIPO%3D4")
            try {
                response = restClient.call()
            } catch (Exception e) {
                failureEnumId = "SiiartPasswordCredentialFailure"
                StringBuffer sb = new StringBuffer("Error calling sii CautInicio certificate: ${e.message}")
                Exception causingException = e.cause
                while (causingException) {
                    sb.append("\nCaused by: ${causingException.message}")
                    causingException = causingException.cause
                }
                throw new BaseException(sb.toString(), e)
            }
            // Always log cookies captured after authentication (this helps diagnose 401 issues)
            int cookieCount = cookieStore.all().size()
            List<String> capturedCookieNames = []
            cookieStore.all().each { cookie -> capturedCookieNames.add("${cookie.getName()}@${cookie.getDomain()}") }
            logger.info("Captured ${cookieCount} cookies after certificate authentication: ${capturedCookieNames}")
            if (debug) {
                logger.warn("Cookie details after request:")
                cookieStore.all().each { cookie -> logger.info("Cookie: ${cookie.getName()} = ${cookie.getValue()} (domain: ${cookie.getDomain()})")}
                logger.info("response: ${response.text()}")
            }
            responseText = response.text()
        } else {
            if (username == null || username == '') {
                failureEnumId = "SiiartPasswordCredentialFailure"
                throw new BaseException("No username defined")
            }
            if (password == null || password == '') {
                failureEnumId = "SiiartPasswordCredentialFailure"
                throw new BaseException("No password defined")
            }
            // Use excludeTls13=true for SII servers that don't properly support TLS 1.3
            requestFactory = new ClientAuthRequestFactory(null, null, proxyHost, proxyPort, true)
            restClient.withRequestFactory(requestFactory)

            // First, visit the login page to initialize session (like a browser would)
            restClient.uri("https://zeusr.sii.cl/AUT2000/InicioAutenticacion/Inaces498.html").method("GET")
            restClient.addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
            try {
                restClient.call()
            } catch (Exception e) {
                logger.warn("Session initialization failed (continuing anyway): ${e.message}")
            }

            // Now post credentials
            restClient = new RestClient().withRequestFactory(requestFactory)
            restClient.uri("https://zeusr.sii.cl/cgi_AUT2000/CAutInicio.cgi").method("POST")
            restClient.contentType("application/x-www-form-urlencoded")
            int pos = username.indexOf('-')
            if (pos < 0)
                throw new BaseException("Username does not have any '-' character")
            String rut = null
            String dv = null
            if (pos > 0 && pos < username.length()-1) {
                rut = username.substring(0,pos)
                dv = username.substring(pos+1)
            }
            Map parameterMap = [rut:rut,dv:dv,referencia:'https://misiir.sii.cl/cgi_misii/siihome.cgi','411':'',rutcntr:username, clave:password]
            String parameterString = parameterMap.collect { key, value ->
                URLEncoder.encode(key.toString(), 'UTF-8') + '=' + URLEncoder.encode(value?.toString() ?: '', 'UTF-8')
            }.join('&')
            // Add browser-like headers - SII may check these
            restClient.addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
            restClient.addHeader("Referer", "https://zeusr.sii.cl/AUT2000/InicioAutwor498/IngresoCertificado.html")
            restClient.addHeader("Origin", "https://zeusr.sii.cl")
            restClient.addHeader("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            restClient.addHeader("Accept-Language", "es-CL,es;q=0.9,en;q=0.8")
            restClient.text(parameterString)
            try {
                response = restClient.call()
            } catch (Exception e) {
                failureEnumId = "SiiartPasswordCredentialFailure"
                throw new BaseException("Error calling sii CautInicio user/pass", e)
            }

            // Check for redirect to error page (indicates authentication failure)
            String locationHeader = response.headerFirst("Location")
            if (response.statusCode == 302 && locationHeader?.contains("errorp.html")) {
                failureEnumId = "SiiartPasswordCredentialFailure"
                throw new BaseException("Incorrect username/password")
            }

            responseText = response.text()
            if (responseText =~ /La Clave Tributaria ingresada no es correcta/) {
                failureEnumId = "SiiartPasswordCredentialFailure"
                throw new BaseException("Incorrect username/password")
            }
        }
        if (responseText =~ /Debido a que usted ha sido autorizado por otros contribuyentes\s+para que los represente electrónicamente en el sitio web del SII, esta página le permitirá decidir\s+si en esta oportunidad desea realizar trámites propios o representar electrónicamente a otro\s+contribuyente/) {
            if (debug) logger.info("Selección de representar o continuar")
            if (rutRepresentado) {
                // Cambiar a Representar
                if (debug) logger.warn("Cambiando a representar")
                // Add SII cookies before request (Jetty 12 stricter domain matching fix)
                addSiiCookiesToRestClient(restClient)
                restClient.uri('https://herculesr.sii.cl/cgi_AUT2000/admRPDOBuild.cgi')
                try {
                    response = restClient.call()
                } catch (Exception e) {
                    failureEnumId = "SiiartAgencyFailure"
                    throw new BaseException("Error calling sii obteniendo RUTs a representar", e)
                }
                responseText = new String(response.bytes(), "iso-8859-1")
                // javascript:sendMethodPost('/cgi_AUT2000/admRepresentar.cgi?RUT_RPDO=76514104&APPLS=RPETC&NOMBRE=MOIT%20SPA&APPLSDES=RPETC%20Consulta%20Registro%20Transferencia%20Credito%27);
                // javascript:sendMethodPost('/cgi_AUT2000/admRepresentar.cgi?RUT_RPDO=76222457&amp;APPLS=RPETC,FIS10&amp;NOMBRE=INVERSIONES CJ LIMITADA&amp;APPLSDES=RPETC Consulta Registro Transferencia Credito, FIS10 Acceso a opciones de Usuarios Relacionados de BBRR');">76.222.457-7 </a>
                //"rPDOsTo":
                Pattern pattern = Pattern.compile('\\{"rutRpteRpdo":"([0-9]+)","dvRpteRpdo":"(.)","codAppl":"([^"]+)","descripcion":"([^"]+)","nameRpte":"([^"]+)","nameRpdo":"([^"]+)","marca":([^"]+)}[,\\]]', Pattern.DOTALL)
                Object matcher = responseText =~ pattern
                Collection results = matcher.findAll()
                Map representeeMap
                results.each { match ->
                    String rutCandidato = "${match[1]}-${match[2]}"
                    if (rutRepresentado == rutCandidato) {
                        representeeMap = [RUT_RPDO:match[1], APPLS:match[3], NOMBRE:match[6], APPLSDES:match[4]]
                    }
                }
                if (representeeMap == null) {
                    failureEnumId = "SiiartAgencyFailure"
                    throw new BaseException("No se pudo encontrar RUT representado: ${rutRepresentado}, matches found: ${results.size()}")
                }
                boolean hasAllFields = true
                ['RUT_RPDO', 'APPLS', 'NOMBRE', 'APPLSDES'].each {
                    if (representeeMap[it] == null || representeeMap[it] == 'null') {
                        logger.error("Parsing representee data did not find key ${it}")
                        hasAllFields = false
                    }
                }
                if (debug) logger.warn("representeeMap: ${representeeMap}")
                if (!hasAllFields) {
                    failureEnumId = "SiiartAgencyFailure"
                    throw new BaseException("Did not receive all fields, received responseText: ${responseText}")
                }
                if (certData != null && certData.size() > 0 && certPass != null && certPass.size() > 0) {
                    restClient.uri('https://herculesr.sii.cl/cgi_AUT2000/admRepresentar.cgi')
                } else {
                    restClient.uri('https://zeusr.sii.cl/cgi_AUT2000/admRepresentar.cgi')
                }
                restClient.contentType("application/x-www-form-urlencoded")
                restClient.addBodyParameters(representeeMap)
                String bodyText = representeeMap.collect { key, value ->
                    URLEncoder.encode(key.toString(), 'UTF-8') + '=' + URLEncoder.encode(value?.toString() ?: '', 'UTF-8')
                }.join('&')
                restClient.text(bodyText)
                try {
                    response = restClient.call()
                } catch (Exception e) {
                    failureEnumId = "SiiartAgencyFailure"
                    throw new BaseArtifactException("Error calling sii admRepresentar", e)
                }
                responseText = response.text()
                if (responseText.contains("En este momento no lo podemos atender, pues hemos detectado un error")) {
                    failureEnumId = "SiiartAgencyFailure"
                    throw new BaseException("Error: ${responseText}")
                }
                if (debug)
                    logger.info("responseText for representación: ${responseText}")
            }
        }
        if (portalMipyme) {
            // Add SII cookies before Portal Mipyme requests (Jetty 12 stricter domain matching fix)
            addSiiCookiesToRestClient(restClient)
            restClient.uri("https://www1.sii.cl/cgi-bin/Portal001/mipeSelEmpresa.cgi?DESDE_DONDE_URL=OPCION=1&TIPO=4")
            try {
                response = restClient.call() // Segundo llamado lleva a formulario
            } catch (Exception e) {
                logger.error("Calling portalMipyme step 1", e)
                failureEnumId = "SiiartPortalMpLoginFailure"
                irrecoverableFailure = true
                throw new BaseException("Error de comunicación con SII autenticando portalMipyme (paso 1)", e)
            }
            responseText = new String(response.bytes(), "iso-8859-1")
            if (debug)
                logger.info("responseText: ${responseText}")

            if (responseText =~ /location.replace\('https:\/\/www1.sii.cl\/cgi-bin\/Portal001\/mipeSelEmpresa.cgi\?DESDE_DONDE_URL=OPCION=1&TIPO=4'\)/) {
                logger.info("Redirección al origen")
                restClient.uri("https://www1.sii.cl/cgi-bin/Portal001/mipeSelEmpresa.cgi?DESDE_DONDE_URL=OPCION=1&amp;TIPO=4")
                try {
                    response = restClient.call() // Segundo llamado lleva a formulario
                } catch (Exception e) {
                    logger.error("Calling portalMipyme step 2", e)
                    failureEnumId = "SiiartPortalMpLoginFailure"
                    throw new BaseException("Error de comunicación con SII autenticando portalMipyme (paso 2)", e)
                }
                responseText = new String(response.bytes(), "iso-8859-1")
                if (debug)
                    logger.info("responseText: ${responseText}")
            }
            if (responseText =~/Para identificar a la empresa con la que desea trabajar\s*en el Portal de Facturaci&oacute;n\s*Electr&oacute;nica del SII,\s*selecci&oacute;nelo de la lista de empresas que\s*lo han registrado como usuario autorizado/) {
                if (debug) logger.info("Selección de empresa")
                if (responseText =~/<option value="${rutOrganizacion}">/) {
                    restClient.uri("https://www1.sii.cl/cgi-bin/Portal001/mipeSelEmpresa.cgi").method("POST")
                    restClient.contentType("application/x-www-form-urlencoded")
                    restClient.addBodyParameters([RUT_EMP: rutOrganizacion, DESDE_DONDE_URL: "OPCION=1&TIPO=4"])
                    restClient.text("RUT_EMP=${rutOrganizacion}&DESDE_DONDE_URL=OPCION%3D1%26TIPO%3D4")
                    try {
                        response = restClient.call()
                    } catch (Exception e) {
                        logger.error("Calling portalMipyme step 3", e)
                        failureEnumId = "SiiartPortalMpLoginFailure"
                        throw new BaseException("Error de comunicación con SII autenticando portalMipyme (paso 3)", e)
                    }
                    responseText = new String(response.bytes(), "iso-8859-1")
                    if (debug)
                        logger.info("responseText: ${responseText}")
                } else {
                    failureEnumId = "SiiartPortalMpLoginFailure"
                    throw new BaseException("Rut ${rutOrganizacion} no aparece entre las opciones de selección en el SII")
                }
            }

        }

        restClient.removeAllBodyParameters()
        return restClient
    }

}
