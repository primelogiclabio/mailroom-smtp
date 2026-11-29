package io.primelogiclab.mailroom.smtp;

import io.primelogiclab.mailroom.Address;
import io.primelogiclab.mailroom.Attachment;
import io.primelogiclab.mailroom.Email;
import jakarta.mail.Header;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimePart;
import jakarta.mail.internet.MimeUtility;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * Reads a message the {@link FakeSmtpServer} received back into an {@link Email}: the transport's statement of how
 * it maps the model, for the TCK's mapping contract. Bcc comes from the envelope (the recipients that aren't in To
 * or Cc), tags and metadata from the {@code X-Mailroom-*} headers, and the headers MIME itself uses are dropped.
 */
final class MimeDecoder {

    private static final Set<String> RESERVED = new HashSet<String>(Arrays.asList("from", "sender", "reply-to", "to",
            "cc", "bcc", "subject", "date", "message-id", "mime-version", "content-type", "content-transfer-encoding",
            "content-id", "content-disposition", "return-path"));

    private MimeDecoder() {
    }

    static MimeMessage parse(byte[] data) {
        try {
            return new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(data));
        } catch (MessagingException e) {
            throw new AssertionError("the message isn't MIME", e);
        }
    }

    static Email decode(FakeSmtpServer.Received received) {
        return decode(received.data, received.recipients);
    }

    /**
     * Decodes a message's source.
     *
     * @param data       the source
     * @param envelope   the envelope recipients, or at least those not in To or Cc (which become Bcc)
     */
    static Email decode(byte[] data, List<String> envelope) {
        try {
            return decode(parse(data), envelope);
        } catch (MessagingException e) {
            throw new AssertionError("can't read the message", e);
        } catch (IOException e) {
            throw new AssertionError("can't read the message", e);
        }
    }

    private static Email decode(MimeMessage message, List<String> envelope) throws MessagingException, IOException {
        Email.Builder email = Email.builder();
        email.from(address((InternetAddress) message.getFrom()[0]));
        String replyTo = message.getHeader("Reply-To", ",");
        if (replyTo != null) {
            for (InternetAddress address : InternetAddress.parseHeader(replyTo, true)) {
                email.replyTo(address(address));
            }
        }
        Set<String> shown = new HashSet<String>();
        for (Message.RecipientType type : new Message.RecipientType[] {Message.RecipientType.TO,
                Message.RecipientType.CC}) {
            jakarta.mail.Address[] recipients = message.getRecipients(type);
            if (recipients == null) {
                continue;
            }
            for (jakarta.mail.Address recipient : recipients) {
                InternetAddress address = (InternetAddress) recipient;
                shown.add(address.getAddress().toLowerCase(Locale.ROOT));
                if (type == Message.RecipientType.TO) {
                    email.to(address(address));
                } else {
                    email.cc(address(address));
                }
            }
        }
        for (String recipient : envelope) {
            if (!shown.contains(recipient.toLowerCase(Locale.ROOT))) {
                email.bcc(recipient);
            }
        }
        if (message.getSubject() != null) {
            email.subject(message.getSubject());
        }
        Enumeration<Header> headers = message.getAllHeaders();
        while (headers.hasMoreElements()) {
            Header header = headers.nextElement();
            String name = header.getName();
            String value = MimeUtility.decodeText(MimeUtility.unfold(header.getValue()));
            if (name.equalsIgnoreCase(SmtpMime.TAGS_HEADER)) {
                email.tag(value.split(", "));
            } else if (name.equalsIgnoreCase(SmtpMime.METADATA_HEADER)) {
                for (Map.Entry<String, String> entry : object(value).entrySet()) {
                    email.metadata(entry.getKey(), entry.getValue());
                }
            } else if (!RESERVED.contains(name.toLowerCase(Locale.ROOT))) {
                email.header(name, value);
            }
        }
        part(message, email);
        return email.build();
    }

    private static void part(Part part, Email.Builder email) throws MessagingException, IOException {
        if (part.isMimeType("multipart/*")) {
            Multipart multipart = (Multipart) part.getContent();
            for (int i = 0; i < multipart.getCount(); i++) {
                part(multipart.getBodyPart(i), email);
            }
            return;
        }
        String contentId = ((MimePart) part).getContentID();
        String type = new ContentType(part.getContentType()).getBaseType();
        if (contentId != null) {
            String id = contentId.replaceAll("^<|>$", "");
            email.attach(part.getFileName() != null
                    ? Attachment.inline(id, part.getFileName(), type, bytes(part))
                    : Attachment.inline(id, type, bytes(part)));
        } else if (Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition())) {
            email.attach(Attachment.of(part.getFileName(), type, bytes(part)));
        } else if (part.isMimeType("text/plain")) {
            email.text((String) part.getContent());
        } else if (part.isMimeType("text/html")) {
            email.html((String) part.getContent());
        } else {
            throw new AssertionError("unexpected part " + type);
        }
    }

    private static byte[] bytes(Part part) throws MessagingException, IOException {
        InputStream in = part.getInputStream();
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) > 0; ) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    private static Address address(InternetAddress address) {
        return address.getPersonal() != null ? Address.of(address.getPersonal(), address.getAddress())
                : Address.of(address.getAddress());
    }

    /** A flat JSON object of strings, as {@link SmtpMime#metadata(Map)} writes it. */
    static Map<String, String> object(String json) {
        Map<String, String> object = new LinkedHashMap<String, String>();
        int[] at = {0};
        expect(json, at, '{');
        if (peek(json, at) == '}') {
            at[0]++;
            return object;
        }
        while (true) {
            String key = string(json, at);
            expect(json, at, ':');
            object.put(key, string(json, at));
            char next = json.charAt(at[0]++);
            if (next == '}') {
                return object;
            }
            if (next != ',') {
                throw new AssertionError("bad metadata JSON: " + json);
            }
        }
    }

    private static char peek(String json, int[] at) {
        return json.charAt(at[0]);
    }

    private static void expect(String json, int[] at, char c) {
        if (json.charAt(at[0]++) != c) {
            throw new AssertionError("bad metadata JSON, expected " + c + ": " + json);
        }
    }

    private static String string(String json, int[] at) {
        expect(json, at, '"');
        StringBuilder text = new StringBuilder();
        while (true) {
            char c = json.charAt(at[0]++);
            if (c == '"') {
                return text.toString();
            }
            if (c != '\\') {
                text.append(c);
                continue;
            }
            char escaped = json.charAt(at[0]++);
            if (escaped == 'u') {
                text.append((char) Integer.parseInt(json.substring(at[0], at[0] + 4), 16));
                at[0] += 4;
            } else {
                text.append(escaped);
            }
        }
    }
}
