/**
 * The SMTP transport for mailroom, on the Jakarta Mail API with Angus Mail:
 * {@link io.primelogiclab.mailroom.smtp.SmtpTransport} sends to any SMTP relay or submission server, and
 * {@link io.primelogiclab.mailroom.smtp.SmtpTransportProvider} creates it from configuration ({@code type: smtp},
 * keys {@code host}, {@code port}, {@code security}, {@code username}, {@code password}, {@code connect-timeout} and
 * {@code read-timeout}).
 *
 * <p>How an email maps: one MIME message, {@code multipart/mixed} around the body when there are attachments; a text
 * and an HTML body make {@code multipart/alternative}; inline parts sit with the HTML body in
 * {@code multipart/related}, under their {@code Content-ID}. The from address is the envelope sender, and To, Cc and
 * Bcc are the envelope recipients; Bcc never appears in a header. Tags and metadata travel as the
 * {@code X-Mailroom-Tags} and {@code X-Mailroom-Metadata} headers. The transport writes its own {@code Message-ID},
 * on the from address's domain, and returns it as the result's message id. {@code sendBatch} sends a list over one
 * connection, with one login.
 *
 * <p>Security: STARTTLS (required, not opportunistic) by default, or SMTPS; the server's certificate and host name
 * are checked. Plain SMTP ({@link io.primelogiclab.mailroom.smtp.SmtpSecurity#NONE}) carries no password except to a
 * loopback host.
 */
package io.primelogiclab.mailroom.smtp;
