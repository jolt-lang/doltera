# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.3.0] - 2026-12-02

### Added

- `doltera.lite`, a driver for embedded DoltLite, a SQLite fork on Dolt's versioned storage that needs no server. Rows and counts have the shapes `jdbc.core` gives over SQLite. Tests run with `jolt -M:test-lite`.
- A license.

## [0.2.1] - 2026-09-01

### Changed

- `jolt.ffi/write` calls use the argument order from jolt 0.8.0, `(write p type value offset)`. `deps.edn` declares `:jolt/min-version "0.8.0"`, since an older jolt would write to the wrong place without reporting anything.

## [0.2.0] - 2026-08-21

### Changed

- Prepared statements are cached per connection and reused by SQL text, which takes a repeated query from about 0.49ms to about 0.25ms. The cache holds 64 and drops the 16 least recently used at a time. `select-db!` clears it, and an unknown-handle error from the server re-prepares and retries once.

## [0.1.0] - 2026-08-21

### Added

- A MySQL wire protocol client for `dolt sql-server` in pure jolt, with no JVM: the handshake with `mysql_native_password` auth, packet framing, text and binary result sets, prepared statements, and thin wrappers over Dolt's version-control procedures.
