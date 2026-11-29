package io.primelogiclab.mailroom.smtp;

import io.primelogiclab.mailroom.Attachment;
import io.primelogiclab.mailroom.Email;
import io.primelogiclab.mailroom.FailureKind;
import io.primelogiclab.mailroom.Secret;
import io.primelogiclab.mailroom.SendFailedException;
import io.primelogiclab.mailroom.SendResult;
import io.primelogiclab.mailroom.spi.BatchItemResult;
import io.primelogiclab.mailroom.smtp.internal.SmtpWire;
import io.primelogiclab.mailroom.spi.Capability;
import io.primelogiclab.mailroom.spi.MailTransport;
import io.primelogiclab.mailroom.spi.Precheck;
import io.primelogiclab.mailroom.spi.SendContext;
import io.primelogiclab.mailroom.spi.TransportCapabilities;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.URLName;
import jakarta.mail.internet.InternetAddress;
import java.io.UnsupportedEncodingException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLSocketFactory;

/**
 * Sends through an SMTP server with Jakarta Mail and Angus Mail.
 *
 * <pre>{@code
 * MailTransport smtp = SmtpTransport.builder()
 *         .host("smtp.example.com")
 *         .username("apps@example.com")
 *         .password(Secret.env("SMTP_PASSWORD"))
 *         .build();
 * }</pre>
 *
 * <p>Each send opens its own connection: {@code STARTTLS} (required) on port 587 by default, or SMTPS on 465, with
 * the server's certificate and host name checked; then the login, if a username is set, and the message. The
 * transport writes its own {@code Message-ID}, on the from address's domain, and returns it, angle brackets included,
 * as the result's message id. The password is read from its {@link Secret} for each send, so a rotated one is picked
 * up. See the package documentation for how an email becomes MIME. {@link #sendBatch} sends a list of emails over
 * one connection, with one login, opening a new one after a failure or every 100 messages.
 *
 * <p>The precheck asks for a from address, a text or HTML body (SMTP has no provider templates), an HTML body for
 * inline parts to sit beside, and metadata that fits on one header line. Size and recipient limits are the server's.
 *
 * <p>Failures follow the server's reply: a refused login is {@code AUTHENTICATION}; a 4xx is {@code RATE_LIMITED}
 * when it speaks of a rate limit, otherwise {@code UNAVAILABLE}; a 5xx about the email itself (too big, bad
 * content, a malformed address) is {@code INVALID_MESSAGE}, any other 5xx {@code REJECTED}. Without a reply, a
 * failure before the end-of-data dot is {@code UNAVAILABLE} and one after it {@code UNKNOWN_OUTCOME}. The reply
 * code and enhanced status code are kept, never the reply text.
 *
 * <p>Thread-safe. {@link #close()} stops the thread that enforces write timeouts.
 *
 * @since 0.1.0
 */
public final class SmtpTransport implements MailTransport {

    static final String PROVIDER_ID = "smtp";

    static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(30);
    static final int DEFAULT_MESSAGES_PER_CONNECTION = 100;

    private static final Duration MIN_TIMEOUT = Duration.ofMillis(1);
    private static final Duration MAX_TIMEOUT = Duration.ofMillis(Integer.MAX_VALUE);

    private static final TransportCapabilities CAPABILITIES = TransportCapabilities.builder()
            .supports(Capability.TEXT, Capability.HTML, Capability.ATTACHMENTS, Capability.INLINE_IMAGES,
                    Capability.CUSTOM_HEADERS, Capability.TAGS, Capability.METADATA, Capability.MESSAGE_ID)
            .build();

    private final String name;
    private final String host;
    private final int port;
    private final SmtpSecurity security;
    private final String username;
    private final Secret password;
    private final Duration connectTimeout;
    private final Duration readTimeout;
    private final int messagesPerConnection;
    private final SSLSocketFactory sslSockets;
    private final ScheduledThreadPoolExecutor writeTimeouts;
    private final Session session;
    private final AtomicBoolean closed = new AtomicBoolean();

    private SmtpTransport(Builder builder) {
        AngusLogging.guard();
        this.name = builder.name;
        this.host = builder.host;
        this.port = builder.port > 0 ? builder.port : builder.security.defaultPort();
        this.security = builder.security;
        this.username = builder.username;
        this.password = builder.password;
        this.connectTimeout = builder.connectTimeout;
        this.readTimeout = builder.readTimeout;
        this.messagesPerConnection = builder.messagesPerConnection;
        this.sslSockets = builder.sslSockets;
        this.writeTimeouts = new ScheduledThreadPoolExecutor(1, new WriteTimeoutThreads(builder.name));
        this.writeTimeouts.setRemoveOnCancelPolicy(true);
        this.writeTimeouts.setKeepAliveTime(30, TimeUnit.SECONDS);
        this.writeTimeouts.allowCoreThreadTimeOut(true);
        this.session = session(connectTimeout, readTimeout);
    }

