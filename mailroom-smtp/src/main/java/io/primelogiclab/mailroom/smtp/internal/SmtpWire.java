package io.primelogiclab.mailroom.smtp.internal;

import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.URLName;
import java.io.IOException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.angus.mail.smtp.SMTPTransport;

/**
 * Not API. Angus Mail's SMTP transport, watching the conversation: which step is under way, and the first 4xx or 5xx
 * reply of the current message, kept as its code, enhanced status code and whether it speaks of a rate limit. The
 * reply text itself is never kept, since it can quote addresses, and no command text is kept, since login lines carry
 * the password. Replies to {@code RSET}, {@code QUIT} and {@code NOOP} are ignored, so Angus Mail's cleanup after a
 * failure can't hide the reply that caused it. One instance is one connection, used by one thread at a time.
 *
 * <p>Angus Mail logs a transport under its class's package, so this class's conversation is logged under
 * {@code io.primelogiclab.mailroom.smtp.internal}, which mailroom-smtp keeps at {@code INFO} like Angus Mail's own.
 *
 * @since 0.2.0
 */
public final class SmtpWire extends SMTPTransport {

    /**
     * Where the conversation is.
     *
     * @since 0.2.0
     */
    public enum Step {
        /** Connecting, and the server's greeting. */
        GREETING("the greeting"),
        /** {@code EHLO}. */
        EHLO("EHLO"),
        /** {@code HELO}, after a refused {@code EHLO}. */
        HELO("HELO"),
        /** {@code STARTTLS} and the TLS handshake. */
        STARTTLS("STARTTLS"),
        /** The login, every line of it. */
        AUTH("the login"),
        /** {@code MAIL FROM}. */
        MAIL("MAIL FROM"),
        /** {@code RCPT TO}. */
        RCPT("RCPT TO"),
        /** {@code DATA} and the message body. */
        DATA("DATA"),
        /** The end-of-data dot (or a last BDAT chunk) is on its way: from here the server may have the message. */
        END("the end of data"),
        /** {@code RSET}. */
        RSET("RSET"),
        /** {@code QUIT}. */
        QUIT("QUIT"),
        /** {@code NOOP}. */
        NOOP("NOOP");

        private final String label;

        Step(String label) {
            this.label = label;
        }

        /**
         * Returns how a message names the step, such as {@code RCPT TO}.
         *
         * @return the label
         */
        public String label() {
            return label;
        }

        /**
         * Returns the step a command starts; any other line, such as a base64 login line, is part of the login.
         *
         * @param command the command line
         * @return the step
         */
        public static Step of(String command) {
            int space = command.indexOf(' ');
            String verb = (space < 0 ? command : command.substring(0, space)).toUpperCase(Locale.ROOT);
            if (verb.equals(".") || verb.equals("BDAT")) {
                return END;
            }
            for (Step step : values()) {
                if (step != GREETING && step != END && step.name().equals(verb)) {
                    return step;
                }
            }
            return AUTH;
        }

        /**
         * Returns whether the step is cleanup, whose replies don't count.
         *
         * @return {@code true} for {@code RSET}, {@code QUIT} and {@code NOOP}
         */
        public boolean isCleanup() {
            return this == RSET || this == QUIT || this == NOOP;
        }
    }

    /**
     * A 4xx or 5xx reply, without its text.
     *
     * @since 0.2.0
     */
    public static final class Reply {

        private static final Pattern ENHANCED = Pattern.compile("^\\d{3}[ -]([245]\\.\\d{1,3}\\.\\d{1,3})(?=\\s|$)");

        /** Phrases that mark a temporary failure as a rate limit; matched in lower case. */
        private static final String[] RATE_LIMITS = {"rate limit", "ratelimit", "rate-limit", "throttl",
            "too many messages", "too many mails", "too many emails", "too many connections",
            "too many concurrent", "sending limit", "sending quota", "unusual rate", "at a rate that"};

