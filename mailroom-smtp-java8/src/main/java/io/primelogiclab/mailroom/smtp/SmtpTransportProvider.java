package io.primelogiclab.mailroom.smtp;

import io.primelogiclab.mailroom.InvalidConfigException;
import io.primelogiclab.mailroom.Secret;
import io.primelogiclab.mailroom.spi.ConfigKey;
import io.primelogiclab.mailroom.spi.MailTransport;
import io.primelogiclab.mailroom.spi.TransportConfig;
import io.primelogiclab.mailroom.spi.TransportProvider;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/**
 * Creates {@link SmtpTransport}s from configuration, for {@code type: smtp}. Found through
 * {@link java.util.ServiceLoader}.
 *
 * <table>
 *   <caption>Keys</caption>
 *   <tr><th>Key</th><th>Default</th><th>Meaning</th></tr>
 *   <tr><td>{@code host}</td><td>required</td><td>the SMTP server</td></tr>
 *   <tr><td>{@code port}</td><td>by security</td><td>587 for {@code starttls}, 465 for {@code smtps}, 25 for
 *       {@code none}</td></tr>
 *   <tr><td>{@code security}</td><td>{@code starttls}</td><td>{@code starttls}, {@code smtps} or {@code none}</td></tr>
 *   <tr><td>{@code username}</td><td>none</td><td>the login name; needs {@code password}</td></tr>
 *   <tr><td>{@code password}</td><td>none</td><td>the login password; a secret</td></tr>
 *   <tr><td>{@code connect-timeout}</td><td>{@code 10s}</td><td>how long to wait for the connection</td></tr>
 *   <tr><td>{@code read-timeout}</td><td>{@code 30s}</td><td>how long to wait for each reply and write</td></tr>
 *   <tr><td>{@code messages-per-connection}</td><td>{@code 100}</td><td>how many messages a batch sends over one
 *       connection</td></tr>
 * </table>
 *
 * @since 0.1.0
 */
public final class SmtpTransportProvider implements TransportProvider {

    static final ConfigKey HOST = ConfigKey.of("host").required()
            .description("The SMTP server's host name or IP address");
    static final ConfigKey PORT = ConfigKey.of("port")
            .description("The server's port; 587 for starttls, 465 for smtps and 25 for none by default");
    static final ConfigKey SECURITY = ConfigKey.of("security").withDefault("starttls")
            .description("Connection security: starttls, smtps or none");
    static final ConfigKey USERNAME = ConfigKey.of("username")
            .description("The login name; needs password");
    static final ConfigKey PASSWORD = ConfigKey.of("password").secret()
            .description("The login password; needs username");
    static final ConfigKey CONNECT_TIMEOUT = ConfigKey.of("connect-timeout").withDefault("10s")
            .description("How long to wait for the connection");
    static final ConfigKey READ_TIMEOUT = ConfigKey.of("read-timeout").withDefault("30s")
            .description("How long to wait for each of the server's replies and each write");
    static final ConfigKey MESSAGES_PER_CONNECTION = ConfigKey.of("messages-per-connection").withDefault("100")
            .description("How many messages a batch sends over one connection before opening a new one");

    private static final Set<ConfigKey> KEYS = Collections.unmodifiableSet(new LinkedHashSet<ConfigKey>(
            Arrays.asList(HOST, PORT, SECURITY, USERNAME, PASSWORD, CONNECT_TIMEOUT, READ_TIMEOUT,
                    MESSAGES_PER_CONNECTION)));

    /**
     * Creates the provider; {@link java.util.ServiceLoader} calls this.
     *
     * @since 0.1.0
     */
    public SmtpTransportProvider() {
    }

    /**
     * Returns {@code smtp}.
     *
     * @return {@code smtp}
     * @since 0.1.0
     */
    @Override
    public String id() {
        return SmtpTransport.PROVIDER_ID;
    }

    /**
     * Returns {@code host}, {@code port}, {@code security}, {@code username}, {@code password},
     * {@code connect-timeout}, {@code read-timeout} and {@code messages-per-connection}.
     *
     * @return the keys
     * @since 0.1.0
     */
    @Override
    public Set<ConfigKey> configKeys() {
        return KEYS;
    }

    /**
     * Creates a transport.
     *
     * @param name   the transport's name
     * @param config the transport's settings
     * @return the transport
     * @throws InvalidConfigException if a value isn't valid, listing every problem
     * @since 0.1.0
     */
    @Override
    public MailTransport create(String name, TransportConfig config) {
        List<String> problems = new ArrayList<String>();
        String prefix = "transport '" + name + "': ";
        SmtpTransport.Builder builder = SmtpTransport.builder().name(name);
        String host = config.require(HOST.name());
        try {
            builder.host(host);
        } catch (IllegalArgumentException e) {
            problems.add(prefix + "'host' must not hold a space");
        }
        try {
            OptionalInt port = config.integer(PORT.name());
            if (port.isPresent()) {
                builder.port(port.getAsInt());
            }
        } catch (InvalidConfigException e) {
            problems.addAll(e.problems());
        } catch (IllegalArgumentException e) {
            problems.add(prefix + "'port' must be from 1 to 65535");
        }
        SmtpSecurity security = SmtpSecurity.STARTTLS;
        try {
            security = SmtpSecurity.of(config.require(SECURITY.name()));
            builder.security(security);
        } catch (IllegalArgumentException e) {
            problems.add(prefix + "'security' must be starttls, smtps or none");
        }
        Optional<String> username = config.get(USERNAME.name());
        Optional<Secret> password = config.secret(PASSWORD.name());
        if (username.isPresent() && !password.isPresent()) {
            problems.add(prefix + "'username' needs 'password'");
        } else if (password.isPresent() && !username.isPresent()) {
            problems.add(prefix + "'password' needs 'username'");
        } else if (username.isPresent()) {
            if (security == SmtpSecurity.NONE && !SmtpTransport.isLoopback(host)) {
                problems.add(prefix + "'username' and 'password' need security starttls or smtps, unless 'host' is "
                        + "localhost, 127.0.0.1 or ::1");
            }
            builder.username(username.get()).password(password.get());
        }
        try {
            builder.connectTimeout(timeout(config, CONNECT_TIMEOUT));
        } catch (InvalidConfigException e) {
            problems.addAll(e.problems());
        }
        try {
            builder.readTimeout(timeout(config, READ_TIMEOUT));
        } catch (InvalidConfigException e) {
            problems.addAll(e.problems());
        }
        try {
            builder.messagesPerConnection(config.integer(MESSAGES_PER_CONNECTION.name()).getAsInt());
        } catch (InvalidConfigException e) {
            problems.addAll(e.problems());
        } catch (IllegalArgumentException e) {
            problems.add(prefix + "'messages-per-connection' must be at least 1");
        }
        if (!problems.isEmpty()) {
            throw new InvalidConfigException(problems);
        }
        return builder.build();
    }

    /** The key's duration, checked against the builder's range. */
    private static Duration timeout(TransportConfig config, ConfigKey key) {
        Duration timeout = config.duration(key.name()).get();
        try {
            SmtpTransport.checkTimeout(key.name(), timeout);
        } catch (IllegalArgumentException e) {
            throw new InvalidConfigException("transport '" + config.name() + "': '" + key.name()
                    + "' must be from 1ms to " + Integer.MAX_VALUE + "ms");
        }
        return timeout;
    }
}
