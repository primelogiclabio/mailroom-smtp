package io.primelogiclab.mailroom.smtp;

import io.primelogiclab.mailroom.FailureKind;
import io.primelogiclab.mailroom.SendFailedException;
import io.primelogiclab.mailroom.smtp.internal.SmtpWire;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLException;

/**
 * Turns a failed SMTP conversation into a {@link SendFailedException}, from the server's reply when there is one and
 * from the step it failed at when there isn't.
 *
 * <ul>
 *   <li>{@code AUTHENTICATION}: a refused login (535, 534, 538 or any other 5xx to {@code AUTH}), or 530 (a login is
 *       required).</li>
 *   <li>A 4xx: {@code RATE_LIMITED} when its enhanced code is 4.7.28 or its text speaks of a rate limit, otherwise
 *       {@code UNAVAILABLE}; a 4xx to {@code AUTH} (454) is {@code UNAVAILABLE}.</li>
 *   <li>A 5xx about the email itself is {@code INVALID_MESSAGE}: 552 and x.3.4 or x.2.3 (too big), x.6.x (content),
 *       x.1.3 or 501 to {@code MAIL} or {@code RCPT} (a malformed address). Any other 5xx, such as an unknown
 *       recipient or a policy refusal, is {@code REJECTED}.</li>
 *   <li>No reply: {@code UNAVAILABLE} before the end-of-data dot, since a server drops a message that never ended,
 *       and {@code UNKNOWN_OUTCOME} from the dot on, since the server may have it.</li>
 * </ul>
 *
 * <p>The failure's status code is the reply code and its provider code the enhanced status code, such as
 * {@code 5.1.1}. Neither Jakarta Mail's exception nor the server's reply text is kept, since both can quote addresses.
 */
final class SmtpFailures {

    private SmtpFailures() {
    }

    /** The failure of a conversation on this connection. */
    static SendFailedException classify(MessagingException e, SmtpWire wire, String where) {
        return classify(e, wire.failure(), wire.step(), where);
    }

    static SendFailedException classify(Throwable e, SmtpWire.Reply reply, SmtpWire.Step step, String where) {
        String server = "the SMTP server at " + where;
        if (reply != null) {
            FailureKind kind = kind(reply);
            String what;
            switch (kind) {
                case AUTHENTICATION:
                    what = reply.code() == 530 ? server + " requires a login" : server + " refused the login";
                    break;
                case RATE_LIMITED:
                    what = server + " is limiting the sending rate";
                    break;
                case UNAVAILABLE:
                    what = server + " can't take the email now";
                    break;
                case INVALID_MESSAGE:
                    what = server + " refused the email itself";
                    break;
                default:
                    what = server + " refused the email";
                    break;
            }
            SendFailedException.Builder failure = SendFailedException.builder(kind,
                    what + " (" + reply.codes() + " to " + reply.step().label() + ")").statusCode(reply.code());
            return reply.enhanced() == null ? failure.build() : failure.providerCode(reply.enhanced()).build();
        }
        if (e instanceof AuthenticationFailedException) {
            return SendFailedException.builder(FailureKind.AUTHENTICATION, server + " refused the login").build();
        }
        switch (step) {
            case END:
                return SendFailedException.builder(FailureKind.UNKNOWN_OUTCOME, "lost " + server
                        + " after the end of data, so the email may have been taken (" + reason(e) + ")").build();
            case MAIL:
            case RCPT:
            case DATA:
                return SendFailedException.builder(FailureKind.UNAVAILABLE, "lost " + server + " at "
                        + step.label() + ", before the email was complete (" + reason(e) + ")").build();
            default:
                return SendFailedException.builder(FailureKind.UNAVAILABLE,
                        "could not connect to " + server + ": " + reason(e)).build();
        }
    }

    /** The kind for a 4xx or 5xx reply. */
    static FailureKind kind(SmtpWire.Reply reply) {
        int code = reply.code();
        if (code == 530 || reply.step() == SmtpWire.Step.AUTH && code >= 500) {
            return FailureKind.AUTHENTICATION;
        }
        if (code < 500) {
            return reply.rateLimited() && reply.step() != SmtpWire.Step.AUTH ? FailureKind.RATE_LIMITED
                    : FailureKind.UNAVAILABLE;
        }
        return isTheEmailsFault(reply) ? FailureKind.INVALID_MESSAGE : FailureKind.REJECTED;
    }

    /** A 5xx any server would give the same email: too big, bad content, or a malformed address. */
    private static boolean isTheEmailsFault(SmtpWire.Reply reply) {
        String enhanced = reply.enhanced() == null ? "" : reply.enhanced();
        boolean addressStep = reply.step() == SmtpWire.Step.MAIL || reply.step() == SmtpWire.Step.RCPT;
        return reply.code() == 552
                || enhanced.equals("5.3.4") || enhanced.equals("5.2.3")
                || enhanced.startsWith("5.6.")
                || enhanced.equals("5.1.3")
                || reply.code() == 501 && addressStep;
    }

    /** What went wrong without a reply, from the exception's type alone. */
    static String reason(Throwable e) {
        String message = e.getMessage();
        if (message != null && message.startsWith("STARTTLS is required")) {
            return "the server doesn't offer STARTTLS";
        }
        for (Throwable cause = e; cause != null; cause = next(cause)) {
            if (cause instanceof UnknownHostException) {
                return "unknown host";
            }
            if (cause instanceof ConnectException) {
                return "connection refused";
            }
            if (cause instanceof SocketTimeoutException) {
                return "timed out";
            }
            if (cause instanceof SSLException) {
                return "TLS failed (" + cause.getClass().getSimpleName() + ")";
            }
        }
        return e.getClass().getSimpleName();
    }

    private static Throwable next(Throwable e) {
        Throwable cause = e instanceof MessagingException ? ((MessagingException) e).getNextException() : null;
        if (cause == null) {
            cause = e.getCause();
        }
        return cause == e ? null : cause;
    }
}
