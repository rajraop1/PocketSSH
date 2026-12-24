# Pocket SSH native runtime

## Architecture

Pocket SSH packages seven ABI-specific native files as extracted APK native
libraries:

- `libpocketssh_pty.so`: JNI PTY bridge built by this module
- `libpocketssh_proot.so` and `libpocketssh_proot_loader.so`: PRoot launcher
- `libpocketssh_toybox.so`: full stable Toybox suite, exposed as `/bin/toybox`
- `libpocketssh_busybox.so`: focused static shell/editor command suite
- `libpocketssh_rsync.so`: static rsync 3.5.2 for local and SSH-transport transfers
- `libpocketssh_exec_limiter.so`: non-PTY process limits and parent-death handling

The selected Android-approved shared folder is passed to PRoot as its root filesystem.
Consequently, guest `/` and SFTP `/` refer to the same selected tree. A session-private
empty `/bin` and `/tmp` are overlaid, then each direct command name is bound individually
into `/bin`. The immutable Toybox executable is available at `/bin/toybox`; its compiled
full stable applet set is therefore available through `toybox COMMAND`. Android `/system`,
`/apex`, `/data`, `/proc`, and the global `/dev/pts` tree are not bound into the guest.

Every PRoot launch includes:

```text
--kill-on-exit
--rootfs=<selected-folder>
--cwd=/
--bind=<session-bin>:/bin
--bind=<packaged-applet>:/bin/<name>
--bind=<session-tmp>:/tmp
<guest-command>
```

`PROOT_LOADER` is set to the absolute installed path of
`libpocketssh_proot_loader.so`. The process environment is built from scratch and exposes
only the guest `/bin` in `PATH`. It also sets:

```text
PROOT_TMP_DIR=<session-private-proot-tmp>
PROOT_DONT_POLLUTE_ROOTFS=1
```

By default, PRoot creates temporary bind-target placeholders such as `bin`, `tmp`, and
`dev` inside a writable root filesystem. That behavior would expose runtime scaffolding
through SFTP because Pocket SSH deliberately uses the selected folder as its rootfs. The
no-pollution setting instead builds missing bind-path glue under the app-owned
`PROOT_TMP_DIR`, which is removed with the command session. It does not create, rename, or
delete those entries in the selected folder. If the user already has entries with those
names, they remain unchanged and visible over SFTP; standard runtime bind paths may shadow
the corresponding names only inside the native command's PRoot view.

## PTY behavior

`pty_bridge.cpp` starts one executable with `execve(2)`, creates a real kernel PTY, and
exposes the PTY master through `NativePtyProcess`. The kernel line discipline owns local
echo, canonical editing, CR/LF conversion, Ctrl-C, Ctrl-D, and job-control input. Do not put
the former Java line reader or CR/LF adapter in this path.

The bridge also:

- applies the requested initial terminal size and later `TIOCSWINSZ` updates;
- delivers supported SSH signals to the PTY foreground process group;
- pumps input and output concurrently;
- wakes blocked I/O during teardown;
- escalates HUP, TERM, then KILL and reaps the launcher;
- disables core dumps and caps child descriptors at 256 and processes at 64.

There is deliberately no file-size limit: SSH commands and SFTP must be able to copy large
videos and archives. There is no unmeasured `RLIMIT_AS`, because address-space requirements
vary significantly across PRoot and the two supported ABIs.

Non-PTY SSH exec requests run PRoot through the packaged exec limiter and use guest
`/bin/sh -c <command>`, passed as distinct process arguments rather than through any Android
host shell. This preserves normal SSH quoting, pipeline, redirection, and chaining behavior
inside the guest while applying the same core-dump, descriptor, and process limits used by
the PTY bridge.

## Android packaging

Android 10 blocks executing files copied into the app's writable data directory. PRoot,
its loader, Toybox, BusyBox, and rsync therefore live in ABI folders under
`third_party/native-runtime/prebuilt` with `lib*.so` names. Gradle's legacy JNI packaging
extracts them to the app's executable `nativeLibraryDir`; the app never copies them to
`filesDir` or `cacheDir`.

Supported ABIs are `arm64-v8a` and `armeabi-v7a`. The project intentionally keeps
`minSdk 26`, while compile and target SDK remain current.

## Security model

PRoot is a user-space path translation and compatibility tool. It is not a kernel chroot,
container, or security boundary. All app-managed SSH users and native children share the
app's Android UID and its legacy raw-storage permission. Native shell access must therefore
be offered only to trusted accounts, and the UI must not promise hostile-user isolation.

The runtime limits exposure by binding only the selected root, immutable packaged applets,
session-private `/bin` and `/tmp`, and a small device-node allowlist. It never accepts caller-
provided PRoot options or host bind paths.

Full Toybox includes networking, signal, scheduling, identity, and privileged
system-management utilities. Android's app UID and SELinux prevent root elevation, and
many commands fail because privileged interfaces and host paths are deliberately absent.
Networking applets can still connect or listen, while signal and scheduling applets can
affect other Pocket SSH children sharing the app UID. Accounts with native shell access
must therefore be trusted.

## Required device checks

Use a disposable subdirectory and temporary SSH account, then verify:

1. interactive input is echoed once and output contains one CR/LF per line;
2. Backspace edits locally, Ctrl-C interrupts `sleep`, and Ctrl-D exits;
3. `stty size` follows SSH window changes;
4. `vi`/`vim` and `less` work interactively;
5. non-PTY commands support quotes, pipes, redirects, and correct exit status;
6. guest `/` matches SFTP `/` and absolute, `..`, and symlink escapes do not reach a
   sentinel outside the selected folder;
7. closing a channel leaves no PRoot or command child behind;
8. bare `df`, `df -h /`, and `df -Pk /` report only the backing storage as
   `shared-folder`, while missing paths fail and Android host paths remain hidden;
9. `chmod 600` changes a mode on an app-private POSIX test directory, local rsync
   preserves file bytes and UTF-8 names, and `rsync --daemon` is rejected;
10. `/bin/toybox` lists full-suite-only applets, and both a direct common command
    and `toybox COMMAND` dispatch correctly;
11. Mac-to-phone and phone-to-Mac rsync-over-SSH work with shared-storage-safe
   metadata options and leave no child processes after interruption;
12. all packaged binaries load on both supported ABIs (and on API 26 when practical).

PRoot confinement tests validate the intended compatibility setup; they do not turn PRoot
into a hard sandbox.
