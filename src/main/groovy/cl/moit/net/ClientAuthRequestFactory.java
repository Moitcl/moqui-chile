package cl.moit.net;

import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.HttpProxy;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.client.transport.HttpClientTransportOverHTTP;
import org.eclipse.jetty.io.ClientConnector;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.moqui.BaseException;
import org.moqui.util.RestClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.ref.Cleaner;
import java.security.*;
import java.security.cert.CertificateException;
import java.util.Base64;

public class ClientAuthRequestFactory implements RestClient.RequestFactory {
    private static final Cleaner cleaner = Cleaner.create();
    private static final Logger logger = LoggerFactory.getLogger(ClientAuthRequestFactory.class);

    private final HttpClient httpClient;
    private final Cleaner.Cleanable cleanable;

    public ClientAuthRequestFactory(String certData, String password, String proxyHost, int proxyPort) throws KeyStoreException, CertificateException, IOException, NoSuchAlgorithmException {
        this(certData, password, proxyHost, proxyPort, false);
    }

    public ClientAuthRequestFactory(String certData, String password, String proxyHost, int proxyPort, boolean excludeTls13) throws KeyStoreException, CertificateException, IOException, NoSuchAlgorithmException {
        ClientConnector clientConnector = new ClientConnector();
        SslContextFactory.Client sslContextFactory = new SslContextFactory.Client();

        if (certData != null) {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(new ByteArrayInputStream(Base64.getDecoder().decode(certData)), password.toCharArray());
            sslContextFactory.setKeyStore(ks);
            String alias = ks.aliases().nextElement();
            sslContextFactory.setCertAlias(alias);
            sslContextFactory.setKeyStorePassword(password);
        }

        // Configure SSL context for compatibility with non-standard servers (e.g., SII Chile)
        sslContextFactory.setEndpointIdentificationAlgorithm("HTTPS");
        if (excludeTls13) {
            // Exclude TLS 1.3 to avoid "Invalid CertificateVerify signature" errors
            // with servers that don't fully support TLS 1.3 signature algorithms (e.g., SII Chile)
            sslContextFactory.setExcludeProtocols("TLSv1.3");
        }
        clientConnector.setSslContextFactory(sslContextFactory);

        // Use HTTP/1.1 transport explicitly - SII servers don't properly support HTTP/2 ALPN negotiation
        httpClient = new HttpClient(new HttpClientTransportOverHTTP(clientConnector));
        if (proxyHost != null && proxyPort != 0)
            httpClient.getProxyConfiguration().getProxies().add(new HttpProxy(proxyHost, proxyPort));
        // use a default idle timeout of 15 seconds, should be lower than server idle timeouts which will vary by server but 30 seconds seems to be common
        httpClient.setIdleTimeout(15000);
        try { httpClient.start(); } catch (Exception e) { throw new BaseException("Error starting HTTP client", e); }
        // Clear all protocol handlers AFTER start() to avoid Jetty 12 strict protocol compliance errors
        // when servers return 401 without WWW-Authenticate header (e.g., SII Chile)
        // Must be done after start() as handlers may be registered during initialization
        httpClient.getProtocolHandlers().clear();

        // Register cleanup action (must use static inner class to avoid preventing GC)
        cleanable = cleaner.register(this, new CleanupAction(httpClient));
    }

    public ClientAuthRequestFactory(String certData, String password) throws KeyStoreException, CertificateException, IOException, NoSuchAlgorithmException {
        this(certData, password, null, 0);
    }

    @Override public Request makeRequest(String uriString) {
        return httpClient.newRequest(uriString);
    }

    HttpClient getHttpClient() { return httpClient; }

    @Override public void destroy() {
        cleanable.clean(); // Cancel automatic cleanup since we're doing it explicitly
        stopHttpClient(httpClient);
    }

    private static void stopHttpClient(HttpClient client) {
        if (client != null && client.isRunning()) {
            try { client.stop(); }
            catch (Exception e) { logger.error("Error stopping ClientAuthRequestFactory HttpClient", e); }
        }
    }

    // Static class required - must not reference the enclosing instance
    private static class CleanupAction implements Runnable {
        private final HttpClient httpClient;

        CleanupAction(HttpClient httpClient) { this.httpClient = httpClient; }

        @Override public void run() {
            if (httpClient != null && httpClient.isRunning()) {
                logger.warn("ClientAuthRequestFactory cleanup: httpClient still running, stopping");
                stopHttpClient(httpClient);
            }
        }
    }
}