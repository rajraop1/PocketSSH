# Pocket Hello

A dependency-free SwiftUI smoke-test app for confirming that this Mac can build,
sign, install, and launch an app on the connected iPhone.

## Install on an iPhone

1. Open `PocketHello.xcodeproj` in Xcode.
2. In Xcode Settings > Accounts, sign in with an Apple Account.
3. Select the PocketHello target, open Signing & Capabilities, enable automatic
   signing, and choose the Personal Team or paid development team.
4. Connect and trust the iPhone, enable Developer Mode when prompted, and select
   the phone as the run destination.
5. Press Run.

The free Personal Team provisioning profile expires after seven days. Running
the project from Xcode again renews and reinstalls it.
