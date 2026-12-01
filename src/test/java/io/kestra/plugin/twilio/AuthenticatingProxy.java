package io.kestra.plugin.twilio;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-process HTTP proxy answering 407 until it receives the right Basic {@code Proxy-Authorization}. An authenticated
 * CONNECT is recorded and answered 200 before the tunnel is closed, an authenticated plain request gets a canned body.
 */
public final class AuthenticatingProxy implements AutoCloseable {
    private final ServerSocket server;
    private final String expectedAuthorization;
    private final String cannedBody;
    private final AtomicInteger challenges = new AtomicInteger();
    private final List<String> authenticatedRequests = new CopyOnWriteArrayList<>();

    public AuthenticatingProxy(String username, String password) throws IOException {
        this(username, password, "{}");
    }

    public AuthenticatingProxy(String username, String password, String cannedBody) throws IOException {
        this.expectedAuthorization = "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
        this.cannedBody = cannedBody;
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());

        var acceptor = new Thread(this::acceptLoop, "authenticating-proxy");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    public int port() {
        return server.getLocalPort();
    }

    public int challenges() {
        return challenges.get();
    }

    public List<String> authenticatedRequests() {
        return authenticatedRequests;
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                var socket = server.accept();
                var handler = new Thread(() -> handle(socket), "authenticating-proxy-connection");
                handler.setDaemon(true);
                handler.start();
            } catch (IOException e) {
                return;
            }
        }
    }

    private void handle(Socket socket) {
        try (socket) {
            var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
            var out = socket.getOutputStream();

            String requestLine;
            while ((requestLine = reader.readLine()) != null && !requestLine.isEmpty()) {
                String authorization = null;
                String header;
                while ((header = reader.readLine()) != null && !header.isEmpty()) {
                    if (header.toLowerCase().startsWith("proxy-authorization:")) {
                        authorization = header.substring(header.indexOf(':') + 1).trim();
                    }
                }

                if (!expectedAuthorization.equals(authorization)) {
                    challenges.incrementAndGet();
                    out.write("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"test\"\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    continue;
                }

                authenticatedRequests.add(requestLine);
                if (requestLine.startsWith("CONNECT ")) {
                    out.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    return;
                }

                var body = cannedBody.getBytes(StandardCharsets.UTF_8);
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(body);
                out.flush();
            }
        } catch (IOException ignored) {
            // the client closing the connection mid-exchange is expected
        }
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
