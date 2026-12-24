# Pocket SSH changes

This changelog starts with version 0.2.8, based on the project records available in this
workspace. Entries are newest first.

## Maintenance rule

Every user-visible, security, compatibility, dependency, native-runtime, or build change
must be recorded under **Unreleased** in the same change that implements it. Move those
entries to a dated version section only after that version's artifact has been built and
verified.

## [Unreleased]

No changes yet.

## [0.2.10] - 2026-12-24

### Added

- Direct **Internal storage** and **Download** choices that use Android's All files access
  permission without requiring an unavailable system-picker grant.
- **Choose another folder** continues to open Android's picker for ordinary folders under
  primary shared storage.
- This maintained project changelog, linked from the user README.

### Changed

- Stored folder selections now identify either a granted tree URI or a canonical path
  relative to primary shared storage. Existing URI-only selections remain compatible.
- Folder changes and removal continue to affect new logins immediately, while active tree
  sessions retain their previous Android grant until they close.
- Storage labels now use **Internal storage** and the correct singular **Download** name.

### Security

- Direct selections are canonicalized and write-probed before being saved. Absolute paths,
  NULs, backslashes, dot/parent/empty path segments, symlink escapes, Android's protected
  Linux `/`, `Android/data`, and `Android/obb` selection roots are rejected.
- Choosing Internal storage warns that every Android-accessible shared file is exposed to
  each enabled SSH account.

## [0.2.9] - 2026-12-21

### Added

- A visible, enabled, key-only `jumbojet` account is created once when absent, using the
  supplied Ed25519 public key and no default password.
- The bundled key can be viewed and removed like any other per-user key. Disabling or
  deleting the user, or removing the key, persists across later launches and upgrades.
- Key-only accounts are identified accurately in the Users UI, and can optionally receive
  a password later.
- APK distribution copies use versioned filenames, and Settings → About shows the internal
  version name and numeric build code.

### Changed

- Server readiness now requires at least one enabled account with a usable password or SSH
  key.

## [0.2.8]

### Added

- App-managed SSH/SFTP users with password authentication and per-user Ed25519, ECDSA, and
  RSA public keys added by paste or QR scan.
- SSH shell and exec channels, SFTP transfers, and optional `-L`, `-D`, and loopback-only
  `-R` forwarding.
- Full Toybox 0.8.15, a focused BusyBox build, and static rsync 3.5.2 for ARM64 and ARMv7,
  including `find`, `vim`, `less`, `echo`, `df`, and `chmod` access.
- A Monitor tab with receive/send rates, totals, sessions, uptime, and a 60-second graph
  with compact right-side scale labels.
- Home, Monitor, Users, and Settings tabs with larger text and a colorful light theme;
  Light is the default, with Dark and System options.
- Selected-folder SSH/SFTP confinement and Android 11+ All files access for the native
  command runtime. Android 8.0 remains the minimum supported version.

### Fixed

- Interactive-terminal echo, line layout, CR/LF handling, Ctrl-C, Ctrl-D, resize behavior,
  and prompt formatting.

### Security

- App-managed accounts remain separate from Android/Linux users and cannot expose Android
  system root or other apps' private data.
- rsync daemon/listener mode is disabled; rsync is available only through authenticated SSH
  sessions or local runtime use.
