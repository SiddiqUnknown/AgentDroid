# AgentDroid (Phase 1 MVP)

**AgentDroid** (`dev.agentdroid`) is a lightweight Android 14 non-root screen-automation agent built with a Rust core (`core/`) and a pure-platform Kotlin + XML Android shell (`android/`, zero Compose/Material3/WebView/Electron), communicating directly with Google's Gemini REST `generateContent` API over `rustls`.

> **Phase 1 Scope:** Text command -> Screen capture + Accessibility UI tree -> Gemini HTTP (`gemini-3.8-flash` default) -> Deterministic safety gate -> Accessibility gesture/action execution. Phase 2 features (microphone, audio, WebSocket live streaming) are intentionally excluded until Phase 1 is verified on a real device.

---

## Pinned Toolchain & Reproducible Build

| Component | Pinned Version |
|---|---|
| Rust toolchain (`rust-toolchain.toml`) | `1.99.1` (`aarch64-linux-android` target) |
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
cargo test --locked

# 2. Verify zero OpenSSL / native-tls dependencies
cargo tree --locked | grep -E "openssl|native-tls" || echo "Clean: rustls + webpki-roots only"

# 3. Build Android Debug APK (Gradle preBuild generates UniFFI Kotlin bindings & runs cargo-ndk arm64-v8a)
cd ../android
./gradlew assembleDebug

# Optional: include x86_64 emulator ABI alongside arm64-v8a
./gradlew assembleDebug -PincludeX86_64=true
```

Output artifacts:
- Native Rust `.so`: `android/app/src/main/jniLibs/arm64-v8a/libagentdroid_core.so`
- Debug APK: `android/app/build/outputs/apk/debug/AgentDroid-debug.apk`

---

## Architecture & FFI

```text
Android App (dev.agentdroid, Kotlin + Platform XML)
 ├── MainActivity            Checklist, sideload hint, privacy consent, KeyStoreVault, Test API Key, Start/Stop
 ├── KeyStoreVault           Android Keystore AES-256-GCM (IV + ciphertext, allowBackup=false)
 ├── SessionService          Foreground mediaProjection service, background step loop, non-blocking Stop
 ├── ScreenCapture           Single VirtualDisplay + ImageReader(maxImages=2), immediate image.close()
 ├── Hud                     XML overlay status pill + STOP + Confirm/Cancel (filterTouchesWhenObscured=true)
 ├── AgentAccessibilityService  Real Accessibility tree capture, dispatchGesture(latch), ACTION_SET_TEXT, Volume Stop
 └── NativeFrame (JNI) ──► Rust Core (agentdroid_core, cdylib + rlib)
                            ├── frame_jni.rs   Zero-clone DirectByteBuffer borrow + checked overflow validation
                            ├── frame.rs       Single-slot frame, <=1280px downscale, FLAG_SECURE black detect,
                            │                  sensitive-rect pixel masking before native Rust JPEG encode
                            ├── tree.rs        Prune invisible/zero-area/redundant/self/HUD, #1/#2 IDs, redact secrets
                            ├── safety.rs      Deterministic EN+ID risk rules, coord/ancestor/descendant hit-test,
                            │                  self/HUD hard block, single-use confirm token + stale re-verification
                            ├── session.rs     Epoch/generation non-blocking HTTP cancel, fast diff skip, loop detect
                            └── brain/gemini_http.rs  rustls(ring)+webpki-roots, strict host guard for x-goog-api-key,
                                                      thoughtSignature multi-turn preservation, 10 strict typed tools