    /**
     * Starts a transport.
     *
     * @return a builder
     * @since 0.1.0
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * {@inheritDoc}
     *
     * @since 0.1.0
     */
    @Override
    public String name() {
        return name;
    }

    /**
     * Returns {@code smtp}.
     *
     * @return {@code smtp}
     * @since 0.1.0
     */
    @Override
    public String providerId() {
        return PROVIDER_ID;
    }

    /**
     * Text and HTML bodies, attachments, inline images, custom headers, tags, metadata (as headers), and a message
     * id; no size limit of its own.
     *
     * @return the capabilities
     * @since 0.1.0
     */
    @Override
    public TransportCapabilities capabilities() {
        return CAPABILITIES;
    }

    /**
     * Rejects an email without a from address, one without a text or HTML body (content from an extension, such as
     * a provider's template, can't go over SMTP), one with inline parts but no HTML body to show them, and one whose
     * metadata header is longer than one line (998 characters). The reason names no address.
     *
     * @param email the email
     * @return the verdict
     * @since 0.1.0
     */
    @Override
    public Precheck precheck(Email email) {
        Optional<String> problem = problem(email);
        return problem.isPresent() ? Precheck.reject(problem.get()) : Precheck.ok();
    }

    /**
     * Sends the email over a new connection.
     *
     * @param email   the email
     * @param context the attempt; its deadline shortens the timeouts
     * @return the result, with the {@code Message-ID} the transport wrote as the message id
     * @throws SendFailedException if the server couldn't be reached, refused the login, or the conversation failed;
     *                             {@code INVALID_MESSAGE} for an email {@link #precheck(Email)} rejects
     * @since 0.1.0
     */
    @Override
    public SendResult send(Email email, SendContext context) {
        Objects.requireNonNull(email, "email");
        Objects.requireNonNull(context, "context");
        try {
            if (closed.get()) {
                throw closedFailure();
            }
            Optional<String> problem = problem(email);
            if (problem.isPresent()) {
                throw SendFailedException.builder(FailureKind.INVALID_MESSAGE, problem.get()).build();
            }
            AngusLogging.guard();
            Session session = session(context);
            SmtpMessage message = message(session, email, context.clock().instant());
            Connection connection = new Connection(session, password());
            try {
                connection.open();
                return connection.deliver(message, email, context);
            } finally {
                connection.close();
            }
        } catch (SendFailedException e) {
            throw named(e);
        }
    }

    /**
     * Sends the emails in order over one connection, with one login, instead of one connection each.
     *
     * <ul>
     *   <li>An email {@link #precheck(Email)} rejects is an {@code INVALID_MESSAGE} item and doesn't touch the
     *       connection.</li>
     *   <li>After a failed email the connection is closed, and the next email gets a new one; the failed email is
     *       not sent again, since it may have gone out.</li>
     *   <li>After {@link Builder#messagesPerConnection(int) messagesPerConnection} messages (100 by default) the
     *       transport quits and opens a new connection, since servers limit messages per connection.</li>
     *   <li>If a connection can't be opened or the login is refused, that failure is every remaining email's, with
     *       no further attempts; so is a password that can't be read.</li>
     *   <li>The context's deadline is for the whole batch: it shortens the timeouts, and once it has passed the
     *       remaining emails are {@code UNAVAILABLE} without being sent.</li>
     * </ul>
     *
     * @param emails  the emails
     * @param context the attempt
     * @return one item per email, in the same order
     * @since 0.1.0
     */
    @Override
    public List<BatchItemResult> sendBatch(List<Email> emails, SendContext context) {
        Objects.requireNonNull(emails, "emails");
        Objects.requireNonNull(context, "context");
        List<BatchItemResult> results = new ArrayList<BatchItemResult>(emails.size());
        if (emails.isEmpty()) {
            return results;
        }
        Batch batch = new Batch();
        if (closed.get()) {
            batch.closed = closedFailure();
        } else {
            AngusLogging.guard();
            Session session = session(context);
            try {
                batch.connection = new Connection(session, password());
            } catch (SendFailedException e) {
                batch.failure = e;
            }
        }
        try {
            for (Email email : emails) {
                Objects.requireNonNull(email, "email");
                try {
                    results.add(BatchItemResult.succeeded(sendInBatch(email, context, batch)));
                } catch (SendFailedException e) {
                    results.add(BatchItemResult.failed(named(e)));
                }
            }
        } finally {
            if (batch.connection != null) {
                batch.connection.close();
            }
        }
        return results;
    }

