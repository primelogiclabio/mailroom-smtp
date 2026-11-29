package io.primelogiclab.mailroom.smtp;

import io.primelogiclab.mailroom.Address;
import io.primelogiclab.mailroom.Attachment;
import io.primelogiclab.mailroom.Email;
import jakarta.activation.DataHandler;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.internet.MimePart;
import jakarta.mail.internet.MimeUtility;
import jakarta.mail.util.ByteArrayDataSource;
import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Writes an {@link Email} as a MIME message.
 *
 * <ul>
 *   <li>Body: text, HTML, or {@code multipart/alternative} with both. Inline parts go with the HTML body in
 *       {@code multipart/related}, so text and HTML with inline parts is
 *       {@code alternative(text, related(html, inline...))}.</li>
 *   <li>Attachments: {@code multipart/mixed(body, attachment...)}.</li>
 *   <li>Text in UTF-8, with the transfer encoding Jakarta Mail picks; attachments and inline parts always in base64,
 *       so their bytes arrive exactly (a 7bit text part would have its line ends rewritten).</li>
 *   <li>Headers: From, Reply-To, To, Cc (never Bcc), Subject, Date, Message-ID, the email's own headers in order,
 *       then {@code X-Mailroom-Tags} and {@code X-Mailroom-Metadata}. Non-ASCII text is RFC 2047 encoded, filenames
 *       RFC 2231.</li>
 * </ul>
 */
final class SmtpMime {

    static final String TAGS_HEADER = "X-Mailroom-Tags";
    static final String METADATA_HEADER = "X-Mailroom-Metadata";

    /** The longest header line RFC 5322 allows, without its CRLF. */
    static final int MAX_LINE = 998;

    private static final String UTF_8 = "UTF-8";
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private SmtpMime() {
    }

    /**
     * Writes the email; the message's headers are final ({@code saveChanges()} has run).
     *
     * @param session   the session the message belongs to
     * @param email     the email, with a from address and a text or HTML body
     * @param messageId the {@code Message-ID}, with angle brackets
     * @param date      the {@code Date}
     * @throws MessagingException           if Jakarta Mail can't write a part
     * @throws UnsupportedEncodingException never in practice: UTF-8 is always there
     */
    static SmtpMessage message(Session session, Email email, String messageId, Date date)
            throws MessagingException, UnsupportedEncodingException {
        SmtpMessage message = new SmtpMessage(session, messageId);
        Address from = email.from().get();
        message.setFrom(internet(from));
        message.setEnvelopeFrom(from.address());
        if (!email.replyTo().isEmpty()) {
            message.setReplyTo(internet(email.replyTo()));
        }
        if (!email.to().isEmpty()) {
            message.setRecipients(Message.RecipientType.TO, internet(email.to()));
        }
        if (!email.cc().isEmpty()) {
            message.setRecipients(Message.RecipientType.CC, internet(email.cc()));
        }
        if (email.subject().isPresent()) {
            message.setSubject(email.subject().get(), UTF_8);
        }
        message.setSentDate(date);
        for (Map.Entry<String, String> header : email.headers().entrySet()) {
            message.addHeader(header.getKey(), headerValue(header.getKey(), header.getValue()));
        }
        if (!email.tags().isEmpty()) {
            message.addHeader(TAGS_HEADER, MimeUtility.fold(TAGS_HEADER.length() + 2, tags(email)));
        }
        if (!email.metadata().isEmpty()) {
            message.addHeader(METADATA_HEADER, metadata(email.metadata()));
        }

        List<Attachment> attachments = new ArrayList<Attachment>();
        List<Attachment> inline = new ArrayList<Attachment>();
        for (Attachment attachment : email.attachments()) {
            (attachment.isInline() ? inline : attachments).add(attachment);
        }
        if (attachments.isEmpty()) {
            body(message, email, inline);
        } else {
            MimeMultipart mixed = new MimeMultipart("mixed");
            MimeBodyPart body = new MimeBodyPart();
            body(body, email, inline);
            mixed.addBodyPart(body);
            for (Attachment attachment : attachments) {
                mixed.addBodyPart(part(attachment));
            }
            message.setContent(mixed);
        }
        message.saveChanges();
        return message;
    }

    /** The envelope recipients: To, Cc and Bcc, each address once. */
    static InternetAddress[] envelope(Email email) throws MessagingException {
        Map<String, InternetAddress> recipients = new LinkedHashMap<String, InternetAddress>();
        for (Address address : email.recipients()) {
            String key = address.address().toLowerCase(Locale.ROOT);
            if (!recipients.containsKey(key)) {
                recipients.put(key, new InternetAddress(address.address()));
            }
        }
        return recipients.values().toArray(new InternetAddress[0]);
    }

