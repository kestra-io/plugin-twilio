package io.kestra.plugin.twilio.notify;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.HttpResponse;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.VoidOutput;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.plugin.twilio.AbstractTwilioConnection;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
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
    title = "Send a Twilio Notify message",
    description = "Post a payload to the Twilio Notify API using the provided service URL with Account SID/Auth Token basic auth. Use in `errors` handlers for flow-level alerts; for Flow-triggered execution summaries, prefer TwilioExecution. See the <a href=\"https://www.twilio.com/docs/notify/send-notifications#sending-notifications\">Twilio documentation</a> for payload details."
)
@Plugin(
    examples = {
        @Example(
            title = "Send a Twilio notification on a failed flow execution.",
            full = true,
            code = """
                id: unreliable_flow
                namespace: company.team

                tasks:
                  - id: fail
                    type: io.kestra.plugin.scripts.shell.Commands
                    runner: PROCESS
                    commands:
                      - exit 1

                errors:
                  - id: alert_on_failure
                    type: io.kestra.plugin.twilio.notify.TwilioAlert
                    url: "{{ secret('TWILIO_NOTIFICATION_URL') }}" # https://notify.twilio.com/v1/Services/ISXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX/Notifications
                    accountSID: "{{ secret('TWILIO_ACCOUNT_SID') }}"
                    authToken: "{{ secret('TWILIO_AUTH_TOKEN') }}"
                    payload: |
                      {
                        "identity": "0000001"
                      }
                """
        ),
        @Example(
            title = "Send a Twilio message via incoming notification API.",
            full = true,
            code = """
                id: twilio_alert
                namespace: company.team

                tasks:
                  - id: send_twilio_message
                    type: io.kestra.plugin.twilio.notify.TwilioAlert
                    url: "{{ secret('TWILIO_NOTIFICATION_URL') }}"
                    accountSID: "{{ secret('TWILIO_ACCOUNT_SID') }}"
                    authToken: "{{ secret('TWILIO_AUTH_TOKEN') }}"
                    payload: |
                      {
                        "identity": "0000001"
                      }
                """
        ),
    },
    aliases = "io.kestra.plugin.notifications.twilio.TwilioAlert"
)
public class TwilioAlert extends AbstractTwilioConnection implements io.kestra.core.models.tasks.RunnableTask<VoidOutput> {

    @Schema(
        title = "Twilio Notify service URL",
        description = "Format: https://notify.twilio.com/v1/Services/ISXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX/Notifications"
    )
    @PluginProperty(dynamic = true, group = "connection")
    @NotBlank
    protected String url;

    @Schema(
        title = "Notify payload body",
        description = "Raw JSON payload sent to Twilio; overrides templated fields when provided"
    )
    @PluginProperty(group = "advanced")
    protected Property<String> payload;

    @Schema(
        title = "Twilio Account SID",
        description = "Used with `authToken` for HTTP basic authentication"
    )
    @NotBlank
    @PluginProperty(dynamic = true, group = "advanced")
    protected String accountSID;

    @Schema(
        title = "Twilio Auth Token",
        description = "Secret token paired with the Account SID; store as a secret"
    )
    @NotBlank
    @PluginProperty(secret = true, dynamic = true, group = "connection")
    protected String authToken;

    @Override
    public VoidOutput run(RunContext runContext) throws Exception {
        String url = runContext.render(this.url);

        try (HttpClient client = new HttpClient(runContext, super.httpClientConfigurationWithOptions(runContext))) {
            String payload = runContext.render(this.payload).as(String.class).orElse(null);
            String authHeader = Base64.getEncoder().encodeToString(
                (runContext.render(accountSID) + ":" + runContext.render(authToken)).getBytes(StandardCharsets.UTF_8)
            );

            runContext.logger().debug("Send Twilio notification: {}", payload);
            HttpRequest.HttpRequestBuilder requestBuilder = createRequestBuilder(runContext)
                .addHeader("Content-Type", "application/x-www-form-urlencoded")
                .addHeader("Authorization", "Basic " + authHeader)
                .uri(URI.create(url))
                .method("POST")
                .body(
                    HttpRequest.UrlEncodedRequestBody.builder()
                        .content(JacksonMapper.toMap(payload))
                        .build()
                );

            HttpRequest request = requestBuilder.build();

            HttpResponse<String> response = client.request(request, String.class);

            runContext.logger().debug("Response: {}", response.getBody());

            if (response.getStatus().getCode() == 200) {
                runContext.logger().info("Request succeeded");
            }
        }
        return null;
    }
}
