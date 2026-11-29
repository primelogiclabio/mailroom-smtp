package io.primelogiclab.mailroom.smtp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.primelogiclab.mailroom.Attachment;
import io.primelogiclab.mailroom.Email;
import io.primelogiclab.mailroom.FailureKind;
import io.primelogiclab.mailroom.Secret;
import io.primelogiclab.mailroom.SendFailedException;
import io.primelogiclab.mailroom.SendResult;
import io.primelogiclab.mailroom.spi.Capability;
import io.primelogiclab.mailroom.spi.SendContext;
import jakarta.mail.BodyPart;
import jakarta.mail.Multipart;
import jakarta.mail.internet.MimeMessage;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class SmtpTransportTest {

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    private static final Instant NOW = Instant.parse("2026-11-29T10:15:30Z");

    private final List<FakeSmtpServer> servers = new ArrayList<FakeSmtpServer>();
    private final List<SmtpTransport> transports = new ArrayList<SmtpTransport>();

    @AfterEach
    void stop() {
        for (SmtpTransport transport : transports) {
            transport.close();
        }
        for (FakeSmtpServer server : servers) {
            server.close();
        }
    }

    private FakeSmtpServer server(FakeSmtpServer.Mode mode) {
        FakeSmtpServer server = FakeSmtpServer.start(mode);
        servers.add(server);
        return server;
    }

    private SmtpTransport.Builder builder(SmtpSecurity security, int port) {
        return SmtpTransport.builder().host("127.0.0.1").port(port).security(security)
                .sslSocketFactory(TestTls.get().client());
    }

    private SmtpTransport track(SmtpTransport transport) {
        transports.add(transport);
        return transport;
    }

    private static Email.Builder email() {
        return Email.builder().from("Sender <sender@example.com>").to("to@example.com").subject("Hello");
    }

    private static SendContext context() {
        return SendContext.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build();
    }

    @Test
    void startTlsComesBeforeTheLoginAndTheMessage() {
        FakeSmtpServer server = server(FakeSmtpServer.Mode.STARTTLS).requireLogin("bob", "secret");
        SmtpTransport smtp = track(builder(SmtpSecurity.STARTTLS, server.port()).username("bob")
                .password(Secret.of("secret")).build());

        SendResult result = smtp.send(email().text("Hi").build(), context());

        FakeSmtpServer.Received received = server.last();
        assertThat(received.tls).isTrue();
        assertThat(received.user).isEqualTo("bob");
        assertThat(received.commands).containsSubsequence("EHLO", "STARTTLS", "EHLO", "AUTH", "MAIL", "RCPT", "DATA");
        assertThat(received.commands.indexOf("STARTTLS")).isLessThan(received.commands.indexOf("AUTH"));
        assertThat(result.transportName()).isEqualTo("smtp");
        assertThat(result.providerId()).isEqualTo("smtp");
        assertThat(result.acceptedAt()).isEqualTo(NOW);
    }

    @Test
    void sendsOverSmtps() {
        FakeSmtpServer server = server(FakeSmtpServer.Mode.SMTPS);
        SmtpTransport smtp = track(builder(SmtpSecurity.SMTPS, server.port()).build());

        smtp.send(email().text("Hi").build(), context());

        assertThat(server.last().tls).isTrue();
        assertThat(server.last().commands).doesNotContain("STARTTLS");
    }

    @Test
    void sendsOverPlainSmtp() {
        FakeSmtpServer server = server(FakeSmtpServer.Mode.PLAIN);
        SmtpTransport smtp = track(builder(SmtpSecurity.NONE, server.port()).build());

        smtp.send(email().text("Hi").build(), context());

        assertThat(server.last().tls).isFalse();
        assertThat(server.last().user).isNull();
    }

    @Test
    void aServerWithoutStartTlsIsUnavailable() {
        FakeSmtpServer server = server(FakeSmtpServer.Mode.PLAIN);
        SmtpTransport smtp = track(builder(SmtpSecurity.STARTTLS, server.port()).build());

        assertFailure(smtp, email().text("Hi").build(), FailureKind.UNAVAILABLE, "doesn't offer STARTTLS");
        assertThat(server.received()).isEmpty();
    }

    @Test
    void anUntrustedCertificateIsUnavailable() {
        FakeSmtpServer server = server(FakeSmtpServer.Mode.STARTTLS);
        SmtpTransport smtp = track(SmtpTransport.builder().host("127.0.0.1").port(server.port()).build());

        assertFailure(smtp, email().text("Hi").build(), FailureKind.UNAVAILABLE, "TLS failed");
        assertThat(server.received()).isEmpty();
    }

    @Test
    void aTrustedCertificateForAnotherHostIsUnavailable() {
        for (FakeSmtpServer.Mode mode : new FakeSmtpServer.Mode[] {FakeSmtpServer.Mode.STARTTLS,
                FakeSmtpServer.Mode.SMTPS}) {
            FakeSmtpServer server = FakeSmtpServer.start(mode, TestTls.otherHost());
            servers.add(server);
            SmtpTransport smtp = track(SmtpTransport.builder().host("127.0.0.1").port(server.port())
                    .security(mode == FakeSmtpServer.Mode.SMTPS ? SmtpSecurity.SMTPS : SmtpSecurity.STARTTLS)
                    .sslSocketFactory(TestTls.otherHost().client()).build());

            assertFailure(smtp, email().text("Hi").build(), FailureKind.UNAVAILABLE, "could not connect");
            assertThat(server.received()).isEmpty();
        }
    }

    @Test
    void aWrongPasswordIsAuthentication() {
        FakeSmtpServer server = server(FakeSmtpServer.Mode.STARTTLS).requireLogin("bob", "secret");
        SmtpTransport smtp = track(builder(SmtpSecurity.STARTTLS, server.port()).username("bob")
                .password(Secret.of("wrong")).build());

        SendFailedException failure = assertFailure(smtp, email().text("Hi").build(), FailureKind.AUTHENTICATION,
                "refused the login");

        assertThat(failure.statusCode().getAsInt()).isEqualTo(535);
        assertThat(failure.getCause()).isNull();
    }

    @Test
    void aPasswordThatCantBeReadIsAuthentication() {
        FakeSmtpServer server = server(FakeSmtpServer.Mode.STARTTLS).requireLogin("bob", "secret");
        SmtpTransport smtp = track(builder(SmtpSecurity.STARTTLS, server.port()).username("bob")
                .password(Secret.of(new Supplier<String>() {
                    @Override
                    public String get() {
                        return null;
                    }
                })).build());

        assertFailure(smtp, email().text("Hi").build(), FailureKind.AUTHENTICATION, "password is not available");
        assertThat(server.connections()).isZero();
    }

    @Test
    void theRotatedPasswordIsReadForEachSend() {
        FakeSmtpServer server = server(FakeSmtpServer.Mode.STARTTLS).requireLogin("bob", "first");
        final String[] current = {"first"};
        SmtpTransport smtp = track(builder(SmtpSecurity.STARTTLS, server.port()).username("bob")
                .password(Secret.of(new Supplier<String>() {
                    @Override
                    public String get() {
                        return current[0];
                    }
                })).build());
        smtp.send(email().text("Hi").build(), context());

        server.requireLogin("bob", "second");
        current[0] = "second";
        smtp.send(email().text("Hi").build(), context());

        assertThat(server.received()).hasSize(2);
    }

    @Test
    void aRefusedConnectionIsUnavailable() {
        SmtpTransport smtp = track(builder(SmtpSecurity.STARTTLS, SmtpContractsTest.closedPort()).build());

        assertFailure(smtp, email().text("Hi").build(), FailureKind.UNAVAILABLE, "connection refused");
    }

    @Test
    void aServerThatNeverAnswersTimesOut() {
        FakeSmtpServer server = server(FakeSmtpServer.Mode.STARTTLS).stall(true);
        SmtpTransport smtp = track(builder(SmtpSecurity.STARTTLS, server.port()).readTimeout(Duration.ofMillis(300))
                .build());

        long start = System.nanoTime();
        assertFailure(smtp, email().text("Hi").build(), FailureKind.UNAVAILABLE, "timed out");

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    }

    @Test
    void theDeadlineShortensTheTimeouts() {
        FakeSmtpServer server = server(FakeSmtpServer.Mode.STARTTLS).stall(true);
        SmtpTransport smtp = track(builder(SmtpSecurity.STARTTLS, server.port()).build());
        SendContext context = SendContext.builder().deadline(Instant.now().plusMillis(300)).build();

        long start = System.nanoTime();
        SendFailedException failure = sendFailing(smtp, email().text("Hi").build(), context);

        assertThat(failure.kind()).isEqualTo(FailureKind.UNAVAILABLE);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    }

    @Test
    void theMessageIdIsTheTransportsOwnAndTheResultsId() {
        FakeSmtpServer server = server(FakeSmtpServer.Mode.STARTTLS);
        SmtpTransport smtp = track(builder(SmtpSecurity.STARTTLS, server.port()).build());

        SendResult first = smtp.send(email().text("Hi").build(), context());
        String header = header(server.last(), "Message-ID");
        SendResult second = smtp.send(email().text("Hi").build(), context());

        assertThat(first.providerMessageId()).hasValue(header);
        assertThat(header).matches("<[0-9a-f]{32}\\.[0-9a-z]+@example\\.com>");
        assertThat(header).contains("." + Long.toString(NOW.toEpochMilli(), 36) + "@");
        assertThat(second.providerMessageId().get()).isNotEqualTo(header);
        assertThat(smtp.capabilities().supports(Capability.MESSAGE_ID)).isTrue();
    }

    @Test
    void messageIdsAreUnique() {
        Set<String> ids = new HashSet<String>();
        for (int i = 0; i < 1000; i++) {
            ids.add(MessageIds.next("example.com", NOW));
        }
        assertThat(ids).hasSize(1000);
    }

    @Test
    void theDateComesFromTheContextsClock() throws Exception {
        FakeSmtpServer server = server(FakeSmtpServer.Mode.STARTTLS);
        SmtpTransport smtp = track(builder(SmtpSecurity.STARTTLS, server.port()).build());

        smtp.send(email().text("Hi").build(), context());

        assertThat(MimeDecoder.parse(server.last().data).getSentDate().toInstant()).isEqualTo(NOW);
    }

    @Test
    void bccIsInTheEnvelopeButNoHeader() {
        FakeSmtpServer server = server(FakeSmtpServer.Mode.STARTTLS);
        SmtpTransport smtp = track(builder(SmtpSecurity.STARTTLS, server.port()).build());

        smtp.send(email().cc("cc@example.com").bcc("hidden@example.com").bcc("TO@example.com").text("Hi").build(),
                context());

        FakeSmtpServer.Received received = server.last();
        assertThat(received.envelopeFrom).isEqualTo("sender@example.com");
        assertThat(received.recipients).containsExactly("to@example.com", "cc@example.com", "hidden@example.com");
        assertThat(received.text()).doesNotContainIgnoringCase("hidden@example.com").doesNotContain("Bcc:");
    }

    @Test
    void textOnlyIsOnePlainPart() throws Exception {
        MimeMessage message = sent(email().text("Just text").build());

        assertThat(message.isMimeType("text/plain")).isTrue();
        assertThat(message.getContentType()).containsIgnoringCase("charset=UTF-8");
    }

    @Test
    void textAndHtmlAreAlternatives() throws Exception {
        MimeMessage message = sent(email().text("Text").html("<p>HTML</p>").build());

        assertThat(message.isMimeType("multipart/alternative")).isTrue();
        Multipart alternative = (Multipart) message.getContent();
        assertThat(alternative.getBodyPart(0).isMimeType("text/plain")).isTrue();
        assertThat(alternative.getBodyPart(1).isMimeType("text/html")).isTrue();
    }

    @Test
    void inlinePartsSitBesideTheHtml() throws Exception {
        MimeMessage message = sent(email().text("Text").html("<img src=\"cid:logo\">")
                .attach(Attachment.inline("logo", "logo.png", "image/png", PNG)).build());

        Multipart alternative = (Multipart) message.getContent();
        BodyPart related = alternative.getBodyPart(1);
        assertThat(related.isMimeType("multipart/related")).isTrue();
        Multipart parts = (Multipart) related.getContent();
        assertThat(parts.getBodyPart(0).isMimeType("text/html")).isTrue();
        BodyPart logo = parts.getBodyPart(1);
        assertThat(logo.getHeader("Content-ID")).containsExactly("<logo>");
        assertThat(logo.getDisposition()).isEqualTo("inline");
        assertThat(logo.getHeader("Content-Transfer-Encoding")).containsExactly("base64");
    }

    @Test
    void attachmentsMakeTheMessageMixed() throws Exception {
        MimeMessage message = sent(email().html("<p>HTML</p>")
                .attach(Attachment.of("notes.txt", "text/plain", "line one\nline two\n".getBytes("UTF-8")))
                .attach(Attachment.of("Grüße.pdf", "application/pdf", new byte[] {0, 1, 2})).build());

        assertThat(message.isMimeType("multipart/mixed")).isTrue();
        Multipart mixed = (Multipart) message.getContent();
        assertThat(mixed.getCount()).isEqualTo(3);
        assertThat(mixed.getBodyPart(0).isMimeType("text/html")).isTrue();
        assertThat(mixed.getBodyPart(1).getDisposition()).isEqualTo("attachment");
        assertThat(mixed.getBodyPart(1).getHeader("Content-Transfer-Encoding")).containsExactly("base64");
        assertThat(mixed.getBodyPart(2).getFileName()).isEqualTo("Grüße.pdf");
    }

    @Test
    void tagsMetadataAndOwnHeadersAreHeaders() throws Exception {
        MimeMessage message = sent(email().text("Hi").header("X-Campaign", "Wïnter").tag("welcome", "tck")
                .metadata("order_id", "A-1042").metadata("note", "café \"x\"").build());

        assertThat(message.getHeader("X-Mailroom-Tags")).containsExactly("welcome, tck");
        assertThat(message.getHeader("X-Mailroom-Metadata"))
                .containsExactly("{\"order_id\":\"A-1042\",\"note\":\"caf\\u00e9 \\\"x\\\"\"}");
        assertThat(message.getHeader("X-Campaign")[0]).startsWith("=?UTF-8?");
        assertThat(jakarta.mail.internet.MimeUtility.decodeText(message.getHeader("X-Campaign")[0]))
                .isEqualTo("Wïnter");
    }

    @Test
    void anEmailThePrecheckRejectsIsAnInvalidMessage() {
        SmtpTransport smtp = track(builder(SmtpSecurity.STARTTLS, 1).build());
        Email noFrom = Email.builder().to("to@example.com").subject("Hi").text("Hi").build();

        assertThat(smtp.precheck(noFrom).passed()).isFalse();
        assertFailure(smtp, noFrom, FailureKind.INVALID_MESSAGE, "no from address");
    }

    @Test
    void aClosedTransportIsUnavailable() {
        SmtpTransport smtp = builder(SmtpSecurity.STARTTLS, 1).build();
        smtp.close();
        smtp.close();

        assertFailure(smtp, email().text("Hi").build(), FailureKind.UNAVAILABLE, "closed");
    }

    @Test
    void toStringShowsNeitherUsernameNorPassword() {
        SmtpTransport smtp = track(SmtpTransport.builder().name("relay").host("smtp.example.com")
                .username("apps@example.com").password(Secret.of("hunter2")).build());

        assertThat(smtp.toString()).isEqualTo("SmtpTransport[relay, smtp.example.com:587, starttls]");
        assertThat(track(SmtpTransport.builder().host("::1").security(SmtpSecurity.NONE).build()).toString())
                .isEqualTo("SmtpTransport[smtp, [::1]:25, none]");
    }

    @Test
    void theDefaultPortFollowsTheSecurity() {
        assertThat(SmtpSecurity.STARTTLS.defaultPort()).isEqualTo(587);
        assertThat(SmtpSecurity.SMTPS.defaultPort()).isEqualTo(465);
        assertThat(SmtpSecurity.NONE.defaultPort()).isEqualTo(25);
        assertThat(track(SmtpTransport.builder().host("h").security(SmtpSecurity.SMTPS).build()).toString())
                .contains("h:465");
        assertThat(SmtpSecurity.of(" SMTPS ")).isEqualTo(SmtpSecurity.SMTPS);
        assertThatThrownBy(() -> SmtpSecurity.of("tls")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theBuilderChecksItsSettings() {
        assertThatThrownBy(() -> SmtpTransport.builder().build()).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("host is required");
        assertThatThrownBy(() -> SmtpTransport.builder().host("h").username("bob").build())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("needs a password");
        assertThatThrownBy(() -> SmtpTransport.builder().host("h").password(Secret.of("x")).build())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("needs a username");
        assertThatThrownBy(() -> SmtpTransport.builder().host("smtp.example.com").security(SmtpSecurity.NONE)
                .username("bob").password(Secret.of("x")).build())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("unencrypted");
        assertThatThrownBy(() -> SmtpTransport.builder().port(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SmtpTransport.builder().port(65536)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SmtpTransport.builder().host(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SmtpTransport.builder().readTimeout(Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        for (String loopback : new String[] {"localhost", "127.0.0.1", "::1"}) {
            track(SmtpTransport.builder().host(loopback).security(SmtpSecurity.NONE).username("bob")
                    .password(Secret.of("x")).build());
        }
    }

    private MimeMessage sent(Email email) {
        FakeSmtpServer server = server(FakeSmtpServer.Mode.STARTTLS);
        SmtpTransport smtp = track(builder(SmtpSecurity.STARTTLS, server.port()).build());
        smtp.send(email, context());
        return MimeDecoder.parse(server.last().data);
    }

    private static String header(FakeSmtpServer.Received received, String name) {
        try {
            return MimeDecoder.parse(received.data).getHeader(name, null);
        } catch (jakarta.mail.MessagingException e) {
            throw new AssertionError(e);
        }
    }

    private static SendFailedException assertFailure(SmtpTransport smtp, Email email, FailureKind kind,
            String message) {
        SendFailedException failure = sendFailing(smtp, email);
        assertThat(failure.kind()).isEqualTo(kind);
        assertThat(failure.getMessage()).contains(message);
        assertThat(failure.transportName()).hasValue(smtp.name());
        assertThat(failure.providerId()).hasValue("smtp");
        return failure;
    }

    private static SendFailedException sendFailing(SmtpTransport smtp, Email email) {
        return sendFailing(smtp, email, context());
    }

    private static SendFailedException sendFailing(SmtpTransport smtp, Email email, SendContext context) {
        try {
            smtp.send(email, context);
        } catch (SendFailedException e) {
            return e;
        }
        throw new AssertionError("the send succeeded");
    }
}
