package cl.moit.sii

import org.eclipse.jetty.client.FormRequestContent
import org.eclipse.jetty.http.HttpCookieStore
import org.eclipse.jetty.http.HttpField
import org.eclipse.jetty.http.HttpHeader
import org.eclipse.jetty.util.Fields
import org.moqui.BaseArtifactException
import org.moqui.BaseException
import org.moqui.util.RestClient
import cl.moit.net.ClientAuthRequestFactory
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.regex.Pattern

class SiiAuthenticator {

    protected final static Logger logger = LoggerFactory.getLogger(SiiAuthenticator.class)

    protected String rutOrganizacion // Usado en PortalMipyme
    protected String rutRepresentado // Usado para representar a otro contribuyente, salvo para Facturación (Consulta DTE, PortalMipyme)
    protected String certData
    protected String certPass
    protected String username
    protected String password
    protected RestClient restClient
    protected RestClient.RequestFactory requestFactory
    protected String proxyHost = null
    protected int proxyPort = 0
    protected boolean portalMipyme = false
    protected String targetUrl = "https://www1.sii.cl/cgi-bin/Portal001/mipeSelEmpresa.cgi"
    protected boolean trustAll = false
    protected boolean excludeTls13 = false  // Set to true for servers that don't support TLS 1.3 properly (e.g., SII Chile)
    protected boolean irrecoverableFailure = false
    protected String failureEnumId = null
    protected boolean sessionClosed = false
    protected boolean siiCookiesAdded = false
    protected HttpCookieStore originalCookieStore = null

    protected boolean debug = false
    protected static final Random random = new Random()
    protected long minDelayMs = 200
    protected long maxDelayMs = 600

    public SiiAuthenticator() {}

    /** Logs all TS cookies and total cookie count from the CookieStore (only when debug is enabled) */
    protected void logTsCookies(HttpCookieStore cookieStore, String context) {
        if (!debug) return
        int tsCookieCount = 0
        int totalCookies = 0
        cookieStore.all().each { cookie ->
            totalCookies++
            if (cookie.getName().startsWith("TS")) {
                tsCookieCount++
                logger.info("TS cookie ${context}: ${cookie.getName()} (domain: ${cookie.getDomain()})")
            }
        }
        logger.info("${context}: ${tsCookieCount} TS cookies, ${totalCookies} total cookies")
    }

    /** Sleeps a random interval between minDelayMs and maxDelayMs to simulate human browsing pace */
    protected void humanDelay(String context) {
        long delay = minDelayMs + random.nextInt((int)(maxDelayMs - minDelayMs))
        if (debug) logger.info("Waiting ${delay}ms before ${context}")
        Thread.sleep(delay)
    }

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

