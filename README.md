# AgentDroid (Phase 1 MVP)

**AgentDroid** (`dev.agentdroid`) is a lightweight Android 14 non-root screen-automation agent built with a Rust core (`core/`) and a pure-platform Kotlin + XML Android shell (`android/`, zero Compose/Material3/WebView/Electron), communicating directly with Google's Gemini REST `generateContent` API over `rustls`.

> **Phase 1 Scope:** Text command -> Screen capture + multi-window Accessibility UI tree -> Gemini HTTP (`gemini-3.8-flash` default) -> Deterministic safety gate & live pre-execution verification -> Accessibility action/gesture execution. Phase 2 features (microphone, audio, WebSocket live streaming) are intentionally excluded until Phase 1 is verified on a real device.

---

## Pinned Toolchain & Reproducible Build

| Component | Pinned Version |
|---|---|
| Rust toolchain (`rust-toolchain.toml`) | `1.99.1` (`aarch64-linux-android` target) |
| `cargo-ndk` | `4.1.2` |
| UniFFI | `0.33.0` (`bindgen-cli` host-only feature) |
| Android `minSdk` / `compileSdk` / `targetSdk` | `29` / `35` / `35` |
| Android NDK | `27.2.12479018` |
| JDK | `21` |
| Gradle Wrapper | `8.13` (JVM capped at `-Xmx1536m`) |
| Android Gradle Plugin / Kotlin | `8.9.1` / `2.1.10` |
| JNA (Android AAR) | `net.java.dev.jna:jna:5.14.0@aar` |
| Default Gemini Model | `gemini-3.8-flash` (configurable in UI) |

### Environment Variables

```bash
export JAVA_HOME=/path/to/jdk-21
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.2.12479018"
```

### Build & Test Commands

```bash
# 1. Run Rust host unit & integration tests (uses local fixtures, zero real API keys)
cd core
cargo test --locked -j 2

# 2. Verify zero OpenSSL / native-tls dependencies
cargo tree --locked | grep -E "openssl|native-tls" || echo "Clean: rustls + webpki-roots only"

# 3. Build Android Debug APK (Gradle preBuild generates UniFFI Kotlin bindings & runs cargo-ndk arm64-v8a)
cd ../android
./gradlew assembleDebug --no-daemon

# Optional: include x86_64 emulator ABI alongside arm64-v8a
./gradlew assembleDebug -PincludeX86_64=true --no-daemon
```

Output artifacts:
- Native Rust `.so`: `android/app/src/main/jniLibs/arm64-v8a/libagentdroid_core.so`
- Debug APK: `android/app/build/outputs/apk/debug/AgentDroid-debug.apk`

---

## Architecture & FFI

```text
Android App (dev.agentdroid, Kotlin + Platform XML)
 ├── MainActivity            FLAG_SECURE onboarding/API key window, consent revocation -> immediate Stop,
 │                           Android 14 default-display MediaProjectionConfig, KeyStoreVault, Test API Key,
 │                           configurable hard max_steps (1–100, default 20; caps model requests / steps)
 ├── KeyStoreVault           Android Keystore AES-256-GCM (IV + ciphertext, allowBackup=false)
 ├── SessionService +        Foreground mediaProjection service, generation-isolated SessionController,
 │   SessionLoopCoordinator  serialized state/UI/timer worker, distinct local HUD Retry vs Rust Resume,
 │                           strict pre/post active-window signature + frame provenance correlation,
 │                           in-flight HTTP invalidation on rotation, single-owner schedule slot, non-blocking Stop
 ├── ScreenCapture +         Single VirtualDisplay (resize + setSurface on rotation), post-hide drained
 │   PostHideCaptureGate     ImageReader surface boundary + strict reader-token & monotonic producer timestamp
 │                           freshness verification, serialized JNI lock
 ├── Hud                     XML overlay status pill + STOP + Retry/Resume + Confirm/Cancel (filterTouchesWhenObscured=true,
 │                           synchronous display verification, Choreographer UI hide sync & fresh bounds)
 ├── AgentAccessibilityService  Strict single verified active application window enumeration (fail-closed if
 │                              missing/ambiguous/incomplete), direct TapNode ACTION_CLICK, strict bound editable
 │                              TypeText (no clipboard fallback), exact Rust Scroll path, Volume Up/Down Stop
 └── NativeFrame (JNI) ──► Rust Core (agentdroid_core, cdylib + rlib)
                            ├── frame_jni.rs   Zero-clone DirectByteBuffer borrow + checked overflow validation +
                            │                  monotonic frame generation & producer timestamp forwarding
                            ├── frame.rs       Atomic (session_id, epoch, !stopped, monotonic gen/ts) frame store,
                            │                  <=1280px downscale, overlay/chrome-excluded dark-content safeguard,
                            │                  strict geometry check, sensitive-rect pixel masking before JPEG encode
                            ├── tree.rs        Multi-window pruning, strict single verified active app window check,
                            │                  cross-node OTP/code redaction, IME/System masking, fail-closed provenance
                            ├── safety.rs      Deterministic EN+ID risk rules, full gesture trajectory checks,
                            │                  fail-closed untagged taps, trigger+ancestor+TTL Confirm binding,
                            │                  identity+occlusion TapNode and trajectory-anchored Swipe/Scroll verification
                            ├── session.rs     Epoch/generation non-blocking HTTP cancel, off-mutex luminance & JPEG encode,
                            │                  bounded static-screen flush, monotonic budgets, hard max_steps cap on total
                            │                  provider send attempts (including malformed/retries; no Resume bonus)
                            └── brain/gemini_http.rs  rustls(ring)+webpki-roots, strict host guard for x-goog-api-key,
                                                      cancellable DNS/TCP connect, wire functionCall/Response `id` +
                                                      thoughtSignature preservation, strict 10-tool parser
```

