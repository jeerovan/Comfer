
# SYNC DATA

This is a launcher for Android but also has modules (Notes,Tasks,Journals). Requirement is to access modules data on different platforms (iOS and Desktops(macOS,Windows,Linux)). A Flutter based app is required just to sync and manage modules (Notes, Tasks Journals), cross platform, except web.

Data will include:

 - All launcher data including Settings,App Lists, Folder and modules(Notes,Tasks,Journals) for Android Devices
 - Modules data (Notes, Tasks, Journal) for Flutter based app (cross platform: iOS and Desktops)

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
