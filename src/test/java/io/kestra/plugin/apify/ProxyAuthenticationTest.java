package io.kestra.plugin.apify;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.http.client.configurations.SslOptions;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import io.kestra.plugin.apify.dataset.GetLastRun;

import jakarta.inject.Inject;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** JDK client cannot answer a Basic 407 on an HTTPS tunnel, so the target is a self-signed HTTPS stub. */
@KestraTest
@Execution(ExecutionMode.SAME_THREAD)
class ProxyAuthenticationTest {
    private static final String USERNAME = "kestra";
    private static final String PASSWORD = "s3cret";
    private static final String RUN_JSON = """
        {"data":{"id":"run1","actId":"act1","userId":"u1","status":"SUCCEEDED","statusMessage":"done",
         "startedAt":"2024-01-01T00:00:00.000Z","finishedAt":"2024-01-01T00:05:00.000Z"}}
        """;

    private static final List<String> stubAuthorizations = new CopyOnWriteArrayList<>();
    private static final List<String> connectTargets = new CopyOnWriteArrayList<>();
    private static final List<String> connectCredentials = new CopyOnWriteArrayList<>();

    private static HttpsServer stub;
    private static ServerSocket proxySocket;
    private static volatile boolean proxyRunning = true;
    private static volatile int connectRefusalStatus = 0;

    @Inject
    private RunContextFactory runContextFactory;

    @BeforeAll
    static void start() throws Exception {
        var keyStore = KeyStore.getInstance("PKCS12");
        try (var in = ProxyAuthenticationTest.class.getResourceAsStream("/test-stub-keystore.p12")) {
            keyStore.load(in, "changeit".toCharArray());
        }
        var keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keyStore, "changeit".toCharArray());
        var sslContext = SSLContext.getInstance("TLS");
        sslContext.init(keyManagers.getKeyManagers(), null, null);