    private SendResult sendInBatch(Email email, SendContext context, Batch batch) {
        if (batch.closed != null) {
            throw batch.closed.toBuilder().build();
        }
        Optional<String> problem = problem(email);
        if (problem.isPresent()) {
            throw SendFailedException.builder(FailureKind.INVALID_MESSAGE, problem.get()).build();
        }
        if (batch.failure != null) {
            throw batch.failure.toBuilder().build();
        }
        Optional<Duration> left = context.timeLeft();
        if (left.isPresent() && left.get().isZero()) {
            throw SendFailedException.builder(FailureKind.UNAVAILABLE,
                    "the attempt's deadline passed before this email was sent").build();
        }
        Connection connection = batch.connection;
        SmtpMessage message = message(connection.session, email, context.clock().instant());
        if (!connection.isOpen()) {
            try {
                connection.open();
            } catch (SendFailedException e) {
                batch.failure = e;
                throw e;
            }
        }
        try {
            return connection.deliver(message, email, context);
        } catch (SendFailedException e) {
            connection.close();
            throw e;
        } finally {
            if (connection.messages >= messagesPerConnection) {
                connection.close();
            }
        }
    }

    private SendFailedException named(SendFailedException failure) {
        return failure.toBuilder().transportName(name).providerId(PROVIDER_ID).build();
    }

    private static SendFailedException closedFailure() {
        return SendFailedException.builder(FailureKind.UNAVAILABLE, "the transport is closed").build();
    }

