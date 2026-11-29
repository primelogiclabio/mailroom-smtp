package io.primelogiclab.mailroom.smtp;

import static org.assertj.core.api.Assertions.assertThat;

import io.primelogiclab.mailroom.FailureKind;
import io.primelogiclab.mailroom.SendFailedException;
import io.primelogiclab.mailroom.smtp.internal.SmtpWire;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import java.net.SocketTimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Each reply code, and each step without a reply, to its failure kind. */
class SmtpFailuresTest {

    private static final String WHERE = "smtp.example.com:587";

    @ParameterizedTest(name = "{1} to {0} is {2}")
    @CsvSource(delimiter = '|', value = {
        // the login
        "AUTH     | 535 5.7.8 Authentication credentials invalid           | AUTHENTICATION  | 535 | 5.7.8",
        "AUTH     | 534 5.7.9 Authentication mechanism is too weak         | AUTHENTICATION  | 534 | 5.7.9",
        "AUTH     | 538 5.7.11 Encryption required for requested auth      | AUTHENTICATION  | 538 | 5.7.11",
        "AUTH     | 504 5.5.4 Unrecognized authentication type             | AUTHENTICATION  | 504 | 5.5.4",
        "AUTH     | 454 4.7.0 Temporary authentication failure             | UNAVAILABLE     | 454 | 4.7.0",
        "AUTH     | 454 4.7.0 Too many login attempts, rate limited        | UNAVAILABLE     | 454 | 4.7.0",
        "MAIL     | 530 5.7.0 Authentication required                      | AUTHENTICATION  | 530 | 5.7.0",
        "RCPT     | 530 Must issue a STARTTLS command first                | AUTHENTICATION  | 530 |",
        // the server not taking mail now
        "GREETING | 421 4.3.2 Service not available, closing channel      | UNAVAILABLE     | 421 | 4.3.2",
        "HELO     | 421 Too busy, try later                                | UNAVAILABLE     | 421 |",
        "STARTTLS | 454 4.7.0 TLS not available due to temporary reason    | UNAVAILABLE     | 454 | 4.7.0",
        "MAIL     | 451 4.3.0 Temporary local problem, try again later     | UNAVAILABLE     | 451 | 4.3.0",
        "RCPT     | 452 4.5.3 Too many recipients                          | UNAVAILABLE     | 452 | 4.5.3",
        "RCPT     | 452 4.2.2 Mailbox over quota                           | UNAVAILABLE     | 452 | 4.2.2",
        "END      | 451 4.7.1 Greylisted, please try again later           | UNAVAILABLE     | 451 | 4.7.1",
        // rate limits
        "MAIL     | 421 4.7.28 Our system has detected an unusual rate     | RATE_LIMITED    | 421 | 4.7.28",
        "MAIL     | 421 4.7.0 Too many messages on this connection         | RATE_LIMITED    | 421 | 4.7.0",
        "MAIL     | 450 4.7.1 Throttled, slow down                         | RATE_LIMITED    | 450 | 4.7.1",
        "MAIL     | 451 Rate limit exceeded                                | RATE_LIMITED    | 451 |",
        "RCPT     | 450 4.2.1 Receiving mail at a rate that prevents more  | RATE_LIMITED    | 450 | 4.2.1",
        "END      | 451 4.4.5 Daily sending limit reached                  | RATE_LIMITED    | 451 | 4.4.5",
        "GREETING | 421 4.7.0 Too many connections from your host          | RATE_LIMITED    | 421 | 4.7.0",
        // the email's own fault
        "RCPT     | 553 5.1.3 Bad recipient address syntax                 | INVALID_MESSAGE | 553 | 5.1.3",
        "RCPT     | 501 5.1.3 Invalid address                              | INVALID_MESSAGE | 501 | 5.1.3",
        "MAIL     | 501 Syntax error in parameters or arguments            | INVALID_MESSAGE | 501 |",
        "MAIL     | 552 5.3.4 Message size exceeds fixed maximum           | INVALID_MESSAGE | 552 | 5.3.4",
        "END      | 552 5.3.4 Message size exceeds fixed limit             | INVALID_MESSAGE | 552 | 5.3.4",
        "END      | 552 Message too big                                    | INVALID_MESSAGE | 552 |",
        "END      | 554 5.3.4 Message too big for system                   | INVALID_MESSAGE | 554 | 5.3.4",
        "END      | 550 5.2.3 Message length exceeds administrative limit  | INVALID_MESSAGE | 550 | 5.2.3",
        "END      | 554 5.6.0 Message content rejected                     | INVALID_MESSAGE | 554 | 5.6.0",
        "END      | 550 5.6.1 Media not supported                          | INVALID_MESSAGE | 550 | 5.6.1",
        // refused: fails over
        "GREETING | 554 5.7.1 Your IP address is blocked                   | REJECTED        | 554 | 5.7.1",
        "MAIL     | 550 5.7.1 Sender address rejected: not owned by user   | REJECTED        | 550 | 5.7.1",
        "MAIL     | 553 5.7.1 Sender address rejected                      | REJECTED        | 553 | 5.7.1",
        "RCPT     | 550 5.1.1 No such user here                            | REJECTED        | 550 | 5.1.1",
        "RCPT     | 550 5.7.1 Relay access denied                          | REJECTED        | 550 | 5.7.1",
        "RCPT     | 551 5.1.6 User not local                               | REJECTED        | 551 | 5.1.6",
        "DATA     | 554 5.5.1 No valid recipients                          | REJECTED        | 554 | 5.5.1",
        "DATA     | 501 5.5.4 Syntax error                                 | REJECTED        | 501 | 5.5.4",
        "END      | 550 5.7.1 Message rejected as spam                     | REJECTED        | 550 | 5.7.1",
        "END      | 554 Transaction failed                                 | REJECTED        | 554 |",
        "END      | 550 5.4.5 Daily sending quota exceeded                 | REJECTED        | 550 | 5.4.5",
        // an enhanced code of another class than the reply is ignored
        "RCPT     | 550 4.1.1 Mismatched codes                             | REJECTED        | 550 |",
    })
    void aReplyHasItsKind(String step, String reply, FailureKind kind, int status, String providerCode) {
        SmtpWire.Reply parsed = SmtpWire.Reply.parse(SmtpWire.Step.valueOf(step), status, reply);
        SendFailedException failure = SmtpFailures.classify(new MessagingException("ignored"), parsed,
                SmtpWire.Step.valueOf(step), WHERE);

        assertThat(failure.kind()).isEqualTo(kind);
        assertThat(failure.statusCode().getAsInt()).isEqualTo(status);
        if (providerCode == null) {
            assertThat(failure.providerCode()).isEmpty();
        } else {
            assertThat(failure.providerCode()).hasValue(providerCode);
        }
        assertThat(failure.getMessage()).contains(WHERE).doesNotContain(reply.substring(4));
        assertThat(failure.getCause()).isNull();
    }

