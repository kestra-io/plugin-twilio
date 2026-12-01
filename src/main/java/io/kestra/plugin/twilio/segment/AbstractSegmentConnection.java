package io.kestra.plugin.twilio.segment;

import java.io.IOException;
import java.net.URI;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.*;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.HttpClientException;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.plugin.twilio.ProxySupport;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.experimental.SuperBuilder;
import io.kestra.core.models.annotations.PluginProperty;

@SuperBuilder
@Getter
@NoArgsConstructor
public abstract class AbstractSegmentConnection extends Task {
    protected static final ObjectMapper MAPPER = JacksonMapper.ofJson();

    protected static final String BASE_URL = "https://api.segmentapis.com";

    @Schema(
        title = "Segment API token",
        description = "Bearer token for Segment Public API calls; must include Reverse ETL scopes for these tasks"
    )
    @NotNull
    @PluginProperty(group = "main", secret = true)
    protected Property<String> token;

    @Schema(
        title = "Segment API URL",
        description = "Base URL for Segment API requests; defaults to https://api.segmentapis.com"
    )
    @Builder.Default
    @PluginProperty(group = "advanced")
    protected Property<String> uri = Property.ofValue(BASE_URL);

    @Schema(
        title = "Proxy",
        description = """
            Optional HTTP proxy used for the calls made by this task, with Basic authentication when `username` and `password` are set.
            An explicit proxy takes precedence over system proxy settings.
            Set `type: HTTP` together with `address` and `port`, the default type is `DIRECT`.
            """
    )
    @PluginProperty(group = "advanced")
    protected ProxyConfiguration proxy;

    protected <T> HttpResponse<T> request(RunContext runContext, String method, String path, Object body, Class<T> responseType)
        throws IOException, IllegalVariableEvaluationException, HttpClientException {
        ProxySupport.render(runContext, proxy);

        HttpRequest.HttpRequestBuilder builder = HttpRequest.builder()
            .uri(URI.create(runContext.render(uri).as(String.class).orElse(BASE_URL) + path))
            .method(method)
            .addHeader(
                "Authorization", "Bearer " +
                    runContext.render(token).as(String.class).orElseThrow()
            )
            .addHeader("Content-Type", "application/vnd.segment.v1alpha+json");

        if (body != null) {
            builder.body(HttpRequest.JsonRequestBody.builder().content(body).build());
        }

        try (HttpClient client = new HttpClient(runContext, HttpConfiguration.builder().proxy(proxy).build())) {
            HttpResponse<String> response = client.request(builder.build(), String.class);

            return HttpResponse.<T> builder()
                .status(response.getStatus())
                .headers(response.getHeaders())
                .body(MAPPER.readValue(response.getBody(), responseType))
                .build();
        }
    }
}
