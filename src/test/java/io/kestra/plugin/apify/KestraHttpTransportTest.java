package io.kestra.plugin.apify;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.apify.client.http.HttpTimeoutException;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;

import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.http.client.configurations.HttpConfiguration.LoggingType;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.executions.LogEntry;
import io.kestra.core.models.property.Property;
import io.kestra.core.queues.QueueFactoryInterface;
import io.kestra.core.queues.QueueInterface;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.apify.dataset.GetLastRun;

import jakarta.inject.Inject;
import jakarta.inject.Named;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
@WireMockTest
class KestraHttpTransportTest {
    @Inject
    private RunContextFactory runContextFactory;

    @Inject
    @Named(QueueFactoryInterface.WORKERTASKLOG_NAMED)
    private QueueInterface<LogEntry> logQueue;

    private KestraHttpTransport transport() throws Exception {
        return new KestraHttpTransport(runContextFactory.of(), null);
    }

    @Test
    void forwardsBodyAndHeadersAndReturnsTheResponse(WireMockRuntimeInfo wm) throws Exception {
        stubFor(post(urlPathEqualTo("/echo")).willReturn(aResponse().withStatus(201).withHeader("X-Reply", "yes").withBody("{\"ok\":true}")));
        var payload = "{\"héllo\":\"wörld\"}";

        var request = HttpRequest.newBuilder(URI.create(wm.getHttpBaseUrl() + "/echo"))
            .header("Content-Type", "application/json; charset=UTF-8")
            .header("Authorization", "Bearer t0ken")
            .header("x-apify-integration-platform", "kestra")
            .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
            .build();

        try (var transport = transport()) {
            var response = transport.sendAsync(request).get(10, TimeUnit.SECONDS);

            assertThat(response.statusCode(), is(201));
            assertThat(new String(response.body(), StandardCharsets.UTF_8), is("{\"ok\":true}"));
            assertThat(response.headers().firstValue("X-Reply").orElse(null), is("yes"));
        }

        verify(
            postRequestedFor(urlPathEqualTo("/echo"))
                .withRequestBody(equalTo(payload))
                .withHeader("Content-Type", equalTo("application/json; charset=UTF-8"))
                .withHeader("Authorization", equalTo("Bearer t0ken"))
                .withHeader("x-apify-integration-platform", equalTo("kestra"))
        );
    }

    @Test
    void returnsErrorStatusesAsResponses(WireMockRuntimeInfo wm) throws Exception {
        stubFor(get(urlPathEqualTo("/missing")).willReturn(aResponse().withStatus(404).withBody("{\"error\":\"nope\"}")));
        stubFor(get(urlPathEqualTo("/broken")).willReturn(aResponse().withStatus(500)));

        try (var transport = transport()) {
            var notFound = transport.sendAsync(getRequest(wm, "/missing")).get(10, TimeUnit.SECONDS);
            var failed = transport.sendAsync(getRequest(wm, "/broken")).get(10, TimeUnit.SECONDS);

            assertThat(notFound.statusCode(), is(404));
            assertThat(new String(notFound.body(), StandardCharsets.UTF_8), is("{\"error\":\"nope\"}"));
            assertThat(failed.statusCode(), is(500));
            assertThat(failed.body().length, is(0));
        }
    }

    @Test
    void failsWithAnHttpTimeoutWhenTheServerIsTooSlow(WireMockRuntimeInfo wm) throws Exception {
        stubFor(get(urlPathEqualTo("/slow")).willReturn(aResponse().withFixedDelay(3000).withStatus(200)));

        var request = HttpRequest.newBuilder(URI.create(wm.getHttpBaseUrl() + "/slow")).timeout(Duration.ofMillis(300)).GET().build();

        try (var transport = transport()) {
            var failure = assertThrows(ExecutionException.class, () -> transport.sendAsync(request).get(10, TimeUnit.SECONDS));

            assertThat(failure.getCause(), instanceOf(HttpTimeoutException.class));
        }
    }

    @Test
    void neverLogsTheApiTokenEvenWhenRequestHeaderLoggingIsRequested(WireMockRuntimeInfo wm) throws Exception {
        stubFor(get(urlPathEqualTo("/logged")).willReturn(aResponse().withStatus(200).withHeader("X-Log-Marker", "done").withBody("ok")));
        var options = HttpConfiguration.builder()
            .logs(new LoggingType[]{LoggingType.REQUEST_HEADERS, LoggingType.RESPONSE_HEADERS})
            .build();
        var runContext = TestsUtils.mockRunContext(
            runContextFactory,
            GetLastRun.builder().id("log-" + IdUtils.create()).type(GetLastRun.class.getName()).apiToken(Property.ofValue("unused")).actorId(Property.ofValue("a")).build(),
            Map.of()
        );
        var taskRunId = ((Map<?, ?>) runContext.getVariables().get("taskrun")).get("id");
        var captured = new CopyOnWriteArrayList<String>();
        var cancel = logQueue.receive(either -> {
            var entry = either.getLeft();
            if (entry != null && taskRunId.equals(entry.getTaskRunId())) {
                captured.add(entry.getMessage());
            }
        });

        try {
            var request = HttpRequest.newBuilder(URI.create(wm.getHttpBaseUrl() + "/logged")).header("Authorization", "Bearer s3cr3t-token").GET().build();
            try (var transport = new KestraHttpTransport(runContext, options)) {
                transport.sendAsync(request).get(10, TimeUnit.SECONDS);
            }

            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (captured.stream().noneMatch(line -> line.contains("X-Log-Marker")) && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertThat(captured.stream().anyMatch(line -> line.contains("X-Log-Marker")), is(true));
            assertThat(captured.stream().noneMatch(line -> line.contains("Bearer") || line.contains("s3cr3t-token")), is(true));
        } finally {
            cancel.run();
        }
    }

    @Test
    void returnsRedirectsAsIsWhenAskedNotToFollowThem(WireMockRuntimeInfo wm) throws Exception {
        stubFor(get(urlPathEqualTo("/moved")).willReturn(aResponse().withStatus(302).withHeader("Location", wm.getHttpBaseUrl() + "/target")));
        stubFor(get(urlPathEqualTo("/target")).willReturn(aResponse().withStatus(200).withBody("target")));

        try (var transport = transport()) {
            var notFollowed = transport.sendAsync(getRequest(wm, "/moved"), false).get(10, TimeUnit.SECONDS);
            var followed = transport.sendAsync(getRequest(wm, "/moved"), true).get(10, TimeUnit.SECONDS);

            assertThat(notFollowed.statusCode(), is(302));
            assertThat(notFollowed.headers().firstValue("Location").orElse(null), is(wm.getHttpBaseUrl() + "/target"));
            assertThat(followed.statusCode(), is(200));
        }
    }

    @Test
    void streamsTheBufferedBody(WireMockRuntimeInfo wm) throws Exception {
        stubFor(get(urlPathEqualTo("/stream")).willReturn(aResponse().withStatus(200).withBody("line")));

        try (var transport = transport()) {
            var response = transport.sendStreamingAsync(getRequest(wm, "/stream")).get(10, TimeUnit.SECONDS);

            assertThat(new String(response.body().readAllBytes(), StandardCharsets.UTF_8), is("line"));
        }
    }

    private static HttpRequest getRequest(WireMockRuntimeInfo wm, String path) {
        return HttpRequest.newBuilder(URI.create(wm.getHttpBaseUrl() + path)).GET().build();
    }
}
