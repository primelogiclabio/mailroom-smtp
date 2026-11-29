# mailroom-smtp

SMTP transport for [mailroom](https://github.com/primelogiclabio/mailroom): sends through any SMTP server, such as an
on-premises relay, a provider's SMTP service, or [Mailpit](https://mailpit.axllent.org/) during development, so a
mailroom app can use SMTP next to its other providers, with routing and failover. It is built on the Jakarta Mail 2.1
API with [Eclipse Angus Mail](https://eclipse-ee4j.github.io/angus-mail/) as the implementation.

> **Status:** 0.2.0 is released. The transport sends text, HTML, attachments and inline images over STARTTLS, SMTPS
> or plain SMTP, with a login, and sends batches over one connection; each SMTP reply maps to its failure kind (in
> 0.1.0 failures were only sorted by phase). Snapshots of the next version are published from `main`.

## Quick start

### 1. Add the dependency

Pick the set by the Java your app runs on: `mailroom-smtp` on Java 21 or newer, `mailroom-smtp-java8` on Java 8 to
20. It brings `mailroom-core` of the same set, the Jakarta Mail API and Angus Mail with it. The artifacts come from
`repo.primelogiclab.io`; add its repositories as shown in [Getting the artifacts](#getting-the-artifacts).

```xml
<dependency>
    <groupId>io.primelogiclab.mailroom</groupId>
    <artifactId>mailroom-smtp</artifactId>   <!-- or mailroom-smtp-java8 -->
    <version>0.2.0</version>
</dependency>
```

### 2. Know your server

- **Host and security.** `STARTTLS` on port 587 is the default; SMTPS (TLS from the first byte) uses 465. Plain SMTP,
  usually on port 25, is for a relay on a trusted network or a local capture server such as Mailpit.
- **A login**, if the server asks for one: a username and a password. Keep the password out of your code and config
  files, for example in an environment variable such as `SMTP_PASSWORD`.
- **A sender the server accepts.** Many relays only send from their own domains.

### 3. Send an email

The same code works on both sets; it's written in Java 8 syntax.

```java
import io.primelogiclab.mailroom.Email;
import io.primelogiclab.mailroom.Mailroom;
import io.primelogiclab.mailroom.Secret;
import io.primelogiclab.mailroom.SendResult;
import io.primelogiclab.mailroom.smtp.SmtpSecurity;
import io.primelogiclab.mailroom.smtp.SmtpTransport;

SmtpTransport smtp = SmtpTransport.builder()
        .host("smtp.example.com")
        .security(SmtpSecurity.STARTTLS)            // the default; port 587 unless you set one
        .username("apps@example.com")
        .password(Secret.env("SMTP_PASSWORD"))      // read for each send, never logged
        .build();

try (Mailroom mailroom = Mailroom.builder()
        .defaultFrom("Example App <no-reply@example.com>")
        .transport(smtp)                            // named "smtp"
        .build()) {
    Email email = Email.builder()
            .to("someone@example.com")
            .subject("Welcome")
            .text("Thanks for signing up.")
            .build();
    SendResult result = mailroom.send(email);
    String messageId = result.providerMessageId().orElse(null);   // the Message-ID the transport wrote
}
```

`send` blocks until the server takes the email. If it doesn't, `send` throws
`io.primelogiclab.mailroom.SendFailedException` (unchecked), whose `kind()` is a `FailureKind` (same package) that
says what went wrong and whether retrying makes sense; see [Errors and limits](#errors-and-limits). Closing the
mailroom closes the transport. Failed sends are also logged through `java.util.logging`, on the logger
`io.primelogiclab.mailroom`.

### Or configure it with properties

The transport registers itself for `type=smtp`, so `Mailroom.fromProperties` finds it on the classpath.

```properties
# mailroom.properties
default-from=Example App <no-reply@example.com>
transports.smtp.type=smtp
transports.smtp.host=smtp.example.com
transports.smtp.username=apps@example.com
```

```java
import io.primelogiclab.mailroom.Email;
import io.primelogiclab.mailroom.Mailroom;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

// in a method that throws IOException; the file is read from the working directory
Properties file = new Properties();
try (Reader in = new InputStreamReader(new FileInputStream("mailroom.properties"), StandardCharsets.UTF_8)) {
    file.load(in);
}
Map<String, String> properties = new HashMap<String, String>();
for (String name : file.stringPropertyNames()) {
    properties.put(name, file.getProperty(name));
}
String password = System.getenv("SMTP_PASSWORD");   // the password stays out of the file
if (password != null) {
    properties.put("transports.smtp.password", password);
}

try (Mailroom mailroom = Mailroom.fromProperties(properties)) {
    Email email = Email.builder().to("someone@example.com").subject("Welcome").text("Thanks for signing up.").build();
    mailroom.send(email);
}
```

`fromProperties` checks the configuration at once: a missing `host`, a username without a password, or a property
name it doesn't know throws `io.primelogiclab.mailroom.InvalidConfigException` listing every problem. To read the file
from the classpath, such as `src/main/resources`, open it with `getClass().getResourceAsStream("/mailroom.properties")`
instead.

| Key under `transports.<name>.` | Default | Meaning |
| --- | --- | --- |
| `type` | | `smtp` |
| `host` | required | The SMTP server's host name or IP address |
| `port` | by `security` | 587 for `starttls`, 465 for `smtps`, 25 for `none` |
| `security` | `starttls` | `starttls`, `smtps` or `none`; see [Security](#security) |
| `username` | none | The login name; needs `password` |
| `password` | none | The login password; needs `username` |
| `connect-timeout` | `10s` | How long to wait for the connection |
| `read-timeout` | `30s` | How long to wait for each of the server's replies, and for each write |
| `messages-per-connection` | `100` | How many messages a batch sends over one connection; see [Batches](#batches) |

An attempt's deadline, when it has one, shortens both timeouts. The mailroom-wide keys, such as `routing.default` for
several transports, are in [mailroom's README](https://github.com/primelogiclabio/mailroom#using-it).

## What it sends

Each send opens its own connection and sends one MIME message:

- **Body:** a text or an HTML part, or both as `multipart/alternative`. Inline images sit with the HTML part in
  `multipart/related`, under their `Content-ID`, so `<img src="cid:logo">` finds them:
  `alternative(text, related(html, images))`.
- **Attachments:** `multipart/mixed` around the body, one part each.
- **Encoding:** text in UTF-8; attachments and inline images in base64, so their bytes arrive exactly. Non-ASCII
  subjects, display names and header values are RFC 2047 encoded, and non-ASCII filenames RFC 2231.
- **Headers:** From, Reply-To, To, Cc, Subject, Date and Message-ID; then the email's own headers; then its tags, as
  `X-Mailroom-Tags: a, b`, and its metadata, as `X-Mailroom-Metadata: {"key":"value"}`, a compact JSON object with
  non-ASCII escaped.
- **Envelope:** the from address is the envelope sender (`MAIL FROM`); To, Cc and Bcc are the envelope recipients
  (`RCPT TO`). Bcc never appears in a header.

The transport writes its own `Message-ID`, such as `<3f2a…9c1d.mihq2x8o@example.com>`: 128 random bits, the time,
and the from address's domain, so it shows no host name. The send result's message id is that header value, angle
brackets included, so a reply's `In-Reply-To` can be matched to it.

### Batches

`SmtpTransport.sendBatch(emails, context)` sends a list over one connection, with one login, and returns one result
per email, in order. An email the precheck rejects fails on its own without touching the connection. After a failed
email the connection is closed and the next email gets a new one; the failed email isn't sent again, since it may
have gone out. After `messages-per-connection` messages (100 by default) the transport quits and opens a new
connection, because servers limit messages per connection. If the connection can't be opened or the login is
refused, every remaining email fails the same way, without further attempts. `Mailroom` has no batch method yet, so
call the transport directly for now.

## Security

| `security` | What happens | Port |
| --- | --- | --- |
| `starttls` (default) | Plain SMTP that must switch to TLS with `STARTTLS` before the login or the message; a server that doesn't offer it fails the send as `UNAVAILABLE` | 587 |
| `smtps` | TLS from the first byte | 465 |
| `none` | No encryption. A username and password are refused unless the host is `localhost`, `127.0.0.1` or `::1` | 25 |

With TLS, the server's certificate must chain to the JVM's trust store and name the host you connect to; neither
check can be turned off. For a relay with a certificate from a private CA, add the CA to the trust store the JVM
uses (`javax.net.ssl.trustStore`).

Logging: Angus Mail logs the SMTP conversation through `java.util.logging`, at `FINE` and `FINEST`, addresses and
message content included. It logs the transport's own conversation under `io.primelogiclab.mailroom.smtp.internal`.
So that a debug level set for everything doesn't show it, the transport pins the `org.eclipse.angus.mail`,
`jakarta.mail` and `io.primelogiclab.mailroom.smtp.internal` loggers to `INFO` while their level is inherited. A level
you set on them yourself is kept; at `FINE` or below, one warning on `io.primelogiclab.mailroom.smtp` says what it
costs. Even then, the login is never logged.

## Errors and limits

Before sending, the transport's precheck rejects an email it can't send, so the router can try another transport
instead:

- no from address;
- no text or HTML body, such as an email whose content comes from another provider's template;
- inline images without an HTML body to show them;
- metadata whose `X-Mailroom-Metadata` header would be longer than one line (998 characters).

Size and recipient limits are the server's own.

When a send fails, `SendFailedException.kind()` says what happened. `statusCode()` holds the server's reply code and
`providerCode()` its enhanced status code, such as `5.1.1`, when there was a reply. The server's reply text, which
can repeat addresses, is read for the enhanced code and signs of a rate limit, then dropped; it is never kept. SMTP
has no `Retry-After`, so a rate limit has no wait.

| The server answers | `kind()` | What mailroom does |
| --- | --- | --- |
| 535, 534, 538 or another 5xx to the login; 530 (a login is required); or the password can't be read | `AUTHENTICATION` | Fails over |
| A 4xx with enhanced code 4.7.28, or whose text speaks of a rate limit, throttling, too many messages or connections, or a sending limit | `RATE_LIMITED` | Fails over |
| Any other 4xx, such as 421 or 451, and 454 to the login | `UNAVAILABLE` | Retries once, then fails over |
| A 5xx about the email itself: 552, x.3.4 or x.2.3 (too big), x.6.x (content), x.1.3 or 501 to `MAIL` or `RCPT` (a malformed address) | `INVALID_MESSAGE` | Stops |
| Any other 5xx, such as an unknown recipient (5.1.1), a refused sender or relay, or spam (5.7.x) | `REJECTED` | Fails over |
| Nothing, before the end-of-data dot: refused, unknown host, timed out, TLS failed, no `STARTTLS`, connection lost | `UNAVAILABLE` | Retries once, then fails over |
| Nothing, after the dot: the connection was lost or timed out waiting for the server's 250 | `UNKNOWN_OUTCOME` | Stops: the email may have gone out |

A server drops a message whose end-of-data dot never came, so a loss before the dot is safe to retry. A message
small enough to fit in the connection's buffer may have its dot sent before the loss shows; then the outcome is
unknown.

## Modules

Like every mailroom module, the transport comes as two sets of jars with the same version and API: one for Java 21
apps and one for Java 8 apps. Use the set that matches mailroom's own: each set depends only on its own mailroom
artifacts.

| Artifact | Set | Depends on |
| --- | --- | --- |
| `mailroom-smtp` | Java 21 | `mailroom-core`, Jakarta Mail API 2.1, Angus Mail 2.0 |
| `mailroom-smtp-java8` | Java 8 | `mailroom-core-java8`, Jakarta Mail API 2.1, Angus Mail 2.0 |

Both sets use the same Angus Mail line, 2.0.x, which runs on Java 8 (from 2.0.1); Angus Mail 2.1 needs Java 11.

The transport uses the `jakarta.mail` packages. An older Java EE server that ships `javax.mail` keeps its own copy:
the packages differ, so the two can sit side by side. A check on a real Java 8 app server is still to come.

## Getting the artifacts

Artifacts are published to `https://repo.primelogiclab.io`, which can be read without signing in: releases to
`releases`, and snapshots of `main` to `snapshots`. Add:

```xml
<repositories>
    <repository>
        <id>primelogiclab-releases</id>
        <url>https://repo.primelogiclab.io/releases</url>
        <snapshots><enabled>false</enabled></snapshots>
    </repository>
    <repository>
        <id>primelogiclab-snapshots</id>
        <url>https://repo.primelogiclab.io/snapshots</url>
        <releases><enabled>false</enabled></releases>
        <snapshots><enabled>true</enabled></snapshots>
    </repository>
</repositories>
```

Coordinates: groupId `io.primelogiclab.mailroom`, artifactIds as above, version `0.2.0`. Only the `releases`
repository is needed for a release.

## Building

Requires Maven 3.9 or newer (or the included wrapper) and JDK 21 or newer to build:

```
./mvnw verify
```

`mailroom-smtp-java8` has a `java8-set` file, which tells
[mailroom-parent](https://github.com/primelogiclabio/mailroom-parent) 0.3.0 to build it for Java 8 and run its tests
on JDK 8. Each set is tested on its own JDKs: the Java 21 set on 21 and 25, the Java 8 set on 8 only, so a build that
runs the tests needs JDK 8 in `~/.m2/toolchains.xml` (see
[mailroom-parent](https://github.com/primelogiclabio/mailroom-parent#running-the-tests-on-another-jdk)). To test on
one JDK, pass its version, which skips the other set's tests:

```
./mvnw verify -Dtest.jdk=8
./mvnw verify -Dtest.jdk=25
```

Tests both sets share live in `shared-tests/java`; tests of one set's implementation stay in its module. CI runs the
Java 8 set's tests on JDK 8 and the Java 21 set's on JDK 21 and 25.

The tests send to a fake SMTP server on loopback (`FakeSmtpServer`), which speaks plain SMTP, `STARTTLS` and SMTPS
with a login, and pass mailroom's TCK contracts (mapping, redaction, precheck) through it. Its certificates are made
at test time by the running JDK's `keytool`, so no key is kept in the repository.

### Tests against Mailpit

`MailpitTest` sends to a real SMTP server, [Mailpit](https://mailpit.axllent.org/), and reads each message back
through its API: the TCK's mapping contract over STARTTLS (trusting the certificate Mailpit makes at start, host name
checked) and over plain SMTP, both with a login. It runs only when `MAILPIT_API` is set. CI runs it in
`.github/workflows/mailpit.yml`, with Mailpit as a service container, on JDK 8, 21 and 25. To run it locally, start
Mailpit with Docker (or Podman, the same arguments):

```
docker run -d --rm --name mailpit -p 127.0.0.1:1025:1025 -p 127.0.0.1:8025:8025 \n    -e MP_SMTP_AUTH=tck:tck-password -e MP_SMTP_AUTH_ALLOW_INSECURE=true \n    -e MP_SMTP_TLS_CERT=sans:localhost -e MP_SMTP_TLS_KEY=sans:localhost axllent/mailpit:v1.34.0
MAILPIT_API=http://localhost:8025 ./mvnw verify -Dtest.jdk=21 -Dtest='MailpitTest*' -Dsurefire.failIfNoSpecifiedTests=false
```

`MAILPIT_SMTP_PORT` sets the SMTP port if it isn't 1025. Each test deletes Mailpit's messages first.

## Compatibility

| mailroom-smtp | Runs on | Built with |
| --- | --- | --- |
| 0.2.x | Java 21, 25 | Maven 3.9+, JDK 21+ and a JDK 8 toolchain, [mailroom-parent](https://github.com/primelogiclabio/mailroom-parent) 0.3.0, mailroom 0.1.x, Jakarta Mail API 2.1.5, Angus Mail 2.0.5 |
| 0.2.x, `-java8` set | Java 8 | The same |
| 0.1.x | Java 21, 25 | Maven 3.9+, JDK 21+ and a JDK 8 toolchain, [mailroom-parent](https://github.com/primelogiclabio/mailroom-parent) 0.3.0, mailroom 0.1.x, Jakarta Mail API 2.1.5, Angus Mail 2.0.5 |
| 0.1.x, `-java8` set | Java 8 | The same |

On Java 21 to 23, Angus Mail holds a lock while it talks to the server, so a send on a virtual thread (such as
mailroom's `sendAsync` default there) keeps its carrier thread busy until it finishes; from Java 24 it doesn't.

## License

[Apache License 2.0](LICENSE)