    /**
     * Stops the thread that enforces write timeouts. Later sends fail as {@code UNAVAILABLE}.
     *
     * @since 0.1.0
     */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            writeTimeouts.shutdownNow();
        }
    }

    /**
     * Returns the transport's name, server and security, never the username or password.
     *
     * @return {@code SmtpTransport[name, host:port, security]}
     */
    @Override
    public String toString() {
        return "SmtpTransport[" + name + ", " + where() + ", " + security.key() + "]";
    }

    private String where() {
        return (host.indexOf(':') >= 0 && !host.startsWith("[") ? "[" + host + "]" : host) + ":" + port;
    }

    private static Optional<String> problem(Email email) {
        if (!email.from().isPresent()) {
            return Optional.of("the email has no from address");
        }
        if (!email.text().isPresent() && !email.html().isPresent()) {
            return Optional.of("SMTP needs a text or HTML body; content from an extension can't be sent over SMTP");
        }
        if (!email.html().isPresent()) {
            for (Attachment attachment : email.attachments()) {
                if (attachment.isInline()) {
                    return Optional.of("inline parts need an HTML body to show them");
                }
            }
        }
        if (SmtpMime.metadataTooLong(email)) {
            return Optional.of("the metadata header is longer than one line (" + SmtpMime.MAX_LINE + " characters)");
        }
        return Optional.empty();
    }

    private static SmtpMessage message(Session session, Email email, Instant now) {
        try {
            return SmtpMime.message(session, email, MessageIds.next(email.from().get().domain(), now),
                    new Date(now.toEpochMilli()));
        } catch (MessagingException e) {
            throw SendFailedException.builder(FailureKind.INVALID_MESSAGE,
                    "the email can't be written as MIME (" + e.getClass().getSimpleName() + ")").build();
        } catch (UnsupportedEncodingException e) {
            throw SendFailedException.builder(FailureKind.INVALID_MESSAGE,
                    "the email can't be written as MIME (no UTF-8)").build();
        }
    }

    private String password() {
        if (password == null) {
            return null;
        }
        try {
            return password.reveal();
        } catch (IllegalStateException e) {
            throw SendFailedException.builder(FailureKind.AUTHENTICATION, "the SMTP password is not available")
                    .cause(e).build();
        }
    }

    /** The shared session, or one with shorter timeouts when the attempt's deadline is nearer. */
    private Session session(SendContext context) {
        Duration connect = capped(connectTimeout, context);
        Duration read = capped(readTimeout, context);
        return connect.equals(connectTimeout) && read.equals(readTimeout) ? session : session(connect, read);
    }

    private Session session(Duration connect, Duration read) {
        return Session.getInstance(SmtpProperties.of(security, host, port, username != null, connect, read,
                writeTimeouts, sslSockets));
    }

    /** The timeout, or the time the attempt has left when that is shorter (at least 1 ms). */
    private static Duration capped(Duration timeout, SendContext context) {
        Optional<Duration> left = context.timeLeft();
        if (!left.isPresent() || left.get().compareTo(timeout) >= 0) {
            return timeout;
        }
        return left.get().compareTo(MIN_TIMEOUT) < 0 ? MIN_TIMEOUT : left.get();
    }

    /** After the message went (or didn't), a failure to say goodbye changes nothing. */
    private static void closeQuietly(Transport transport) {
        try {
            transport.close();
        } catch (MessagingException e) {
            // the outcome is already decided
        } catch (RuntimeException e) {
            // the same
        }
    }

    static Duration checkTimeout(String what, Duration timeout) {
        Objects.requireNonNull(timeout, what);
        if (timeout.compareTo(MIN_TIMEOUT) < 0 || timeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new IllegalArgumentException("the " + what + " must be from 1 ms to " + Integer.MAX_VALUE + " ms");
        }
        return timeout;
    }

    /** Whether a host is {@code localhost} or a loopback literal, the only hosts a password may go to unencrypted. */
    static boolean isLoopback(String host) {
        String h = host.trim().toLowerCase(Locale.ROOT);
        return h.equals("localhost") || h.equals("127.0.0.1") || h.equals("::1") || h.equals("[::1]");
    }

    /** One SMTP connection: opened once, then one message after another. Used by one thread at a time. */
    private final class Connection {

        final Session session;
        private final String secret;
        private SmtpWire transport;
        int messages;

        Connection(Session session, String secret) {
            this.session = session;
            this.secret = secret;
        }

        boolean isOpen() {
            return transport != null;
        }

        /** Connects, switches to TLS and logs in. */
        void open() {
            SmtpWire opening = new SmtpWire(session, new URLName(security.protocol(), host, port, null, null, null),
                    security == SmtpSecurity.SMTPS);
            try {
                opening.connect(host, port, username, secret);
            } catch (MessagingException e) {
                SendFailedException failure = SmtpFailures.classify(e, opening, where());
                closeQuietly(opening);
                throw failure;
            }
            transport = opening;
            messages = 0;
        }

        /** Sends one message over the open connection. */
        SendResult deliver(SmtpMessage message, Email email, SendContext context) {
            InternetAddress[] envelope;
            try {
                envelope = SmtpMime.envelope(email);
            } catch (MessagingException e) {
                throw SendFailedException.builder(FailureKind.INVALID_MESSAGE,
                        "a recipient can't be written as an SMTP address").build();
            }
            messages++;
            transport.startMessage();
            try {
                transport.sendMessage(message, envelope);
            } catch (MessagingException e) {
                throw SmtpFailures.classify(e, transport, where());
            }
            return SendResult.builder()
                    .transportName(name)
                    .providerId(PROVIDER_ID)
                    .providerMessageId(message.messageId())
                    .acceptedAt(context.clock().instant())
                    .build();
        }

        void close() {
            if (transport != null) {
                closeQuietly(transport);
                transport = null;
            }
        }
    }

    /** A batch's state: its connection, or the failure every remaining email gets. */
    private static final class Batch {
        Connection connection;
        SendFailedException closed;
        SendFailedException failure;
    }

    /** Names the write-timeout thread after the transport; a daemon, so it never keeps the JVM alive. */
    private static final class WriteTimeoutThreads implements ThreadFactory {

        private static final AtomicInteger COUNT = new AtomicInteger();

        private final String name;

        WriteTimeoutThreads(String name) {
            this.name = name;
        }

        @Override
        public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "mailroom-smtp-" + name + "-write-timeouts-" + COUNT.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }

    /**
     * Builds an {@link SmtpTransport}. Only the host is required.
     *
     * @since 0.1.0
     */
    public static final class Builder {

        private String name = PROVIDER_ID;
        private String host;
        private int port;
        private SmtpSecurity security = SmtpSecurity.STARTTLS;
        private String username;
        private Secret password;
        private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
        private Duration readTimeout = DEFAULT_READ_TIMEOUT;
        private int messagesPerConnection = DEFAULT_MESSAGES_PER_CONNECTION;
        private SSLSocketFactory sslSockets;

        private Builder() {
        }

        /**
         * Sets the transport's name, used in routes, results and logs.
         *
         * @param name the name; {@code smtp} by default
         * @return this builder
         * @throws IllegalArgumentException if the name is blank
         * @since 0.1.0
         */
        public Builder name(String name) {
            Objects.requireNonNull(name, "name");
            if (name.trim().isEmpty()) {
                throw new IllegalArgumentException("the name must not be blank");
            }
            this.name = name;
            return this;
        }

        /**
         * Sets the SMTP server.
         *
         * @param host a host name or IP address
         * @return this builder
         * @throws IllegalArgumentException if the host is blank or holds a space
         * @since 0.1.0
         */
        public Builder host(String host) {
            Objects.requireNonNull(host, "host");
            String trimmed = host.trim();
            if (trimmed.isEmpty() || trimmed.indexOf(' ') >= 0) {
                throw new IllegalArgumentException("the host must not be blank or hold a space");
            }
            this.host = trimmed;
            return this;
        }

        /**
         * Sets the server's port.
         *
         * @param port from 1 to 65535; by default 587 for {@code STARTTLS}, 465 for SMTPS and 25 for none
         * @return this builder
         * @throws IllegalArgumentException if the port is out of range
         * @since 0.1.0
         */
        public Builder port(int port) {
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("the port must be from 1 to 65535");
            }
            this.port = port;
            return this;
        }

        /**
         * Sets how the connection is protected.
         *
         * @param security the mode; {@link SmtpSecurity#STARTTLS} by default
         * @return this builder
         * @since 0.1.0
         */
        public Builder security(SmtpSecurity security) {
            this.security = Objects.requireNonNull(security, "security");
            return this;
        }

        /**
         * Sets the login name; the server must then offer {@code AUTH}.
         *
         * @param username the name, often an address; needs {@link #password(Secret)}
         * @return this builder
         * @throws IllegalArgumentException if the name is blank
         * @since 0.1.0
         */
        public Builder username(String username) {
            Objects.requireNonNull(username, "username");
            if (username.trim().isEmpty()) {
                throw new IllegalArgumentException("the username must not be blank");
            }
            this.username = username;
            return this;
        }

        /**
         * Sets the password, read for each send.
         *
         * @param password the password, such as {@code Secret.env("SMTP_PASSWORD")}; needs {@link #username(String)}
         * @return this builder
         * @since 0.1.0
         */
        public Builder password(Secret password) {
            this.password = Objects.requireNonNull(password, "password");
            return this;
        }

        /**
         * Sets how long to wait for the connection, cut short by an attempt's deadline.
         *
         * @param timeout from 1 ms to {@code Integer.MAX_VALUE} ms; 10 seconds by default
         * @return this builder
         * @throws IllegalArgumentException if the timeout is out of range
         * @since 0.1.0
         */
        public Builder connectTimeout(Duration timeout) {
            this.connectTimeout = checkTimeout("connect timeout", timeout);
            return this;
        }

        /**
         * Sets how long to wait for each of the server's replies, and for each write, cut short by an attempt's
         * deadline.
         *
         * @param timeout from 1 ms to {@code Integer.MAX_VALUE} ms; 30 seconds by default
         * @return this builder
         * @throws IllegalArgumentException if the timeout is out of range
         * @since 0.1.0
         */
        public Builder readTimeout(Duration timeout) {
            this.readTimeout = checkTimeout("read timeout", timeout);
            return this;
        }

        /**
         * Sets how many messages {@link SmtpTransport#sendBatch} sends over one connection before it quits and opens
         * a new one. Servers limit messages per connection, and one that drops the connection fails the next email.
         *
         * @param messages at least 1; 100 by default
         * @return this builder
         * @throws IllegalArgumentException if the number is below 1
         * @since 0.1.0
         */
        public Builder messagesPerConnection(int messages) {
            if (messages < 1) {
                throw new IllegalArgumentException("the messages per connection must be at least 1");
            }
            this.messagesPerConnection = messages;
            return this;
        }

        /** For tests: TLS sockets from this factory, such as one trusting a test certificate. */
        Builder sslSocketFactory(SSLSocketFactory factory) {
            this.sslSockets = Objects.requireNonNull(factory, "factory");
            return this;
        }

        /**
         * Builds the transport.
         *
         * @return the transport
         * @throws IllegalStateException if no host was set; if only one of the username and password was; or if
         *                               they were with {@link SmtpSecurity#NONE} to a host other than
         *                               {@code localhost}, {@code 127.0.0.1} or {@code ::1}
         * @since 0.1.0
         */
        public SmtpTransport build() {
            if (host == null) {
                throw new IllegalStateException("a host is required: call host(...)");
            }
            if (username != null && password == null) {
                throw new IllegalStateException("a username needs a password: call password(...)");
            }
            if (password != null && username == null) {
                throw new IllegalStateException("a password needs a username: call username(...)");
            }
            if (username != null && security == SmtpSecurity.NONE && !isLoopback(host)) {
                throw new IllegalStateException("a password would go unencrypted: use STARTTLS or SMTPS, or a "
                        + "loopback host");
            }
            return new SmtpTransport(this);
        }
    }
}
