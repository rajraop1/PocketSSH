# PocketSSH native runtime

This directory contains the complete, rebuildable native command runtime for
PocketSSH. The Android build packages `prebuilt/<abi>/` directly as its JNI
library source directory; the `.so` suffix is an APK packaging convention.
Every file here is a static ELF executable, not a shared library.

## Packaged executables

Both `arm64-v8a` and `armeabi-v7a` contain:

- `libpocketssh_proot.so` — PRoot 5.1.107.92 (Termux fork)
- `libpocketssh_proot_loader.so` — matching freestanding PRoot loader
- `libpocketssh_busybox.so` — BusyBox 1.38.0
- `libpocketssh_toybox.so` — Toybox 0.8.15, full stable `defconfig` suite
- `libpocketssh_rsync.so` — rsync 3.5.2 with bundled popt and zlib
- `libpocketssh_exec_limiter.so` — PocketSSH's 0BSD exec limiter

`SHA256SUMS` covers all twelve executables and every corresponding upstream source
archive. `PROVENANCE.md` records the pinned upstream inputs and Termux reference
commit. `TOOLCHAINS.md` records the verified toolchains. Run `build.sh` with the
documented environment to rebuild both ABIs and repeat the static-ELF audit.

## Command exposure

Do not expose a generic `/bin/busybox`. Bind that focused executable separately
at each approved guest basename.

The exact BusyBox applets are in `manifests/busybox-applets.txt` (12 names):
`ash`, `awk`, `bunzip2`, `bzip2`, `expr`, `less`, `more`, `sh`, `stty`, `unzip`,
`vi`, and `vim`. `vim` is an audited alias of BusyBox `vi`.

The immutable Toybox executable is exposed as `/bin/toybox`. Its exact full stable
command set is in `manifests/toybox-full-applets.txt` (243 names), generated from
upstream's `defconfig` plus the checked-in PocketSSH overrides. Common commands are
also bound directly under the 61 names in `manifests/toybox-applets.txt`.
Toybox `whoami` prints the independently validated app-managed `USER` value rather
than the Android process UID name.

The full suite includes networking, signal, scheduling, identity, and privileged
system-management utilities. Android's app UID and SELinux prevent root elevation,
and the guest deliberately lacks Android system paths, `/proc`, and `/sys`, so many
system utilities are unavailable or limited. Those restrictions do not make PRoot a
security boundary: networking applets can connect or listen, and signal/scheduling
applets can affect PocketSSH processes that share the app UID. SSH accounts must be
trusted.

The standalone command manifest contains only `rsync`. PocketSSH binds the immutable
rsync executable at `/bin/rsync`; it never exposes the APK library filename. A local patch
rejects every option that enters daemon mode, while leaving the `--server` and `--sender`
roles used by normal rsync-over-SSH transfers available. The build disables `openat2`
because PRoot translates it to `openat` while dropping resolution flags; rsync therefore
uses its hardened per-component portable resolver instead.

The local Toybox `df` patch uses `statvfs(2)` on the confined guest path rather
than reading Android's hidden `/proc/mounts`. It reports one `shared-folder`
row for `/` (or for each explicit guest path) without exposing host paths or
mount topology. Filesystem-type filtering with `df -t` is unavailable because
it requires that hidden mount table.

## PRoot invocation contract

Use the matching ABI's executables and set these variables before every launch:

```text
PROOT_LOADER=<absolute nativeLibraryDir>/libpocketssh_proot_loader.so
PROOT_TMP_DIR=<absolute app-private per-session writable temp directory>
PATH=/bin
```

The loader path must be absolute because Android randomizes `nativeLibraryDir`.
The build has no compiled installation path and fails closed if `PROOT_LOADER`
is absent. `PROOT_LOADER_32` is supported only when an arm64 process is
deliberately given a separate 32-bit loader; PocketSSH's normal matching-ABI
launch does not need it.

Use lowercase `--rootfs=<selected-folder>` (or `-r`) and explicit binds only:

```text
libpocketssh_proot.so
  --rootfs=<selected-folder>
  --bind=<private-empty-bin-dir>:/bin
  --bind=<packaged-command>:/bin/<direct-name>  # repeat per direct command
  --bind=<private-session-tmp>:/tmp
  --bind=/dev/null:/dev/null
  --bind=/dev/zero:/dev/zero
  --bind=/dev/random:/dev/random
  --bind=/dev/urandom:/dev/urandom
  --bind=/dev/tty:/dev/tty
  --cwd=/
  --kill-on-exit
  /bin/sh
```

Do not use uppercase `-R` or `-S`; those modes add convenience host bindings.
Do not bind `/proc`, `/sys`, `/system`, `/apex`, or `/data`. Lowercase rootfs
adds none of them. PRoot synthesizes the guest bind destinations, so the shared
folder does not need pre-existing `bin`, `tmp`, or `dev` entries. Do not insert
a literal `--` before the guest command with this PRoot CLI.

For non-PTY SSH exec, invoke the requested approved command through
`libpocketssh_exec_limiter.so`. It applies `PR_SET_PDEATHSIG=SIGHUP`, detects a
parent-death race, sets core dumps to zero, caps open files at 256, caps
processes at 64 where supported, and then calls `execve` with the original
environment.

## Verification scope

The runtime shape, both ABIs, the restricted rootfs/binds, and the limiter were
exercised on a connected Pixel XL running Android 10 (API 29). The build targets
the app's Android 8.0 (API 26) minimum, but no physical API-26 device was
available for this build. The final APK should therefore be regression-tested
on API 26 before a production release.
