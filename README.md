# Tailscale Switcher

Minimal, self-contained Kotlin Android app (`minSdk 26`, `targetSdk 35`) providing a compact **2×1 pill-style home-screen AppWidget** to switch between two Tailscale accounts in the official Play Store Tailscale app (`com.tailscale.ipn`).

## Features

- **MainActivity** (Material 3): configure Account 1 & Account 2 widget labels and exact match text (email or tailnet shown in Tailscale's Accounts list), see live Accessibility Service status, and jump straight to Android Accessibility Settings.
- **2×1 Pill AppWidget**: side-by-side account pills with active-state highlighting (light & dark mode aware).
- **Narrowly Scoped AccessibilityService** (`android:packageNames="com.tailscale.ipn"`):
  - Launches `com.tailscale.ipn` when a pill is tapped
  - Taps Settings / Avatar icon (including unlabeled Compose profile photo fallback)
  - Opens Accounts (handles both explicit `"Accounts"` row and current Play Store Tailscale's account row on the Settings screen)
  - Clicks the matching account row (walking up to clickable parent nodes / `ACTION_CLICK` for Jetpack Compose compatibility)
  - Waits ~450 ms and performs `GLOBAL_ACTION_HOME`, with an 8-second fail-safe reset timeout

## Setup

1. Install the debug APK (`app/build/outputs/apk/debug/app-debug.apk` from GitHub Actions artifacts or local build).
2. Open **Tailscale Switcher**, enter labels and exact match text (email or tailnet) for both accounts, and tap **Save accounts**.
3. Tap **Open Accessibility Settings** and enable **Tailscale Switcher**.
4. Long-press your home screen → **Widgets** → **Tailscale Switcher** and place the 2×1 pill switcher.

## Build locally

```bash
./gradlew assembleDebug
```

Output APK: `app/build/outputs/apk/debug/app-debug.apk`
