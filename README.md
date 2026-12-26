# RTSP Camera

A cross-platform native RTSP camera streaming app that turns your phone into a high-performance RTSP server. Supports up to **4K/60FPS** with hardware-accelerated **H.264/H.265** encoding and real-time camera controls.

- **Android** — Kotlin, `com.gld.rtsp_camera`
- **iOS** — Swift, `RTSPCamera`

## Highlights

- **Fully native** — Kotlin on Android and Swift on iOS, with reusable buffers for encoded media.
- **Zero-copy pipeline** — `Camera → Surface → Hardware Encoder` on Android; `AVCaptureSession → CVPixelBuffer → VideoToolbox` on iOS. Pixel data stays in dedicated hardware buffers.
- **H.264 & H.265** — Both codecs supported on both platforms with hardware acceleration.
- **TCP & UDP** — Automatic mode selection via RTSP `Transport` negotiation. On iOS each frame is submitted as a single write containing individually framed RTP packets.
- **Adaptive Bitrate** — RTCP receiver reports drive congestion control. See the iOS controls below for thresholds and thermal limits.
- **Real-time performance HUD** — FPS, ABR, CPU, memory, network throughput, battery, frame counters, and packet loss all visible during streaming.

## Core Features

### Camera Controls

| Feature | Android | iOS |
|---------|---------|-----|
| Resolution | 4K / 1080p / 720p | 4K / 1080p / 720p |
| Frame rate | Up to device max (120) | Up to device max |
| Manual zoom | 1x–10x slider | Lens-dependent range |
| Exposure bias | −3 to +3 EV | −3 to +3 EV |
| Manual focus | Focus distance slider + AF toggle | Lens position slider + AF toggle |
| Torch / Flash | Toggle during streaming | Toggle during streaming |
| Camera flip | Front/rear switch | Physical lens selection or automatic rear switching |
| White balance | AUTO, Incandescent, Fluorescent, Daylight, Cloudy | Auto and supported color temperature presets |
| Color filters | MONO, NEGATIVE, SOLARIZE, SEPIA, POSTERIZE | N/A |
| Edge enhancement | Hardware sharpness control | N/A |
| Distortion correction | Camera2 hardware mode | N/A |
| Stabilization | OIS + EIS, one switch | Standard stabilization or off |

### Streaming Configuration

- **GOP control** — Adjustable keyframe interval (1–120 frames)
- **Dynamic bitrate** — 1–60 Mbps, adjustable mid-stream without restart
- **Auto profile** — Optional. Picks codec, bitrate, GOP and queue for the chosen size and frame rate
- **Clock interface for multi-camera setups** — A PC sets the time or NTP server of each phone over HTTP; frames then carry their capture time
- **Codec selection** — H.264 or H.265, configurable before starting
- **Audio** — AAC-LC 44.1 kHz (optional, disable before starting)
- **Network** — Configurable RTSP port and path
- **Language** — English / Chinese / Auto (runtime switching, no restart)

### RTSP Server

- Full RTSP 1.0 state machine: `OPTIONS → DESCRIBE → SETUP → PLAY → TEARDOWN`
- SDP generation with extracted SPS/PPS/VPS parameter sets
- A second client gets 453 while the current player is active. Complete track setup before PLAY. Both platforms return 455 for SETUP during playback.
- Each TCP track uses adjacent RTP and RTCP channels. Before PLAY, a repeated SETUP without explicit channels keeps the previous pair. Overlapping pairs return 461.
- A failed TCP write ends the affected session. Repeated UDP send failures have a two-second grace period. UDP delivery statistics describe local writes and cannot confirm receipt by the player.
- Client IP display and disconnect alert with flashing red border
- TCP interleaved mode (`$|ch|len`) and UDP unicast mode

## Architecture

```
Camera API  →  Hardware Encoder  →  Frame Provider  →  RTP Sender  →  UDP/TCP
   ↑                ↑                    ↑                  ↑
   |          SettingsManager       Frame Pool        RTCP Sender (SR/RR)
   |                                     |
Settings UI                        Low-latency Queue
```

