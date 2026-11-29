package io.primelogiclab.mailroom.smtp;

import io.primelogiclab.mailroom.FailureKind;
import io.primelogiclab.mailroom.SendFailedException;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import jakarta.mail.Transport;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLException;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.eclipse.angus.mail.smtp.SMTPTransport;

/**
 * Turns Jakarta Mail's exceptions into {@link SendFailedException}s. For now (SMTP-1) by phase only: a refused login
 * is {@code AUTHENTICATION}, any other failure before the connection is up is {@code UNAVAILABLE}, and a failure
 * after it is {@code UNKNOWN_OUTCOME}, which never risks a duplicate. Reply codes are mapped in SMTP-2.
 *
 * <p>Neither Jakarta Mail's exception nor the server's reply text is kept, since both can quote addresses; the
 * failure carries the reply code and the kind of network error only.
 */
final class SmtpFailures {

    private SmtpFailures() {
    }

    /** A failure while connecting, switching to TLS or logging in. */
    static SendFailedException connecting(MessagingException e, Transport transport, String where) {
        int reply = replyCode(e, transport);
        if (e instanceof AuthenticationFailedException) {
            return withReply(SendFailedException.builder(FailureKind.AUTHENTICATION,
                    "the SMTP server at " + where + " refused the login"), reply).build();
        }
        return withReply(SendFailedException.builder(FailureKind.UNAVAILABLE,
                "could not connect to the SMTP server at " + where + ": " + reason(e)), reply).build();
    }

    /** A failure once connected: until SMTP-2 reads the reply codes, it may have been sent. */
    static SendFailedException sending(MessagingException e, Transport transport) {
        return withReply(SendFailedException.builder(FailureKind.UNKNOWN_OUTCOME,
                "the SMTP conversation failed after connecting (" + reason(e) + ")"), replyCode(e, transport)).build();
    }

    /**
     * The reply code the failure was about: the one Angus Mail's exception carries, else the server's last reply if
     * it was a 4xx or 5xx (after a refused recipient Angus sends {@code RSET}, so the last reply is a 250), else -1.
     */
    static int replyCode(MessagingException e, Transport transport) {
        for (Throwable cause = e; cause != null; cause = next(cause)) {
            if (cause instanceof SMTPSendFailedException) {
                return ((SMTPSendFailedException) cause).getReturnCode();
            }
            if (cause instanceof SMTPAddressFailedException) {
                return ((SMTPAddressFailedException) cause).getReturnCode();
            }
        }
        int last = transport instanceof SMTPTransport ? ((SMTPTransport) transport).getLastReturnCode() : -1;
        return last >= 400 && last <= 599 ? last : -1;
    }

    private static SendFailedException.Builder withReply(SendFailedException.Builder failure, int reply) {
        return reply >= 100 && reply <= 999 ? failure.statusCode(reply) : failure;
    }

    /** What went wrong, from the exception's type alone. */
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
        if (e instanceof jakarta.mail.SendFailedException) {
            return "a recipient or the message was refused";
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
