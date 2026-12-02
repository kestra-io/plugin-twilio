package io.kestra.plugin.twilio;

import java.io.IOException;
import java.net.Proxy;
import java.util.Optional;
import java.util.regex.Pattern;

import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.HttpHost;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;

import com.fasterxml.jackson.core.JacksonException;
import com.twilio.exception.ApiConnectionException;
import com.twilio.http.HttpClient;
import com.twilio.http.NetworkHttpClient;
import com.twilio.http.Request;
import com.twilio.http.Response;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.runners.RunContext;

// Applies a ProxyConfiguration to the Twilio SDK (HttpClient 5) and SendGrid SDK (HttpClient 4) clients.
public final class ProxySupport {
    private static final Pattern PROXY_AUTH_STATUS = Pattern.compile("HTTP/\\d(\\.\\d)? 407\\b");
    private static final int MAX_CONNECTIONS_PER_ROUTE = 20;
    private static final int MAX_CONNECTIONS_TOTAL = 100;

    private ProxySupport() {
    }

    /** Rendered proxy settings, {@code toString} never exposes the credentials. */
    public record Rendered(Proxy.Type type, String host, int port, String username, String password) {
        public boolean hasCredentials() {
            return username != null;
        }

        public String endpoint() {
            return host + ":" + port;
        }

        @Override
        public String toString() {
            return "Rendered[type=" + type + ", endpoint=" + endpoint() + "]";
        }
    }

    /** Fails fast on an invalid proxy configuration; the rendered result is not needed. */
    public static void validate(RunContext runContext, ProxyConfiguration proxy) throws IllegalVariableEvaluationException {
        render(runContext, proxy);
    }

    /** Empty when no proxy applies: like core, an empty address means no proxy. */
    public static Optional<Rendered> render(RunContext runContext, ProxyConfiguration proxy) throws IllegalVariableEvaluationException {
        if (proxy == null) {
            return Optional.empty();
        }

        var rAddress = runContext.render(proxy.getAddress()).as(String.class).filter(value -> !value.isEmpty());
        if (rAddress.isEmpty()) {
            return Optional.empty();
        }

        var rType = runContext.render(proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);
        if (rType == Proxy.Type.DIRECT) {
            throw new IllegalArgumentException("proxy.address is set but proxy.type is DIRECT (the default), set `type: HTTP` to use the proxy");
        }

        var rPort = runContext.render(proxy.getPort()).as(Integer.class)
            .orElseThrow(() -> new IllegalArgumentException("proxy.port is required when proxy.address is set"));
        var rUsername = runContext.render(proxy.getUsername()).as(String.class).orElse(null);
        var rPassword = runContext.render(proxy.getPassword()).as(String.class).orElse(null);
        if ((rUsername == null) != (rPassword == null)) {
            throw new IllegalArgumentException("proxy.username and proxy.password must be set together");
        }

        return Optional.of(new Rendered(rType, rAddress.get(), rPort, rUsername, rPassword));
    }

    /** Like {@link #render}, for the SDK clients which only speak to HTTP proxies. */
    public static Optional<Rendered> renderHttpOnly(RunContext runContext, ProxyConfiguration proxy) throws IllegalVariableEvaluationException {
        var rendered = render(runContext, proxy);
        if (rendered.isPresent() && rendered.get().type() != Proxy.Type.HTTP) {
            throw new IllegalArgumentException("proxy.type %s is not supported by this task, only HTTP proxies are".formatted(rendered.get().type()));
        }

        return rendered;
    }

    /** HttpClient 5 builder for the Twilio SDK, keeping the SDK's default timeouts and pool sizes. */
    public static HttpClientBuilder hc5Builder(Rendered proxy) {
        var host = new HttpHost(proxy.host(), proxy.port());
        var builder = HttpClientBuilder.create()
            .setProxy(host)
            .setDefaultRequestConfig(HttpClient.DEFAULT_REQUEST_CONFIG)
            .setConnectionManager(
                PoolingHttpClientConnectionManagerBuilder.create()
                    .setDefaultSocketConfig(HttpClient.DEFAULT_SOCKET_CONFIG)
                    .setMaxConnPerRoute(MAX_CONNECTIONS_PER_ROUTE)
                    .setMaxConnTotal(MAX_CONNECTIONS_TOTAL)
                    .build()
            );

        if (proxy.hasCredentials()) {
            var provider = new BasicCredentialsProvider();
            provider.setCredentials(
                new AuthScope(proxy.host(), proxy.port()),
                new UsernamePasswordCredentials(proxy.username(), proxy.password().toCharArray())
            );
            builder.setDefaultCredentialsProvider(provider);
        }

        return builder;
    }

    public static ProxiedNetworkHttpClient twilioClient(Rendered proxy) {
        return new ProxiedNetworkHttpClient(hc5Builder(proxy), proxy);
    }

    /** Closes its connection pool, and surfaces the 407 the SDK would otherwise hand to its JSON parser. */
    public static final class ProxiedNetworkHttpClient extends NetworkHttpClient implements AutoCloseable {
        private final Rendered proxy;

        private ProxiedNetworkHttpClient(HttpClientBuilder builder, Rendered proxy) {
            super(builder);
            this.proxy = proxy;
        }

        @Override
        public Response makeRequest(Request request) {
            var response = super.makeRequest(request);
            if (response.getStatusCode() == 407) {
                throw new ProxyAuthenticationException(authenticationFailed(proxy));
            }

            return response;
        }

        @Override
        public void close() throws IOException {
            client.close();
        }
    }

    private static final class ProxyAuthenticationException extends ApiConnectionException {
        private ProxyAuthenticationException(String message) {
            super(message);
        }
    }

    /** HttpClient 4 client for the SendGrid SDK. */
    public static CloseableHttpClient hc4Client(Rendered proxy) {
        var builder = HttpClients.custom()
            .setProxy(new org.apache.http.HttpHost(proxy.host(), proxy.port()));

        if (proxy.hasCredentials()) {
            var provider = new org.apache.http.impl.client.BasicCredentialsProvider();
            provider.setCredentials(
                new org.apache.http.auth.AuthScope(proxy.host(), proxy.port()),
                new org.apache.http.auth.UsernamePasswordCredentials(proxy.username(), proxy.password())
            );
            builder.setDefaultCredentialsProvider(provider);
        }

        return builder.build();
    }

    public static String authenticationFailed(Rendered proxy) {
        return "proxy authentication failed (407) on %s, check proxy.username and proxy.password".formatted(proxy.endpoint());
    }

    /** Actionable message for a failed call made through the proxy, without any credential. */
    public static String failureMessage(Rendered proxy, Throwable failure) {
        for (var cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ProxyAuthenticationException || (cause.getMessage() != null && PROXY_AUTH_STATUS.matcher(cause.getMessage()).find())) {
                return authenticationFailed(proxy);
            }
        }

        return "call through proxy %s failed: %s".formatted(proxy.endpoint(), failure.getMessage());
    }

    public static boolean hasIoCause(Throwable failure) {
        for (var cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof JacksonException) {
                return false;
            }

            if (cause instanceof IOException) {
                return true;
            }
        }

        return false;
    }
}