    /** The {@code X-Mailroom-Tags} value: the tags joined with a comma and a space. */
    static String tags(Email email) {
        StringBuilder value = new StringBuilder();
        for (String tag : email.tags()) {
            if (value.length() > 0) {
                value.append(", ");
            }
            value.append(tag);
        }
        return value.toString();
    }

    /**
     * The {@code X-Mailroom-Metadata} value: a compact JSON object with non-ASCII escaped as {@code \}{@code uXXXX},
     * so the header stays ASCII. It has no space to fold at, so it must fit on one line.
     */
    static String metadata(Map<String, String> metadata) {
        StringBuilder json = new StringBuilder("{");
        Iterator<Map.Entry<String, String>> entries = metadata.entrySet().iterator();
        while (entries.hasNext()) {
            Map.Entry<String, String> entry = entries.next();
            string(json, entry.getKey());
            json.append(':');
            string(json, entry.getValue());
            if (entries.hasNext()) {
                json.append(',');
            }
        }
        return json.append('}').toString();
    }

    /** Whether the metadata header would be longer than one line. */
    static boolean metadataTooLong(Email email) {
        return !email.metadata().isEmpty()
                && METADATA_HEADER.length() + 2 + metadata(email.metadata()).length() > MAX_LINE;
    }

    private static void string(StringBuilder json, String text) {
        json.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') {
                json.append('\\').append(c);
            } else if (c < 0x20 || c > 0x7E) {
                json.append("\\u").append(HEX[(c >> 12) & 0xF]).append(HEX[(c >> 8) & 0xF])
                        .append(HEX[(c >> 4) & 0xF]).append(HEX[c & 0xF]);
            } else {
                json.append(c);
            }
        }
        json.append('"');
    }

    /** Text, HTML, or both as alternatives, with the inline parts beside the HTML. */
    private static void body(MimePart target, Email email, List<Attachment> inline) throws MessagingException {
        boolean hasText = email.text().isPresent();
        boolean hasHtml = email.html().isPresent();
        if (hasText && hasHtml) {
            MimeMultipart alternative = new MimeMultipart("alternative");
            MimeBodyPart text = new MimeBodyPart();
            text.setText(email.text().get(), UTF_8, "plain");
            alternative.addBodyPart(text);
            MimeBodyPart html = new MimeBodyPart();
            html(html, email.html().get(), inline);
            alternative.addBodyPart(html);
            target.setContent(alternative);
        } else if (hasHtml) {
            html(target, email.html().get(), inline);
        } else {
            target.setText(email.text().get(), UTF_8, "plain");
        }
    }

    private static void html(MimePart target, String html, List<Attachment> inline) throws MessagingException {
        if (inline.isEmpty()) {
            target.setText(html, UTF_8, "html");
            return;
        }
        MimeMultipart related = new MimeMultipart("related");
        MimeBodyPart htmlPart = new MimeBodyPart();
        htmlPart.setText(html, UTF_8, "html");
        related.addBodyPart(htmlPart);
        for (Attachment attachment : inline) {
            related.addBodyPart(part(attachment));
        }
        target.setContent(related);
    }

    private static MimeBodyPart part(Attachment attachment) throws MessagingException {
        MimeBodyPart part = new MimeBodyPart();
        part.setDataHandler(new DataHandler(new ByteArrayDataSource(attachment.content(),
                attachment.contentType())));
        part.setHeader("Content-Transfer-Encoding", "base64");
        if (attachment.isInline()) {
            part.setDisposition(Part.INLINE);
            part.setContentID("<" + attachment.contentId().get() + ">");
        } else {
            part.setDisposition(Part.ATTACHMENT);
        }
        if (attachment.filename().isPresent()) {
            part.setFileName(attachment.filename().get());
        }
        return part;
    }

    private static String headerValue(String name, String value) throws UnsupportedEncodingException {
        String encoded = ascii(value) ? value : MimeUtility.encodeText(value, UTF_8, null);
        return MimeUtility.fold(name.length() + 2, encoded);
    }

    private static boolean ascii(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 0x7E) {
                return false;
            }
        }
        return true;
    }

    private static InternetAddress internet(Address address) throws UnsupportedEncodingException {
        return address.displayName().isPresent()
                ? new InternetAddress(address.address(), address.displayName().get(), UTF_8)
                : new InternetAddress(address.address(), null, UTF_8);
    }

    private static InternetAddress[] internet(List<Address> addresses) throws UnsupportedEncodingException {
        InternetAddress[] internet = new InternetAddress[addresses.size()];
        for (int i = 0; i < internet.length; i++) {
            internet[i] = internet(addresses.get(i));
        }
        return internet;
    }
}
