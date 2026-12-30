# HomeDock v6.0.1 — refinement notes

## Fixed / improved
- Connected live Bike HUD GPS telemetry to the fullscreen Bike Cockpit through an explicit cross-module bridge.
- Synchronized speed, heading, trip distance, max/average speed, and ride time between the two interfaces.
- Added a dedicated Android runtime location-permission flow for the Bike experience instead of requesting unrelated camera/microphone permissions.
- GPS permission is requested when the Bike dashboard/cockpit is opened, not automatically during app initialization.
- Ignored low-accuracy location fixes and improved short-distance trip accumulation.
- Added GPS speed fallback from location deltas when the device does not provide a speed value.
- Stops GPS tracking when leaving the Bike dashboard/cockpit to reduce unnecessary battery use.
- Added an explicit shared core bridge between the main app module and the separately scoped cockpit module to avoid cross-IIFE reference errors.
- Updated version metadata to 6.0.1 / versionCode 23.

## Verification
- JavaScript syntax check: passed with Node.js `--check`.
- Android Gradle build: not run because this environment does not have an Android SDK or Gradle wrapper/installation.
- Device tests still required: runtime location permission, GPS signal behavior, orientation restore, and real-world telemetry accuracy.
