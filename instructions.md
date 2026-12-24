# Pocket SSH for iPhone — engineering handoff

## Purpose

This document hands the Pocket SSH project to a Codex agent working on a compatible
Apple-silicon Mac. The goal is to build an iPhone version of the existing Android app,
preserving the product experience where iOS permits it and clearly changing the design
where iOS does not.

Read this document and the Android [README](README.md) before changing code. Inspect the
actual Android source when behavior is ambiguous; do not assume that an Android
implementation detail is portable to iOS.

The iPhone app does **not** exist yet. The only iOS code in this workspace is a small
SwiftUI build/install smoke test. Do not report the SSH server, SFTP, shell, account
management, or monitor as implemented until each feature is actually built and tested.

## Repository map

- `app/` — current Android application; this is the product and UI reference.
- `README.md` — concise Android installation and user guide.
- `third_party/native-runtime/` — Android-only Toybox/BusyBox/PRoot/rsync sources,
  patches, prebuilt libraries, and licenses. These binaries cannot be reused on iOS.
- `iPhoneSmokeTest/PocketHello.xcodeproj` — dependency-free SwiftUI smoke-test project.
- `iPhoneSmokeTest/PocketHello/` — welcome screen and tap-counter source only.
- `iPhoneSmokeTest/README.md` — signing/install steps for that smoke test.

Create the real iPhone implementation in a clearly named new directory such as
`ios/PocketSSH/`. Preserve `iPhoneSmokeTest` as evidence and scaffolding unless the user
explicitly asks to remove it. Do not make unrelated Android changes while implementing
the iPhone app.

## Current status and hardware constraint

The smoke-test SwiftUI project has been source-checked and built successfully as an
unsigned `arm64` device app. That proves only that its two Swift files and basic Xcode
project are valid. It has **not** been installed or launched on the user's iPhone.

The machine used for the smoke test was an Intel MacBookPro16,1 on macOS 13.6.9 with
Xcode 15.2 and the iOS 17.2 SDK. Xcode's Devices and Simulators/CoreDevice tooling detected
the connected phone but could not prepare it for development because the phone reports
iOS 27.2.1. That Xcode/Mac combination is too old for the device.

