# Native runtime provenance

All corresponding source archives needed for the shipped native executables
are stored in `sources/`.  Hashes are SHA-256.

| Component | Version | Upstream archive | SHA-256 |
| --- | --- | --- | --- |
| BusyBox | 1.38.0 | https://busybox.net/downloads/busybox-1.38.0.tar.bz2 | `34f9ea6ff8636f2c9241153b9114eefa9e65674a45318ae1ef95bb5f31c53bb2` |
| PRoot (Termux fork) | 5.1.107.92 | https://github.com/termux/proot/archive/v5.1.107.92.zip | `29385d1ddb619a9c4449ab512bfd55032034b22f724ddf98fc95ff300ea32135` |
| rsync | 3.5.2 | https://download.samba.org/pub/rsync/src/rsync-3.5.2.tar.gz | `a10d591825251e070f74c98df3daad195def4ed81b4a2de16169026aea33f6c8` |
| talloc | 2.4.3 | https://www.samba.org/ftp/talloc/talloc-2.4.3.tar.gz | `dc46c40b9f46bb34dd97fe41f548b0e8b247b77a918576733c528e83abd854dd` |
| Toybox | 0.8.15 | https://landley.net/toybox/downloads/toybox-0.8.15.tar.gz | `44e2bab43dfe2c171743297631ce558c6d9ed38b87a66fd751cef617574b375e` |

The Android packaging baseline was checked against the official
`termux/termux-packages` repository at commit
`8bc521c2b362636f0f320dbaa12d3c4a7661bfc8` (commit timestamp
`1790028095`).  The relevant unmodified package recipes and the complete
BusyBox patch set from that commit are preserved under
`reference/termux-packages/` together with that repository's license.

PocketSSH differs from the normal Termux PRoot package in two audited ways:

1. The executables use Zig's static musl target so the guest never needs
   Android's `/system` or `/apex` dynamic linker and cannot use it to execute
   uploaded dynamic programs.
2. `libandroid-shmem` is not linked.  musl already supplies native System V IPC
   calls; the Termux compatibility library is for Android bionic and depends on
   Android shared libraries.

The rsync build uses the release archive's bundled popt and zlib and disables optional
OpenSSL, xxhash, zstd, LZ4, IDN, ACL, and xattr dependencies. The local patch rejects
standalone daemon mode because PocketSSH provides rsync only locally and over authenticated
SSH. `--server` and `--sender` remain available for standard SSH transport. Rsync's
`openat2` path is disabled because PRoot drops `RESOLVE_*` flags while translating that
syscall; the upstream portable resolver is used instead.

The local patches, exact Kconfig fragments, applet manifests, compatibility
headers, resource-limiter source, toolchain record, and complete rebuild script
are included beside the archives. BusyBox and PRoot license texts are shipped
with the corresponding source, as are rsync's GPLv3-or-later terms, its bundled
popt and zlib notices, talloc's LGPLv3 plus the incorporated GPLv3 terms,
Toybox's 0BSD notice, musl's copyright and compatible license notices, and the
local-source license notices.

Toybox uses upstream's maximum-sane `defconfig` with a small checked-in overlay:
SUID support and compressed help are disabled, while `diff`, `gzip`, and `tr` are
retained from the earlier PocketSSH suite. The complete resolved configuration and
the 243-name generated applet manifest are checked into `config/` and `manifests/`;
the build regenerates and compares both before packaging.
