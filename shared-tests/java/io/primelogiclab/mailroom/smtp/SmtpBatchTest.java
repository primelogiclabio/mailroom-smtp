package io.primelogiclab.mailroom.smtp;

import static org.assertj.core.api.Assertions.assertThat;

import io.primelogiclab.mailroom.Email;
import io.primelogiclab.mailroom.FailureKind;
import io.primelogiclab.mailroom.Secret;
import io.primelogiclab.mailroom.SendFailedException;
import io.primelogiclab.mailroom.spi.BatchItemResult;
import io.primelogiclab.mailroom.spi.SendContext;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** {@link SmtpTransport#sendBatch}: one connection and one login for many emails, and what ends a connection. */
class SmtpBatchTest {

    private static final Instant NOW = Instant.parse("2026-11-29T10:15:30Z");

    private FakeSmtpServer server;
    private SmtpTransport smtp;

    @AfterEach
    void stop() {
        if (smtp != null) {
            smtp.close();
        }
        if (server != null) {
            server.close();
        }
    }

    private FakeSmtpServer start() {
        server = FakeSmtpServer.start(FakeSmtpServer.Mode.STARTTLS).requireLogin("bob", "secret");
        return server;
    }

    private SmtpTransport.Builder builder(int port) {
        return SmtpTransport.builder().name("batch").host("127.0.0.1").port(port)
                .sslSocketFactory(TestTls.get().client()).username("bob").password(Secret.of("secret"));
    }

    private static Email email(String to) {
        return Email.builder().from("sender@example.com").to(to).subject("Hello").text("Hi").build();
    }

    private static List<Email> emails(int count) {
        List<Email> emails = new ArrayList<Email>();
        for (int i = 1; i <= count; i++) {
            emails.add(email("to" + i + "@example.com"));
        }
        return emails;
    }

    private static SendContext context() {
        return SendContext.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build();
    }

    private static List<Integer> connections(List<FakeSmtpServer.Received> received) {
        List<Integer> connections = new ArrayList<Integer>();
        for (FakeSmtpServer.Received message : received) {
            connections.add(message.connection);
        }
        return connections;
    }

    private static SendFailedException failure(BatchItemResult item) {
        assertThat(item.succeeded()).as("the item succeeded").isFalse();
        return item.failure().get();
    }

    @Test
    void aBatchGoesOverOneConnectionWithOneLogin() throws Exception {
        smtp = builder(start().port()).build();

        List<BatchItemResult> results = smtp.sendBatch(emails(3), context());

        assertThat(results).hasSize(3);
        assertThat(server.connections()).isEqualTo(1);
        assertThat(connections(server.received())).containsExactly(1, 1, 1);
        List<String> commands = server.last().commands;
        assertThat(Collections.frequency(commands, "AUTH")).isEqualTo(1);
        assertThat(Collections.frequency(commands, "MAIL")).isEqualTo(3);
        Set<String> ids = new HashSet<String>();
        for (int i = 0; i < 3; i++) {
            BatchItemResult item = results.get(i);
            assertThat(item.succeeded()).isTrue();
            assertThat(item.result().get().transportName()).isEqualTo("batch");
            assertThat(item.result().get().acceptedAt()).isEqualTo(NOW);
            assertThat(server.received().get(i).recipients).containsExactly("to" + (i + 1) + "@example.com");
            assertThat(MimeDecoder.parse(server.received().get(i).data).getMessageID())
                    .isEqualTo(item.result().get().providerMessageId().get());
            ids.add(item.result().get().providerMessageId().get());
        }
        assertThat(ids).hasSize(3);
    }

    @Test
    void anEmailThePrecheckRejectsLeavesTheConnectionAlone() {
        smtp = builder(start().port()).build();
        Email noFrom = Email.builder().to("to@example.com").subject("Hi").text("Hi").build();

        List<BatchItemResult> results = smtp.sendBatch(Arrays.asList(email("a@example.com"), noFrom,
                email("c@example.com")), context());

        assertThat(results.get(0).succeeded()).isTrue();
        assertThat(failure(results.get(1)).kind()).isEqualTo(FailureKind.INVALID_MESSAGE);
        assertThat(failure(results.get(1)).transportName()).hasValue("batch");
        assertThat(failure(results.get(1)).providerId()).hasValue("smtp");
        assertThat(results.get(2).succeeded()).isTrue();
        assertThat(connections(server.received())).containsExactly(1, 1);
    }

    @Test
    void aRefusedRecipientFailsOnlyItsEmailAndTheNextGetsANewConnection() {
        smtp = builder(start().rejectRecipient("bounce@example.com").port()).build();

        List<BatchItemResult> results = smtp.sendBatch(Arrays.asList(email("a@example.com"),
                email("bounce@example.com"), email("c@example.com")), context());

        assertThat(results.get(0).succeeded()).isTrue();
        SendFailedException refused = failure(results.get(1));
        assertThat(refused.kind()).isEqualTo(FailureKind.REJECTED);
        assertThat(refused.statusCode().getAsInt()).isEqualTo(550);
        assertThat(refused.providerCode()).hasValue("5.1.1");
        assertThat(refused.getMessage()).doesNotContain("bounce@example.com");
        assertThat(results.get(2).succeeded()).isTrue();
        assertThat(connections(server.received())).containsExactly(1, 2);
    }

    @Test
    void afterTheLimitTheBatchOpensANewConnection() {
        smtp = builder(start().port()).messagesPerConnection(2).build();

        List<BatchItemResult> results = smtp.sendBatch(emails(5), context());

        for (BatchItemResult item : results) {
            assertThat(item.succeeded()).isTrue();
        }
        assertThat(connections(server.received())).containsExactly(1, 1, 2, 2, 3);
        assertThat(server.connections()).isEqualTo(3);
    }

    @Test
    void aDroppedConnectionFailsOneEmailAndTheBatchGoesOn() {
        smtp = builder(start().closeAfter(2).port()).build();

        List<BatchItemResult> results = smtp.sendBatch(emails(5), context());

        assertThat(results.get(0).succeeded()).isTrue();
        assertThat(results.get(1).succeeded()).isTrue();
        // Angus Mail answers the 421 with RSET, which fails on the closed connection; the 421 is still the failure.
        assertThat(failure(results.get(2)).kind()).isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(failure(results.get(2)).statusCode().getAsInt()).isEqualTo(421);
        assertThat(results.get(3).succeeded()).isTrue();
        assertThat(results.get(4).succeeded()).isTrue();
        assertThat(connections(server.received())).containsExactly(1, 1, 2, 2);
        assertThat(server.received().get(2).recipients).containsExactly("to4@example.com");
    }

    @Test
    void aRefusedLoginFailsEveryEmailAfterOneAttempt() {
        start();
        smtp = builder(server.port()).password(Secret.of("wrong")).build();
        Email noFrom = Email.builder().to("to@example.com").subject("Hi").text("Hi").build();

        List<BatchItemResult> results = smtp.sendBatch(Arrays.asList(email("a@example.com"), noFrom,
                email("c@example.com")), context());

        assertThat(failure(results.get(0)).kind()).isEqualTo(FailureKind.AUTHENTICATION);
        assertThat(failure(results.get(0)).statusCode().getAsInt()).isEqualTo(535);
        assertThat(failure(results.get(1)).kind()).isEqualTo(FailureKind.INVALID_MESSAGE);
        assertThat(failure(results.get(2)).kind()).isEqualTo(FailureKind.AUTHENTICATION);
        assertThat(failure(results.get(2))).isNotSameAs(failure(results.get(0)));
        assertThat(failure(results.get(2)).transportName()).hasValue("batch");
        assertThat(server.connections()).isEqualTo(1);
        assertThat(server.received()).isEmpty();
    }

    @Test
    void aRefusedPortFailsEveryEmail() {
        smtp = builder(SmtpContractsTest.closedPort()).build();

        List<BatchItemResult> results = smtp.sendBatch(emails(3), context());

        for (BatchItemResult item : results) {
            assertThat(failure(item).kind()).isEqualTo(FailureKind.UNAVAILABLE);
            assertThat(failure(item).getMessage()).contains("connection refused");
        }
    }

    @Test
    void aPasswordThatCantBeReadFailsEveryEmailWithoutConnecting() {
        start();
        smtp = builder(server.port()).password(Secret.of(new Supplier<String>() {
            @Override
            public String get() {
                return null;
            }
        })).build();

        List<BatchItemResult> results = smtp.sendBatch(emails(2), context());

        for (BatchItemResult item : results) {
            assertThat(failure(item).kind()).isEqualTo(FailureKind.AUTHENTICATION);
        }
        assertThat(server.connections()).isZero();
    }

    @Test
    void aPassedDeadlineFailsEveryEmailWithoutConnecting() {
        start();
        smtp = builder(server.port()).build();
        SendContext late = SendContext.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC))
                .deadline(NOW.minusSeconds(1)).build();

        List<BatchItemResult> results = smtp.sendBatch(emails(2), late);

        for (BatchItemResult item : results) {
            assertThat(failure(item).kind()).isEqualTo(FailureKind.UNAVAILABLE);
            assertThat(failure(item).getMessage()).contains("deadline passed");
        }
        assertThat(server.connections()).isZero();
    }

    @Test
    void anEmptyBatchOpensNoConnection() {
        start();
        smtp = builder(server.port()).build();

        assertThat(smtp.sendBatch(Collections.<Email>emptyList(), context())).isEmpty();
        assertThat(server.connections()).isZero();
    }

    @Test
    void aClosedTransportFailsEveryEmail() {
        start();
        smtp = builder(server.port()).build();
        smtp.close();

        List<BatchItemResult> results = smtp.sendBatch(emails(2), context());

        for (BatchItemResult item : results) {
            assertThat(failure(item).kind()).isEqualTo(FailureKind.UNAVAILABLE);
            assertThat(failure(item).getMessage()).contains("closed");
        }
        assertThat(server.connections()).isZero();
    }

    @Test
    void theLimitIsAtLeastOne() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> SmtpTransport.builder().messagesPerConnection(0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
