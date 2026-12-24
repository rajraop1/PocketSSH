# PocketSSH Toybox runtime

## Inputs

- Toybox 0.8.15: `sources/toybox-0.8.15.tar.gz`
- Source SHA-256: `44e2bab43dfe2c171743297631ce558c6d9ed38b87a66fd751cef617574b375e`
- Resolved configuration: `config/toybox-full.config`
- Defconfig overlay: `config/toybox-full-overrides.config`
- Full applet manifest: `manifests/toybox-full-applets.txt`
- Direct-name manifest: `manifests/toybox-applets.txt`
- Apply `patches/toybox/*.patch` in numeric order.
- Compiler: Zig 0.16.0, using `tools/zig-cc-wrapper.sh`.
- Host tools: GNU sed 4.9, Python 3, and a C compiler.

Put executable GNU `sed` and `gsed` names first in `PATH`. Toybox's source
generation uses GNU-sed behavior in multiple places; macOS `/usr/bin/sed` is not
sufficient. The host C compiler builds upstream `scripts/install.c`, which emits
the enabled installed applet names without executing the target binary.

## Configuration and targets

Upstream `make defconfig` is the full stable, maximum-sane Toybox configuration.
The build regenerates it, applies `toybox-full-overrides.config`, removes the
nondeterministic generated header line, and compares the result byte-for-byte
with `toybox-full.config`. The overlay disables SUID support and compressed help
and retains `diff`, `gzip`, and `tr` from PocketSSH's earlier command suite.

Set `VERSION=0.8.15`, `LDFLAGS=-static`, and `NOSTRIP=1` for the build. Use a
no-spaces path to the compiler wrapper because upstream's build script expands
`CC` without quoting it.

- `arm64-v8a`: `POCKETSSH_ZIG_TARGET=aarch64-linux-musl`
- `armeabi-v7a`: `POCKETSSH_ZIG_TARGET=arm-linux-musleabihf`

The final files are named `libpocketssh_toybox.so` under each ABI's `prebuilt`
directory. Confirm with `llvm-readelf` that each is `ET_EXEC` and has no
`PT_INTERP` or `DT_NEEDED` entries.

The build also compiles and runs `scripts/install.c`, adds the `toybox`
multiplexer name, sorts the result under the C locale, and compares it with
`manifests/toybox-full-applets.txt`. This fails closed if an upstream config or
local patch changes the 243-name command set.

The local `whoami` patch reads the SSH session's `USER` and independently
validates the unbounded `[a-z][a-z0-9_-]*` account name before printing it. The
local `df` patch obtains capacity data with `statvfs(2)` so it does not need the
intentionally hidden Android mount table. It labels results `shared-folder`, maps
them to guest `/`, and rejects `-t` rather than revealing or guessing filesystem
types.

## Command exposure

Bind the immutable executable as `/bin/toybox`. Users can run `toybox` to list
the compiled applets and `toybox COMMAND` to invoke any command in the full
manifest. PocketSSH additionally binds the same executable under the 61 common
direct names in `manifests/toybox-applets.txt`.

The compiled set includes networking, signal, scheduling, identity, and
privileged system-management commands. They remain confined to the unprivileged
Android app UID and cannot obtain root. Many require unavailable privileges or
the intentionally hidden `/proc`, `/sys`, system, or device paths and therefore
fail or provide limited results. Networking commands can still connect or listen,
and signal tools can affect other PocketSSH children that share the app UID.
PRoot is not a security boundary, so only trusted accounts should receive SSH
access.

Full Toybox is not a package manager and does not make downloaded native ELF
files executable. Android 10 and newer restrict execution from app-writable
locations, shared storage is normally mounted `noexec`, and dynamically linked
Linux programs commonly need loaders and libraries that are absent here.

## Rebuilt artifacts

`SHA256SUMS` records both ABI-specific Toybox executables after the complete
native build. Release verification requires two independent source/build/cache
roots to produce byte-identical artifacts, followed by the static-ELF audit and
device tests on both supported ABIs where practical.
