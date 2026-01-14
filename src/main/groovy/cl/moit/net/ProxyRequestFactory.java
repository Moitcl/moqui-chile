package cl.moit.net;

import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.HttpProxy;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.client.transport.HttpClientTransportDynamic;
import org.eclipse.jetty.io.ClientConnector;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.moqui.BaseException;
import org.moqui.util.RestClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.ref.Cleaner;

public class ProxyRequestFactory implements RestClient.RequestFactory {
    private static final Cleaner cleaner = Cleaner.create();
    private static final Logger logger = LoggerFactory.getLogger(ProxyRequestFactory.class);

    private final HttpClient httpClient;
    private final Cleaner.Cleanable cleanable;

    public ProxyRequestFactory(String proxyHost, int proxyPort) {
        SslContextFactory.Client sslContextFactory = new SslContextFactory.Client(true);
        ClientConnector clientConnector = new ClientConnector();
        clientConnector.setSslContextFactory(sslContextFactory);

        httpClient = new HttpClient(new HttpClientTransportDynamic(clientConnector));
        httpClient.getProxyConfiguration().getProxies().add(new HttpProxy(proxyHost, proxyPort));
        // use a default idle timeout of 15 seconds, should be lower than server idle timeouts which will vary by server but 30 seconds seems to be common
        httpClient.setIdleTimeout(15000);
        try { httpClient.start(); } catch (Exception e) { throw new BaseException("Error starting HTTP client", e); }

        // Register cleanup action (must use static inner class to avoid preventing GC)
        cleanable = cleaner.register(this, new CleanupAction(httpClient));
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
            catch (Exception e) { logger.error("Error stopping ProxyRequestFactory HttpClient", e); }
        }
    }

    // Static class required - must not reference the enclosing instance
    private static class CleanupAction implements Runnable {
        private final HttpClient httpClient;

        CleanupAction(HttpClient httpClient) { this.httpClient = httpClient; }

        @Override public void run() {
            if (httpClient != null && httpClient.isRunning()) {
                logger.warn("ProxyRequestFactory cleanup: httpClient still running, stopping");
                stopHttpClient(httpClient);
            }
        }
    }
}