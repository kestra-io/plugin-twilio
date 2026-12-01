package io.kestra.plugin.twilio;

import java.net.Proxy;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.twilio.http.HttpMethod;
import com.twilio.http.Request;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.plugin.twilio.notify.TwilioAlert;
import io.kestra.plugin.twilio.notify.sms.Send;
import io.kestra.plugin.twilio.segment.reverseetl.Status;
import io.kestra.plugin.twilio.sendgrid.SendGridMailSend;

import jakarta.inject.Inject;

import static io.kestra.plugin.twilio.notify.TwilioStub.ACCOUNT_SID;
import static io.kestra.plugin.twilio.notify.TwilioStub.AUTH_TOKEN;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class ProxyTest {
    private static final String USER = "proxy-user";
    private static final String PASSWORD = "s3cr3t-proxy-pass";

    @Inject
    private RunContextFactory runContextFactory;

    private static ProxyConfiguration proxy(int port, String password) {
        return ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("localhost"))
            .port(Property.ofValue(port))
            .username(Property.ofValue(USER))
            .password(Property.ofValue(password))
            .build();
    }

    private static Send sms(ProxyConfiguration proxy) {
        return Send.builder()
            .id("sms")
            .type(Send.class.getName())
            .accountSID(Property.ofValue(ACCOUNT_SID))
            .authToken(Property.ofValue(AUTH_TOKEN))
            .from(Property.ofValue("+15005550006"))
            .to(Property.ofValue("+15555550100"))
            .body(Property.ofValue("Hello"))
            .proxy(proxy)
            .build();
    }

    private static SendGridMailSend mail(ProxyConfiguration proxy) {
        return SendGridMailSend.builder()
            .id("mail")
            .type(SendGridMailSend.class.getName())
            .sendgridApiKey("SG.test")
            .from("from@example.com")
            .to(java.util.List.of("to@example.com"))
            .subject(Property.ofValue("Hello"))
            .htmlContent(Property.ofValue("<p>Hello</p>"))
            .proxy(proxy)
            .build();
    }

    @Test
    void twilioSdkAnswersTheProxyChallenge() throws Exception {
        try (var proxy = new AuthenticatingProxy(USER, PASSWORD)) {
            var rendered = ProxySupport.renderHttpOnly(runContextFactory.of(Map.of()), proxy(proxy.port(), PASSWORD)).orElseThrow();
            var client = ProxySupport.twilioClient(rendered);

            // the tunnel is closed right after the CONNECT, so the call itself fails once authenticated
            assertThrows(RuntimeException.class, () -> client.makeRequest(new Request(HttpMethod.GET, "https://api.twilio.com/2010-04-01/Accounts")));

            assertThat(proxy.challenges(), is(1));
            assertThat(proxy.authenticatedRequests(), contains(startsWith("CONNECT api.twilio.com:443")));
        }
    }

    @Test
    void smsTaskFailsClearlyOnWrongProxyPassword() throws Exception {
        try (var proxy = new AuthenticatingProxy(USER, PASSWORD)) {
            var task = sms(proxy(proxy.port(), "wrong-password"));

            var exception = assertThrows(RuntimeException.class, () -> task.run(runContextFactory.of(Map.of())));

            assertThat(exception.getMessage(), containsString("proxy authentication failed (407)"));
            assertThat(exception.getMessage(), not(containsString("wrong-password")));
            assertThat(proxy.authenticatedRequests(), empty());
        }
    }

    @Test
    void smsTaskAuthenticatesAgainstTheProxy() throws Exception {
        try (var proxy = new AuthenticatingProxy(USER, PASSWORD)) {
            var task = sms(proxy(proxy.port(), PASSWORD));

            var exception = assertThrows(RuntimeException.class, () -> task.run(runContextFactory.of(Map.of())));

            assertThat(exception.getMessage(), not(containsString("407")));
            assertThat(proxy.authenticatedRequests(), hasItem(startsWith("CONNECT api.twilio.com:443")));
        }
    }

    @Test
    void sendGridAnswersTheProxyChallenge() throws Exception {
        try (var proxy = new AuthenticatingProxy(USER, PASSWORD)) {
            var task = mail(proxy(proxy.port(), PASSWORD));

            var exception = assertThrows(Exception.class, () -> task.run(runContextFactory.of(Map.of())));

            assertThat(exception.getMessage(), not(containsString("407")));
            assertThat(exception.getMessage(), not(containsString(PASSWORD)));
            assertThat(proxy.challenges(), is(1));
            assertThat(proxy.authenticatedRequests(), contains(startsWith("CONNECT api.sendgrid.com:443")));
        }
    }

    @Test
    void sendGridFailsClearlyOnWrongProxyPassword() throws Exception {
        try (var proxy = new AuthenticatingProxy(USER, PASSWORD)) {
            var task = mail(proxy(proxy.port(), "wrong-password"));

            var exception = assertThrows(Exception.class, () -> task.run(runContextFactory.of(Map.of())));

            assertThat(exception.getMessage(), containsString("proxy authentication failed (407)"));
            assertThat(exception.getMessage(), not(containsString("wrong-password")));
            assertThat(proxy.authenticatedRequests(), empty());
        }
    }

    @Test
    void segmentRequestGoesThroughTheProxy() throws Exception {
        var body = """
            {"data":{"reverseETLSyncStatus":{"syncId":"sync-456","syncStatus":"SUCCESS"}}}
            """;
        try (var proxy = new AuthenticatingProxy(USER, PASSWORD, body)) {
            var task = Status.builder()
                .id("status")
                .type(Status.class.getName())
                .token(Property.ofValue("test-token"))
                .modelId(Property.ofValue("model-123"))
                .syncId(Property.ofValue("sync-456"))
                .uri(Property.ofValue("http://segment.invalid"))
                .proxy(proxy(proxy.port(), PASSWORD))
                .build();

            var output = task.run(runContextFactory.of(Map.of()));

            assertThat(output.getStatus().getStatus(), is("SUCCESS"));
            assertThat(proxy.challenges(), is(1));
            assertThat(proxy.authenticatedRequests(), contains(containsString("segment.invalid")));
        }
    }

    @Test
    void twilioAlertConfigurationCarriesTheProxy() throws Exception {
        var proxy = proxy(3128, PASSWORD);
        var alert = TwilioAlert.builder().proxy(proxy).build();

        var configuration = alert.httpClientConfigurationWithOptions(runContextFactory.of(Map.of()));

        assertThat(configuration.getProxy(), is(proxy));
    }

    @Test
    void unsetOrBlankProxyMeansNoProxy() throws Exception {
        var runContext = runContextFactory.of(Map.of());

        assertThat(ProxySupport.render(runContext, null).isPresent(), is(false));
        assertThat(ProxySupport.render(runContext, ProxyConfiguration.builder().build()).isPresent(), is(false));
        assertThat(ProxySupport.render(runContext, ProxyConfiguration.builder().address(Property.ofValue(" ")).build()).isPresent(), is(false));
    }

    @Test
    void rejectsSocksOnSdkTasks() {
        var socks = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.SOCKS))
            .address(Property.ofValue("localhost"))
            .port(Property.ofValue(1080))
            .build();

        var sms = assertThrows(IllegalArgumentException.class, () -> sms(socks).run(runContextFactory.of(Map.of())));
        var mail = assertThrows(IllegalArgumentException.class, () -> mail(socks).run(runContextFactory.of(Map.of())));

        assertThat(sms.getMessage(), containsString("SOCKS"));
        assertThat(mail.getMessage(), containsString("SOCKS"));
    }

    @Test
    void rejectsDirectTypeWithAnAddress() {
        var direct = ProxyConfiguration.builder()
            .address(Property.ofValue("localhost"))
            .port(Property.ofValue(3128))
            .build();

        var alert = assertThrows(IllegalArgumentException.class,
            () -> TwilioAlert.builder().proxy(direct).build().httpClientConfigurationWithOptions(runContextFactory.of(Map.of())));
        var sms = assertThrows(IllegalArgumentException.class, () -> sms(direct).run(runContextFactory.of(Map.of())));

        assertThat(alert.getMessage(), containsString("type: HTTP"));
        assertThat(sms.getMessage(), containsString("type: HTTP"));
    }

    @Test
    void rejectsAMissingPort() {
        var noPort = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("localhost"))
            .build();

        var exception = assertThrows(IllegalArgumentException.class, () -> mail(noPort).run(runContextFactory.of(Map.of())));

        assertThat(exception.getMessage(), containsString("proxy.port"));
    }

    @Test
    void rejectsHalfSetCredentials() {
        var halfSet = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("localhost"))
            .port(Property.ofValue(3128))
            .username(Property.ofValue(USER))
            .build();

        var exception = assertThrows(IllegalArgumentException.class, () -> sms(halfSet).run(runContextFactory.of(Map.of())));

        assertThat(exception.getMessage(), containsString("must be set together"));
    }

    @Test
    void renderedProxyDoesNotExposeCredentials() throws Exception {
        var rendered = ProxySupport.renderHttpOnly(runContextFactory.of(Map.of()), proxy(3128, PASSWORD)).orElseThrow();

        assertThat(rendered.toString(), not(containsString(PASSWORD)));
    }
}
