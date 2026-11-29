package io.primelogiclab.mailroom.smtp;

import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import org.eclipse.angus.mail.smtp.SMTPMessage;

/** A MIME message that keeps the {@code Message-ID} it was given instead of making one from the local host name. */
final class SmtpMessage extends SMTPMessage {

    private final String messageId;

    SmtpMessage(Session session, String messageId) {
        super(session);
        this.messageId = messageId;
    }

    /** The {@code Message-ID}, with its angle brackets. */
    String messageId() {
        return messageId;
    }

    @Override
    protected void updateMessageID() throws MessagingException {
        setHeader("Message-ID", messageId);
    }
}