### FFI Contract
- **UniFFI (`dev.agentdroid.uniffi`)**: `Session(config, apiKey)`, `sessionId()`, `currentEpoch()`, `start(command)`, `step(frameId, nodes, meta)`, `verifyBeforeExecute(...)`, `resolve(confirmId, approved)`, `report(actionId, result)`, `stop()`, `resume()`, `refreshSnapshot(nodes, meta)`, `notifyGeometryChanged(reason)`, `setHudBounds(bounds)`, plus standalone `testGeminiApiKey(apiKey, model, timeoutMs)`.
- **Direct JNI (`dev.agentdroid.NativeFrame`)**: `ingest(...)` and `ingestForSession(...)` synchronously borrow the `ImageReader` `DirectByteBuffer` under `ScreenCapture`'s capture lock and validate `(session_id, session_epoch, !stopped)` atomically under the Rust frame store mutex before publishing.

---

## Privacy & Security Guarantees (Honest Scope)

1. **Explicit Consent & Immediate Revocation:** Nothing is captured or transmitted while idle. Starting a session requires explicit privacy consent and a fresh Android 14 `MediaProjection` grant (default display). Unchecking the consent box immediately triggers session stop. `MainActivity` sets `WindowManager.LayoutParams.FLAG_SECURE` to protect onboarding and API key entry.
2. **Key & In-Memory State Handling:** API keys are encrypted at rest with Android Keystore AES-256-GCM (`allowBackup="false"`, `fullBackupContent="false"`, empty `dataExtractionRules`), excluded from `savedInstanceState` and Intent extras, and never logged. On `stop()` / `Drop`, Rust explicitly `zeroize`s the `SessionInner` API key, command string, and owned frame pixel buffers and clears session history. **Honest limit:** transient JVM `String` instances (e.g., during key load/FFI handoff) and short-lived Rust serialization buffers remain managed by the JVM garbage collector / allocator until reclaimed or overwritten; AgentDroid does not claim absolute zeroing of all transient heap copies.
3. **Host-Locked Credential Header:** `x-goog-api-key` is sent **only** over HTTPS (`rustls` + `webpki-roots`) to `https://generativelanguage.googleapis.com` (never in URL queries or third-party hosts).
4. **Sensitive Screen, Overlay & Field Protection:** Password/OTP/PIN nodes—including cross-node/sibling verification codes—are redacted to `[REDACTED_SENSITIVE]` in the UI tree and masked black in pixel buffers *before* JPEG encoding. Soft keyboards (`TYPE_INPUT_METHOD`), status bar/heads-up notifications (`TYPE_SYSTEM`), and overlays are masked out of JPEG and omitted from the prompt. Credential/autofill/biometric/keyguard overlays, failed/partial interactive window enumeration (no unmarked root-only fallback), unverified HUD hide handoff/provenance, truncated trees, window switches during capture, insufficient unmasked app area, and dark/blank application content (evaluated *after* excluding known overlays and system chrome) pause fail-closed without calling Gemini. **Honest limit:** pixel luminance checks are a fail-closed dark/blank content safeguard and cannot by themselves definitively identify or prove Android `FLAG_SECURE` state across all OEM compositors; actual HiOS/Android 14 `FLAG_SECURE` window and tree behavior must be verified on physical hardware. `TypeText` targets only verified live editable non-sensitive fields via `ACTION_SET_TEXT` without clipboard fallback.
5. **Deterministic High-Risk Gate, Live Pre-Execution Re-Validation & Hard Model-Request / Step Limit:** Controls matching EN/ID payment, send/submit, or destructive keywords (and untagged/ambiguous targets or gesture trajectories crossing risky controls) require local HUD confirmation. Confirmations are single-use, bound to `(session, epoch, snapshot, triggering control identity, risk category, ancestor context, window/display/package, bounds, geometry)`, guarded by a monotonic TTL, and require verifiable HUD display. Every action (normal and confirmed) is re-validated against the live UI tree and display geometry immediately before OS dispatch (`TapNode` resolves bound identity with separate occlusion/replacement checks; `Swipe`/`Scroll` validate origin and trajectory anchors). `max_steps` (default `20`, configurable `1–100`) is a hard per-session cap on total provider model requests / steps (including malformed/rejected turns and retries; local unchanged skips are not counted, and `Resume` never adds bonus steps).
6. **Emergency Stop Semantics:** Tapping **STOP** (HUD, foreground notification, or `MainActivity`) or pressing hardware **Volume Up / Volume Down** immediately flips the per-session generation stop state, shuts down active HTTP sockets, marks the Rust frame store stopped, and blocks subsequent sub-actions and steps. **Honest limit:** once a gesture has already been accepted by Android's OS `AccessibilityService.dispatchGesture()` pipeline, the OS may still finish that in-flight touch stroke even after Stop is triggered; all subsequent actions and steps are aborted.

