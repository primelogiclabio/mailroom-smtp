package io.primelogiclab.mailroom.smtp;

import static org.assertj.core.api.Assertions.assertThat;

import io.primelogiclab.mailroom.Email;
import io.primelogiclab.mailroom.Secret;
import io.primelogiclab.mailroom.spi.SendContext;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The pin on Jakarta Mail's and Angus Mail's loggers, and what Angus Mail logs when an application lifts it. */
class AngusLoggingTest {

    private static final String[] NAMES = {AngusLogging.ANGUS, AngusLogging.JAKARTA, AngusLogging.SMTP,
            AngusLogging.PROTOCOL, AngusLogging.WIRE, AngusLogging.WIRE_PROTOCOL};

    private final Logger[] loggers = new Logger[NAMES.length];
    private final Level[] levels = new Level[NAMES.length];
    private final List<LogRecord> records = new ArrayList<LogRecord>();
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord record) {
            synchronized (records) {
                records.add(record);
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @BeforeEach
    void remember() {
        for (int i = 0; i < NAMES.length; i++) {
            loggers[i] = Logger.getLogger(NAMES[i]);
            levels[i] = loggers[i].getLevel();
            loggers[i].setLevel(null);
        }
        capture.setLevel(Level.ALL);
        Logger.getLogger("").addHandler(capture);
        AngusLogging.resetForTests();
    }

    @AfterEach
    void restore() {
        Logger.getLogger("").removeHandler(capture);
        for (int i = 0; i < NAMES.length; i++) {
            loggers[i].setLevel(levels[i]);
        }
        AngusLogging.resetForTests();
    }

    @Test
    void pinsInheritedLevelsToInfo() {
        AngusLogging.guard();

        assertThat(Logger.getLogger(AngusLogging.ANGUS).getLevel()).isEqualTo(Level.INFO);
        assertThat(Logger.getLogger(AngusLogging.JAKARTA).getLevel()).isEqualTo(Level.INFO);
        assertThat(Logger.getLogger(AngusLogging.WIRE).getLevel()).isEqualTo(Level.INFO);
        assertThat(warnings()).isEmpty();
    }

    @Test
    void leavesALevelTheApplicationSetAndWarnsOnce() {
        Logger.getLogger(AngusLogging.ANGUS).setLevel(Level.FINE);

        AngusLogging.guard();
        AngusLogging.guard();

        assertThat(Logger.getLogger(AngusLogging.ANGUS).getLevel()).isEqualTo(Level.FINE);
        assertThat(warnings()).hasSize(1);
        assertThat(warnings().get(0)).startsWith("org.eclipse.angus.mail is at FINE or below");
    }

    @Test
    void warnsAboutAVerboseChildLogger() {
        Logger.getLogger(AngusLogging.PROTOCOL).setLevel(Level.FINEST);

        AngusLogging.guard();

        assertThat(warnings()).hasSize(1);
        assertThat(warnings().get(0)).startsWith("org.eclipse.angus.mail.smtp.protocol is at FINE or below");
    }

    @Test
    void aQuietLevelTheApplicationSetIsKeptWithoutAWarning() {
        Logger.getLogger(AngusLogging.ANGUS).setLevel(Level.WARNING);

        AngusLogging.guard();

        assertThat(Logger.getLogger(AngusLogging.ANGUS).getLevel()).isEqualTo(Level.WARNING);
        assertThat(warnings()).isEmpty();
    }

    @Test
    void withTheRootAtAllNothingOfTheConversationIsLogged() {
        Level root = Logger.getLogger("").getLevel();
        Logger.getLogger("").setLevel(Level.ALL);
        try {
            send();
        } finally {
            Logger.getLogger("").setLevel(root);
        }

        for (LogRecord record : records()) {
            assertThat(record.getLoggerName()).doesNotStartWith("org.eclipse.angus").doesNotStartWith("jakarta.mail")
                    .doesNotStartWith(AngusLogging.WIRE);
        }
    }

    @Test
    void evenAtFinestTheLoginIsNeverLogged() {
        Logger.getLogger(AngusLogging.ANGUS).setLevel(Level.FINEST);
        Logger.getLogger(AngusLogging.WIRE).setLevel(Level.FINEST);

        send();

        String all = text(records());
        assertThat(all).contains("MAIL FROM");
        assertThat(all).doesNotContain("s3cr3t-pass")
                .doesNotContain(base64("s3cr3t-pass"))
                .doesNotContain(base64("\u0000login-name\u0000s3cr3t-pass"))
                .doesNotContain(base64("login-name"));
    }

    private void send() {
        FakeSmtpServer server = FakeSmtpServer.start(FakeSmtpServer.Mode.STARTTLS)
                .requireLogin("login-name", "s3cr3t-pass");
        SmtpTransport smtp = SmtpTransport.builder().host("127.0.0.1").port(server.port())
                .sslSocketFactory(TestTls.get().client()).username("login-name").password(Secret.of("s3cr3t-pass"))
                .build();
        try {
            smtp.send(Email.builder().from("sender@example.com").to("to@example.com").subject("Hi").text("Hello")
                    .build(), SendContext.builder().build());
        } finally {
            smtp.close();
            server.close();
        }
    }

    private List<LogRecord> records() {
        synchronized (records) {
            return new ArrayList<LogRecord>(records);
        }
    }

    private List<String> warnings() {
        List<String> warnings = new ArrayList<String>();
        for (LogRecord record : records()) {
            if (record.getLevel() == Level.WARNING && "io.primelogiclab.mailroom.smtp".equals(record.getLoggerName())) {
                warnings.add(record.getMessage());
            }
        }
        return warnings;
    }

    private static String text(List<LogRecord> records) {
        StringBuilder text = new StringBuilder();
        for (LogRecord record : records) {
            text.append(record.getMessage()).append('\n');
            if (record.getParameters() != null) {
                for (Object parameter : record.getParameters()) {
                    text.append(parameter).append('\n');
                }
            }
        }
        return text.toString();
    }

    private static String base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