        stub = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.setHttpsConfigurator(new HttpsConfigurator(sslContext));
        stub.createContext("/v2/actors/act1/runs/last", exchange ->
        {
            stubAuthorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            var body = RUN_JSON.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        stub.createContext("/v2/actors/missing/runs/last", exchange ->
        {
            var body = "{\"error\":{\"type\":\"record-not-found\",\"message\":\"Actor was not found\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(404, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        stub.createContext("/v2/head-check", exchange ->
        {
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        stub.start();

        proxySocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.startVirtualThread(ProxyAuthenticationTest::acceptLoop);

        System.setProperty("apify.api.base.url", "https://localhost:" + stub.getAddress().getPort() + "/v2");
    }

    @AfterAll
    static void stop() throws IOException {
        System.clearProperty("apify.api.base.url");
        proxyRunning = false;
        proxySocket.close();
        stub.stop(0);
    }

    @Test
    void wrongProxyPasswordFailsFastWithAHintOnOptionsProxy() {
        connectTargets.clear();
        connectCredentials.clear();
        var task = GetLastRun.builder()
            .id("proxy-" + IdUtils.create())
            .type(GetLastRun.class.getName())
            .apiToken(Property.ofValue("t0ken"))
            .actorId(Property.ofValue("act1"))
            .options(proxyOptions("wrong-password"))
            .build();

        var start = System.nanoTime();
        var failure = assertThrows(Exception.class, () -> task.run(runContextFactory.of()));
        var elapsed = Duration.ofNanos(System.nanoTime() - start);

        assertThat(elapsed.compareTo(Duration.ofSeconds(5)) < 0, is(true));
        assertThat(allMessages(failure), containsString("options.proxy"));
        assertThat(allMessages(failure), not(containsString("wrong-password")));
        assertThat(connectCredentials.stream().filter(Objects::nonNull).count(), lessThanOrEqualTo(1L));
    }

    @Test
    void proxyRefusingTheTunnelWith403FailsFast() {
        connectRefusalStatus = 403;
        try {
            var task = GetLastRun.builder()
                .id("proxy-" + IdUtils.create())
                .type(GetLastRun.class.getName())
                .apiToken(Property.ofValue("t0ken"))
                .actorId(Property.ofValue("act1"))
                .options(proxyOptions(PASSWORD))
                .build();

            var start = System.nanoTime();
            var failure = assertThrows(Exception.class, () -> task.run(runContextFactory.of()));

            assertThat(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(5)) < 0, is(true));
            assertThat(allMessages(failure), containsString("options.proxy"));
            assertThat(allMessages(failure), containsString("403"));
        } finally {
            connectRefusalStatus = 0;
        }
    }

    @Test
    void apifyNotFoundThroughTheProxyIsNotReportedAsAProxyProblem() {
        var task = GetLastRun.builder()
            .id("proxy-" + IdUtils.create())
            .type(GetLastRun.class.getName())
            .apiToken(Property.ofValue("t0ken"))
            .actorId(Property.ofValue("missing"))
            .options(proxyOptions(PASSWORD))
            .build();

        var failure = assertThrows(IllegalStateException.class, () -> task.run(runContextFactory.of()));

        assertThat(failure.getMessage(), containsString("no runs"));
        assertThat(allMessages(failure), not(containsString("options.proxy")));
    }

    @Test
    void headRequestsAreNeverRelabelledAsProxyRefusals() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("https://localhost:" + stub.getAddress().getPort() + "/v2/head-check"))
            .method("HEAD", HttpRequest.BodyPublishers.noBody())
            .build();

        try (var transport = new KestraHttpTransport(runContextFactory.of(), proxyOptions(PASSWORD))) {
            var response = transport.sendAsync(request).get(10, TimeUnit.SECONDS);

            assertThat(response.statusCode(), is(401));
            assertThat(response.body().length, is(0));
        }
    }

    private static String allMessages(Throwable failure) {
        var messages = new StringBuilder();
        for (var current = failure; current != null; current = current.getCause()) {
            messages.append(current.getMessage()).append(' ');
        }
        return messages.toString();
    }

    private static HttpConfiguration proxyOptions(String password) {
        return HttpConfiguration.builder()
            .proxy(
                ProxyConfiguration.builder()
                    .type(Property.ofValue(Proxy.Type.HTTP))
                    .address(Property.ofValue("localhost"))
                    .port(Property.ofValue(proxySocket.getLocalPort()))
                    .username(Property.ofValue(USERNAME))
                    .password(Property.ofValue(password))
                    .build()
            )
            .ssl(SslOptions.builder().insecureTrustAllCertificates(Property.ofValue(true)).build())
            .build();
    }

    @Test
    void sdkTaskAuthenticatesAgainstTheProxyForAnHttpsTarget() throws Exception {
        var options = proxyOptions(PASSWORD);

        var run = GetLastRun.builder()
            .id("proxy-" + IdUtils.create())
            .type(GetLastRun.class.getName())
            .apiToken(Property.ofValue("t0ken"))
            .actorId(Property.ofValue("act1"))
            .options(options)
            .build()
            .run(runContextFactory.of());

        assertThat(run.getId(), is("run1"));
        assertThat(stubAuthorizations, contains("Bearer t0ken"));
        assertThat(connectTargets, hasItem("localhost:" + stub.getAddress().getPort()));
        var expected = "Basic " + Base64.getEncoder().encodeToString((USERNAME + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
        assertThat(connectCredentials, hasItem(expected));
    }

    private static void acceptLoop() {
        while (proxyRunning) {
            try {
                var client = proxySocket.accept();
                Thread.startVirtualThread(() -> serve(client));
            } catch (IOException e) {
                return;
            }
        }
    }

    private static void serve(Socket client) {
        try (client) {
            var in = client.getInputStream();
            var out = client.getOutputStream();
            while (true) {
                var head = readHead(in);
                if (head == null) {
                    return;
                }
                var lines = head.split("\r\n");
                var parts = lines[0].split(" ");
                String credentials = null;
                for (var line : lines) {
                    if (line.regionMatches(true, 0, "Proxy-Authorization:", 0, 20)) {
                        credentials = line.substring(20).strip();
                    }
                }

                var authorized = credentials != null
                    && credentials.equals("Basic " + Base64.getEncoder().encodeToString((USERNAME + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8)));
                if (parts[0].equals("CONNECT")) {
                    connectTargets.add(parts[1]);
                    connectCredentials.add(credentials);
                }

                if (parts[0].equals("CONNECT") && connectRefusalStatus != 0) {
                    out.write(("HTTP/1.1 " + connectRefusalStatus + " Forbidden\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    return;
                }

                if (!parts[0].equals("CONNECT") || !authorized) {
                    out.write("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"test\"\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    continue;
                }

                var hostPort = parts[1].split(":");
                try (var upstream = new Socket(hostPort[0], Integer.parseInt(hostPort[1]))) {
                    out.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    var pump = Thread.startVirtualThread(() -> pipe(client, upstream));
                    pipe(upstream, client);
                    pump.join();
                }
                return;
            }
        } catch (Exception e) {
            // the client closing the tunnel ends the connection
        }
    }

    private static void pipe(Socket from, Socket to) {
        try {
            from.getInputStream().transferTo(to.getOutputStream());
        } catch (IOException ignored) {
            // peer closed
        } finally {
            try {
                to.shutdownOutput();
            } catch (IOException ignored) {
                // already closed
            }
        }
    }

    private static String readHead(InputStream in) throws IOException {
        var buffer = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            buffer.write(b);
            var size = buffer.size();
            if (size >= 4) {
                var bytes = buffer.toByteArray();
                if (bytes[size - 4] == '\r' && bytes[size - 3] == '\n' && bytes[size - 2] == '\r' && bytes[size - 1] == '\n') {
                    return buffer.toString(StandardCharsets.US_ASCII);
                }
            }
        }
        return null;
    }
}