```

### FFI Contract
- **UniFFI (`dev.agentdroid.uniffi`)**: `Session(config, apiKey)`, `start(command)`, `step(frameId, nodes)`, `resolve(confirmId, approved)`, `report(actionId, result)`, `stop()`, `resume()`, `refreshSnapshot(nodes)`, `setHudBounds(bounds)`, plus standalone `testGeminiApiKey(apiKey, model, timeoutMs)` (never starts a session).
- **Direct JNI (`dev.agentdroid.NativeFrame`)**: `ingest(directByteBuffer, width, height, rowStride, pixelStride)` and `ingestForSession(...)` synchronously borrow the `ImageReader` `DirectByteBuffer` without cloning the entire buffer and release immediately before `image.close()` and before any network I/O.

---

## Privacy & Security Guarantees

1. **Explicit Consent & No Silent Control:** Nothing is captured or transmitted while idle. Starting a session requires checking the explicit privacy disclosure consent box and granting fresh Android 14 `MediaProjection` permission.
2. **Key Protection:** API keys are encrypted at rest with Android Keystore AES-256-GCM (`allowBackup="false"`, `fullBackupContent="false"`, empty `dataExtractionRules`), excluded from `savedInstanceState` and Intent extras, never logged, and `zeroize`d in Rust memory on `stop()` / `Drop`.
3. **Host-Locked Credential Header:** `x-goog-api-key` is sent **only** over HTTPS (`rustls` + `webpki-roots`) to `https://generativelanguage.googleapis.com` (never in query parameters, never to third-party hosts).
4. **Sensitive Screen & Field Protection:** Password/OTP/PIN nodes are redacted to `[REDACTED_SENSITIVE]` in the UI tree and painted black in pixel buffers *before* JPEG encoding. Attempts to type into password/OTP fields pause the session for manual entry (no clipboard for sensitive data). Black/`FLAG_SECURE` frames pause immediately without sending to Gemini or retry-looping.
5. **Deterministic High-Risk Gate (English & Indonesian):** Controls matching payment, transfer, purchase, checkout, send, submit, delete, uninstall, or factory reset (`bayar`, `kirim`, `beli`, `hapus`, `copot`, `reset pabrik`, etc.)—including coordinate-bypass taps on parent/child containers—require local HUD confirmation. `confirm_id` is single-use, bound to `(session, epoch, snapshot, action)`, re-verified against the latest live UI snapshot, never exposed as a Gemini tool or Android Intent, and protected against occluded touches (`filterTouchesWhenObscured` + `FLAG_WINDOW_IS_OBSCURED` / `FLAG_WINDOW_IS_PARTIALLY_OBSCURED`).
6. **Instant Non-Blocking Emergency Stop:** Tapping **STOP** (HUD, foreground notification, or MainActivity) or pressing hardware **Volume Up / Volume Down** interrupts any pending HTTP socket immediately via lock-free cancellation + `TcpStream::shutdown`, discards late responses, and clears all in-memory session state.

---

## Real-Device Test Checklist (Infinix Hot 50 · Android 14 / HiOS · Non-Root Sideload)

1. **Sideload APK** onto the test device (do not auto-install from CI/agent).
2. **Allow Restricted Settings (Android 13/14 Sideload Requirement):**
   - Open **Settings > Apps > AgentDroid**.
   - Tap the **3-dot menu** (top-right) -> **Allow restricted settings** (authenticate with PIN/fingerprint).
   - Open **Settings > Accessibility > AgentDroid UI Controller** -> enable.
3. **Grant Overlay & Battery Exemption:**
   - Tap **Allow** on *Overlay HUD (`SYSTEM_ALERT_WINDOW`)*.
   - Tap **Exempt** on *Battery Optimization Exemption* (important on HiOS to keep foreground service alive).
4. **Verify API Key Independently:**
   - Enter your Gemini API key -> tap **Save Key** -> tap **Test API Key** (verify HTTP 200 without starting a session).
5. **Run Smoke & Safety Verification:**
   - Check the Privacy Consent box, enter a benign command (e.g., *"Open Settings and navigate to About Phone"*), tap **Start Session**, and select **Entire screen** in the Android 14 screen-sharing prompt.
   - Verify `MainActivity` can be backgrounded/closed while the HUD & foreground service keep running.
   - Verify tapping a risky EN/ID button (e.g., *"Hapus"* / *"Send"* / *"Bayar"*) shows the HUD Confirm/Cancel card and does **not** execute until Confirm is tapped.
   - Open a `FLAG_SECURE` app (e.g., banking app / incognito tab) and confirm AgentDroid transitions cleanly to **Paused** without retrying.
   - Press **Volume Down** or tap **STOP** while the HUD displays **Thinking...** and verify immediate abort.

---

## PSS Memory Measurement Procedure

> **Status:** The **35–55 MB PSS** target is **unproven** until measured on a real target device (e.g., Infinix Hot 50 Android 14).

Measure process PSS with `adb` at three lifecycle points:

```bash
# 1. Idle (app launched, no active session)
adb shell dumpsys meminfo dev.agentdroid | grep "TOTAL PSS"

# 2. Active session (while Thinking / Acting with VirtualDisplay + HUD running)
adb shell dumpsys meminfo dev.agentdroid | grep "TOTAL PSS"

# 3. After Stop / Done (10 seconds after session stopped; verify frame & native buffers released)
adb shell dumpsys meminfo dev.agentdroid | grep "TOTAL PSS"
```

Record `TOTAL PSS`, `Native Heap`, `Dalvik Heap`, and `Graphics` across all three snapshots.

---

## License

**Undecided.** No open-source or proprietary legal license has been chosen yet by the repository owner. Do not redistribute or assume license grant terms until the owner adds an explicit `LICENSE` file.