    @ParameterizedTest(name = "no reply at {0} is {1}")
    @CsvSource(delimiter = '|', value = {
        "GREETING | UNAVAILABLE     | could not connect",
        "EHLO     | UNAVAILABLE     | could not connect",
        "HELO     | UNAVAILABLE     | could not connect",
        "STARTTLS | UNAVAILABLE     | could not connect",
        "AUTH     | UNAVAILABLE     | could not connect",
        "MAIL     | UNAVAILABLE     | before the email was complete",
        "RCPT     | UNAVAILABLE     | before the email was complete",
        "DATA     | UNAVAILABLE     | before the email was complete",
        "END      | UNKNOWN_OUTCOME | may have been taken",
    })
    void noReplyDependsOnTheStep(String step, FailureKind kind, String message) {
        MessagingException lost = new MessagingException("Exception reading response",
                new SocketTimeoutException("Read timed out"));

        SendFailedException failure = SmtpFailures.classify(lost, null, SmtpWire.Step.valueOf(step), WHERE);

        assertThat(failure.kind()).isEqualTo(kind);
        assertThat(failure.getMessage()).contains(message).contains("timed out");
        assertThat(failure.statusCode()).isEmpty();
    }

    @Test
    void aRefusedLoginWithoutAReplyIsAuthentication() {
        SendFailedException failure = SmtpFailures.classify(new AuthenticationFailedException("no AUTH offered"),
                null, SmtpWire.Step.EHLO, WHERE);

        assertThat(failure.kind()).isEqualTo(FailureKind.AUTHENTICATION);
    }

    @ParameterizedTest(name = "{0} starts {1}")
    @CsvSource(delimiter = '|', value = {
        "EHLO client.example       | EHLO",
        "ehlo client.example       | EHLO",
        "HELO client.example       | HELO",
        "STARTTLS                  | STARTTLS",
        "AUTH LOGIN                | AUTH",
        "dXNlcm5hbWU=              | AUTH",
        "MAIL FROM:<a@example.com> | MAIL",
        "RCPT TO:<b@example.com>   | RCPT",
        "DATA                      | DATA",
        ".                         | END",
        "BDAT 1000 LAST            | END",
        "RSET                      | RSET",
        "QUIT                      | QUIT",
        "NOOP                      | NOOP",
    })
    void aCommandStartsAStep(String command, SmtpWire.Step step) {
        assertThat(SmtpWire.Step.of(command)).isEqualTo(step);
    }

    @Test
    void cleanupStepsAreIgnored() {
        assertThat(SmtpWire.Step.RSET.isCleanup()).isTrue();
        assertThat(SmtpWire.Step.QUIT.isCleanup()).isTrue();
        assertThat(SmtpWire.Step.NOOP.isCleanup()).isTrue();
        assertThat(SmtpWire.Step.MAIL.isCleanup()).isFalse();
    }

    @Test
    void aMultiLineReplyIsReadFromItsFirstLine() {
        SmtpWire.Reply reply = SmtpWire.Reply.parse(SmtpWire.Step.MAIL, 421,
                "421-4.7.28 Our system has detected an unusual rate of\n421 4.7.28 unsolicited mail.");

        assertThat(reply.enhanced()).isEqualTo("4.7.28");
        assertThat(reply.rateLimited()).isTrue();
        assertThat(reply.codes()).isEqualTo("421 4.7.28");
    }
}
