package io.primelogiclab.mailroom.smtp;

import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.ScheduledExecutorService;
import javax.net.ssl.SSLSocketFactory;

/** The Jakarta Mail session properties for one transport's settings. */
final class SmtpProperties {

    private SmtpProperties() {
    }

    /**
     * Builds the properties.
     *
     * @param security       the connection's protection
     * @param host           the server
     * @param port           its port
     * @param auth           whether a username and password are set
     * @param connectTimeout how long to wait for the connection
     * @param readTimeout    how long to wait for each reply, and for each write
     * @param writeTimeouts  the executor that enforces the write timeout, shared by the transport's connections
     * @param sslSockets     a socket factory for tests, or {@code null} for the JDK's trust store
     */
    static Properties of(SmtpSecurity security, String host, int port, boolean auth, Duration connectTimeout,
            Duration readTimeout, ScheduledExecutorService writeTimeouts, SSLSocketFactory sslSockets) {
        String p = "mail." + security.protocol() + ".";
        Properties props = new Properties();
        props.setProperty("mail.transport.protocol", security.protocol());
        props.setProperty(p + "host", host);
        props.setProperty(p + "port", Integer.toString(port));
        props.setProperty(p + "auth", Boolean.toString(auth));
        props.setProperty(p + "connectiontimeout", Long.toString(connectTimeout.toMillis()));
        props.setProperty(p + "timeout", Long.toString(readTimeout.toMillis()));
        props.setProperty(p + "writetimeout", Long.toString(readTimeout.toMillis()));
        // An object, not a string: Angus Mail reads it with get, and otherwise starts a thread per connection.
        props.put(p + "executor.writetimeout", writeTimeouts);
        if (security == SmtpSecurity.STARTTLS) {
            props.setProperty(p + "starttls.enable", "true");
            props.setProperty(p + "starttls.required", "true");
        }
        if (security != SmtpSecurity.NONE) {
            props.setProperty(p + "ssl.checkserveridentity", "true");
            if (sslSockets != null) {
                props.put(p + "ssl.socketFactory", sslSockets);
            }
        }
        // Never write credentials into Angus Mail's protocol trace, whatever the log level.
        props.setProperty("mail.debug.auth", "false");
        props.setProperty("mail.debug.auth.username", "false");
        props.setProperty("mail.debug.auth.password", "false");
        return props;
    }
}
