package io.kestra.plugin.apify;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient.Version;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.net.ssl.SSLSession;

import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.impl.TunnelRefusedException;

import com.apify.client.http.HttpTimeoutException;
import com.apify.client.http.HttpTransport;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;

/**
 * Sends the Apify SDK traffic through the Kestra {@link HttpClient}, so {@code options} (proxy, SSL, timeouts, logs)
 * applies to the SDK-backed tasks the same way as to the raw HTTP ones. The JDK client cannot do Basic proxy
 * authentication for HTTPS targets without a JVM-wide property change.
 */
final class KestraHttpTransport implements HttpTransport, AutoCloseable {
    private static final Set<String> RESTRICTED_HEADERS = Set.of("content-length", "host", "connection", "content-type");

    private final RunContext runContext;
    private final HttpConfiguration followingConfiguration;
    private final HttpConfiguration nonFollowingConfiguration;
    private final HttpClient followingClient;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private HttpClient nonFollowingClient;

    KestraHttpTransport(RunContext runContext, HttpConfiguration options) throws IllegalVariableEvaluationException {
        this.runContext = runContext;
        this.followingConfiguration = configuration(options, options == null ? null : options.getFollowRedirects());
        this.nonFollowingConfiguration = configuration(options, Property.ofValue(false));
        this.followingClient = new HttpClient(runContext, followingConfiguration);
    }

    /**
     * Copies field by field because HttpConfiguration.toBuilder() replays its deprecated proxy fields through the
     * builder and wipes the proxy address.
     */
    private static HttpConfiguration configuration(HttpConfiguration options, Property<Boolean> followRedirects) {
        var builder = HttpConfiguration.builder()
            .allowFailed(Property.ofValue(true));

        if (followRedirects != null) {
            builder.followRedirects(followRedirects);
        }

        if (options != null) {
            builder.timeout(options.getTimeout())
                .proxy(options.getProxy())
                .ssl(options.getSsl())
                .logs(options.getLogs())
                .enabledTcpExtendedKeepAlive(options.getEnabledTcpExtendedKeepAlive())
                .defaultCharset(options.getDefaultCharset());
        }

        return builder.build();
    }

    @Override
    public CompletableFuture<HttpResponse<byte[]>> sendAsync(HttpRequest request) {
        return sendAsync(request, true);
    }

    @Override
    public CompletableFuture<HttpResponse<byte[]>> sendAsync(HttpRequest request, boolean followRedirects) {
        var future = CompletableFuture.supplyAsync(() -> execute(request, followRedirects), executor);
        var timeout = request.timeout();
        if (timeout.isPresent()) {
            future = future.orTimeout(timeout.get().toMillis(), TimeUnit.MILLISECONDS);
        }
        return future.handle((response, failure) ->
        {
            if (failure == null) {
                return response;
            }
            throw new CompletionException(mapFailure(failure));
        });
    }

    @Override
    public CompletableFuture<HttpResponse<InputStream>> sendStreamingAsync(HttpRequest request) {
        return sendStreamingAsync(request, true);
    }

    @Override
    public CompletableFuture<HttpResponse<InputStream>> sendStreamingAsync(HttpRequest request, boolean followRedirects) {
        return sendAsync(request, followRedirects).thenApply(
            response -> new BufferedResponse<InputStream>(
                response.statusCode(),
                response.request(),
                response.headers(),
                new ByteArrayInputStream(response.body())
            )
        );
    }

    @Override
    public void close() {
        executor.shutdownNow();
        closeQuietly(followingClient);
        synchronized (this) {
            closeQuietly(nonFollowingClient);
        }
    }

