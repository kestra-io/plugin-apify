package io.kestra.plugin.apify.dataset;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.apify.ApifyConnection;
import io.kestra.plugin.apify.actor.ActorRun;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Fetch latest actor run",
    description = "Returns the most recent run for the specified actor ID."
)
@Plugin(
    examples = {
        @Example(
            title = "Get details about the last actor run of given actor id.",
            full = true,
            code = """
                id: get_last_run
                namespace: company.team

                tasks:
                  - id: list_runs
                    type: io.kestra.plugin.apify.dataset.GetLastRun
                    apiToken: "{{ secret('APIFY_API_TOKEN') }}"
                    actorId: GdWCkxBtKWOsKjdch
                """
        )
    }
)
public class GetLastRun extends ApifyConnection implements RunnableTask<ActorRun> {
    @Schema(
        title = "Actor ID",
        description = "Apify actor identifier whose last run will be returned."
    )
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> actorId;

    @Override
    public ActorRun run(RunContext runContext) throws Exception {
        String rActorId = runContext.render(this.actorId).as(String.class).orElseThrow(
            () -> new IllegalArgumentException("actorId is required")
        );

        try (var sdk = this.apifyClient(runContext)) {
            var lastRun = sdk.client()
                .actor(rActorId)
                // null status means the last run whatever its outcome, the cast picks the String overload
                .lastRun((String) null)
                .get()
                .join()
                .orElseThrow(() -> new IllegalStateException("Actor %s has no runs".formatted(rActorId)));

            return asPluginModel(lastRun, ActorRun.class);
        }
    }
}
