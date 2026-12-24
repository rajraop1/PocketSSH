# Pocket SSH for Android

Pocket SSH turns an Android phone into an SSH and SFTP server on your Wi-Fi network. It
does not need root. Accounts are managed inside the app and one folder you choose is
exposed as `/`.

## Requirements

- Android 8.0 or newer
- A phone and client computer on the same Wi-Fi network
- An APK from a source you trust

The app supports 32-bit and 64-bit ARM phones. It is intended for direct APK installation,
not Google Play distribution.

## Install the APK

1. Send the APK to the phone with Google Drive, WhatsApp, USB, or another file-transfer
   method.
2. Open the APK on the phone.
3. If Android asks, allow **Install unknown apps** for the app that opened the APK.
4. Tap **Install**, then open **Pocket SSH**.

Built APK filenames include their version, for example
`PocketSSH-v<version>-debug.apk`. Gradle places these distribution copies under
`app/build/outputs/versioned-apk/`. The same version and numeric build code are shown
under **Settings → About** inside the app.

Only install an APK you trust. You can turn off the **Install unknown apps** permission
again after installation.

## First-time setup

1. Open **Users**. The included `jumbojet` key-only login is ready if you own its matching
   private key. Otherwise delete it, add your own key, set a password, or create another
   user.
2. Open **Settings → Shared folder**, then choose **Internal storage**, **Download**, or
   **Choose another folder**.
3. Leave the port at `2222`, or choose another port from `1024` to `65535`.
4. Return to **Home** and tap **Start server**.

On Android 11 and newer, Pocket SSH first asks for Android's **All files access** special
permission. This is required because Toybox, rsync, and the other native commands need a
real filesystem path. **Internal storage** directly selects the primary shared-storage
root (normally `/storage/emulated/0`), **Download** directly selects its `Download`
directory, and **Choose another folder** opens Android's directory picker. On Android 8
through 10, grant the requested Files/Storage permission first.

SSH and SFTP are rooted at the selected folder, but **All files access gives the app itself
broader shared-storage access**. Use the app only with trusted SSH accounts.
Choosing **Internal storage** exposes every shared file Android lets Pocket SSH access to
every enabled SSH account. Android continues to enforce protected system and app-data
locations. Pocket SSH will not accept Linux `/`, `Android/data`, or `Android/obb` as the
selected shared-folder root.

While the server is running, Pocket SSH shows a foreground-service notification and keeps
the phone and Wi-Fi awake. Stop the server when you are finished.

## Connect from a computer

The Home page shows the phone's current Wi-Fi address and ready-to-copy commands. Replace
the example values below with that address and your username:

```bash
ssh -p 2222 USER@PHONE_IP
sftp -P 2222 USER@PHONE_IP
```

The computer and phone must be able to reach each other on the local network. A guest or
isolated Wi-Fi network may block this even when both devices show the same Wi-Fi name.

## SSH keys

Users created with a password can sign in immediately. To add key login:

1. On the computer, generate a key if needed: `ssh-keygen -t ed25519`.
2. In Pocket SSH, open **Users → user → SSH keys → Add key**.
3. Paste one OpenSSH `.pub` line, or scan a QR code containing that line.
4. Check the displayed fingerprint before saving.

The private key stays on the computer. Do not put `.ssh/authorized_keys` in the shared
folder; Pocket SSH stores public keys in its private account data.

On first launch after installing this version, if `jumbojet` does not already exist, the
app creates it as a visible, enabled, key-only account with one bundled Ed25519 public
key. An existing `jumbojet` account and a previously removed key are left unchanged. The
new default account has no password. Its fingerprint is
`SHA256:rR7Jd7USM4H3i99M61IMfxFDm51Z+7DvbE0ShGjwAbo`. It is shown as a normal key and can
be removed from that user's **SSH keys** page. You can set a password, disable the user,
or delete it. Deleting the included key or user is remembered and an app restart or upgrade
does not restore it. Remove it if you do not recognize or need it.

## Commands and file transfer

Common commands include:

```text
ls find cp mv rm mkdir touch ln chmod stat file
cat less more grep sed awk head tail sort uniq wc
tar gzip gunzip bzip2 bunzip2 unzip
vi vim df du base64 xxd md5sum sha1sum sha256sum
sh cd pwd echo printf env tty stty whoami rsync
```

