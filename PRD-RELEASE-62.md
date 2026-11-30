# Release 62 ANR follow-up

Version 62 reached production. Investigate recurring ANRs using retained main-thread stacks, device observations and prior fix attempts. A change can target a proven application call even when the production frequency attributable to that call is unknown.

- **R62-ANR-MAIN-THREAD.** Home must remain responsive when optional work contacts a slow Android service. Preserve existing wallpaper selection, saved widget placement, live provider updates and lifecycle ordering.
- **62-R01.** A widget host with no view in this process should make no listener registration call. A host that receives its first view while Home is visible must receive live updates. Preserve pending updates and ordered stops on subsequent visits.
- **62-R02.** Leaving Home must submit widget stop independently of the wallpaper power check. An interactive stop may unload the in-memory image. A noninteractive stop retains it. Returning Home restores the saved path, and a late response from an earlier stop may never clear it.
- **62-R03.** When a circular drawer swipe settles across the start of the list, icons that stay visible must keep their rendered snapshots. Each visible copy in a short list must keep its own identity in both directions. Preserve center selection, tap and long-press behavior, and bitmap ownership and failure recovery from 58-R05.
- **62-R04.** After notification preferences have loaded, the Home notification row must remain usable with the last committed configuration while another edit is saving. Publish the new configuration after a successful commit. Preserve saved setup across restart, malformed-data recovery and backup/write ordering.
- **ANR-CLOCK-PRODUCTION.** Track the shipped clock mitigation (60-R11) against comparable production exposure. Historical verification of its local cache behavior applies to its tested artifact.
- **62-R05.** Home and its clock previews should extract the colon outline only when a visible colon needs its dot spacing preserved. Keep the same appearance for squeezed, stretched, angled, glass and height-constrained clocks. A change of font or size must use the matching outline.
- **62-R06.** On older Android versions, Home should open with a transparent status bar without a separate system-service call to change that color during startup. Preserve immersive Home, the navigation bar, task appearance and the platform's edge-to-edge behavior on Android 15 and later.
- **62-R07.** Home must respond while Play initializes or checks for a flexible update. Preserve the eligible update offer, the 48-hour prompt cooldown, and the downloaded-update action during cooldown. A Play failure must leave Home usable for a later check. A canceled check must not surface a stale prompt.

- **62-R08.** Home should format the date when the local day or display language changes. Keep it current at midnight, after time or time-zone changes and when returning to Home. If Android refuses receiver registration, continue updating the date. Selecting the device language through the picker should preserve regional month names and digits.

- **62-R09.** A slow Android notification-listener access check must leave Home and the inbox responsive. Revocation must clear live notifications and expose the access controls. Restoring access must recover current notifications. Preserve the older Android recovery path for an already-granted listener with a stale binding.

- **62-R10.** With a saved location, Home must remain responsive while the first forecast initializes its client and builds the request. A result may update the current location’s weather only while that request is still active. Show the last successful temperature when a subsequent request cannot reach the service.

- **62-R11.** Showing or removing a long-press guide must leave the UI free while Android registers or removes the animation-setting observer. Visible guides must share the subscription and release it after the last guide leaves. With animations off, show a stationary, visible hand and full ring at the original position. Preserve hold-before-drag timing, touch delivery, and guide completion when motion is on.

- **R62-WEATHER-LOCATION.** Enabling Weather must request approximate access and guide the user to turn on device Location or resolve missing provider settings when needed. An enabled Home widget without a reading shows progress while acquiring a position and fetching a forecast. It must recover on return from settings, offer a retry when a position or forecast is unavailable, and preserve the last successful reading across restart. Retain the off-main forecast and cancellation behavior of 62-R10.

The [implementation plan](PLAN-RELEASE-62-IMPLEMENTATION.md) tracks local verification, delivery and production follow-up. Preserve exact issue and attempt identities in the canonical reporting database.
