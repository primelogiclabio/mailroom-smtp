package io.primelogiclab.mailroom.smtp;

import io.primelogiclab.mailroom.smtp.internal.SmtpWire;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Keeps Jakarta Mail and Angus Mail from logging the SMTP conversation when an application turns on debug logging in
 * general. Angus Mail logs through {@code java.util.logging}: at {@code FINE} what it does, and at {@code FINEST}
 * every line sent and received, addresses and the whole message included, under the package of the transport class:
 * {@code io.primelogiclab.mailroom.smtp.internal} for {@link SmtpWire}. While the application hasn't set the levels of
 * {@code org.eclipse.angus.mail}, {@code jakarta.mail} and {@code io.primelogiclab.mailroom.smtp.internal} itself,
 * they are pinned to {@code INFO}, so a root logger at {@code FINE} (or DEBUG through an SLF4J bridge) shows none of
 * it. A level the application did set, on those loggers or on their {@code smtp} and {@code protocol} children, is
 * left alone; if it is {@code FINE} or below, one {@code WARNING} per JVM says what it costs.
 */
final class AngusLogging {

    static final String ANGUS = "org.eclipse.angus.mail";
    static final String JAKARTA = "jakarta.mail";
    static final String SMTP = "org.eclipse.angus.mail.smtp";
    static final String PROTOCOL = "org.eclipse.angus.mail.smtp.protocol";
    static final String WIRE = "io.primelogiclab.mailroom.smtp.internal";
    static final String WIRE_PROTOCOL = "io.primelogiclab.mailroom.smtp.internal.protocol";

    /** Held strongly: JUL forgets the level of a logger nobody references. */
    private static final Logger[] PINNED = {Logger.getLogger(ANGUS), Logger.getLogger(JAKARTA),
        Logger.getLogger(WIRE)};
    private static final Logger[] CHILDREN = {Logger.getLogger(SMTP), Logger.getLogger(PROTOCOL),
        Logger.getLogger(WIRE_PROTOCOL)};
    private static final Logger LOG = Logger.getLogger("io.primelogiclab.mailroom.smtp");
    private static final AtomicBoolean WARNED = new AtomicBoolean();

    private AngusLogging() {
    }

    /**
     * Pins the loggers whose level is inherited to {@code INFO}, or warns once if the application set one to
     * {@code FINE} or below. Cheap enough for every send, which also pins them again after a
     * {@code LogManager.readConfiguration()} cleared the levels.
     */
    static void guard() {
        String verbose = null;
        for (Logger logger : PINNED) {
            Level level = logger.getLevel();
            if (level == null) {
                logger.setLevel(Level.INFO);
            } else if (level.intValue() <= Level.FINE.intValue()) {
                verbose = logger.getName();
            }
        }
        for (Logger logger : CHILDREN) {
            Level level = logger.getLevel();
            if (level != null && level.intValue() <= Level.FINE.intValue()) {
                verbose = logger.getName();
            }
        }
        if (verbose != null && WARNED.compareAndSet(false, true)) {
            LOG.warning(verbose + " is at FINE or below, so Angus Mail logs the SMTP conversation, addresses and "
                    + "message content included; set it to INFO or above");
        }
    }

    /** Lets a test see the warning again. */
    static void resetForTests() {
        WARNED.set(false);
    }
}
