# Changelog

All notable changes to mailroom-smtp are listed here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow [Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added

- The SMTP transport (SMTP-1): `SmtpTransport` and its builder, and `SmtpTransportProvider` for `type: smtp` with the
  keys `host`, `port`, `security` (`starttls` by default, `smtps` or `none`), `username`, `password` (a secret),
  `connect-timeout` and `read-timeout`. One connection per send; required `STARTTLS` or SMTPS with the certificate and
  host name checked; no password over plain SMTP except to a loopback host. One MIME message per email (text and HTML
  as `multipart/alternative`, inline images in `multipart/related` beside the HTML, attachments in
  `multipart/mixed`, base64 for binary parts), tags and metadata as the `X-Mailroom-Tags` and `X-Mailroom-Metadata`
  headers, Bcc in the envelope only, and the transport's own `Message-ID` (on the from address's domain) as the
  result's message id. Angus Mail's and Jakarta Mail's loggers are pinned to `INFO` unless the app set them, so the
  SMTP conversation stays out of debug logs. Failures are sorted by phase for now: `AUTHENTICATION`, `UNAVAILABLE`
  before the connection is up, `UNKNOWN_OUTCOME` after. Passes the TCK's `MappingContract` over STARTTLS, SMTPS and
  plain SMTP, `RedactionContract` and `PrecheckContract`, against a fake SMTP server in the shared tests.
- Module skeleton on mailroom-parent 0.3.0 and mailroom 0.1.0-SNAPSHOT: `mailroom-smtp` (Java 21 set, tested on
  JDK 21 and 25) and `mailroom-smtp-java8` (Java 8 set, tested on JDK 8), each with its `Automatic-Module-Name`
  `io.primelogiclab.mailroom.smtp` and a smoke test, plus tests both sets share in `shared-tests/`.
- Jakarta Mail API 2.1.5 and Angus Mail 2.0.5 in both sets, with a shared test that finds Angus Mail's `smtp` and
  `smtps` providers on each set's JDKs.
- CI and release workflows from mailroom-parent 0.3.0's templates; snapshots deploy from `main`.

[Unreleased]: https://github.com/primelogiclabio/mailroom-smtp/commits/main