### Layer Responsibilities

**Android** — `Camera2 → Surface → MediaCodec → H264FrameProvider → RTPSender → Client`

**iOS** — `AVCaptureSession → CVPixelBuffer → VTCompressionSession → FrameProvider → RTPSender → Client`

### Key Design Patterns

- **Android startup** — The UI shows the stream address after the RTSP socket binds. Leaving the foreground during startup cancels the pending start. Already listening sessions keep running.
- **Android frame pool** — The pool reuses the smallest free buffer that fits each frame. It retains at most 4 MiB in free buffers and releases those arrays on memory pressure or stop. A single frame may grow to 16 MiB.
- **Android idle mode** — CameraX selects the encoder dimensions. After the encoder publishes its parameters and two idle health checks pass, the app detaches the encoder input. The drain thread sleeps once CameraX releases the surface and output drains. PLAY resumes it and requests a keyframe. Rebinding restores zoom, exposure and torch settings for the selected lens. Microphone capture starts only for clients that set up audio.
- **iOS packetization** — The encoder checks NAL lengths before counting output. A damaged access unit triggers a keyframe request and dependent frames are skipped until recovery. The sender reuses the validated NAL slices and appends any sender report before handing the TCP buffer to the writer.
- **Low-latency queue** — The default video queue holds five frames at 30 FPS. Overflow requests a keyframe. Synchronized TCP sessions can buffer up to two seconds of frames within the byte budget, recalculated on FPS changes.
- **Adaptive bitrate** — RTCP Receiver Reports lower the bitrate on packet loss and restore it once the network is clean
- **Dynamic parameters** — Bitrate, FPS and GOP can change during playback. On Android, increasing the GOP beyond the hardware configuration restarts the encoder while keeping the RTSP connection open. This can briefly interrupt video.
- **Frame-level backpressure** — iOS limits frames in flight to four per sender. Android uses bounded queues with interruptible waits and synchronous socket writes.
- **iOS memory bounds** — Immutable encoded frames share storage. The video queue holds up to five frames at 24–30 FPS or ten at 60–120 FPS, always capped at 8 MiB, the audio queue up to 12 packets or 64 KiB. Each sender permits four frames in flight until network completion.

## Getting Started

For streaming from several phones (Android, iPhone or both), the PC client does the synchronizing. There is nothing to configure in the app: see the [HTTP clock interface and RTP timestamps](ios/SYNC.md).

### Android

**Requirements:** Android Studio, JDK 17, Android 8.0+ (API 24) device

```bash
cd android
./gradlew.bat assembleDebug          # Build debug APK
./gradlew.bat :app:assembleRelease   # Build release APK (ProGuard + shrink)
```

Build output: `android/app/build/outputs/apk/`

### iOS

**Requirements:** Xcode 26, iOS 15+ device

```bash
xcodebuild -project ios/RTSPCamera.xcodeproj \
  -scheme RTSPCamera \
  -sdk iphonesimulator \
  -configuration Debug build
```

### Testing the Stream

1. Connect your phone and player (VLC, PotPlayer, ffplay) to the same local network
2. Tap the start button — the RTSP URL appears in the top bar
3. Open the displayed URL in your player. The iOS default is `rtsp://<phone-ip>:9527/live`.

### Android controls and diagnostics

| Control | Behavior |
|---|---|
| Bitrate chip | Choose a value, **Auto (recommended)** or **Adaptive bitrate**. Auto uses the same table as iOS with H.265, or H.264 at 1.5 times the bitrate when the phone has no hardware H.265 encoder, and turns stabilization off. Changing a managed setting turns Auto off and keeps the current values. |
| Adaptive bitrate | More than 5% loss reduces the target by 25%, down to 20% of the setting. 15 seconds of clean reports raise it by 10%. Reports are read over UDP and TCP. |
| Network | RTSP port, path, and listen address (all interfaces or one local IPv4). |
| Thermal protection (Android 10+) | At severe heat with the frame rate below 90%, the target drops to 75% after 10 seconds and 50% after 45 seconds. Every 30 stable seconds restores 25 points. Streaming stops at the emergency level, where Android closes the camera. |
| HUD | RTP is the video RTP rate. TX is capture to local socket write. Loss is shown once a receiver report arrives. |
| Warnings | Heat, low frame rate, low memory, battery saver, and battery at or below 20% while not charging. |
| Recovery | When the foreground camera is expected to produce video, a stall triggers one encoder restart per outage. The timeout is ten seconds before the first frame and four seconds thereafter. A second timeout stops the stream and reports the failure. Reconnecting a player cannot reset an ongoing stall. Startup has a separate 25-second deadline. |