Continue on an Apple-silicon Mac with a current macOS and a current Xcode release that
explicitly supports iOS 27.2.1. Do not infer support from the Xcode version number alone;
confirm that Xcode can prepare the phone and lists it as an eligible run destination.
As checked on 2026-12-21, Apple's
[Xcode system-requirements table](https://developer.apple.com/xcode/system-requirements/)
lists Xcode 27.2/27.3 as supporting iOS 27 devices and requiring macOS Tahoe 26.6 or
later, while the [Xcode 27 release notes](https://developer.apple.com/documentation/xcode-release-notes/xcode-27-release-notes)
state that Xcode 27 runs only on Apple-silicon Macs. Recheck both pages when work starts,
because these requirements change.

Before implementing features, record the output of:

```bash
xcodebuild -version
xcodebuild -showsdks
xcrun devicectl list devices
```

Then sign, install, and launch `PocketHello` on the real phone. Resolve trust, Developer
Mode, Apple Account/team, device-support, and provisioning problems at that stage. A
simulator-only launch is not sufficient.

The smoke project currently targets iOS 16.0 and uses bundle identifier
`com.rj.PocketHello`. The production app needs its own unique bundle identifier and app
name. Use the lowest iOS deployment target that safely supports all selected APIs and
dependencies; iOS 16.0 is a reasonable starting point because it matches the smoke
project and provides modern SwiftUI/QR APIs, but verify rather than raising it
unnecessarily.

## Product intent

Pocket SSH turns a phone on trusted Wi-Fi into an app-managed SSH and SFTP endpoint. It
does not create real operating-system users. A user should be able to:

- choose one folder that SSH and SFTP expose as `/`;
- create, modify, enable/disable, and delete app-managed login accounts;
- authenticate by password or an enrolled per-user SSH public key;
- paste a public key or scan it as a QR code with the phone camera;
- start and stop the server;
- configure the listening port, defaulting to `2222`;
- optionally enable SSH `-L`, `-D`, and loopback-only `-R` tunneling;
- use SFTP to transfer files;
- use a useful, safe set of file-oriented commands in an interactive SSH session;
- see live receive/send rates, totals, active sessions, uptime, and a 60-second graph;
- select Light, Dark, or System appearance, with Light as the default.

The intended client commands are:

```text
ssh -p 2222 USER@PHONE_WIFI_IP
sftp -P 2222 USER@PHONE_WIFI_IP
```

The service is intended for trusted local networks. Do not present it as an
Internet-hardened public server.

## Android reference behavior

The Android implementation currently provides:

- Android 8+ support (`minSdk 26`), no root required.
- Four bottom tabs: **Home**, **Monitor**, **Users**, and **Settings**.
- App-managed accounts, not Linux/Android users.
- Password and per-user public-key authentication.
- Ed25519, ECDSA, and RSA public-key import; RSA must be at least 2048 bits.
- Paste and QR enrollment with a fingerprint confirmation/review flow.
- A selected shared folder used as the SSH/SFTP root. Android 11+ can directly select
  **Internal storage** or **Download** after All files access, while **Choose another
  folder** retains the system picker for ordinary primary-storage subfolders.
- A foreground Android service with CPU, dim-screen, and Wi-Fi locks.
- SSH shell/exec, SFTP, and optional forwarding.
- Port and forwarding edits saved while running and applied at the next start.
- User/folder edits saved while running and used by new logins; active sessions remain
  open with the resources they acquired at login.
- Session/channel limits and loopback-only remote-forward listeners.
- A real Android PTY with echo, editing, CR/LF handling, Ctrl-C, Ctrl-D, resize, `vim`, and
  `less`.
- A PRoot environment containing full Toybox 0.8.15, a focused BusyBox build, and a
  patched static rsync.
- One centralized Android version name/code; the app shows both under Settings → About,
  and Gradle creates version-tagged distribution copies under
  `app/build/outputs/versioned-apk/`.
- A light, colorful card UI. Important reference colors are background `#F8FAFB`, card
  `#FFFFFF`, primary/receive `#4169E1`, send `#E86D3E`, success `#15824D`, primary text
  `#172033`, and secondary text `#667287`.

The Android server is Apache MINA SSHD. It creates a virtual filesystem rooted at the
chosen folder, acquires per-session folder/runtime resources, and invalidates an
authentication attempt if account authorization changes before the SSH session is
promoted. Consult these files for reference behavior:

- `app/src/main/java/com/pocketssh/app/server/PocketSshServer.java`
- `app/src/main/java/com/pocketssh/app/accounts/UserStore.java`
- `app/src/main/java/com/pocketssh/app/accounts/PublicKeyImporter.java`
- `app/src/main/java/com/pocketssh/app/storage/FolderAccessManager.java`
- `app/src/main/java/com/pocketssh/app/monitor/TrafficMonitor.java`
- `app/src/main/java/com/pocketssh/app/ui/ThroughputGraphView.java`
- `app/src/main/java/com/pocketssh/app/MainActivity.java`

Use the Android app as a behavior and visual reference, not as evidence that a feature is
possible on iOS.

## Non-negotiable iOS differences

### Foreground-only server

iOS has no legitimate general-purpose background mode for an arbitrary SSH/SFTP server.
The server can be reliable only while Pocket SSH is visible in the foreground. Setting
`UIApplication.shared.isIdleTimerDisabled = true` while the server is running prevents
automatic screen lock, but it does not prevent suspension after the user switches apps,
manually locks the phone, answers certain system UI, or the system otherwise backgrounds
the process.

Required behavior:

- Make **foreground-only** explicit in onboarding, Home, and the start confirmation.
- Keep the screen awake only while the server is running; restore the previous/default
  behavior when it stops or errors.
- Observe scene lifecycle changes. On loss of active foreground state, stop accepting new
  connections and close the listener/sessions cleanly. Do not claim that the server will
  continue.
- A short `beginBackgroundTask` window may be used only for orderly cleanup, not to keep
  serving indefinitely.
- Do not fake background execution with silent audio, location, VoIP, or another unrelated
  background entitlement.

This foreground-only limitation must be confirmed with the user before calling the iPhone
product complete.

### Folder access

iOS does not offer Android-style All Files Access. Use a system document/folder picker and
a security-scoped URL for exactly the folder the user selected.

Required behavior:

- Pick a folder with the system document picker (`UIDocumentPickerViewController` or the
  equivalent SwiftUI API) without copying it into the app.
- Store a security-scoped bookmark or the appropriate persisted provider reference.
- Resolve it on launch, detect stale/revoked access, and ask the user to choose again.
- Call `startAccessingSecurityScopedResource()` before serving and balance it with
  `stopAccessingSecurityScopedResource()` on every stop/error path.
- Coordinate provider-backed file operations using `NSFileCoordinator` where required.
- Treat the selected folder as virtual `/` for both SSH shell and SFTP.
- Test at least an **On My iPhone** folder and an iCloud Drive folder. Third-party document
  providers may have different latency and filesystem semantics; do not promise support
  until tested.

Every file operation must remain under the selected root. Normalize `.` and `..`, reject
NULs and malformed components, resolve or reject symlinks that escape the root, and avoid
time-of-check/time-of-use path races. A file-descriptor-relative design is preferable for
local filesystem operations; provider-coordinated URLs need equally careful containment.
Add unit tests for traversal and symlink escapes before exposing destructive commands.

### No Toybox, BusyBox, arbitrary binaries, or package installation

The Android native runtime cannot be ported as-is. Android ELF binaries do not run on iOS,
and a normal App Store iOS app cannot `fork`/`exec` arbitrary downloaded executables or
act as a general package manager. Code signing, sandboxing, platform ABI, dynamic-library,
and executable-memory rules all apply.

Therefore:

- Do not bundle or advertise the Android Toybox, BusyBox, PRoot, or rsync executables.
- Do not add an “install package” or “upload a binary and chmod it” workflow.
- Do not claim that `toybox`, `vim`, or a normal native shell exists on iPhone.
- Do not expose `/bin/sh`, `/system`, other apps' private storage, or the complete phone
  filesystem.
- Implement commands in-process in Swift against the selected virtual root.

The first command set should be small and honest. Recommended v1 commands are:

```text
help pwd cd ls find stat cat head tail grep wc
mkdir touch cp mv rm echo printf df du clear exit
```

Implement only commands with well-defined selected-folder semantics. `df` should report
the selected volume's capacity/free space, not an invented folder quota. `chmod` should
either be omitted or return a clear “not supported by this provider/iOS storage” result;
it must never pretend to grant additional access. A simple in-process pager can later be
presented as `less`, but it is not GNU less. A full `vim` clone is out of scope unless a
separately licensed in-process implementation is deliberately integrated and reviewed.

The shell is a virtual command interpreter, not a Unix process. If pipelines, redirection,
globbing, quoting, or chaining are not implemented, document that in `help` and return a
clear error. Do not silently pass strings to any system shell.

### No ordinary rsync-over-SSH in v1

Desktop rsync invokes `rsync --server ...` on the remote side. Since iOS cannot launch a
normal rsync executable, ordinary commands such as this will not work merely because SSH
and SFTP work:

```text
rsync -e 'ssh -p 2222' SOURCE/ USER@PHONE:/DESTINATION/
```

Supporting it would require an audited, in-process implementation of the compatible rsync
wire protocol and server command. That is a substantial separate project. Do not promise
or simulate rsync in v1. Recommend SFTP for transfers. If rsync is later requested, scope
it as a separate milestone with interoperability and GPL/licensing review.

## Target UI

Use SwiftUI unless a UIKit component is needed for the folder picker, camera scanner, or a
lower-level lifecycle integration. Match the Android information architecture and the
approved visual direction: colorful cards on a white/light background, slightly larger
readable type, and concise labels. Light is the default; Dark and System remain options.

### Home

- Title/subtitle: **Home** / **SSH + SFTP over Wi-Fi**.
- Status card: Stopped, Starting, Running, Stopping, or Needs attention.
- Prominent **Start server** / **Stop server** button.
- Current `PHONE_IP:PORT`.
- Copyable SSH and SFTP commands using the first enabled user.
- Folder card with selected folder and read/write/access status.
- Setup checklist while stopped: Wi-Fi, at least one enabled user, and valid folder grant.
- A conspicuous “Runs only while this app is open; the screen stays awake” message.

### Monitor

The user selected the graph-first option:

- Top metric cards: **Receive** and **Send** current rates.
- One graph card titled **Last 60 seconds** with Running/Idle state.
- Blue receive series and orange send series, with subtle fill.
- Compact numeric Y-axis labels on the **right**, not the left.
- Keep the right label gutter narrow and let the plot fill all remaining width from left to
  right. Do not let axis labels consume a large fraction of the card.
- Bottom metric cards: total **Received**, total **Sent**, **Sessions**, and **Uptime**.
- Update once per second without retaining unbounded samples.
- Provide a VoiceOver summary such as current receive/send rates and maximum graph scale;
  color must not be the only distinction.

Count SSH transport bytes consistently. Define whether graph totals include handshake,
shell, SFTP, and forwarding traffic, then test that definition. Use saturating/64-bit
counters and reset session totals only at a clearly defined server start.

### Users

- List app-managed accounts with Enabled/Disabled and Password only / N SSH keys.
- Add, edit, enable/disable, delete, and change password.
- User edits made while running affect new authentication attempts; existing authenticated
  sessions should not be silently killed unless the UI explicitly offers that action.
- Normalize usernames like Android: trim, lowercase, require a leading `a-z`, and then only
  `a-z`, `0-9`, `_`, or `-`. There is no product-level username length cap beyond safe SSH
  protocol/storage resource limits.
- Passwords must be non-empty. Do not add an arbitrary product-level length rule, but do
  cap SSH packet/message sizes globally so an unauthenticated peer cannot exhaust memory.
- Never log passwords, derived values, full authentication packets, or private keys.

### SSH keys

- Each key belongs to exactly one app-managed user.
- Add by paste or QR scan, one plain OpenSSH `.pub` line at a time.
- Reject private-key material and `authorized_keys` option prefixes for v1.
- Show a normalized label, key type, and SHA-256 fingerprint before saving.
- The private key stays on the user's Mac.
- Support only the algorithms actually accepted by the selected SwiftNIO SSH version.
  Ed25519 and the supported ECDSA variants are the initial interoperability target.
  Android also accepts RSA (minimum 2048 bits), but do not advertise RSA on iOS unless the
  resolved library stack can verify it safely and an end-to-end test passes.
- QR scanning needs a camera privacy purpose string and a paste/manual fallback. Prefer
  VisionKit's scanner when available; provide an AVFoundation fallback only if the chosen
  deployment target or device support requires it.

### Settings

- Connection card: Port, default `2222`, valid range `1024...65535`.
- SSH tunneling switch, default Off, with `-L, -R and -D` explanation.
- Storage card: selected folder, Choose/Change, Remove, and current access status.
- Appearance card: Light, Dark, System; default Light.
- While running card: Keep phone awake = On, plus foreground-only warning.
- Capabilities/commands card must list only commands implemented on iOS. It must not copy
  Android's “Full Toybox suite, BusyBox, and rsync” text.

Port and tunneling changes while the server is running should be saved immediately and
apply at the next start. Folder changes should apply to new sessions; an existing session
must retain a valid lease to the folder it started with or be closed safely. If iOS's
security-scoped access makes multiple simultaneous folder leases unsafe, require a stop
for folder replacement and say so in the UI rather than hiding the limitation.

## Recommended technical architecture

Use Swift concurrency to make lifecycle and ownership explicit. A reasonable module split
is:

```text
PocketSSHApp / AppModel (@MainActor)
├── UI (Home, Monitor, Users, Settings, onboarding)
├── ServerController (actor; single lifecycle state machine)
│   ├── SSHListener (SwiftNIO SSH + Network.framework transport)
│   ├── SessionRegistry (limits, cancellation, auth revision)
│   ├── ForwardingPolicy
│   └── TrafficRecorder
├── AuthenticationStore
│   ├── AccountStore
│   ├── PasswordHasher
│   ├── AuthorizedKeyParser
│   └── HostKeyStore
├── FolderGrantStore / FolderLease
├── VirtualFileSystem
│   ├── PathResolver
│   ├── SFTPV3Subsystem
│   └── FileOperationService
└── VirtualShell
    ├── TerminalSession / line editor
    ├── CommandParser
    └── CommandRegistry
```

### Server lifecycle

Represent lifecycle as a serialized state machine such as `stopped`, `starting`,
`running`, `stopping`, and `failed(message)`. Make start idempotent and prevent two
listeners. A successful start should require:

1. active foreground scene;
2. Wi-Fi or an explicitly accepted local-network interface;
3. at least one enabled account;
4. a valid folder lease;
5. a loaded/generated SSH host key;
6. a bound listener on the configured port.

Only show Running after the bind succeeds. On every failure, unwind the listener, leases,
idle-timer flag, tasks, and counters in reverse order. Stop should await closure with a
short timeout, then force-close remaining channels. Do not retain NIO channels or an
active security-scope lease past stop. Retain only the bookmark/provider reference needed
to request a fresh lease on a later start.

### SSH transport

The recommended base is Apple's SwiftNIO family:

- `apple/swift-nio-ssh` for SSH transport, server authentication, channels, and forwarding.
- `apple/swift-nio-transport-services` for a Network.framework-backed listener/event loop
  on Apple platforms.

Start with a narrow proof-of-concept that accepts an SSH connection on a real iPhone and
implements password authentication plus one `exec` response. Validate that the current
releases work together with the selected Xcode/Swift toolchain before building the UI.
There are no approved dependency pins in this handoff. Check current official tags,
package manifests, security advisories, and Xcode compatibility on the new Mac, then pin
exact reviewed versions in `Package.resolved`.

Use a server authentication delegate backed by immutable account snapshots or an actor.
Issue an authentication revision/token after password/key verification and revalidate it
before promoting the connection. This prevents a disable/delete race during login. Apply
explicit limits for concurrent sessions per user, channels per session, authentication
attempts, packet sizes, pending outbound bytes, command length, SFTP requests, open file
handles, and forwarding listeners.

Generate a persistent SSH host key on first launch and keep it in the Keychain. Preserve
it across ordinary upgrades so clients do not see a new host fingerprint every launch.
Provide a deliberate “Regenerate host key” action only if needed, with a clear warning.
Use an algorithm supported by the current library/client matrix; do not assume Secure
Enclave keys are compatible with SwiftNIO SSH without a tested adapter.

### Shell and PTY behavior

SwiftNIO SSH supplies SSH session channels; it does not provide a Unix shell. Implement a
virtual terminal/session state machine. At minimum:

- send a prompt like `USER@pocketssh:/$ `;
- echo typed characters correctly;
- handle CR, LF, and CRLF without double line breaks;
- support backspace/delete and basic cursor-safe editing;
- make Ctrl-C cancel the current in-process command and print a fresh prompt;
- make Ctrl-D close an empty prompt/session and act as EOF where meaningful;
- track PTY resize requests;
- serialize output so asynchronous messages do not corrupt prompt/input layout;
- return exit status for `exec` requests and close the channel cleanly.

The Android project previously had prompt drift and broken Ctrl-C/Ctrl-D; this behavior is
specifically important. Add byte-level terminal tests and test from macOS Terminal with
both interactive `ssh` and one-shot `ssh ... command`.

Configure every accepted SwiftNIO child channel for remote half-closure as recommended by
SwiftNIO SSH (currently `ChannelOptions.allowRemoteHalfClosure = true`), and verify the
exact current API when packages are pinned. Without this, client EOF and orderly SSH
channel close behavior can be incorrect.

For one-shot commands, parse with the same in-process parser. Never forward to `/bin/sh`.
If unsupported syntax is received, return a nonzero status and a precise message.

### SFTP

SwiftNIO SSH does not by itself provide a production SFTP filesystem server. Implement or
adopt an audited **SFTP v3 server subsystem** on top of SSH subsystem channels. Do not
confuse an SFTP client library with a server implementation.

Before choosing a third-party package:

- verify that it implements server mode and the operations needed by OpenSSH `sftp`;
- inspect maintenance activity, tests, protocol bounds checking, and license;
- confirm iOS/Xcode/Swift compatibility;
- audit all path-to-URL conversion and selected-root containment;
- pin the exact revision and retain its license notices.

If no suitable maintained server exists, write a small SFTP v3 codec/state machine with
strict packet-size and handle-count limits. Minimum interoperability target:

- INIT/VERSION;
- REALPATH and canonical `/` behavior;
- STAT/LSTAT/FSTAT;
- OPENDIR/READDIR/CLOSE;
- OPEN/READ/WRITE/CLOSE;
- MKDIR/RMDIR/REMOVE/RENAME;
- clear status mapping for permission, missing file, unsupported operation, and I/O errors.

Test with the macOS OpenSSH `sftp` client, including binary files, zero-byte files,
Unicode names, large transfers, interrupted transfers, rename, recursive client actions,
provider latency, and attempts to escape `/`.

### Forwarding

When the user enables tunneling:

- `direct-tcpip` enables OpenSSH `-L` and `-D`.
- Remote forwarding enables `-R`, but listeners must bind only to the phone's loopback
  interface, never all interfaces.
- Limit remote-forward listeners per SSH connection (Android uses four).
- Apply connect and request timeouts and count forwarded bytes in Monitor.
- Block SSH-agent and X11 forwarding.
- Explain that forwarding lets authenticated users reach phone-local, LAN, and Internet
  destinations from the phone.

Forwarding may cause outgoing local-network access. Include and accurately word
`NSLocalNetworkUsageDescription`, then test the permission flow on a clean install. Check
current Apple documentation to determine whether Bonjour service declarations are
necessary; do not add unrelated Bonjour advertising merely to trigger a prompt.

## Storage and secrets

- Store the SSH host private key in Keychain with an appropriate device-only accessibility
  class, normally usable while the device is unlocked.
- Store password-verifier records (KDF parameters, salt, and derived verifier), never
  plaintext passwords, in Keychain with an appropriate device-only accessibility class.
  Match Android's baseline of
  PBKDF2-HMAC-SHA256, unique random salt, 256-bit output, and at least 210,000 iterations,
  or adopt a stronger reviewed KDF available on iOS. Calibrate to resist abuse without
  making the phone unusable. Use constant-time comparison.
- Account metadata and authorized public keys may live in a versioned local database or
  app-protected file. Use atomic writes/migrations and fail closed on corruption. Never
  overwrite damaged account data with an empty database.
- Keep public-key comments/labels as untrusted display text. Bound imported public-key and
  QR payload sizes before parsing.
- Public keys are not secrets, but account association and migration state are security
  relevant.
- Do not sync host private keys or password verifiers through iCloud by default.
- Turn off verbose protocol logging in release builds; redact usernames where appropriate
  and never log credentials or user file contents.

All app-managed accounts share one iOS app sandbox and one selected-folder grant. They are
authentication identities, not separate Unix users or security containers. A defect in a
shell/SFTP/forwarding handler can therefore expose anything the Pocket SSH process can
access. Keep the exported surface small, apply the same root-containment checks after every
login, and grant access only to trusted accounts.

## Required built-in public key behavior

The following public key must be supplied as an ordinary, removable credential for the
normalized app-managed username `jumbojet` only:

```text
ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIASmmEmU7wyflWI6wD1PdLisPxWa/JWDK/6UIZLkM+Xm rj@SandboxHost-639206206959012096
```

Expected fingerprint:

```text
SHA256:rR7Jd7USM4H3i99M61IMfxFDm51Z+7DvbE0ShGjwAbo
```

Semantics must match Android:

- A separate one-time default-account migration creates a visible, enabled `jumbojet`
  account only when that account is absent. It runs on a fresh install and when upgrading
  from Android v0.2.8.
- The automatically created account is key-only: password authentication is explicitly
  disabled and there is no default password. Setting a password later enables password
  authentication.
- If `jumbojet` already exists, preserve its enabled/disabled and password state. Never
  re-enable or replace an existing account.
- Do **not** authorize this key for any other user.
- If `jumbojet` exists when the revision-1 migration first runs, add the key once if it is
  missing.
- If `jumbojet` is created after that, seed the key during account creation.
- Display it in the user's SSH key list as a normal key with label derived from the comment,
  for example `Included: rj@SandboxHost-639206206959012096`.
- Let the user delete it.
- Persist separate completed key and default-account migration revisions. Deleting the key
  or the entire `jumbojet` account remains deleted across relaunches and upgrades. If the
  user explicitly recreates `jumbojet`, new-account seeding may add the included key again.
  Do not otherwise “heal” a deleted key or account after migration.
- Verify the parsed key material and computed fingerprint in a unit test; do not trust the
  displayed fingerprint constant alone.

Android reference: `app/src/main/java/com/pocketssh/app/accounts/BundledPublicKeys.java`.

This is a public key, not a private credential. It must still be treated as an intentional
authorization grant and covered by account/key management tests.

## Dependencies and licensing

Use Swift Package Manager and commit `Package.resolved` after dependency review. Prefer
small, maintained packages with permissive licenses and avoid bringing in a general shell
or binary runtime.

Expected base dependencies and current understanding:

- SwiftNIO SSH — Apache License 2.0.
- SwiftNIO Transport Services — Apache License 2.0.
- Their transitive Apple SwiftNIO/crypto/collections/atomics dependencies — inspect the
  actual resolved graph and preserve every required notice.
- Any QR fallback or SFTP package — not approved merely by appearing in this document;
  perform source, maintenance, security, and license review first.

Before distributing:

1. generate a resolved dependency inventory with exact versions/revisions;
2. record the upstream URL and license for each direct and transitive dependency;
3. include required acknowledgements/notices in the app or distribution bundle;
4. scan the resolved dependency graph with an actual software-composition/advisory tool
   (for example an OSV-capable scanner or repository Dependabot where available), and
   separately review upstream security advisories; do not mistake SwiftPM checksum or
   package-signature validation for a CVE audit;
5. confirm that no Android GPL binary/source obligation has accidentally been copied into
   the iOS target;
6. review cryptography/export-compliance declarations for App Store Connect/TestFlight.

Do not copy Android Apache MINA SSHD, Toybox, BusyBox, PRoot, or rsync binaries into the
iOS app. Their architecture, runtime model, and/or licensing obligations do not solve the
iOS constraints.

## Implementation milestones

Keep each milestone buildable and testable on the real iPhone. Do not build the complete UI
around an unproven server core.

### Milestone 0 — toolchain and device

- Build, sign, install, and launch `PocketHello` on the iOS 27.2.1 phone.
- Confirm current Xcode supports the device and capture Xcode/Swift/iOS versions.
- Choose a unique bundle identifier and signing team strategy.
- Create the production iOS project and unit/UI test targets.
- Decide and document the minimum iOS deployment target from actual dependency/API needs.

Exit criterion: a signed production-shell app launches on the real phone and CI or a clean
command-line build succeeds.

### Milestone 1 — SSH transport spike

- Pin reviewed SwiftNIO packages.
- Bind a listener on a configurable non-privileged port while foregrounded.
- Generate/persist a host key.
- Authenticate one in-memory test user by password.
- Support one `exec` request such as `echo hello`.
- Confirm macOS OpenSSH host-key and authentication behavior.
- Close listener/sessions on background and Stop.

Exit criterion: a Mac can connect to the real iPhone over Wi-Fi, run the test command, and
observe a stable host fingerprint after app restart.

### Milestone 2 — secure accounts and key enrollment

- Persistent account store and KDF.
- Create/edit/enable/disable/delete/change-password flows.
- Public-key parser, paste, fingerprint review, QR scan, per-user delete.
- Implement the `jumbojet` built-in-key revision semantics exactly.
- Authentication revision/race protection and rate limits.

Exit criterion: password and each advertised key algorithm work end-to-end, disabled or
deleted users cannot start a new session, and all migration tests pass.

### Milestone 3 — selected folder and virtual filesystem

- Folder picker, persisted security-scoped reference, stale/revoked recovery.
- Balanced folder lease lifecycle.
- Root-contained path resolver and provider coordination.
- File operation service plus traversal/symlink/race tests.

Exit criterion: the app can relaunch, reacquire the selected folder, read/write it, and
cannot access any path outside it through adversarial tests.

### Milestone 4 — virtual shell

- Interactive prompt, echo/editing, CR/LF, Ctrl-C, Ctrl-D, resize, orderly exit.
- One-shot exec and exit status.
- Implement and test only the documented in-process commands.
- Add help text that accurately states unsupported shell syntax/features.

Exit criterion: macOS Terminal sessions remain correctly formatted under normal typing,
pasted text, resize, cancellation, EOF, long output, and reconnect.

### Milestone 5 — SFTP v3

- Audited subsystem codec/server.
- Bounded request/handle state.
- Root-contained operations and error mapping.
- OpenSSH SFTP interoperability and large/interrupted transfer testing.

Exit criterion: upload/download/list/rename/delete workflows pass on the real phone and no
SFTP request can escape the selected root.

### Milestone 6 — UI and Monitor

- Complete Home, Monitor, Users, and Settings tabs.
- Light default plus Dark/System.
- Live byte accounting, 60-second graph, right-side scale, totals/sessions/uptime.
- VoiceOver, Dynamic Type, contrast, camera denial, folder denial, and error states.
- Foreground/screen-awake messaging and lifecycle behavior.

Exit criterion: UI matches the approved direction, remains usable at large text sizes, and
all displayed state comes from the server state machine rather than optimistic toggles.

### Milestone 7 — optional forwarding

- Feature-gated `-L`/`-D` direct forwarding.
- Loopback-only, bounded `-R` forwarding.
- Local-network privacy flow and traffic accounting.
- Negative tests for external bind, agent forwarding, and X11 forwarding.

Exit criterion: all three requested forwarding modes work only when enabled and obey the
documented limits.

### Milestone 8 — hardening and distribution

- Fuzz/property tests for SSH-adjacent parsers, SFTP packets, shell parser, and paths.
- Resource limits, cancellation, memory-pressure behavior, and long-run foreground test.
- Release logging/redaction audit and threat-model review.
- License acknowledgements and export-compliance determination.
- TestFlight/Ad Hoc/App Store packaging decision and user installation instructions.

## Security and correctness test checklist

### Authentication

- Correct/wrong/empty/very long password handling without crashes or timing-leaky string
  equality.
- Unknown and disabled users fail closed.
- Delete/disable/change-password during authentication cannot promote a stale attempt.
- Duplicate key rejection and cross-user key isolation.
- Malformed, oversized, multiline, option-prefixed, and private-key paste rejection.
- Built-in key only authorizes `jumbojet` and stays deleted after removal/upgrade.
- Per-IP/session attempt throttling and bounded concurrent unauthenticated connections.

### Filesystem and SFTP

- `../`, repeated separators, absolute paths, Unicode normalization, NUL, extremely long
  names, symlinks, rename races, and provider aliases cannot escape `/`.
- Destructive operations affect only the selected folder.
- Security-scope acquisition/release is balanced on start, stop, failure, background, and
  crash-recovery paths.
- Removed/revoked/stale folder grants fail closed without replacing stored user data.
- Concurrent SFTP/shell operations do not corrupt files or deadlock coordination.
- Interrupted uploads have a documented partial-file behavior.

### SSH/session/terminal

- Stable host key and expected client warning after deliberate regeneration only.
- SSH handshake/auth/channel/packet timeouts and size limits.
- Session and channel limits per user.
- Echo, backspace, CR/LF, Ctrl-C, Ctrl-D, resize, paste, Unicode, and long output.
- One-shot command output, stderr, exit code, and close ordering.
- Backgrounding and manual screen lock terminate or suspend with truthful UI state; no
  claim of continued service.

### Forwarding

- Disabled by default and rejected when off.
- `-L` and `-D` destination/timeouts work when on.
- `-R` binds loopback only and enforces listener count.
- No X11 or agent forwarding.
- Local-network denial produces an actionable error.

### Monitor and lifecycle

- Receive/send direction is correct for shell, SFTP, and forwarding.
- Rates do not overflow and graph retains exactly the intended 60 samples.
- Right-side Y-axis labels remain visible without shrinking the plot excessively.
- Start/stop/restart loops do not leak listeners, tasks, folder leases, or idle-timer state.
- Port-in-use, Wi-Fi loss/change, provider failure, Keychain failure, and low-memory errors
  have recoverable states.

### Accessibility and privacy

- VoiceOver order/labels/actions for all tabs and graph summary.
- Dynamic Type, dark mode, contrast, Reduce Motion, and landscape/small screen layouts.
- Camera and local-network purpose strings accurately describe use.
- No credentials, public-key blobs, private file contents, or full paths leak into analytics
  or release logs.

## Signing and distribution

Decide the intended distribution before release work:

- **Direct Xcode install with a free Personal Team:** suitable for development; provisioning
  normally expires quickly (commonly seven days) and needs reinstall/re-signing.
- **Registered-device development or Ad Hoc:** requires a paid Apple Developer membership,
  correct certificates/profiles, and registered device identifiers.
- **TestFlight:** best for repeatable beta distribution; requires a paid team and App Store
  Connect. External testers require TestFlight App Review; internal testing does not use
  that external-review step.
- **App Store:** requires policy review, privacy disclosures, support metadata, and a clear
  explanation of foreground-only server behavior and selected-folder access.

An `.ipa` sent through WhatsApp or Google Drive is not generally tap-to-install. It must be
correctly signed/provisioned and delivered through a supported installation path. Do not
promise Android-style APK sideloading.

For every release candidate:

- use a unique production bundle identifier and explicit version/build numbers;
- verify Release configuration, archive, signing identity, entitlements, and provisioning;
- inspect the archive for accidental secrets, debug assets, and unneeded entitlements;
- retain dSYMs and a reproducible dependency/version record;
- complete encryption/export-compliance answers for SSH cryptography;
- install through the chosen distribution path on a clean device and test Wi-Fi prompts,
  camera prompts, folder selection, start/stop, SSH, and SFTP.

## Explicitly not implemented yet

As of this handoff, none of the following exists for iPhone:

- production Pocket SSH Xcode project or bundle identifier;
- SSH listener, host key, authentication, sessions, or forwarding;
- SFTP server;
- selected-folder security-scoped persistence;
- account/password/key storage or QR enrollment;
- built-in `jumbojet` key migration;
- virtual shell, commands, PTY behavior, or terminal formatting;
- Monitor counters or graph;
- Home/Monitor/Users/Settings production UI;
- foreground lifecycle/idle-timer handling;
- iPhone tests, TestFlight build, archive, or distributable IPA.

Only the dependency-free PocketHello screen and tap counter have built successfully, and
they have not run on the user's iOS 27.2.1 device.

## Decisions to confirm with the user

Before committing to the complete product, explicitly confirm:

1. The server may run only while Pocket SSH is foregrounded and the screen remains awake.
2. The iPhone version provides an in-process safe command set, not Toybox/BusyBox/full Unix
   shell, arbitrary packages, `vim`, or uploaded executables.
3. Normal rsync-over-SSH is not included; SFTP is the supported file-transfer mechanism.
4. Whether SSH forwarding is required for the first release or can follow SSH/SFTP.
5. Intended distribution: personal Xcode install, Ad Hoc, TestFlight, or App Store.
6. Apple Developer team/bundle identifier preference.
7. Whether an iOS 16 minimum is acceptable after dependency/API verification.

Do not bury these constraints after implementation. They materially affect what the user
can do with the iPhone version.

## Definition of done

The iPhone version is done only when all of the following are true on the real target
iPhone:

- the signed app installs and launches with the selected distribution method;
- the user can select and later restore access to one folder;
- app-managed password and public-key accounts work, including QR enrollment;
- the supplied `jumbojet` public key follows the one-time/removable semantics above;
- SSH interactive and exec sessions have correct formatting, cancellation, EOF, resize,
  exit status, and resource limits;
- SFTP interoperates with macOS OpenSSH and stays rooted in the selected folder;
- start/stop, foreground-only termination, and screen-awake behavior are truthful and
  leak-free;
- Monitor accurately displays receive/send rates, totals, sessions, uptime, and the
  right-labeled 60-second graph;
- Light is the default and Light/Dark/System all render accessibly;
- every advertised command and forwarding mode has an end-to-end test;
- unsupported Toybox/package/rsync behavior is plainly documented;
- security, license, signing, export-compliance, and clean-device release checklists pass.

When reporting progress, distinguish **built**, **simulator-tested**, **device-tested**, and
**distribution-tested**. Never turn a successful compile into a claim that the SSH/SFTP
product works.
