
# Comfer Launcher sync requirements

The Google Play release of Comfer Launcher stores its data locally. Production cloud sync has not launched. The native Android launcher and the Flutter app must implement the following behavior through the shared sync service.

- **Notes, Tasks and Journal.** Both clients create and edit the same records. Confirmed changes on either client must reach the other after sync. An existing launcher user can update in place, continue working offline, then opt in and merge eligible local entries with the account.
- **Automatic Notes recovery (CH-122).** On startup or the next permitted unlock, finish interrupted saves as ordinary notes and queue eligible changes for sync immediately. Show no recovery controls. For a competing deletion and edit, the later user action wins across both clients. Use the original Bin time for automatic expiry. A later edit gets a new synced ID if the old one was permanently retired.
- **Launcher configuration.** Comfer Launcher must also back up settings, ordered app lists, folders, the selected wallpaper and widget placements. An enrolled Android launcher must restore this configuration on another Android device. App placements resolve by package name through the receiving launcher’s inventory.
- **Comfer App.** The Flutter app for iOS, macOS, Windows and Linux reads and writes the three productivity modules only. Launcher configuration belongs to Comfer Launcher.

**Public availability (CH-137).** Before directing launcher users to Comfer App, verify that the iOS and macOS releases are publicly downloadable in the relevant storefront. Reference other platforms only when available. Private sync testing may continue. See [P7.3–P7.4 in the companion plan](../comfer_app/PLAN-APP-IMPLEMENTATION.md#phase-7--qualify-the-release-candidate).

## Flutter app

Flutter app to sync and manage: Notes,Tasks,Journals.

- on iOS, UI/UX should be similar to Android including themes,colors,thumb reach. a navigation back button at the bottom along with other buttons whenever required.
- for iOS, use mobile-design skill
- on Desktop, use standard UI recommendations
- Desktop does not require thumb reach access. All actions should be at top.

## Backend

Comfer already has a backend which fetches wallpaper assets, at /Volumes/JS/Repos/comferweb/ and it is hosted at https://comfer.jeerovan.com. It already has a local auth to manage wallpapers, uses local/cloud postgres database. Wallpaper service is free, but sync is going to be a paid service (subscription based).
The launcher and Flutter companion use the Node.js sync service in the [companion repository](../comfer_app/backend/). Its Cloudflare Workers are `comfer` and `comfer-beta`.

- Each Worker uses its own PostgreSQL database through Hyperdrive. Production uses `comfer` and beta uses `comfer_test`.
- Both clients use Jeero Auth email OTP with the `comfer/production` auth scope.
- cloud will have only encrypted data
- user will have 24 words recovery phrase only to decrypt data locally, no secondary authorised device
- consult repository at /Volumes/JS/Repos/secure_file_vault for authentication, onboarding, encryption, sync, lost recovery phrase handling
- sync is gated by a paid subscription which should appear before device registration
- Restore RevenueCat purchase support for the Android launcher, including active legacy subscribers. Play Publisher confirms subscription `comfer_pro_1` with the active `yearly` base plan. The backend must verify and bind the purchase to one Jeero account.
- iOS and macOS use StoreKit directly. Windows and Linux read the account subscription. The [shared PRD](../comfer_app/PRD-APP.md) and [implementation plan](../comfer_app/PLAN-APP-IMPLEMENTATION.md) define enrollment, cross-device merge and Android layout restore.
- For an explicitly confirmed lost-phrase reset, keep the account, subscription and initiating device’s records. Erase the old generation’s Notes, Tasks and Journal on other installations when they reconnect. Remove the old cloud Home backup and queued transfers while retaining each launcher’s local settings, app lists, folders, wallpaper and widgets. Require a verified reset receipt. See [CH-131 and CH-132](../comfer_app/PRD-APP.md#reset-without-a-recovery-phrase-ch-131-app-060709).
- The Notes and Journal viewing locks keep content hidden on the launcher. Confirmed, enrolled records and photos continue encrypted sync while locked, including after a restart. Preserve Jeero session, subscription and device checks. See CH-102 in the shared plan.
