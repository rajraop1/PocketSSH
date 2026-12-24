# Verified build toolchains

The checked-in prebuilts were built on macOS 13 with these inputs:

- Zig 0.16.0, official `zig-x86_64-macos-0.16.0.tar.xz`
  from https://ziglang.org/download/0.16.0/zig-x86_64-macos-0.16.0.tar.xz,
  SHA-256 `0387557ed1877bc6a2e1802c8391953baddba76081876301c522f52977b52ba7`.
- Android NDK r30 LTS, official `android-ndk-r30-darwin.dmg`
  from https://dl.google.com/android/repository/android-ndk-r30-darwin.dmg,
  SHA-256 `285f6c877b0bdd3986b4549a0157f9ffcb653cecdf107837c19c8af1ceff37da`.
- GNU sed 4.9 for Toybox's source-generation scripts.
- Python 3 for deterministic BusyBox and Toybox Kconfig overlays.
- A host C compiler for Toybox's upstream applet-manifest generator.

The NDK's API-26 compiler driver is used only to link PRoot's freestanding,
libc-free loader at its fixed load address. BusyBox, Toybox, rsync, the PRoot main
executable, talloc, and the exec limiter use Zig's static Linux-musl targets:
`aarch64-linux-musl` and `arm-linux-musleabihf`.

`build.sh` checks the Zig version and the NDK release before building.  Set
`ZIG`, `ANDROID_NDK`, and `GNU_SED` to the verified installed paths.  Builds
use `SOURCE_DATE_EPOCH=1790028095`, `TZ=UTC`, and a fresh work directory.

The checked-in artifacts were rebuilt in two independent source, build, and
Zig-cache roots; all twelve executable SHA-256 values matched byte-for-byte.
The recipe compiles talloc from its source directory with a relative input
name because its runtime diagnostics contain `__FILE__`. The exec limiter
disables the ELF build ID because Zig/LLD otherwise hashes pre-strip debug
data containing the cache path into the retained build-ID note.