        private final Step step;
        private final int code;
        private final String enhanced;
        private final boolean rateLimited;

        private Reply(Step step, int code, String enhanced, boolean rateLimited) {
            this.step = step;
            this.code = code;
            this.enhanced = enhanced;
            this.rateLimited = rateLimited;
        }

        /**
         * Reads the code, the enhanced status code and the rate-limit hint from a reply, then drops its text.
         *
         * @param step     the step the reply answers
         * @param code     the reply code
         * @param response the reply as the server sent it, every line
         * @return the reply
         */
        public static Reply parse(Step step, int code, String response) {
            String text = response == null ? "" : response;
            Matcher enhanced = ENHANCED.matcher(text);
            String status = enhanced.find() && enhanced.group(1).charAt(0) == Integer.toString(code).charAt(0)
                    ? enhanced.group(1) : null;
            boolean rateLimited = "4.7.28".equals(status);
            String lower = text.toLowerCase(Locale.ROOT);
            for (String phrase : RATE_LIMITS) {
                rateLimited |= lower.contains(phrase);
            }
            return new Reply(step, code, status, rateLimited);
        }

        /**
         * Returns the step the reply answers.
         *
         * @return the step
         */
        public Step step() {
            return step;
        }

        /**
         * Returns the reply code.
         *
         * @return from 400 to 599
         */
        public int code() {
            return code;
        }

        /**
         * Returns the enhanced status code, such as {@code 5.1.1}.
         *
         * @return the code, or {@code null} if the reply had none (or one of another class than its code)
         */
        public String enhanced() {
            return enhanced;
        }

        /**
         * Returns whether the reply speaks of a rate limit: enhanced code 4.7.28, or words such as "rate limit",
         * "throttled" or "too many messages".
         *
         * @return whether it does
         */
        public boolean rateLimited() {
            return rateLimited;
        }

        /**
         * Returns the code and enhanced code, such as {@code 550 5.1.1}.
         *
         * @return the codes
         */
        public String codes() {
            return enhanced == null ? Integer.toString(code) : code + " " + enhanced;
        }
    }

    /** The last step that wasn't cleanup: where a failure happened, even once Angus Mail has sent RSET. */
    private Step step = Step.GREETING;
    /** The command under way, cleanup included. */
    private Step current = Step.GREETING;
    private Reply failure;

    /**
     * Creates the transport for one connection.
     *
     * @param session the session with the connection's properties
     * @param url     the server
     * @param ssl     {@code true} for SMTPS ({@code mail.smtps.*} properties), {@code false} for SMTP
     */
    public SmtpWire(Session session, URLName url, boolean ssl) {
        super(session, url, ssl ? "smtps" : "smtp", ssl);
    }

    /**
     * Returns the step under way, or the one before the cleanup ({@code RSET}, {@code QUIT}, {@code NOOP}) that
     * followed it.
     *
     * @return the step
     */
    public Step step() {
        return step;
    }

    /**
     * Returns the first 4xx or 5xx reply since the connection opened or the current message began.
     *
     * @return the reply, or {@code null}
     */
    public Reply failure() {
        return failure;
    }

    /** Forgets the last message's failure before the next one. */
    public void startMessage() {
        failure = null;
    }

    @Override
    protected void sendCommand(String command) throws MessagingException {
        current = Step.of(command);
        if (!current.isCleanup()) {
            step = current;
        }
        super.sendCommand(command);
    }

    @Override
    protected void finishData() throws IOException, MessagingException {
        step = Step.END;
        current = Step.END;
        super.finishData();
    }

    @Override
    protected int readServerResponse() throws MessagingException {
        int code = super.readServerResponse();
        // A refused EHLO makes Angus Mail fall back to HELO, so it isn't the failure; HELO's own reply counts.
        if (failure == null && code >= 400 && code <= 599 && !current.isCleanup() && step != Step.EHLO) {
            failure = Reply.parse(step, code, getLastServerResponse());
        }
        return code;
    }
}
