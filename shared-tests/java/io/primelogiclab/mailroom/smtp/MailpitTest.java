package io.primelogiclab.mailroom.smtp;

import static org.assertj.core.api.Assertions.assertThat;

import io.primelogiclab.mailroom.Email;
import io.primelogiclab.mailroom.FailureKind;
import io.primelogiclab.mailroom.Secret;
import io.primelogiclab.mailroom.SendFailedException;
import io.primelogiclab.mailroom.spi.BatchItemResult;
import io.primelogiclab.mailroom.spi.MailTransport;
import io.primelogiclab.mailroom.spi.SendContext;
import io.primelogiclab.mailroom.tck.MappingContract;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Against a real SMTP server, Mailpit, set up as in the README's "Building": the TCK's mapping contract over STARTTLS
 * (trusting Mailpit's generated certificate, host name checked) and over plain SMTP, both with a login, read back
 * through Mailpit's API. Runs only when {@code MAILPIT_API} is set.
 */
@EnabledIfEnvironmentVariable(named = "MAILPIT_API", matches = ".+")
class MailpitTest {

    static final String USER = "tck";
    static final String PASSWORD = "tck-password";

    private static SmtpTransport.Builder builder(SmtpSecurity security) {
        SmtpTransport.Builder builder = SmtpTransport.builder().name("mailpit").host(Mailpit.host())
                .port(Mailpit.smtpPort()).security(security);
        return security == SmtpSecurity.STARTTLS
                ? builder.sslSocketFactory(MailpitTls.trust(Mailpit.host(), Mailpit.smtpPort())) : builder;
    }

    /** The mapping contract, each email read back from Mailpit. */
    abstract static class MappingAgainstMailpit extends MappingContract {

        private final SmtpSecurity security;

        MappingAgainstMailpit(SmtpSecurity security) {
            this.security = security;
        }

        @Override
        protected MailTransport newTransport() {
            return builder(security).username(USER).password(Secret.of(PASSWORD)).build();
        }

        @Override
        protected void acceptNextSend() {
            Mailpit.clear();
        }

        @Override
        protected Email lastSent() {
            Mailpit.awaitCount(1);
            return MimeDecoder.decode(Mailpit.latestRaw(), Mailpit.latestBcc());
        }
    }

    @Nested
    class MappingOverStartTls extends MappingAgainstMailpit {
        MappingOverStartTls() {
            super(SmtpSecurity.STARTTLS);
        }
    }

    @Nested
    class MappingOverPlainSmtp extends MappingAgainstMailpit {
        MappingOverPlainSmtp() {
            super(SmtpSecurity.NONE);
        }
    }

    @Test
    void aBatchArrivesAsOneMessageEach() {
        Mailpit.clear();
        List<Email> emails = new ArrayList<Email>();
        for (int i = 1; i <= 3; i++) {
            emails.add(Email.builder().from("sender@example.com").to("to" + i + "@example.com").subject("Batch " + i)
                    .text("Message " + i).build());
        }
        SmtpTransport smtp = builder(SmtpSecurity.STARTTLS).username(USER).password(Secret.of(PASSWORD)).build();
        try {
            List<BatchItemResult> results = smtp.sendBatch(emails, SendContext.builder().build());

            for (BatchItemResult result : results) {
                assertThat(result.succeeded()).isTrue();
            }
            Mailpit.awaitCount(3);
        } finally {
            smtp.close();
        }
    }

    @Test
    void aWrongPasswordIsAuthentication() {
        SmtpTransport smtp = builder(SmtpSecurity.STARTTLS).username(USER).password(Secret.of("wrong")).build();
        try {
            SendFailedException failure = sendFailing(smtp);

            assertThat(failure.kind()).isEqualTo(FailureKind.AUTHENTICATION);
            assertThat(failure.statusCode().getAsInt()).isEqualTo(535);
        } finally {
            smtp.close();
        }
    }

    @Test
    void mailpitsCertificateIsCheckedNotTrustedByDefault() {
        SmtpTransport smtp = SmtpTransport.builder().host(Mailpit.host()).port(Mailpit.smtpPort())
                .username(USER).password(Secret.of(PASSWORD)).build();
        try {
            SendFailedException failure = sendFailing(smtp);

            assertThat(failure.kind()).isEqualTo(FailureKind.UNAVAILABLE);
            assertThat(failure.getMessage()).contains("TLS failed");
        } finally {
            smtp.close();
        }
    }

    private static SendFailedException sendFailing(SmtpTransport smtp) {
        try {
            smtp.send(Email.builder().from("sender@example.com").to("to@example.com").subject("Hi").text("Hi")
                    .build(), SendContext.builder().build());
        } catch (SendFailedException e) {
            return e;
        }
        throw new AssertionError("the send succeeded");
    }
}
