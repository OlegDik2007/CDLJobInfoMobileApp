# CDL Hub — iOS release guide

Version 0.9.1 (build 10), bundle ID `info.cdljob.driverhub`, iPhone, iOS 16+. Shared production UI: https://cdljob.info/mobile-app/.

## Build verification
The shared CDLDriverHub Xcode scheme supports Debug simulator builds and Release device archives. GitHub Actions runs both without signing; the archive workflow uploads the unsigned archive and diagnostic logs. These artifacts are not installable on an iPhone.

## Signed TestFlight release (account owner)
1. Open CDLDriverHub.xcodeproj in current Xcode on a Mac. Sign in with the enrolled Apple Developer account.
2. In Signing & Capabilities choose the actual team, enable automatic signing, and confirm the existing bundle ID and Push Notifications capability. Register this exact App ID in the Apple portal if not already registered.
3. Create the matching iOS app record in App Store Connect if one does not exist. Choose an unused build number before uploading.
4. Select Any iOS Device (arm64), Product > Archive, then Distribute App > App Store Connect > Upload. Use the signed Release build, not the unsigned CI archive.
5. Complete export compliance, add internal TestFlight testers, and install via Apple's TestFlight invitation. External testing may require Beta App Review.
6. Configure APNS_TEAM_ID, APNS_KEY_ID, APNS_PRIVATE_KEY and APNS_BUNDLE_ID in the production backend secret store. Never commit private keys or signing certificates. Debug uses sandbox APNs; Release/TestFlight uses production.
7. Verify on physical iPhone: launch, manual roads, GPS, separate background opt-in/Always permission, stopping monitoring, map pinch/drag, camera HLS, news, photo chat, account deletion, and APNs alert receipt/tap. Simulator success does not prove these work.

Privacy policy: https://cdljob.info/privacy-policy
Support: contact@cdljob.info

Before public submission, complete App Privacy declarations based on actual binary and backend traffic; review background location, user-generated chat moderation, account deletion and App Review requirements. No Apple account, signing identity, or TestFlight invitation is included in this repository.