---

## Real-Device Verification Checklist (Infinix Hot 50 · Android 14 / HiOS · Non-Root Sideload)

> **Important:** Automated host tests and static APK verification do **not** prove runtime safety on physical hardware. Run every item below on the target Infinix Hot 50 (Android 14 / HiOS) using synthetic/test screens first before any real account usage.

1. **Sideload & Onboarding (Restricted Settings):**
   - Sideload `AgentDroid-debug.apk` manually (never auto-install from CI/agent).
   - Verify `MainActivity` blocks screenshots/screen recording (`FLAG_SECURE`).
   - Open **Settings > Apps > AgentDroid** -> 3-dot menu -> **Allow restricted settings** -> enable **Accessibility > AgentDroid UI Controller**.
   - Grant **Display over other apps** and **Battery optimization exemption** (important on HiOS).
   - Test **Save Key** -> **Test API Key** (verify HTTP 200 and candidate evidence in output, without starting a session).
2. **Projection Modes, Rotation & Coordinate Mapping:**
   - Start a session; verify Android 14 requests **Entire screen** (default display).
   - Verify corner/center tap accuracy in portrait, landscape rotation, and split-screen (confirm rotation resizes cleanly without crashing `SecurityException` and cancels pending confirmation).
   - Test revoking capture or triggering app-only/invisible content -> verify clean fail-closed pause/stop.
3. **Live Target Binding & Confirmation Integrity:**
   - Trigger a risky EN/ID button (*Delete / Hapus / Send / Kirim / Bayar*) -> verify HUD Confirm/Cancel card displays and blocks obscured touches.
   - Switch Activity/window or swap button semantics while network is delayed or while Confirm card is open -> verify action is rejected as stale and does NOT execute on the new screen.
   - Wait past the 30s Confirm TTL -> verify card dismisses and action expires safely.
4. **Privacy Fixtures:**
   - Open a test screen with password field + separate `"Verification code"` caption and sibling 6-digit OTP -> verify masked/paused behavior.
   - Open a `FLAG_SECURE` Activity (e.g., incognito tab or banking login with bright status/nav bars) -> verify clean **Paused** state without retry loop.
   - Open soft keyboard (IME), pull down notification shade, trigger heads-up notification, or open credential/autofill sheet -> verify masking or fail-closed pause.
   - Uncheck Privacy Consent in `MainActivity` while a session is running -> verify immediate session termination.
5. **Emergency Stop & Rapid Restart Stress:**
   - Test Stop via HUD button, notification action, `MainActivity` Stop, and hardware **Volume Up / Volume Down** (verify HiOS delivers volume key events to `onKeyEvent`) during DNS/HTTP Thinking, Waiting Confirm, Wait, and active gesture.
   - Perform rapid **Stop -> Start** cycles and rotation during capture ingest; check `logcat` for zero crashes, zero JNI exceptions, and zero cross-session HUD interference.
6. **PSS Memory Measurement (Unproven Until Measured on Device):**
   - Measure `adb shell dumpsys meminfo dev.agentdroid | grep "TOTAL PSS"` at **Idle**, **Active (Thinking/Acting)**, and **10s after Stop/Done** (record `TOTAL PSS`, `Native Heap`, `Dalvik Heap`, `Graphics`).

---

## Offline Hardware Test Suite (Zero `INTERNET`, Zero API Key)

For isolated offline verification on an Infinix Hot 50 without touching production `dev.agentdroid` or any real API key, see [`docs/OFFLINE_TEST_GUIDE.md`](docs/OFFLINE_TEST_GUIDE.md). It documents the separate `offlineTest` build variant (`dev.agentdroid.offlinetest`, `INTERNET` permission removed, Cargo feature `offline-test-provider` excluded from normal builds) and the separate `dev.agentdroid.fixturetarget` synthetic target APK.

---

## License

**Undecided.** No open-source or proprietary legal license has been chosen yet by the repository owner. Do not redistribute or assume license grant terms until the owner adds an explicit `LICENSE` file.
