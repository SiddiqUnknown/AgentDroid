# AgentDroid Offline Hardware Test Guide (Infinix Hot 50 · Android 14 / HiOS)

This guide explains how to run **100% offline, zero-API-key, zero-`INTERNET`** physical-device verification of AgentDroid's capture, JNI, HUD handoff, safety confirmation, scroll bounds, rotation, and emergency stop paths on an Infinix Hot 50 (Android 14 / HiOS) using the isolated test artifacts.

## Artifacts (Strictly Isolated from Normal Release/Debug APK)

| Artifact | Application ID | `INTERNET` Permission | Provider |
|---|---|---|---|
| `android/app/build/outputs/apk/debug/AgentDroid-debug.apk` | `dev.agentdroid` | Yes (Gemini HTTPS only) | Normal Gemini HTTP (0 test provider symbols in `.so` or DEX) |
| `android/app/build/outputs/apk/offlineTest/AgentDroid-offlineTest.apk` | `dev.agentdroid.offlinetest` | **Removed** (`tools:node="remove"`) | Rust `OfflineFixtureBrain` (non-default Cargo feature `offline-test-provider`, scoped strictly to `dev.agentdroid.fixturetarget` through dispatch) |
| `android/fixture-target/build/outputs/apk/debug/AgentDroid-FixtureTarget-debug.apk` | `dev.agentdroid.fixturetarget` | **None** | Synthetic local target UI only |

## Build Commands

Run sequentially from the repository `android/` directory (with `JAVA_HOME`, `ANDROID_HOME`, `ANDROID_NDK_HOME` configured):

```powershell
.\gradlew.bat :app:assembleOfflineTest --no-daemon
.\gradlew.bat :fixture-target:assembleDebug --no-daemon
```

## Device Verification Steps (Manual Sideload by User)

1. Enable **Airplane Mode** (optional, confirms zero network usage). Install **both** `AgentDroid-offlineTest.apk` and `AgentDroid-FixtureTarget-debug.apk` on the Infinix Hot 50.
2. Open **AgentDroid OfflineTest**:
   - Confirm banner displays `Offline Fixture (No Internet)` and API key inputs are disabled (no key required).
   - Allow Restricted Settings if Android 14 greys out Accessibility (`Settings > Apps > AgentDroid OfflineTest > ⋮ > Allow restricted settings`), then enable `AgentDroid UI Controller`.
   - Grant Display over other apps (`SYSTEM_ALERT_WINDOW`) and tick explicit privacy consent.
   - Set `Max Model Requests / Steps` (default `20`).
3. Open **AgentDroid Fixture Target** in fullscreen **before** starting each test session (use one session per command below):
   - If the initial step pauses while still on the launcher/home screen, manually open **AgentDroid Fixture Target** in fullscreen and tap **Resume** or **Retry** according to the button shown on the HUD.
4. On the Android 14 `MediaProjection` prompt, always select **Entire screen**.
5. Run the 3 offline scripted commands in **separate sessions**:
   - **Default (`Run offline fixture verification`) — safe parent+child `TapNode`**:
     - Targets **`Open profile`** (parent clickable container with decorative child label `Profile`).
     - Confirm `Safe taps` increments on Fixture Target and HUD shows advancing `gen=N` (no screen text logged).
   - **`confirm` — simulated risky `Delete Fixture Item` (no external effect)**:
     - Triggers the real Rust confirmation gate and HUD **Confirm / Cancel** card.
     - Run separate sessions to test: (a) tap **Cancel** (`Simulated delete taps` stays `0`), (b) tap **Confirm** (`Simulated delete taps` increments by `1`), (c) **rotate** the phone while the Confirm card is visible (card dismisses immediately; do NOT expect stale approval to execute), and (d) emergency **Stop** via HUD Stop or hardware Volume Up/Down.
   - **`scroll` — `Scrollable Fixture List` bounded strictly to Fixture Target**:
     - Scrolls inside `dev.agentdroid.fixturetarget` fullscreen (prefers direct `ACTION_SCROLL_FORWARD` on bound scrollable node, falling back to full-segment validated gesture).
     - Split-screen or floating windows/overlays crossing the scroll trajectory are blocked before dispatch.
6. Privacy checks:
   - **Toggle FLAG_SECURE**: Tap **Toggle FLAG_SECURE** inside Fixture Target and verify AgentDroid fails closed / pauses without executing actions on the protected window.
   - **Note on `Toggle Synthetic OTP`**: Toggling the synthetic OTP box **does not by itself automatically prove pause or redaction** in offline scripted mode (the scripted provider still only targets the Fixture Target controls, and there is no live network payload to inspect). Use `FLAG_SECURE` for fail-closed pause verification on device; OTP sibling redaction/pixel masking is covered by automated Rust host tests.
7. Emergency Stop & strict package scope:
   - Press hardware **Volume Up / Volume Down** or HUD **Stop** and verify immediate termination and HUD dismissal.
   - Switch away from **AgentDroid Fixture Target** (e.g., to Home/Settings) and verify AgentDroid refuses to act outside `dev.agentdroid.fixturetarget` both in Rust and at the Kotlin dispatch boundary.
