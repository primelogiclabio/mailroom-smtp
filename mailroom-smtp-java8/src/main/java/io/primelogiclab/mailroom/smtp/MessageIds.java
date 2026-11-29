package io.primelogiclab.mailroom.smtp;

import java.security.SecureRandom;
import java.time.Instant;

/**
 * Makes {@code Message-ID} values: {@code <}<i>32 hex digits</i>{@code .}<i>epoch milliseconds in base 36</i>
 * {@code @}<i>domain</i>{@code >}. The 128 random bits make it unique on their own; the time only helps a person
 * reading a log. The domain is the from address's, so the id shows no host name.
 */
final class MessageIds {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private MessageIds() {
    }

    /**
     * Returns a new id with its angle brackets.
     *
     * @param domain the from address's domain, already lower-case ASCII
     * @param now    when the message is written
     */
    static String next(String domain, Instant now) {
        byte[] random = new byte[16];
        RANDOM.nextBytes(random);
        StringBuilder id = new StringBuilder(64 + domain.length()).append('<');
        for (byte b : random) {
            id.append(HEX[(b >> 4) & 0xF]).append(HEX[b & 0xF]);
        }
        return id.append('.').append(Long.toString(now.toEpochMilli(), 36)).append('@').append(domain).append('>')
                .toString();
    }
}
