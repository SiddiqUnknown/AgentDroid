<div align="center">

<img src="assets/agentdroid-banner.png" alt="AgentDroid" width="420" />

**A lightweight, non-root Android AI voice &amp; screen agent built with a Rust core and pure-platform Kotlin XML — Pure Monochrome Voice-First UI featuring real-time 2-way Gemini Live voice control, smart multi-step thinking, encrypted on-device habit memory &amp; playbooks, visual coordinate grid for casual games, and a draggable pill HUD.**

[![Android APK](https://img.shields.io/badge/Android%20APK-v0.3.1-0ea5e9?style=for-the-badge&logo=android&logoColor=white)](https://github.com/SiddiqUnknown/AgentDroid/releases/latest)
[![Gemini Live](https://img.shields.io/badge/Gemini%20Live-gemini--live--1-14b8a6?style=for-the-badge&logo=googlegemini&logoColor=white)](https://ai.google.dev/)
[![Core](https://img.shields.io/badge/Core-Rust%20%2B%20Kotlin%20XML-f97316?style=for-the-badge&logo=rust&logoColor=white)](#tech-stack)
[![Support on Saweria](https://img.shields.io/badge/Support-Saweria-f59e0b?style=for-the-badge&logo=buymeacoffee&logoColor=white)](https://saweria.co/SiddiqNakKaya)

<br />

**[Download Latest Android APK](https://github.com/SiddiqUnknown/AgentDroid/releases/latest)** · **[Report a Bug](https://github.com/SiddiqUnknown/AgentDroid/issues)** · **[Support the Project](https://saweria.co/SiddiqNakKaya)**

</div>

---

## Why AgentDroid?

- **Real-Time 2-Way Voice (`Gemini Live`)** — Full-duplex WebSocket streaming (`gemini-live-1` / `gemini-4-live`, 16 kHz PCM in / 24 kHz PCM out) with hardware AEC/NS and speakerphone echo suppression, plus text-command REST fallback (`gemini-3.8-flash`).
- **In-App Auto-Updater (1-Tap In-Place Update)** — Silently checks GitHub Releases on launch, verifies APK ZIP magic + SHA-256 over pinned HTTPS, and installs updates in-place via Android `PackageInstaller` so your API key, memories, and Accessibility permissions stay intact (also available in **Settings → Periksa pembaruan**).
- **Low-Latency Live & Landscape Game Adaptation** — Defaults to `MINIMAL` instant Live thinking, prioritized async WebSocket queues (`control > audio > video`), compact `768px` Live JPEG frames, and automatic landscape HUD placement (top-center, notch-safe) for fullscreen games like **Clash of Clans**.
- **Smart Multi-Step Reasoning** — Configurable Live thinking depth (`MINIMAL` / `LOW` / `MEDIUM`) with `NON_BLOCKING` tools, self-verification after each action, and installed-app awareness (`list_installed_apps`) for OEM phones (Infinix/HiOS, Xiaomi, Samsung) including game aliases (`coc`, `mlbb`, `ff`, `pubg`, `roblox`, `genshin`, `minecraft`).
- **Encrypted On-Device Habit Memory & Playbooks** — Teach preferences by voice (*"ingat ya, kalau putar musik buka YouTube Music"*) and auto-learn recurring app workflows, encrypted locally via Android Keystore AES-256-GCM with strict secret/OTP/banking sanitization and 1-tap reset in Settings.
- **Visual Coordinate Grid & Casual Game Mode** — Auto-activates on canvas/game apps (or via Settings toggle), drawing a display-pixel `(x, y)` grid strictly on the privacy-masked frame sent to Gemini (never shown on your screen) with fast zero-blink refresh.
- **Pure Monochrome Voice-First UI** — High-contrast obsidian &amp; crisp white design matching the custom geometric brand mark, with a 1-tap **"Mulai Gemini Live"** hero button and a dedicated **Live Model** selector (`gemini-live-1` / `gemini-4-live`) separate from collapsed **Advanced (REST Text)** settings.
- **Compact Draggable Pill HUD** — Single-row centered capsule docked cleanly above the bottom nav bar (never blocking top search icons in YouTube, Settings, or WhatsApp), freely draggable, with instant Mute and emergency `STOP`.
- **Zero-Bloat Rust Core & Pure Platform Android UI** — Rust `cdylib` (`rustls` + `webpki-roots`, zero OpenSSL) + pure Kotlin & Android XML (zero Compose, Material3, WebView, or third-party UI frameworks).

---

## Download (Android)

1. Open the **[Latest Release](https://github.com/SiddiqUnknown/AgentDroid/releases/latest)** page on your Android device (ARM64 / `aarch64`, Android 10–14+).
2. Download **`AgentDroid-debug.apk`** and install it (verify with `SHA256SUMS.txt` if desired).
3. On Android 13/14 (Infinix/HiOS, Xiaomi, Samsung): open **App Info → ⋮ → Allow restricted settings**, then enable **Accessibility → AgentDroid UI Controller**.
4. Grant **Display over other apps**, **Microphone** (for Gemini Live), and **Battery optimization exemption**.
5. Open **Settings (⚙)** in AgentDroid, save your Gemini API key (encrypted in Android Keystore), grant Privacy Consent, and tap the **Mic** button to start talking.

> **Upgrading from `v0.3.0` / `v0.2.0` / `v0.1.0-r3.1`?** Install `AgentDroid-debug.apk` directly over the existing app (`versionCode 4` / `versionName 0.3.1`, same `dev.agentdroid` package and signing key) so your encrypted Gemini API key and habit memories stay intact. From `v0.3.1` onward, future updates appear automatically inside the app!

---

## Tech Stack

| Layer | Technology |
|-------|------------|
| App Shell | Pure-platform Kotlin + Android XML (`minSdk 29` / `targetSdk 35`, zero Compose/Material3/WebView) |
| Voice & Live AI | Gemini Live `BidiGenerateContent` WebSocket (`gemini-live-1` / `gemini-4-live`), REST fallback (`gemini-3.8-flash`), `AudioRecord` 16 kHz / `AudioTrack` 24 kHz |
| Core Engine | Rust (`1.99.1`, `cdylib` + `rlib`, `rustls` + `webpki-roots`, zero OpenSSL) |
| Native Bridge | UniFFI `0.33.0` + Direct JNI (`NativeFrame`) zero-clone `DirectByteBuffer` ingest |
| Security & Storage | Android Keystore `AES-256-GCM` (API key + habit memory), `FLAG_SECURE`, `filterTouchesWhenObscured`, `zeroize` |
| CI / CD | GitHub Actions (`arm64-v8a` Rust + Kotlin build, unit tests, APK badging/ZIP/alignment/signature checks) |

---

## Privacy & Security

1. **Explicit Consent & Immediate Revocation** — Nothing is captured or transmitted while idle. Starting a session requires explicit privacy consent and a fresh Android 14 `MediaProjection` grant (default display). Unchecking consent immediately stops the active session. `MainActivity` and `SettingsActivity` enforce `FLAG_SECURE`.
2. **Key & On-Device Memory Encryption** — Gemini API keys and learned habit/playbook memories are encrypted at rest with Android Keystore `AES-256-GCM` (`allowBackup="false"`, `fullBackupContent="false"`, excluded from `savedInstanceState`, Intent extras, and logs). Memory writes fail closed if Keystore is unavailable and reject passwords, PINs, OTPs, CVVs, emails, API keys, long numbers, and banking/wallet/password-manager apps. On `stop()` / `Drop`, Rust explicitly `zeroize`s session API key, command, and frame pixel buffers. *Honest limit:* transient JVM `String` objects and short-lived allocator buffers remain managed by GC/OS until reclaimed.
3. **Host-Locked Credential Header** — `x-goog-api-key` is sent **only** over TLS to `generativelanguage.googleapis.com` (never in URL queries or third-party hosts).
4. **Sensitive Screen, Overlay & Field Redaction** — Password/OTP/PIN nodes (including cross-node verification codes) are redacted to `[REDACTED_SENSITIVE]` in the UI tree and masked black in pixel buffers *before* JPEG encoding. Soft keyboards (`TYPE_INPUT_METHOD`), status bar/heads-up notifications (`TYPE_SYSTEM`), and overlays are masked out of frames. Dark/blank content, credential/keyguard/autofill overlays, incomplete window enumeration, truncated trees, and frame-provenance mismatches pause fail-closed. *Honest limit:* pixel luminance checks are a dark/blank safeguard and cannot by themselves prove OEM `FLAG_SECURE` state across all devices.
5. **Confirmation Gate & Pre-Execution Verification** — Controls matching EN/ID payment, send/submit, or destructive keywords (and untagged/ambiguous targets or crossing trajectories) require single-use local HUD confirmation bound to target identity, window/display/package, geometry, and a monotonic TTL. Every action is re-verified against the live UI tree immediately before OS dispatch.
6. **Emergency Stop** — Tapping **STOP** (HUD, notification, or `MainActivity`) or pressing hardware **Volume Up / Volume Down** immediately flips the generation stop state, closes active sockets, marks Rust frames stopped, and aborts subsequent steps. *Honest limit:* an OS `dispatchGesture()` stroke already accepted by Android may still finish executing.

---

## Develop from Source

### Pinned Toolchain

| Component | Pinned Version |
|-----------|----------------|
| Rust (`rust-toolchain.toml`) | `1.99.1` (`aarch64-linux-android` target) |
| `cargo-ndk` | `4.1.2` |
| UniFFI | `0.33.0` (`bindgen-cli` host-only feature) |
| Android SDK / NDK | `compileSdk 35` / `targetSdk 35` / NDK `27.2.12479018` |
| JDK / Gradle / AGP / Kotlin | `JDK 21` / `Gradle 8.13` / `AGP 8.9.1` / `Kotlin 2.1.10` |
| JNA (Android AAR) | `net.java.dev.jna:jna:5.14.0@aar` |

### Build & Test Commands

```bash
export JAVA_HOME=/path/to/jdk-21
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.2.12479018"

# 1. Run Rust host tests (default + offline-test-provider)
cd core
cargo test --locked -j 2
cargo test --locked --features offline-test-provider -j 2

# 2. Verify zero OpenSSL / native-tls dependencies
cargo tree --locked | grep -E "openssl|native-tls" || echo "Clean: rustls + webpki-roots only"

# 3. Build Android Debug APK & run Kotlin/Robolectric unit tests
cd ../android
./gradlew :app:testDebugUnitTest :app:assembleDebug --no-daemon

# Optional: include x86_64 emulator ABI alongside arm64-v8a
./gradlew :app:assembleDebug -PincludeX86_64=true --no-daemon
```

Output artifacts:
- Native Rust `.so`: `android/app/src/main/jniLibs/arm64-v8a/libagentdroid_core.so`
- Debug APK: `android/app/build/outputs/apk/debug/AgentDroid-debug.apk`

<details>
<summary><strong>Architecture &amp; FFI Diagram</strong></summary>

```text
Android App (dev.agentdroid, Kotlin + Platform XML)
 ├── MainActivity               FLAG_SECURE onboarding, 1-tap Gemini Live Mic, consent revocation -> immediate Stop
 ├── SettingsActivity           FLAG_SECURE API key vault, model/max_steps, Live thinking level, learning & game grid toggles
 ├── KeyStoreVault              Android Keystore AES-256-GCM (API key + encrypted habit/playbook memory blob)
 ├── AgentMemoryStore           Voice memory tools + auto-playbook learning with strict secret/banking sanitizer
 ├── GeminiLiveController       RawWebSocketClient (RFC 6455 TLS, host-locked) + LiveAudioEngine (16k in / 24k out PCM)
 │                              + NON_BLOCKING tools, interactionStatus, 1007 fallback, fast zero-blink capture
 ├── VisualGridOverlay          Draws (x, y) display coordinate grid on ALREADY-masked JPEG for canvas/game screens
 ├── AppPackageResolver         OEM package synonym resolver & installed-app directory (Infinix/HiOS, Xiaomi, Samsung)
 ├── SessionService +           Foreground mediaProjection|microphone service, generation-isolated SessionController,
 │   SessionLoopCoordinator     REST fallback with exponential backoff, HUD Retry/Resume, strict frame provenance
 ├── ScreenCapture +            Single VirtualDisplay (resize + setSurface), post-hide drained ImageReader freshness gate
 │   PostHideCaptureGate
 ├── Hud                        Compact centered draggable bottom pill (Mute, STOP) + top-docked Confirmation Card
 ├── AgentAccessibilityService  Strict active-window enumeration, non-app bounds clamping, TapNode/TypeText/Scroll, Vol Stop
 └── NativeFrame (JNI) ──► Rust Core (agentdroid_core, cdylib + rlib)
                            ├── frame_jni.rs / frame.rs   Zero-clone DirectByteBuffer ingest, <=1280px, dark/blank guard, masking
                            ├── tree.rs                   Multi-window pruning, cross-node OTP redaction, IME/System masking
                            ├── safety.rs                 EN+ID risk rules, gesture trajectory checks, TTL Confirm binding
                            ├── session.rs                REST step() + Live prepare_live_frame() / evaluate_live_tool_call()
                            └── brain/gemini_http.rs      rustls(ring)+webpki-roots, cancellable DNS/TCP, strict 10-tool parser
```

</details>

<details>
<summary><strong>Real-Device Verification Checklist (Infinix Hot 50 · Android 14 / HiOS)</strong></summary>

1. **Sideload & Onboarding:** Install `AgentDroid-debug.apk`, verify `FLAG_SECURE` on `MainActivity` & `SettingsActivity`, allow restricted settings, enable Accessibility, Display over other apps, Microphone, and Battery optimization exemption.
2. **Gemini Live & Memory:** Tap Mic, verify 2-way audio without stuttering/echo, test opening **Pengaturan → Tentang ponsel**, teach a preference (*"ingat ya..."*), restart session and confirm recall, then verify reset via **Settings → Hapus semua memori**.
3. **HUD & Visual Grid:** Confirm centered bottom capsule stays clear of YouTube/Settings/WhatsApp top search bars, drags smoothly, auto-moves to top for Confirmation Card, and draws clean coordinates in Game Mode.
4. **Privacy & Safety Fixtures:** Test password/OTP masking, `FLAG_SECURE` pause, Gboard/notification shade handling, consent revocation immediate Stop, and **Volume Up / Volume Down** emergency Stop.
5. **Rapid Restart & PSS Memory:** Test rapid Stop → Start cycles and record `adb shell dumpsys meminfo dev.agentdroid | grep "TOTAL PSS"` at Idle, Active, and 10s post-Stop.

</details>

<details>
<summary><strong>Offline Hardware Test Suite (Zero <code>INTERNET</code>, Zero API Key)</strong></summary>

For isolated offline verification without touching production `dev.agentdroid` or any real API key, see [`docs/OFFLINE_TEST_GUIDE.md`](docs/OFFLINE_TEST_GUIDE.md). It documents the separate `offlineTest` variant (`dev.agentdroid.offlinetest`, `INTERNET` permission removed, Cargo feature `offline-test-provider` excluded from normal builds) and the `dev.agentdroid.fixturetarget` synthetic target APK.

</details>

---

## Support & Star

If AgentDroid is useful for you, consider:
- Leaving a **⭐ Star** on this repository — it helps others discover the project!
- Supporting development via **[Saweria](https://saweria.co/SiddiqNakKaya)**.

---

## License

**Undecided.** No open-source or proprietary legal license has been chosen yet by the repository owner. Do not redistribute or assume license grant terms until the owner adds an explicit `LICENSE` file.