    /** Landing/referer/login target URL used throughout the warm-up and authentication steps.
     *  Defaults to the Portal Mipyme landing page so every existing caller keeps working
     *  unchanged. Pass a different target (e.g. the certBolElectDteInternet portal) to reuse
     *  the SAME SII login flow (cert or password) against another SII-authenticated site. */
    public SiiAuthenticator setTargetUrl(String targetUrl) { this.targetUrl = targetUrl; return this }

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
        if (originalCookieStore == null) {
            logger.warn("Cannot add SII cookies: originalCookieStore is null")
            return
        }
        HttpCookieStore cookieStore = originalCookieStore
        List<String> cookieParts = []
        List<String> cookieNames = []
        int totalCookies = 0
        cookieStore.all().each { cookie ->
            totalCookies++
            String domain = cookie.getDomain()
            // Include cookies for .sii.cl subdomains AND host-only cookies (domain=null, set without Domain attribute)
            if (domain == null || domain == '.sii.cl' || domain == 'sii.cl' || domain.endsWith('.sii.cl')) {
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

    /** Closes the SII session and destroys the underlying RequestFactory and its Jetty HttpClient
     *  thread pool. Must be called when the authenticator is no longer needed. */
    public void cleanup() {
        try { closeSession() }
        catch (Exception e) { logger.error("Error closing SII session during cleanup", e) }
        if (requestFactory != null) {
            try { requestFactory.destroy() }
            catch (Exception e) { logger.error("Error destroying SiiAuthenticator requestFactory", e) }
            requestFactory = null
        }
        restClient = null
        siiCookiesAdded = false
        originalCookieStore = null
        sessionClosed = false
    }

    public RestClient createRestClient() {
        RestClient restClient = new RestClient()
        RestClient.RestResponse response
        String responseText = null
        // Configurable login/landing target (see setTargetUrl); defaults to Portal Mipyme so
        // every other caller of this class keeps working unchanged.
        String portalMipymeUrl = targetUrl

        // Set up requestFactory first (needed for all paths)
        if (certData != null && certData.size() > 0 && certPass != null && certPass.size() > 0) {
            requestFactory = new ClientAuthRequestFactory(certData, certPass, proxyHost, proxyPort, true)
        } else {
            if (username == null || username == '') {
                failureEnumId = "SiiartPasswordCredentialFailure"
                throw new BaseException("No username defined")
            }
            if (password == null || password == '') {
                failureEnumId = "SiiartPasswordCredentialFailure"
                throw new BaseException("No password defined")
            }
            requestFactory = new ClientAuthRequestFactory(null, null, proxyHost, proxyPort, true)
        }
        if (trustAll) {
            requestFactory.getHttpClient().sslContextFactory.setTrustAll(true)
            requestFactory.getHttpClient().sslContextFactory.setPkixCertPathChecker(null)
        }
        requestFactory.setDebugRequests(debug)
        requestFactory.getHttpClient().setUserAgentField(new HttpField(HttpHeader.USER_AGENT,
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"))
        HttpCookieStore cookieStore = requestFactory.getHttpClient().getHttpCookieStore()
        this.originalCookieStore = cookieStore
        restClient.withRequestFactory(requestFactory)

        // Add browser-like headers from the start (before any request)
        restClient.addHeader("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8")
        restClient.addHeader("Accept-Language", "es-CL,es;q=0.9,en;q=0.8")
        restClient.addHeader("Accept-Encoding", "gzip, deflate")
        restClient.addHeader("Sec-Fetch-Dest", "document")
        restClient.addHeader("Sec-Fetch-Mode", "navigate")
        restClient.addHeader("Sec-Fetch-Site", "none")
        restClient.addHeader("Sec-Fetch-User", "?1")
        restClient.addHeader("Upgrade-Insecure-Requests", "1")

        // Step 1: Visit www.sii.cl homepage (as error code 52 requires: start from https://www.sii.cl/)
        logger.info("Warm-up: visiting www.sii.cl")
        restClient.uri("https://www.sii.cl/").method("GET")
        try {
            response = restClient.call()
            logger.info("www.sii.cl response status: ${response.statusCode}")
        } catch (Exception e) {
            logger.warn("www.sii.cl warm-up failed (continuing): ${e.message}")
        }

        // Step 2: Visit the portal mipyme info page (natural navigation path)
        humanDelay("visiting portal mipyme info page")
        restClient.addHeader("Referer", "https://www.sii.cl/servicios_online/")
        restClient.removeAllHeaders("Sec-Fetch-Site")
        restClient.addHeader("Sec-Fetch-Site", "same-origin")
        restClient.uri("https://www.sii.cl/servicios_online/1039-1183.html").method("GET")
        try {
            response = restClient.call()
            if (debug) logger.info("Portal mipyme info page response status: ${response.statusCode}")
        } catch (Exception e) {
            if (debug) logger.warn("Portal mipyme info page warm-up failed (continuing): ${e.message}")
        }

        // Step 3: Visit www1.sii.cl — with redirect following enabled, this follows the full chain:
        //   www1.sii.cl (302) → zeus.sii.cl (302) → zeusr.sii.cl (200, login page)
        // This collects TS cookies from all servers in the chain (www1 + zeusr).
        // A second visit returns those cookies, triggering F5's active bot defense cookie (TS*027 suffix).
        humanDelay("visiting portal mipyme (pre-auth visit 1, follows redirect chain)")
        restClient.removeAllHeaders("Referer")
        restClient.addHeader("Referer", "https://www.sii.cl/servicios_online/1039-1183.html")
        restClient.removeAllHeaders("Sec-Fetch-Site")
        restClient.addHeader("Sec-Fetch-Site", "cross-site")
        restClient.uri(portalMipymeUrl).method("GET")
        try {
            response = restClient.call()
            if (debug) logger.info("Portal Mipyme pre-auth visit 1: final URL status ${response.statusCode}")
            logTsCookies(cookieStore, "after pre-auth visit 1")
        } catch (Exception e) {
            if (debug) logger.warn("Portal Mipyme pre-auth visit 1 failed (continuing): ${e.message}")
        }

        // Step 3b: Second visit — returns cookies from visit 1 to trigger active TS cookie
        humanDelay("visiting portal mipyme (pre-auth visit 2 for active TS cookie)")
        restClient.removeAllHeaders("Referer")
        restClient.addHeader("Referer", "https://www.sii.cl/servicios_online/1039-1183.html")
        restClient.uri(portalMipymeUrl).method("GET")
        try {
            response = restClient.call()
            if (debug) logger.info("Portal Mipyme pre-auth visit 2: final URL status ${response.statusCode}")
            logTsCookies(cookieStore, "after pre-auth visit 2")
        } catch (Exception e) {
            if (debug) logger.warn("Portal Mipyme pre-auth visit 2 failed (continuing): ${e.message}")
        }

        // Step 4: Authenticate
        humanDelay("authentication")
        if (certData != null && certData.size() > 0 && certPass != null && certPass.size() > 0) {
            // Certificate authentication
            restClient.addHeader("Referer", "https://www.sii.cl/servicios_online/1039-1183.html")
            restClient.uri("https://herculesr.sii.cl/cgi_AUT2000/CAutInicio.cgi?${portalMipymeUrl}").method("POST").acceptContentType("*/*")
            restClient.text("referencia=${portalMipymeUrl}")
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
            // Log cookies captured after authentication
            if (debug) {
                int cookieCount = cookieStore.all().size()
                List<String> capturedCookieNames = []
                cookieStore.all().each { cookie -> capturedCookieNames.add("${cookie.getName()}@${cookie.getDomain()}") }
                logger.info("Captured ${cookieCount} cookies after certificate authentication: ${capturedCookieNames}")
            }
            if (debug) {
                logger.warn("Cookie details after request:")
                cookieStore.all().each { cookie -> logger.info("Cookie: ${cookie.getName()} = ${cookie.getValue()} (domain: ${cookie.getDomain()})")}
                logger.info("response: ${response.text()}")
            }
            responseText = response.text()
            humanDelay("post-authentication")
        } else {
            // Username/password authentication
            // Visit the login page first (as browser does via redirect from mipeSelEmpresa.cgi)
            restClient.addHeader("Referer", "https://www.sii.cl/servicios_online/1039-1183.html")
            restClient.uri("https://zeusr.sii.cl/AUT2000/InicioAutenticacion/IngresoRutClave.html?${portalMipymeUrl}").method("GET")
            try {
                response = restClient.call()
                logger.info("Login page response status: ${response.statusCode}")
            } catch (Exception e) {
                logger.warn("Login page visit failed (continuing): ${e.message}")
            }

            humanDelay("posting credentials")
            // Post credentials
            restClient = new RestClient().withRequestFactory(requestFactory)
            restClient.addHeader("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8")
            restClient.addHeader("Accept-Language", "es-CL,es;q=0.9,en;q=0.8")
            restClient.addHeader("Accept-Encoding", "gzip, deflate")
            restClient.addHeader("Sec-Fetch-Dest", "document")
            restClient.addHeader("Sec-Fetch-Mode", "navigate")
            restClient.addHeader("Sec-Fetch-Site", "same-origin")
            restClient.addHeader("Sec-Fetch-User", "?1")
            restClient.addHeader("Upgrade-Insecure-Requests", "1")
            restClient.addHeader("Referer", "https://zeusr.sii.cl/AUT2000/InicioAutenticacion/IngresoRutClave.html?" + portalMipymeUrl)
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
            Map parameterMap = [rut:rut, dv:dv, referencia:portalMipymeUrl, '411':'', rutcntr:username, clave:password]
            Fields fields = new Fields()
            parameterMap.each { key, value ->
                fields.add(key, value)
            }
            String parameterString = FormRequestContent.convert(fields)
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
            humanDelay("post-authentication")
        }
        if (responseText =~ /Debido a que usted ha sido autorizado por otros contribuyentes\s+para que los represente electrónicamente en el sitio web del SII, esta página le permitirá decidir\s+si en esta oportunidad desea realizar trámites propios o representar electrónicamente a otro\s+contribuyente/) {
            if (debug) logger.info("Selección de representar o continuar")
            if (rutRepresentado) {
                // Cambiar a Representar
                if (debug) logger.warn("Cambiando a representar")
                // Add SII cookies before request (Jetty 12 stricter domain matching fix)
                addSiiCookiesToRestClient(restClient)
                humanDelay("fetching representees")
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
                humanDelay("selecting representee")
                if (certData != null && certData.size() > 0 && certPass != null && certPass.size() > 0) {
                    restClient.uri('https://herculesr.sii.cl/cgi_AUT2000/admRepresentar.cgi')
                } else {
                    restClient.uri('https://zeusr.sii.cl/cgi_AUT2000/admRepresentar.cgi')
                }
                restClient.contentType("application/x-www-form-urlencoded")
                restClient.addBodyParameters(representeeMap)
                Fields representeeFields = new Fields()
                representeeMap.each { key, value ->
                    representeeFields.add(key, value)
                }
                String bodyText = FormRequestContent.convert(representeeFields)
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
            humanDelay("portal mipyme step 1")
            logTsCookies(cookieStore, "before portal mipyme step 1")
            // Reset RestClient state from auth step — auth leaves method=POST, bodyText set,
            // and acceptContentType="*/*" which would carry over to portal navigation requests.
            // jsonObject(null) clears bodyText (removeAllBodyParameters only clears form params).
            // acceptContentType must be set here because RestClient.makeRequest() calls
            // request.accept(acceptContentType) AFTER headers, overwriting any addHeader("Accept",...).
            restClient.method("GET")
            restClient.jsonObject(null)
            restClient.acceptContentType("text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8")
            // Add all SII cookies manually — Jetty 12's CookieStore.match() has stricter domain
            // matching that may not send .sii.cl scoped cookies (TOKEN, CSESSIONID, etc.) to www1.sii.cl.
            // Do NOT clear CookieStore (redirect following needs it for redirect hops).
            addSiiCookiesToRestClient(restClient)
            restClient.addHeader("Referer", "https://www.sii.cl/servicios_online/1039-1183.html")
            restClient.uri(portalMipymeUrl)
            try {
                response = restClient.call()
            } catch (Exception e) {
                logger.error("Calling portalMipyme step 1", e)
                failureEnumId = "SiiartPortalMpLoginFailure"
                irrecoverableFailure = true
                throw new BaseException("Error de comunicación con SII autenticando portalMipyme (paso 1)", e)
            }
            responseText = new String(response.bytes(), "iso-8859-1")
            logger.info("Portal Mipyme step 1 response status: ${response.statusCode}")
            if (responseText.contains("Request Rejected")) {
                logger.error("WAF blocked portal mipyme step 1 (status ${response.statusCode}): ${responseText}")
                failureEnumId = "SiiartPortalMpLoginFailure"
                irrecoverableFailure = true
                throw new BaseException("Portal Mipyme bloqueado por WAF en paso 1")
            }
            if (debug)
                logger.info("responseText: ${responseText}")

            if (responseText =~ /location.replace\('https:\/\/www1.sii.cl\/cgi-bin\/Portal001\/mipeSelEmpresa.cgi/) {
                logger.info("Redirección al origen")
                humanDelay("portal mipyme step 2 (redirect)")
                restClient.removeAllHeaders("Referer")
                restClient.addHeader("Referer", portalMipymeUrl)
                restClient.uri(portalMipymeUrl)
                try {
                    response = restClient.call()
                } catch (Exception e) {
                    logger.error("Calling portalMipyme step 2", e)
                    failureEnumId = "SiiartPortalMpLoginFailure"
                    throw new BaseException("Error de comunicación con SII autenticando portalMipyme (paso 2)", e)
                }
                responseText = new String(response.bytes(), "iso-8859-1")
                logger.info("Portal Mipyme step 2 response status: ${response.statusCode}")
                if (responseText.contains("Request Rejected")) {
                    logger.error("WAF blocked portal mipyme step 2 (status ${response.statusCode}): ${responseText}")
                    failureEnumId = "SiiartPortalMpLoginFailure"
                    irrecoverableFailure = true
                    throw new BaseException("Portal Mipyme bloqueado por WAF en paso 2")
                }
                if (debug)
                    logger.info("responseText: ${responseText}")
            }
            if (responseText =~/Para identificar a la empresa con la que desea trabajar\s*en el Portal de Facturaci&oacute;n\s*Electr&oacute;nica del SII,\s*selecci&oacute;nelo de la lista de empresas que\s*lo han registrado como usuario autorizado/) {
                if (debug) logger.info("Selección de empresa")
                if (responseText =~/<option value="${rutOrganizacion}">/) {
                    humanDelay("portal mipyme step 3 (company selection)")
                    restClient.removeAllHeaders("Referer")
                    restClient.addHeader("Referer", portalMipymeUrl)
                    restClient.uri(portalMipymeUrl).method("POST")
                    restClient.contentType("application/x-www-form-urlencoded")
                    restClient.text("RUT_EMP=${rutOrganizacion}")
                    try {
                        response = restClient.call()
                    } catch (Exception e) {
                        logger.error("Calling portalMipyme step 3", e)
                        failureEnumId = "SiiartPortalMpLoginFailure"
                        throw new BaseException("Error de comunicación con SII autenticando portalMipyme (paso 3)", e)
                    }
                    responseText = new String(response.bytes(), "iso-8859-1")
                    logger.info("Portal Mipyme step 3 response status: ${response.statusCode}")
                    if (responseText.contains("Request Rejected")) {
                        logger.error("WAF blocked portal mipyme step 3 (status ${response.statusCode}): ${responseText}")
                        failureEnumId = "SiiartPortalMpLoginFailure"
                        irrecoverableFailure = true
                        throw new BaseException("Portal Mipyme bloqueado por WAF en paso 3")
                    }
                    if (debug)
                        logger.info("responseText: ${responseText}")
                } else {
                    failureEnumId = "SiiartPortalMpLoginFailure"
                    throw new BaseException("Rut ${rutOrganizacion} no aparece entre las opciones de selección en el SII")
                }
            }

        }

        // Reset RestClient state before returning to callers — clear POST body, form params,
        // and set method to GET so callers start with a clean state.
        restClient.method("GET")
        restClient.jsonObject(null)
        restClient.removeAllBodyParameters()
        return restClient
    }

}
