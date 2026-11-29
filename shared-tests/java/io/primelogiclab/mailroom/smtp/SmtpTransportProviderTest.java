package io.primelogiclab.mailroom.smtp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.primelogiclab.mailroom.Email;
import io.primelogiclab.mailroom.InvalidConfigException;
import io.primelogiclab.mailroom.TransportRegistry;
import io.primelogiclab.mailroom.spi.ConfigKey;
import io.primelogiclab.mailroom.spi.MailTransport;
import io.primelogiclab.mailroom.spi.SendContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Discovery, config keys and validation of {@link SmtpTransportProvider}. */
class SmtpTransportProviderTest {

    private static Map<String, String> properties(String... keysAndValues) {
        Map<String, String> properties = new HashMap<String, String>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            properties.put(keysAndValues[i], keysAndValues[i + 1]);
        }
        return properties;
    }

    private static MailTransport create(String... keysAndValues) {
        return TransportRegistry.discover().create("relay", "smtp", properties(keysAndValues));
    }

    private static void assertProblems(Map<String, String> properties, String... problems) {
        try {
            TransportRegistry.discover().create("relay", "smtp", properties).close();
        } catch (InvalidConfigException e) {
            assertThat(e.problems()).containsExactly(problems);
            return;
        }
        throw new AssertionError("the configuration was accepted");
    }

    @Test
    void isFoundOnTheClasspath() {
        assertThat(TransportRegistry.discover().providerIds()).contains("smtp");
        assertThat(new SmtpTransportProvider().id()).isEqualTo("smtp");
    }

    @Test
    void declaresItsKeys() {
        List<String> names = new ArrayList<String>();
        for (ConfigKey key : new SmtpTransportProvider().configKeys()) {
            names.add(key.name());
        }
        assertThat(names).containsExactly("host", "port", "security", "username", "password", "connect-timeout",
                "read-timeout", "messages-per-connection");
        assertThat(SmtpTransportProvider.HOST.isRequired()).isTrue();
        assertThat(SmtpTransportProvider.PASSWORD.isSecret()).isTrue();
        assertThat(SmtpTransportProvider.USERNAME.isSecret()).isFalse();
        assertThat(SmtpTransportProvider.PORT.defaultValue()).isEmpty();
        assertThat(SmtpTransportProvider.SECURITY.defaultValue()).hasValue("starttls");
        assertThat(SmtpTransportProvider.CONNECT_TIMEOUT.defaultValue()).hasValue("10s");
        assertThat(SmtpTransportProvider.READ_TIMEOUT.defaultValue()).hasValue("30s");
        assertThat(SmtpTransportProvider.MESSAGES_PER_CONNECTION.defaultValue()).hasValue("100");
    }

    @Test
    void createsANamedTransport() {
        try (MailTransport transport = create("host", "smtp.example.com", "username", "apps@example.com",
                "password", "hunter2")) {
            assertThat(transport).isInstanceOf(SmtpTransport.class);
            assertThat(transport.name()).isEqualTo("relay");
            assertThat(transport.providerId()).isEqualTo("smtp");
            assertThat(transport.toString()).isEqualTo("SmtpTransport[relay, smtp.example.com:587, starttls]");
        }
    }

    @Test
    void thePortFollowsTheSecurityUnlessSet() {
        try (MailTransport smtps = create("host", "h", "security", "SMTPS");
                MailTransport none = create("host", "h", "security", "none");
                MailTransport set = create("host", "h", "port", "2525")) {
            assertThat(smtps.toString()).isEqualTo("SmtpTransport[relay, h:465, smtps]");
            assertThat(none.toString()).isEqualTo("SmtpTransport[relay, h:25, none]");
            assertThat(set.toString()).isEqualTo("SmtpTransport[relay, h:2525, starttls]");
        }
    }

    @Test
    void sendsWithTheConfiguredSettings() {
        FakeSmtpServer server = FakeSmtpServer.start(FakeSmtpServer.Mode.PLAIN).requireLogin("bob", "secret");
        try (MailTransport transport = create("host", "localhost", "port", Integer.toString(server.port()),
                "security", "none", "username", "bob", "password", "secret", "read-timeout", "5s")) {
            transport.send(Email.builder().from("sender@example.com").to("to@example.com").subject("Hi")
                    .text("Hello").build(), SendContext.builder().build());
            assertThat(server.last().user).isEqualTo("bob");
        } finally {
            server.close();
        }
    }

    @Test
    void theHostIsRequired() {
        assertProblems(properties(), "transport 'relay': 'host' is required");
    }

    @Test
    void listsEveryBadValue() {
        assertProblems(properties("host", "smtp example.com", "port", "70000", "security", "tls",
                "connect-timeout", "0s", "read-timeout", "0ms", "messages-per-connection", "0"),
                "transport 'relay': 'host' must not hold a space",
                "transport 'relay': 'port' must be from 1 to 65535",
                "transport 'relay': 'security' must be starttls, smtps or none",
                "transport 'relay': 'connect-timeout' must be from 1ms to 2147483647ms",
                "transport 'relay': 'read-timeout' must be from 1ms to 2147483647ms",
                "transport 'relay': 'messages-per-connection' must be at least 1");
    }

    @Test
    void aPortMustBeANumber() {
        assertProblems(properties("host", "h", "port", "smtp"), "transport 'relay': 'port' must be a whole number");
        assertProblems(properties("host", "h", "messages-per-connection", "many"),
                "transport 'relay': 'messages-per-connection' must be a whole number");
    }

    @Test
    void theUsernameAndPasswordGoTogether() {
        assertProblems(properties("host", "h", "username", "bob"), "transport 'relay': 'username' needs 'password'");
        assertProblems(properties("host", "h", "password", "x"), "transport 'relay': 'password' needs 'username'");
    }

    @Test
    void aPasswordNeverGoesUnencryptedToAnotherHost() {
        assertProblems(properties("host", "smtp.example.com", "security", "none", "username", "bob", "password", "x"),
                "transport 'relay': 'username' and 'password' need security starttls or smtps, unless 'host' is "
                        + "localhost, 127.0.0.1 or ::1");
        create("host", "127.0.0.1", "security", "none", "username", "bob", "password", "x").close();
        create("host", "smtp.example.com", "security", "none").close();
    }

    @Test
    void anUnknownKeyIsRefused() {
        assertThatThrownBy(() -> create("host", "h", "tls", "true")).isInstanceOf(InvalidConfigException.class)
                .hasMessageContaining("unknown key 'tls'");
    }
}
