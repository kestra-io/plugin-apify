package io.kestra.plugin.apify.actor;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.apify.client.actor.ActorStartOptions;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.apify.ApifyConnection;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Start an Apify actor run",
    description = "Triggers an Apify actor with optional input and run caps, adding query parameters only when set. Returns the run detail from Apify."
)
@Plugin(
    examples = {
        @Example(
            title = "Run an Apify actor with input.",
            full = true,
            code = """
                 id: run_actor
                 namespace: company.team

                 tasks:
                   - id: run_actor
                     type: io.kestra.plugin.apify.actor.Run
                     actorId: GdWCkxBtKWOsKjdch
                     maxItems: 1
                     apiToken: "{{ secret('APIFY_API_TOKEN') }}"
                     input:
                       excludePinnedPosts: false
                       hashtags: ["fyp"]
                       resultsPerPage: 2
                """
        ),
        @Example(
            title = "Run an Apify actor through an authenticated HTTP proxy.",
            full = true,
            code = """
                id: run_actor_behind_proxy
                namespace: company.team

                tasks:
                  - id: run_actor
                    type: io.kestra.plugin.apify.actor.Run
                    actorId: GdWCkxBtKWOsKjdch
                    apiToken: "{{ secret('APIFY_API_TOKEN') }}"
                    options:
                      proxy:
                        type: HTTP
                        address: proxy.example.com
                        port: 3128
                        username: kestra
                        password: "{{ secret('PROXY_PASSWORD') }}"
                """
        )
    }
)
public class Run extends ApifyConnection implements RunnableTask<ActorRun> {
    @Schema(
        title = "Actor ID",
        description = "Actor ID or owner~actor name to execute."
    )
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> actorId;

    @Schema(
        title = "Input",
        description = "JSON payload passed to the actor; omitted when empty so the actor uses its default input."
    )
    @PluginProperty(group = "main")
    private Property<Map<String, Object>> input;

    @Schema(
        title = "Timeout (seconds)",
        description = "Actor run timeout override in seconds; falls back to the actor's default if unset."
    )
    @PluginProperty(group = "execution")
    private Property<Double> requestTimeout;

    @Schema(
        title = "Memory (MB)",
        description = "Memory allocation for the run; must be a power of two between 128 MB and 32768 MB."
    )
    @PluginProperty(group = "execution")
    private Property<MemoryMbytes> memory;

    @Schema(
        title = "Max items",
        description = "Cap number of items returned to control pay-per-result charges."
    )
    @PluginProperty(group = "advanced")
    private Property<Integer> maxItems;

    @Schema(
        title = "Max total charge (USD)",
        description = "Maximum allowed cost for the run; stops charges beyond this ceiling."
    )
    @PluginProperty(group = "destination")
    private Property<Double> maxTotalChargeUsd;

    @Schema(
        title = "Build",
        description = "Build tag or number to run; defaults to the actor's configured build (typically latest)."
    )
    @PluginProperty(group = "advanced")
    private Property<String> build;

    @Schema(
        title = "Wait for finish (seconds)",
        description = "Seconds to wait synchronously for the run to complete (0–60); 0 returns immediately with a transitional status if still running. Maximum is 60 seconds."
    )
    @PluginProperty(group = "execution")
    private Property<@Min(0) @Max(60) Integer> waitForFinish;

    @Schema(
        title = "Webhooks",
        description = "Base64-encoded JSON array describing webhooks for lifecycle events."
    )
    @PluginProperty(group = "advanced", secret = true)
    private Property<String> webhooks;

    private static final Logger log = LoggerFactory.getLogger(Run.class);

    @Override
    public ActorRun run(RunContext runContext) throws Exception {
        String rActorId = runContext.render(this.actorId).as(String.class).orElseThrow(
            () -> new IllegalArgumentException("actorId is required")
        );

        Map<String, Object> rInput = runContext.render(this.input).asMap(String.class, Object.class);

        ActorStartOptions startOptions = new ActorStartOptions();
        runContext.render(this.requestTimeout).as(Double.class).ifPresent(v -> startOptions.timeoutSecs(v.longValue()));
        runContext.render(this.memory).as(MemoryMbytes.class).ifPresent(v -> startOptions.memoryMbytes((long) v.getValue()));
        runContext.render(this.maxItems).as(Integer.class).ifPresent(v -> startOptions.maxItems(v.longValue()));
        runContext.render(this.maxTotalChargeUsd).as(Double.class).ifPresent(startOptions::maxTotalChargeUsd);
        runContext.render(this.build).as(String.class).ifPresent(startOptions::build);
        runContext.render(this.waitForFinish).as(Integer.class).ifPresent(v -> startOptions.waitForFinish(v.longValue()));
        decodedWebhooks(runContext.render(this.webhooks).as(String.class).orElse(null)).ifPresent(startOptions::webhooks);

        try (var sdk = this.apifyClient(runContext)) {
            return asPluginModel(
                sdk.client().actor(rActorId).start(rInput, startOptions).join(),
                ActorRun.class
            );
        }
    }

}
