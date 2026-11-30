package io.kestra.plugin.apify;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient.Version;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.net.ssl.SSLSession;

import org.apache.hc.client5.http.ConnectTimeoutException;

import com.apify.client.http.HttpTimeoutException;
import com.apify.client.http.HttpTransport;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.http.client.configurations.HttpConfiguration.LoggingType;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;

/** Sends the SDK traffic through the Kestra {@link HttpClient}: the JDK client cannot do Basic proxy auth on HTTPS tunnels. */
final class KestraHttpTransport implements HttpTransport, AutoCloseable {
    private static final Set<String> RESTRICTED_HEADERS = Set.of("content-length", "host", "connection", "content-type");

    private static final String PROXY_CREDENTIALS_MESSAGE = "The proxy rejected the credentials (407 Proxy Authentication Required), check `options.proxy` username and password";

    private static final String TUNNEL_REFUSED_MESSAGE = "Received HTTP %d without an Apify error body through the proxy, the proxy probably refused the connection to Apify, check `options.proxy` and the proxy access rules. Response: %s";

    private final RunContext runContext;
    private final boolean proxied;
    private final HttpConfiguration followingConfiguration;
    private final HttpConfiguration nonFollowingConfiguration;
    private final HttpClient followingClient;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable ->
    {
        var thread = new Thread(runnable, "apify-request-timeout");
        thread.setDaemon(true);
        return thread;
    });
    private HttpClient nonFollowingClient;

    KestraHttpTransport(RunContext runContext, HttpConfiguration options) throws IllegalVariableEvaluationException {
        this.runContext = runContext;
        this.proxied = options != null && options.getProxy() != null
            && runContext.render(options.getProxy().getAddress()).as(String.class).filter(address -> !address.isBlank()).isPresent();
        this.followingConfiguration = configuration(options, options == null ? null : options.getFollowRedirects());
        this.nonFollowingConfiguration = configuration(options, Property.ofValue(false));
        this.followingClient = new HttpClient(runContext, followingConfiguration);
    }

    /** Copies field by field: toBuilder() replays the deprecated proxy fields and wipes the proxy address. */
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
                .logs(withoutRequestHeaders(options.getLogs()))
                .enabledTcpExtendedKeepAlive(options.getEnabledTcpExtendedKeepAlive())
                .defaultCharset(options.getDefaultCharset());
        }

        return builder.build();
    }

    /** The core client logs request headers verbatim, which would print the Bearer token. */
    private static LoggingType[] withoutRequestHeaders(LoggingType[] logs) {
        return logs == null ? null : Arrays.stream(logs).filter(type -> type != LoggingType.REQUEST_HEADERS).toArray(LoggingType[]::new);
    }

    @Override
    public CompletableFuture<HttpResponse<byte[]>> sendAsync(HttpRequest request) {
        return sendAsync(request, true);
    }

    @Override
    public CompletableFuture<HttpResponse<byte[]>> sendAsync(HttpRequest request, boolean followRedirects) {
        var result = new CompletableFuture<HttpResponse<byte[]>>();
        var task = executor.submit(() ->
        {
            try {
                result.complete(execute(request, followRedirects));
            } catch (Throwable failure) {
                result.completeExceptionally(mapFailure(failure));
            }
        });

        var timeout = request.timeout();
        if (timeout.isPresent()) {
            var limit = timeout.get().toMillis();
            var timer = scheduler.schedule(
                () -> result.completeExceptionally(
                    new HttpTimeoutException(
                        "Apify request timed out after %d ms, raise `options.timeout.readIdleTimeout` if the API is slow".formatted(limit),
                        new TimeoutException()
                    )
                ),
                limit,
                TimeUnit.MILLISECONDS
            );
            result.whenComplete((response, failure) -> timer.cancel(false));
        }

        // interrupting the virtual thread closes the Apache socket, so a timed out or cancelled call stops running
        result.whenComplete((response, failure) ->
        {
            if (failure != null) {
                task.cancel(true);
            }
        });
        return result;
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
        scheduler.shutdownNow();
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
                    throw new UncheckedIOException(e);
                }
            });

            var response = captured[0];
            var status = response.getStatus().getCode();
            if (status == 407) {
                return proxyError(request, 407, "proxy-authentication-required", PROXY_CREDENTIALS_MESSAGE);
            }
            var bytes = body.toByteArray();
            if (isTunnelRefusal(request, status, bytes)) {
                return proxyError(request, status, "proxy-tunnel-refused", TUNNEL_REFUSED_MESSAGE.formatted(status, excerpt(bytes)));
            }
            return new BufferedResponse<>(status, request, response.getHeaders(), bytes);
        } catch (Exception e) {
            if (e instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new CompletionException(e);
        }
    }

    /** Apache hands a refused CONNECT back as a plain response, which only differs from an Apify error by its missing JSON error body. */
    private boolean isTunnelRefusal(HttpRequest request, int status, byte[] body) {
        return proxied
            && !"HEAD".equals(request.method())
            && "https".equalsIgnoreCase(request.uri().getScheme())
            && status >= 400 && status < 500 && status != 429
            && !new String(body, StandardCharsets.UTF_8).contains("\"error\"");
    }

    private static String excerpt(byte[] body) {
        var text = new String(body, StandardCharsets.UTF_8).replaceAll("\\s+", " ").strip();
        if (text.isEmpty()) {
            return "(empty body)";
        }
        return text.length() > 200 ? text.substring(0, 200) + "..." : text;
    }

    /** A synthetic Apify-style error response: a transport exception would be retried by the SDK, a 4xx is not. */
    private static HttpResponse<byte[]> proxyError(HttpRequest request, int status, String type, String message) {
        byte[] body;
        try {
            body = JacksonMapper.ofJson().writeValueAsBytes(Map.of("error", Map.of("type", type, "message", message)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        var headers = HttpHeaders.of(Map.of("Content-Type", List.of("application/json")), (name, value) -> true);
        return new BufferedResponse<>(status, request, headers, body);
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
            return new HttpTimeoutException("Apify request timed out (connect or read idle limit reached), check `options.timeout`", timeout);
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