Run `toybox` to see the full bundled Toybox command list. Common applets have direct names;
less common ones can be run as `toybox COMMAND`. Commands run as Pocket SSH's unprivileged
Android app user, not as root.

`chmod` is bundled, but shared storage and FAT/exFAT media may not preserve Unix permission
bits. It cannot grant access beyond Android's permissions.

For rsync from a Mac or Linux computer, use SSH transport and avoid Unix ownership and
permission metadata on Android shared storage:

```bash
rsync -rt --no-perms --no-owner --no-group \
  -e 'ssh -p 2222' SOURCE/ USER@PHONE_IP:/DESTINATION/

rsync -rt --no-perms --no-owner --no-group \
  -e 'ssh -p 2222' USER@PHONE_IP:/SOURCE/ DESTINATION/
```

Normal rsync-over-SSH is supported. `rsync --daemon` and `rsync://` listener mode are
disabled. Pocket SSH does not include an SSH client for phone-initiated remote transfers.

There is no in-app package manager. Copying a desktop or ordinary Linux binary to the phone
usually fails because its CPU type, Android ABI, dynamic loader, or libraries do not match.
Additional native commands must be built for the supported Android ABIs and bundled into a
new APK.

## SSH tunneling

Enable **Settings → SSH tunneling**, then restart the server. The app supports:

```bash
ssh -p 2222 -N -L LOCAL_PORT:TARGET_HOST:TARGET_PORT USER@PHONE_IP
ssh -p 2222 -N -D LOCAL_SOCKS_PORT USER@PHONE_IP
ssh -p 2222 -N -R REMOTE_PORT:CLIENT_HOST:CLIENT_PORT USER@PHONE_IP
```

Phone-side `-R` listeners bind only to phone loopback and are limited to four per SSH
connection. SSH-agent and X11 forwarding are not supported.

## App pages and live changes

- **Home** starts and stops the server and shows connection commands.
- **Monitor** shows receive/send rates, totals, active sessions, uptime, and a 60-second
  graph.
- **Users** creates, edits, enables, disables, or deletes logins and keys.
- **Settings** changes the port, tunneling, shared folder, and appearance. Light is the
  default; Dark and System modes are available.

User and folder changes affect new logins without restarting the server. Existing sessions
keep the account and folder state they received when they connected. Port and tunneling
changes apply after the next server restart.

## Troubleshooting

- **Connection refused:** Start the server and use the IP address and port currently shown
  on Home.
- **Connection times out:** Check that both devices are on the same non-isolated Wi-Fi and
  that no firewall blocks the selected port.
- **Storage root or Download is disabled in Android's picker:** Cancel the picker and use
  Pocket SSH's direct **Internal storage** or **Download** choice. The standard directory
  is named `Download`, not `Downloads`.
- **Folder not accepted:** Choose a folder on primary shared storage and grant read/write
  access. Linux `/`, `Android/data`, and `Android/obb` cannot be selected as the shared
  root.
- **All files access is still off:** Open Android Settings → Special access → All files
  access, enable Pocket SSH, then return and choose the folder again.
- **Key login fails:** Enroll the public `.pub` key, not the private key, and compare its
  fingerprint.
- **A command is missing:** Run `toybox`; an uncommon applet may require
  `toybox COMMAND`.
- **rsync reports metadata errors:** Use the `--no-perms --no-owner --no-group` options
  shown above.
- **Phone IP changed:** Reconnect using the new address shown on Home.

## Security

Use Pocket SSH on a trusted local network. Do not forward its SSH port directly from the
public Internet. All app-managed accounts and native commands share the same Android app
identity. PRoot provides path translation and compatibility; it is not a security sandbox.

## Developer and license information

- [Project changelog](CHANGES.md)
- [iPhone and engineering handoff](instructions.md)
- [Native runtime build details](third_party/native-runtime/README.md)
- [Bundled native license texts](third_party/native-runtime/licenses/)

The native-runtime source archives, patches, configurations, notices, and hashes are kept
under `third_party/native-runtime` for redistribution and license compliance.