### iOS controls and diagnostics

| Control | Behavior |
|---|---|
| Network | Auto listens on all interfaces. Choose a specific local IPv4 address before starting to restrict the listener. Tap an address to copy its URL. If the selected address disappears, choose another one and restart. |
| Lens | The default is the rear wide camera. Select Auto to let iOS switch physical cameras based on zoom, focus and light. While streaming, incompatible lenses are disabled. |
| Auto / 推荐 | Optional bottom-bar switch. Sets HEVC, ABR, stabilization off, GOP of 30 frames (24 at 24 fps), and a target based on validated size and FPS. Examples include 1080p60 at 10 Mbps, 4K30 at 15 Mbps and 4K60 at 25 Mbps. HLG increases the target by 20%, rounded up. Editing a managed setting or turning Auto off keeps the current values in manual mode. Stop H.264 streaming before enabling. |
| RES, FPS, GOP | Choose a resolution before connecting a player. FPS is filtered by exact lens format. FPS and GOP can change during playback. |
| IMAGE → HDR | Before streaming, choose H.265 and a lens, resolution and FPS that expose 10-bit HLG. This session-only option uses HEVC Main 10, BT.2020 and HLG. Disable HDR before changing the codec or resolution. Use an HLG-aware player. This is not a Dolby Vision stream. |
| IMAGE → Low light | Requests continuous auto exposure at +0.5 EV and native low-light boost where supported. The optional 30 FPS action gives the sensor more exposure time. At maximum ISO and shutter duration, EV alone cannot brighten the scene. |
| IMAGE → Shutter | Physical cameras expose shutter presets bounded by the active format and frame period. Changing the shutter compensates ISO once, within sensor limits, then locks it. AUTO restores continuous exposure at zero bias. |
| IMAGE → Anti-flicker | Select the local lighting frequency. 50 Hz uses 1/100 s, 60 Hz uses 1/120 s. LED dimmers using other frequencies may still flicker. |
| Power | Toggle the eye icon to stop local preview without affecting the stream. Preview-only mode disables video data delivery to the encoder. The app requests power-efficient VideoToolbox encoding and lossless packed HDR buffers when the camera supports them. GOP is a frame-count limit. Encoders can insert earlier keyframes. |
| RATE | ABR reduces the current target by 25% when a receiver reports more than 5% loss, with a floor of 20% of the user setting. After 15 seconds of clean reports it increases the network target by 10%. TARGET ignores network loss for bitrate control. |
| Thermal protection | Both iOS modes keep the full user ceiling at nominal and fair. Serious heat pauses local preview. Sustained camera pressure beyond system temperature alone or slow encoding below 90% of requested FPS while serious caps the target at 75% after 10 seconds and 50% after 45 seconds. Every 30 stable seconds restores 25 percentage points. Cooling to fair or nominal restores the full ceiling. Critical heat stops streaming and capture. Retry after cooling. The encoder targets an average bitrate. It cannot guarantee constant output. |
| HUD | RTP is the video RTP rate. TX measures capture to local send completion, excluding receiver buffering and display. LOSS is unavailable until an RTCP report arrives. DROP estimates upstream losses using the larger of camera and encoded timestamp gap counts, then adds queue drops. |
| Warnings | The app indicates thermal limits, camera pressure, sustained low FPS, memory warnings, low power mode and battery at or below 20%. Low FPS alone does not prove CPU throttling. |
| Encoder recovery | Four silent checks trigger one restart if thermal conditions permit. At the fifteenth check a newly lifted restriction allows the first retry. If the restriction persists, or fifteen checks pass without output after a retry, streaming stops. Camera interruptions suspend the check. |
| Controls | Use the button above the red start/stop button to collapse and restore controls. Tapping the image leaves the controls unchanged. |


