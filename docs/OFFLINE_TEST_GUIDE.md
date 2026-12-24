# AgentDroid Offline Hardware Test Guide (Infinix Hot 50 · Android 14 / HiOS)

This guide explains how to run **100% offline, zero-API-key, zero-`INTERNET`** physical-device verification of AgentDroid's capture, JNI, HUD handoff, safety confirmation, rotation, and emergency stop paths on an Infinix Hot 50 (Android 14 / HiOS) using the isolated test artifacts.

## Artifacts (Strictly Isolated from Normal Release/Debug APK)

| Artifact | Application ID | `INTERNET` Permission | Provider |
|---|---|---|---|
| `android/app/build/outputs/apk/debug/AgentDroid-debug.apk` | `dev.agentdroid` | Yes (Gemini HTTPS only) | Normal Gemini HTTP (0 test provider symbols in `.so` or DEX) |
| `android/app/build/outputs/apk/offlineTest/AgentDroid-offlineTest.apk` | `dev.agentdroid.offlinetest` | **Removed** (`tools:node="remove"`) | Rust `OfflineFixtureBrain` (compiled via non-default Cargo feature `offline-test-provider`, scoped strictly to `dev.agentdroid.fixturetarget`) |
| `android/fixture-target/build/outputs/apk/debug/AgentDroid-FixtureTarget-debug.apk` | `dev.agentdroid.fixturetarget` | **None** | Synthetic local target UI only |

## Build Commands

Run sequentially from `D:\AgentDroid\AgentDroid\android` (with `JAVA_HOME`, `ANDROID_HOME`, `ANDROID_NDK_HOME` configured):

```powershell
.\gradlew.bat :app:assembleOfflineTest --no-daemon
.\gradlew.bat :fixture-target:assembleDebug --no-daemon
```

## Device Verification Steps (Manual Sideload by User)

1. Install **both** `AgentDroid-offlineTest.apk` and `AgentDroid-FixtureTarget-debug.apk` on the Infinix Hot 50 (optional: enable Airplane Mode to prove zero network usage).
2. Open **AgentDroid OfflineTest**:
   - Confirm banner displays `Offline Fixture (No Internet)` and API key inputs are disabled.
   - Allow Restricted Settings if Android 14 greys out Accessibility (`Settings > Apps > AgentDroid OfflineTest > ⋮ > Allow restricted settings`), then enable `AgentDroid UI Controller`.
   - Grant Display over other apps (`SYSTEM_ALERT_WINDOW`) and tick explicit privacy consent.
   - Set `Max Model Requests / Steps` (default `20`), leave the prefilled command, and tap **Start Session**.
   - On Android 14 MediaProjection prompt, select **Entire screen**.
3. Verify each real runtime behavior on `dev.agentdroid.fixturetarget`:
   - **Post-hide frame freshness**: Observe the HUD hide/restore cycle while the synthetic high-contrast `SYNTHETIC FRAME BEACON` ticks; confirm status shows strictly advancing `gen=N` (no screen text logged).
   - **Safe parent+child `TapNode`**: Confirm `Safe taps` increments on the `Open profile` button (which has decorative child text `Profile`).
   - **Real Confirm/Cancel gate**: When the fixture provider targets `Delete Fixture Item`, verify the HUD displays the Confirm/Cancel card; tap **Cancel** first (verify `Simulated delete taps` stays `0`), or tap **Confirm** (verify counter increments by `1` with zero external effect).
   - **Scroll**: Verify the `Scrollable Fixture List` scrolls cleanly.
   - **Rotation during Confirm & HTTP**: Rotate the phone while the Confirm card is visible — confirm the card dismisses immediately, stale approval cannot fire, and a single new step resumes cleanly after rotation without creating a second `VirtualDisplay`.
   - **FLAG_SECURE & OTP privacy**: Tap **Toggle FLAG_SECURE** (or **Toggle Synthetic OTP**) inside Fixture Target and verify AgentDroid fails closed / pauses cleanly without executing actions on the protected screen.
   - **Emergency Stop**: Press hardware Volume Up/Down or HUD **Stop** and verify immediate session termination and HUD dismissal.
   - **Strict package scope**: Switch away from `AgentDroid Fixture Target` (e.g., to Settings or Home) and verify `OfflineFixtureBrain` refuses to act on non-fixture apps and ends cleanly.
