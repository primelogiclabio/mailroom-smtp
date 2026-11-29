package io.primelogiclab.mailroom.smtp;

import io.primelogiclab.mailroom.Attachment;
import io.primelogiclab.mailroom.Email;
import io.primelogiclab.mailroom.FailureKind;
import io.primelogiclab.mailroom.Secret;
import io.primelogiclab.mailroom.spi.MailTransport;
import io.primelogiclab.mailroom.tck.FailureCase;
import io.primelogiclab.mailroom.tck.FailureContract;
import io.primelogiclab.mailroom.tck.MappingContract;
import io.primelogiclab.mailroom.tck.PrecheckContract;
import io.primelogiclab.mailroom.tck.RedactionContract;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;

/**
 * The TCK's contracts against the fake SMTP server: mapping (in each security mode, so every content type reaches
 * the server over STARTTLS, SMTPS and plain SMTP), failures (one case per reply rule and lost connection), redaction
 * and precheck.
 */
class SmtpContractsTest {

    static final String USER = "tck-user";
    static final String PASSWORD = "tck-password";

    private FakeSmtpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
    }

    private SmtpTransport.Builder transport(SmtpSecurity security, int port) {
        return SmtpTransport.builder().name("smtp-tck").host("127.0.0.1").port(port).security(security)
                .sslSocketFactory(TestTls.get().client());
    }

    /** The mapping contract against a server in one mode, with a login. */
    abstract class MappingIn extends MappingContract {

        private final FakeSmtpServer.Mode mode;
        private final SmtpSecurity security;

        MappingIn(FakeSmtpServer.Mode mode, SmtpSecurity security) {
            this.mode = mode;
            this.security = security;
        }

        @BeforeEach
        void start() {
            server = FakeSmtpServer.start(mode).requireLogin(USER, PASSWORD);
        }

        @Override
        protected MailTransport newTransport() {
            return transport(security, server.port()).username(USER).password(Secret.of(PASSWORD)).build();
        }

        @Override
        protected void acceptNextSend() {
            // the fake server takes every message
        }

        @Override
        protected Email lastSent() {
            return MimeDecoder.decode(server.last());
        }
    }

    @Nested
    class MappingOverStartTls extends MappingIn {
        MappingOverStartTls() {
            super(FakeSmtpServer.Mode.STARTTLS, SmtpSecurity.STARTTLS);
        }
    }

    @Nested
    class MappingOverSmtps extends MappingIn {
        MappingOverSmtps() {
            super(FakeSmtpServer.Mode.SMTPS, SmtpSecurity.SMTPS);
        }
    }

    @Nested
    class MappingOverPlainSmtp extends MappingIn {
        MappingOverPlainSmtp() {
            super(FakeSmtpServer.Mode.PLAIN, SmtpSecurity.NONE);
        }
    }

    /** Set by a failure case: connect to a port nothing listens on. */
    private boolean refuse;
    /** Set by a failure case: send without logging in. */
    private boolean anonymous;

    /** A transport for the failure cases, with a short read timeout for the ones that stall. */
    private MailTransport failing(Secret password) {
        SmtpTransport.Builder builder = transport(SmtpSecurity.STARTTLS, refuse ? closedPort() : server.port())
                .readTimeout(Duration.ofMillis(500));
        return anonymous ? builder.build() : builder.username(USER).password(password).build();
    }

    /** One case per reply rule and lost connection, against a STARTTLS server whose login is user and password. */
    private List<FailureCase> failureCases(final String password) {
        List<FailureCase> cases = new ArrayList<FailureCase>();
        cases.add(reply("greeting 421", "GREETING", "421 4.3.2 Service not available, closing channel",
                FailureKind.UNAVAILABLE, 421, password));
        cases.add(prime("login refused", new Runnable() {
            @Override
            public void run() {
                server.requireLogin(USER, "another password");
            }
        }, FailureKind.AUTHENTICATION, password).status(535));
        cases.add(reply("login failing for now", "AUTH", "454 4.7.0 Temporary authentication failure",
                FailureKind.UNAVAILABLE, 454, password));
        cases.add(prime("login required", new Runnable() {
            @Override
            public void run() {
                anonymous = true;
            }
        }, FailureKind.AUTHENTICATION, password).status(530));
        cases.add(reply("MAIL 451", "MAIL", "451 4.3.0 Temporary local problem, try again later",
                FailureKind.UNAVAILABLE, 451, password));
        cases.add(reply("MAIL 421 rate limited", "MAIL", "421 4.7.28 Unusual rate of mail from your account",
                FailureKind.RATE_LIMITED, 421, password));
        cases.add(reply("MAIL 450 throttled", "MAIL", "450 4.7.1 Throttled, slow down",
                FailureKind.RATE_LIMITED, 450, password));
        cases.add(reply("MAIL 550 sender refused", "MAIL", "550 5.7.1 Sender address rejected: not owned by user",
                FailureKind.REJECTED, 550, password));
        cases.add(reply("RCPT 550 unknown recipient", "RCPT", "550 5.1.1 No such user here",
                FailureKind.REJECTED, 550, password));
        cases.add(reply("RCPT 553 malformed address", "RCPT", "553 5.1.3 Bad recipient address syntax",
                FailureKind.INVALID_MESSAGE, 553, password));
        cases.add(reply("RCPT 452 too many recipients", "RCPT", "452 4.5.3 Too many recipients",
                FailureKind.UNAVAILABLE, 452, password));
        cases.add(reply("DATA 554", "DATA", "554 5.5.1 No valid recipients",
                FailureKind.REJECTED, 554, password));
        cases.add(reply("end of data 552 too big", ".", "552 5.3.4 Message size exceeds fixed limit",
                FailureKind.INVALID_MESSAGE, 552, password));
        cases.add(reply("end of data 554 refused as spam", ".", "554 5.7.1 Message rejected as spam",
                FailureKind.REJECTED, 554, password));
        cases.add(reply("end of data 451 greylisted", ".", "451 4.7.1 Greylisted, please try again later",
                FailureKind.UNAVAILABLE, 451, password));
        // Big enough that writing the body fails before the dot: a small one fits in the socket's buffer, and then the
        // client can't tell a loss during the body from one after the dot.
        cases.add(prime("lost during the body", new Runnable() {
            @Override
            public void run() {
                server.dropDuringData();
            }
        }, FailureKind.UNAVAILABLE, password).email(Email.builder().from("sender@tck.example.com")
                .to("to@tck.example.com").subject("Big").text("Attached")
                .attach(Attachment.of("big.bin", "application/octet-stream", new byte[4000000])).build()));
        cases.add(prime("lost after the end of data", new Runnable() {
            @Override
            public void run() {
                server.dropAfterData();
            }
        }, FailureKind.UNKNOWN_OUTCOME, password));
        cases.add(prime("no answer after the end of data", new Runnable() {
            @Override
            public void run() {
                server.stallAfterData();
            }
        }, FailureKind.UNKNOWN_OUTCOME, password));
        cases.add(prime("no greeting", new Runnable() {
            @Override
            public void run() {
                server.stall(true);
            }
        }, FailureKind.UNAVAILABLE, password));
        cases.add(prime("connection refused", new Runnable() {
            @Override
            public void run() {
                refuse = true;
            }
        }, FailureKind.UNAVAILABLE, password));
        return cases;
    }

    private FailureCase reply(String name, final String verb, final String reply, FailureKind kind, int status,
            String password) {
        return prime(name, new Runnable() {
            @Override
            public void run() {
                server.reply(verb, reply);
            }
        }, kind, password).status(status);
    }

    /** A case whose priming starts from a normal server and transport. */
    private FailureCase prime(String name, final Runnable fault, FailureKind kind, final String password) {
        return FailureCase.of(name, new Runnable() {
            @Override
            public void run() {
                refuse = false;
                anonymous = false;
                server.clearFaults().requireLogin(USER, password);
                fault.run();
            }
        }, kind);
    }

    @Nested
    class Failures extends FailureContract {

        @BeforeEach
        void start() {
            server = FakeSmtpServer.start(FakeSmtpServer.Mode.STARTTLS).requireLogin(USER, PASSWORD);
        }

        @Override
        protected MailTransport newTransport() {
            return failing(Secret.of(PASSWORD));
        }

        @Override
        protected List<FailureCase> failureCases() {
            return SmtpContractsTest.this.failureCases(PASSWORD);
        }
    }

    @Nested
    class Redaction extends RedactionContract {

        @BeforeEach
        void start() {
            server = FakeSmtpServer.start(FakeSmtpServer.Mode.STARTTLS).requireLogin(USER, CANARY_SECRET);
        }

        @Override
        protected MailTransport newTransport(Secret secret) {
            return failing(secret);
        }

        @Override
        protected void acceptNextSend() {
            refuse = false;
            anonymous = false;
            server.clearFaults().requireLogin(USER, CANARY_SECRET);
        }

        @Override
        protected List<FailureCase> failureCases() {
            return SmtpContractsTest.this.failureCases(CANARY_SECRET);
        }
    }

    @Nested
    class Prechecks extends PrecheckContract {

        @Override
        protected MailTransport newTransport() {
            return transport(SmtpSecurity.STARTTLS, 1).build();
        }

        @Override
        protected Map<String, Email> rejectedEmails() {
            Map<String, Email> rejected = new LinkedHashMap<String, Email>();
            rejected.put("no from address", Email.builder().to("to@tck.example.com").subject("Hi").text("Hello")
                    .build());
            rejected.put("inline part without an HTML body", Email.builder().from("sender@tck.example.com")
                    .to("to@tck.example.com").subject("Hi").text("See the logo")
                    .attach(Attachment.inline("logo", "image/png", new byte[] {1, 2}))
                    .build());
            rejected.put("metadata longer than one header line", Email.builder().from("sender@tck.example.com")
                    .to("to@tck.example.com").subject("Hi").text("Hello").metadata("notes", repeat('x', 970))
                    .build());
            return rejected;
        }
    }

    /** A port nothing listens on. */
    static int closedPort() {
        try {
            ServerSocket socket = new ServerSocket(0);
            int port = socket.getLocalPort();
            socket.close();
            return port;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static String repeat(char c, int count) {
        StringBuilder text = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            text.append(c);
        }
        return text.toString();
    }
}