## Build Configuration

| | Android | iOS |
|---|---------|-----|
| Language | Kotlin 2.0.21 | Swift 5 |
| Build system | Gradle 8.13 (Groovy DSL) | Xcode project |
| AGP | 8.13.2 | — |
| Min SDK / Target | API 24 / 35 | iOS 15 |
| Compile SDK | 36 | — |
| JVM target | 17 | — |
| ABI filters | armeabi-v7a, arm64-v8a | arm64 |
| ProGuard | Enabled (release) | N/A |
| Page alignment | 16 KB (Android 15+) | N/A |

## Testing

### Android (JUnit 4)

```bash
cd android
./gradlew.bat :app:testDebugUnitTest
```

Test files:
- `RTPSenderTest.kt` — NAL unit parsing, FU-A fragmentation, RTP packetization
- `H264EncoderTest.kt` — Hardware GOP fallback and dynamic keyframe requests
- `SettingsManagerTest.kt` — SharedPreferences migration logic
- `H264FrameProviderTest.kt` — Frame pool allocation and SPS/PPS handling
- `AudioFrameProviderTest.kt` — Audio buffer pool
- `SyncClockTest.kt` — NTP parsing, clock fit, capture time extension, Sender Reports, HTTP control parsing
- `StreamPolicyTest.kt` — Auto profile, adaptive bitrate, thermal policy, idle pause and encoder recovery
- `SimpleRTSPServerTest.kt` — Session replacement, repeated SETUP, interleaved RTP and RTCP over loopback
- `StreamRegressionTest.kt` — Reconnects, failed writes, capture timestamps, codec changes and queue limits

### iOS

On macOS, run `ios/Tests/run.sh` from the repository root. It exercises RTSP request framing, RTP fragmentation, send failures, the encoder watchdog, slow readers, keyframe recovery, repeated H.264 and HEVC teardown, and AAC conversion from 8, 16, 44.1 and 48 kHz. Physical camera capabilities, thermal limits and network handover require device testing.

## CI/CD

GitHub Actions (`.github/workflows/build.yml`):
- Triggers on push to `main`/`master`, pull requests, and manual dispatch
- **Android**: Runs unit tests, then builds a signed release APK on `ubuntu-latest` (debug APK for pull requests or when signing secrets are missing)
- **iOS tests**: Runs `ios/Tests/run.sh`. Reported separately, it does not block a release
- **iOS**: Builds an unsigned IPA on `macos-15` with its default Xcode
- Every run uploads the APK/IPA as workflow artifacts
- **Release**: Pushing a version tag creates a GitHub release, and the apps get that version: `git tag v1.2.0 && git push origin v1.2.0`

## Platform Differences

| Aspect | Android | iOS |
|--------|---------|-----|
| Camera API | CameraX + Camera2 interop | AVCaptureSession |
| Encoder | MediaCodec (Surface input) | VideoToolbox (CVPixelBuffer input) |
| Encoder input | Zero-copy Surface | CVPixelBuffer from AVCaptureVideoDataOutput |
| UDP socket | `java.net.DatagramSocket` | `Network.framework NWConnection` |
| TCP pacing | Batch buffer per frame | One write per frame |
| Backpressure | Implicit (synchronous write) | Explicit (semaphore-based frame throttling) |
| Background streaming | Foreground service + WakeLock | Audio background mode |
| Color filters | Hardware `CONTROL_EFFECT_MODE` | N/A |
| Stabilization | OIS + EIS with one switch | Combined `.standard` mode or off |
| UI framework | XML layouts + programmatic | SwiftUI |

## License

This project is for learning and research purposes.
