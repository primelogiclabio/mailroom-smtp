package io.primelogiclab.mailroom.smtp;

import java.util.Locale;
import java.util.Objects;

/**
 * How the connection to the SMTP server is protected.
 *
 * @since 0.1.0
 */
public enum SmtpSecurity {

    /**
     * Plain SMTP that must switch to TLS with {@code STARTTLS} before anything else is sent; a server that doesn't
     * offer it fails the send. Port 587 by default. The default.
     *
     * @since 0.1.0
     */
    STARTTLS("starttls", 587, "smtp"),

    /**
     * TLS from the first byte (SMTPS, "implicit TLS"). Port 465 by default.
     *
     * @since 0.1.0
     */
    SMTPS("smtps", 465, "smtps"),

    /**
     * No encryption, for relays on a trusted network and local capture servers. A username and password are refused
     * unless the host is {@code localhost}, {@code 127.0.0.1} or {@code ::1}. Port 25 by default.
     *
     * @since 0.1.0
     */
    NONE("none", 25, "smtp");

    private final String key;
    private final int defaultPort;
    private final String protocol;

    SmtpSecurity(String key, int defaultPort, String protocol) {
        this.key = key;
        this.defaultPort = defaultPort;
        this.protocol = protocol;
    }

    /**
     * Returns the configuration value: {@code starttls}, {@code smtps} or {@code none}.
     *
     * @return the key
     * @since 0.1.0
     */
    public String key() {
        return key;
    }

    /**
     * Returns the port used when none is set: 587, 465 or 25.
     *
     * @return the port
     * @since 0.1.0
     */
    public int defaultPort() {
        return defaultPort;
    }

    /** The Jakarta Mail protocol name: {@code smtps} for SMTPS, otherwise {@code smtp}. */
    String protocol() {
        return protocol;
    }

    /**
     * Finds the mode for a configuration value, ignoring case and surrounding space.
     *
     * @param key {@code starttls}, {@code smtps} or {@code none}
     * @return the mode
     * @throws IllegalArgumentException if the value names no mode
     * @since 0.1.0
     */
    public static SmtpSecurity of(String key) {
        Objects.requireNonNull(key, "key");
        String wanted = key.strip().toLowerCase(Locale.ROOT);
        for (SmtpSecurity security : values()) {
            if (security.key.equals(wanted)) {
                return security;
            }
        }
        throw new IllegalArgumentException("security must be starttls, smtps or none");
    }
}
