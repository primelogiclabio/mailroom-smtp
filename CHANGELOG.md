# Changelog

All notable changes to mailroom-smtp are listed here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow [Semantic Versioning](https://semver.org/).

## [Unreleased]

## [0.2.0] - 2026-11-29

### Added

- Integration tests against Mailpit (SMTP-3): `MailpitTest` runs the TCK's `MappingContract` over STARTTLS (Mailpit's
  generated certificate, host name checked) and plain SMTP with a login, plus a batch, a refused login and an
  untrusted certificate, reading each message back through Mailpit's API. CI runs it in its own `mailpit.yml`
  workflow on JDK 8, 21 and 25, with Mailpit 1.34.0 as a service container; locally it needs `MAILPIT_API`.

### Changed

- Each SMTP reply now maps to its failure kind (SMTP-2): a refused login (535, 534, 538, any 5xx to `AUTH`) or 530 is
  `AUTHENTICATION`; a 4xx is `RATE_LIMITED` when its enhanced code is 4.7.28 or its text speaks of a rate limit,
  otherwise `UNAVAILABLE`; a 5xx about the email itself (552, x.3.4, x.2.3, x.6.x, x.1.3, 501 to `MAIL` or `RCPT`)
  is `INVALID_MESSAGE`, and any other 5xx, an unknown recipient included, is `REJECTED`, so mailroom fails over.
  Without a reply, a failure before the end-of-data dot is `UNAVAILABLE` and one after it `UNKNOWN_OUTCOME`.
  `providerCode()` holds the enhanced status code, such as `5.1.1`. The reply that caused a failure is kept even
  when Angus Mail's `RSET` afterwards fails, so a 421 that closes the connection is still reported as 421. Angus
  Mail now logs the transport's conversation under `io.primelogiclab.mailroom.smtp.internal` (not API), which is
  pinned to `INFO` like Angus Mail's own loggers. Passes the TCK's `FailureContract` too.

## [0.1.0] - 2026-11-29

### Added

- `SmtpTransport.sendBatch` sends a list over one connection with one login, instead of one connection per email.
  A precheck-rejected email fails without touching the connection; after a failed email, or every
  `messages-per-connection` messages (new key and builder setting, default 100), the next email gets a new
  connection; a connection or login that fails fails every remaining email without further attempts. A failure's
  status code now comes from Angus Mail's exception (such as 550 for a refused recipient) rather than the last reply,
  which is `RSET`'s 250 after a refused recipient.
- The SMTP transport (SMTP-1): `SmtpTransport` and its builder, and `SmtpTransportProvider` for `type: smtp` with the
  keys `host`, `port`, `security` (`starttls` by default, `smtps` or `none`), `username`, `password` (a secret),
  `connect-timeout` and `read-timeout`. One connection per send; required `STARTTLS` or SMTPS with the certificate and
  host name checked; no password over plain SMTP except to a loopback host. One MIME message per email (text and HTML
  as `multipart/alternative`, inline images in `multipart/related` beside the HTML, attachments in
  `multipart/mixed`, base64 for binary parts), tags and metadata as the `X-Mailroom-Tags` and `X-Mailroom-Metadata`
  headers, Bcc in the envelope only, and the transport's own `Message-ID` (on the from address's domain) as the
  result's message id. Angus Mail's and Jakarta Mail's loggers are pinned to `INFO` unless the app set them, so the
  SMTP conversation stays out of debug logs. Failures are sorted by phase for now: `AUTHENTICATION`, `UNAVAILABLE`
  before the connection is up, `UNKNOWN_OUTCOME` after, so a refused recipient or a 5xx stops mailroom instead of
  failing over; each reply code is mapped in 0.2.0. Passes the TCK's `MappingContract` over STARTTLS, SMTPS and
  plain SMTP, `RedactionContract` and `PrecheckContract`, against a fake SMTP server in the shared tests.
- Module skeleton on mailroom-parent 0.3.0 and mailroom 0.1.0-SNAPSHOT: `mailroom-smtp` (Java 21 set, tested on
  JDK 21 and 25) and `mailroom-smtp-java8` (Java 8 set, tested on JDK 8), each with its `Automatic-Module-Name`
  `io.primelogiclab.mailroom.smtp` and a smoke test, plus tests both sets share in `shared-tests/`.
- Jakarta Mail API 2.1.5 and Angus Mail 2.0.5 in both sets, with a shared test that finds Angus Mail's `smtp` and
  `smtps` providers on each set's JDKs.
- CI and release workflows from mailroom-parent 0.3.0's templates; snapshots deploy from `main`.

[Unreleased]: https://github.com/primelogiclabio/mailroom-smtp/compare/v0.2.0...HEAD
[0.2.0]: https://github.com/primelogiclabio/mailroom-smtp/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/primelogiclabio/mailroom-smtp/tree/v0.1.0
