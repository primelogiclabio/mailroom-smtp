package io.primelogiclab.mailroom.smtp;

import io.primelogiclab.mailroom.Email;
import io.primelogiclab.mailroom.FailureKind;
import io.primelogiclab.mailroom.Secret;
import io.primelogiclab.mailroom.spi.MailTransport;
import io.primelogiclab.mailroom.tck.FailureCase;
import io.primelogiclab.mailroom.tck.MappingContract;
import io.primelogiclab.mailroom.tck.PrecheckContract;
import io.primelogiclab.mailroom.tck.RedactionContract;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;

/**
 * The TCK's contracts against the fake SMTP server: mapping (in each security mode, so every content type reaches
 * the server over STARTTLS, SMTPS and plain SMTP), redaction and precheck. The failure contract comes with the reply
 * code mapping.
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

    @Nested
    class Redaction extends RedactionContract {

        private boolean refuse;

        @BeforeEach
        void start() {
            server = FakeSmtpServer.start(FakeSmtpServer.Mode.STARTTLS).requireLogin(USER, CANARY_SECRET);
        }

        @Override
        protected MailTransport newTransport(Secret secret) {
            int port = refuse ? closedPort() : server.port();
            return transport(SmtpSecurity.STARTTLS, port).username(USER).password(secret).build();
        }

        @Override
        protected void acceptNextSend() {
            refuse = false;
            server.requireLogin(USER, CANARY_SECRET);
        }

        @Override
        protected List<FailureCase> failureCases() {
            List<FailureCase> cases = new ArrayList<FailureCase>();
            cases.add(FailureCase.of("login refused", new Runnable() {
                @Override
                public void run() {
                    refuse = false;
                    server.requireLogin(USER, "another password");
                }
            }, FailureKind.AUTHENTICATION).status(535));
            cases.add(FailureCase.of("connection refused", new Runnable() {
                @Override
                public void run() {
                    refuse = true;
                }
            }, FailureKind.UNAVAILABLE));
            return cases;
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
                    .attach(io.primelogiclab.mailroom.Attachment.inline("logo", "image/png", new byte[] {1, 2}))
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
