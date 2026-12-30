# HomeDock v6.0.1

Turn an Android phone into a Smart Desk Station and control it from another phone over local Wi-Fi or the configured Cloud Bridge.

## Modes
- **Station Mode:** desk clock, ambient audio, alarms, timers, battery monitoring, notifications, local file drop, and GPS bike dashboard/cockpit.
- **Remote Mode:** station pairing, status monitoring, remote controls, alarms, timers, notes, and file transfer.

## Bike Cockpit notes
- The classic Bike HUD and fullscreen cockpit now share the same live GPS telemetry state.
- Location permission is requested only when the Bike dashboard/cockpit is opened.
- Low-accuracy GPS fixes are ignored, and short valid movements are accumulated into trip distance.
- Simulated speed is a demonstration only and must not be treated as real riding data.

## Build
Open this project in Android Studio with JDK 17 and a compatible Android Gradle Plugin/Gradle installation, then build the `debug` variant for local testing.

The repository workflow currently builds a development/debug APK. A public production release should use a privately managed release keystore and a separately verified release-signing pipeline; never use a debug keystore as a production signing identity.

## Verification status
JavaScript syntax was checked during this refinement. An Android Gradle build and on-device GPS/permission testing still need to be run in Android Studio or CI before calling this release production-ready.
