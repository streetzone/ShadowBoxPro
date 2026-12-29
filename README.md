# HomeDock

Turn your old Android phone into a dedicated **Smart Desk Station** and control it wirelessly from your daily phone over local Wi-Fi or Hotspot — zero cloud, zero subscription.

## Modes (One APK)
- **Station Mode (Old Phone on Stand):** Always-on desk clock (4 themes, anti-burn-in pixel shift, night dim overlay), remote screen messages, offline Web Audio ambient sounds (rain, white/brown noise, calm drone), alarms, Pomodoro/countdown timer, battery safety guard (`%` & `°C`), and a built-in local Wi-Fi File Drop server (`http://<ip>:8080`).
- **Remote Mode (Primary Phone):** 1-tap pairing via Station IP + **6-digit PIN**. Live Station battery/temperature/status, remote controls for display/night-dim/notes/sound/alarms/timers, and wireless File Drop upload/download.

## Build & Auto-Update
Every push to `main` triggers `.github/workflows/build-apk.yml` using the permanent `app/fixed-debug.keystore` and publishes a GitHub Release APK (`HomeDock-v3.0.0.apk`) for in-app auto-updates.