    private HttpResponse<byte[]> execute(HttpRequest request, boolean followRedirects) {
        try {
            var kestraRequest = toKestraRequest(request);
            var body = new ByteArrayOutputStream();
            var captured = new io.kestra.core.http.HttpResponse<?>[1];
            clientFor(followRedirects).request(kestraRequest, response ->
            {
                captured[0] = response;
                try (var stream = response.getBody()) {
                    if (stream != null) {
                        stream.transferTo(body);
                    }
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });

            var response = captured[0];
            var status = response.getStatus().getCode();
            if (status == 407) {
                return proxyAuthenticationRequired(request);
            }
            return new BufferedResponse<>(status, request, response.getHeaders(), body.toByteArray());
        } catch (Exception e) {
            if (findCause(e, TunnelRefusedException.class) instanceof TunnelRefusedException tunnel && tunnel.getResponse().getCode() == 407) {
                return proxyAuthenticationRequired(request);
            }
            if (e instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new CompletionException(e);
        }
    }

    /** A synthetic Apify-style error response: a transport exception would be retried by the SDK, a 407 is not. */
    private static HttpResponse<byte[]> proxyAuthenticationRequired(HttpRequest request) {
        var body = """
            {"error":{"type":"proxy-authentication-required","message":"The proxy rejected the credentials (407 Proxy Authentication Required), check `options.proxy` username and password"}}"""
            .getBytes(StandardCharsets.UTF_8);
        var headers = HttpHeaders.of(java.util.Map.of("Content-Type", List.of("application/json")), (name, value) -> true);
        return new BufferedResponse<>(407, request, headers, body);
    }

    private HttpClient clientFor(boolean followRedirects) throws IllegalVariableEvaluationException {
        if (followRedirects) {
            return followingClient;
        }
        synchronized (this) {
            if (nonFollowingClient == null) {
                nonFollowingClient = new HttpClient(runContext, nonFollowingConfiguration);
            }
            return nonFollowingClient;
        }
    }

    private static io.kestra.core.http.HttpRequest toKestraRequest(HttpRequest request) {
        var builder = io.kestra.core.http.HttpRequest.builder()
            .uri(request.uri())
            .method(request.method());

        request.headers().map().forEach((name, values) ->
        {
            if (!RESTRICTED_HEADERS.contains(name.toLowerCase())) {
                values.forEach(value -> builder.addHeader(name, value));
            }
        });

        var publisher = request.bodyPublisher();
        if (publisher.isPresent() && publisher.get().contentLength() != 0) {
            var content = readBody(publisher.get());
            var contentType = request.headers().firstValue("Content-Type").orElse(null);
            var bodyBuilder = io.kestra.core.http.HttpRequest.ByteArrayRequestBody.builder().content(content);
            if (contentType != null) {
                var parts = contentType.split(";");
                bodyBuilder.contentType(parts[0].strip());
                for (var part : parts) {
                    var stripped = part.strip();
                    if (stripped.regionMatches(true, 0, "charset=", 0, 8)) {
                        bodyBuilder.charset(Charset.forName(stripped.substring(8).replace("\"", "")));
                    }
                }
            }
            builder.body(bodyBuilder.build());
        }

        return builder.build();
    }

    private static byte[] readBody(HttpRequest.BodyPublisher publisher) {
        var result = new CompletableFuture<byte[]>();
        publisher.subscribe(new Flow.Subscriber<ByteBuffer>() {
            private final ByteArrayOutputStream out = new ByteArrayOutputStream();

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                var bytes = new byte[item.remaining()];
                item.get(bytes);
                out.writeBytes(bytes);
            }

            @Override
            public void onError(Throwable throwable) {
                result.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                result.complete(out.toByteArray());
            }
        });
        return result.join();
    }

    private static Throwable mapFailure(Throwable failure) {
        var timeout = findCause(failure, TimeoutException.class, SocketTimeoutException.class, ConnectTimeoutException.class);
        if (timeout != null) {
            return new HttpTimeoutException("Request to Apify timed out: " + timeout.getMessage(), timeout);
        }

        return failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
    }

    @SafeVarargs
    private static Throwable findCause(Throwable failure, Class<? extends Throwable>... types) {
        for (var current = failure; current != null; current = current.getCause()) {
            for (var type : types) {
                if (type.isInstance(current)) {
                    return current;
                }
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return null;
    }

    private static void closeQuietly(HttpClient client) {
        if (client == null) {
            return;
        }
        try {
            client.close();
        } catch (IOException ignored) {
            // nothing useful to do on release
        }
    }

    private record BufferedResponse<T>(int statusCode, HttpRequest request, HttpHeaders headers, T body) implements HttpResponse<T> {
        @Override
        public Optional<HttpResponse<T>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return request.uri();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }
    }
}
