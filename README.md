# RTSP Camera

A cross-platform native RTSP camera streaming app that turns your phone into a high-performance RTSP server. Supports up to **4K/60FPS** with hardware-accelerated **H.264/H.265** encoding and real-time camera controls.

- **Android** — Kotlin, `com.gld.rtsp_camera`
- **iOS** — Swift, `RTSPCamera`

[HTTP API · 推流、相机控制与多机校时](API.md) · [RTP timestamps and synchronization](ios/SYNC.md#收流端约定)

## Highlights

- **Fully native** — Kotlin on Android and Swift on iOS, with reusable buffers for encoded media.
- **Hardware video pipeline** — Android feeds MediaCodec directly or through an SDR GPU relay for shared preview and device compatibility. iOS uses `AVCaptureSession → CVPixelBuffer → VideoToolbox`. Pixel data stays in dedicated hardware buffers.
- **H.264 & H.265** — Both codecs supported on both platforms with hardware acceleration.
- **TCP & UDP** — Automatic mode selection via RTSP `Transport` negotiation. On iOS each frame is submitted as a single write containing individually framed RTP packets.
- **Adaptive Bitrate** — RTCP receiver reports and TCP send queues drive [network adaptation](ios/SYNC.md#弱网恢复). Thermal limits apply independently.
- **Real-time performance HUD** — FPS, ABR, CPU, memory, network throughput, battery, frame counters, and packet loss all visible during streaming.

## Core Features

### Production workflow

- [Preflight and stream diagnostics](API.md#开拍预检和双流诊断) report the main and preview mounts separately. Both support RTSP PAUSE and resume. Enable the optional video-only RTSP preview before starting an MP4 to monitor it remotely on supported devices.
- Choose **Setup** for recommended modes and reusable presets. **Shooting tools** includes the horizon, grid, torch and touch locks. **Status & monitoring** includes preflight checks, stream status, audio levels and write speed.

### Camera Controls

| Feature | Android | iOS |
|---------|---------|-----|
| Resolution | 4K / 1080p / 720p | 4K / 1080p / 720p |
| Capture orientation | Landscape (default), Auto, Portrait | Landscape (default), Auto, Portrait |
| Frame rate | Normal camera and encoder rates for the selected size | Up to device max |
| Manual zoom | Lens-dependent range | Lens-dependent range |
| Exposure bias | −3 to +3 EV | −3 to +3 EV |
| Manual focus | Focus distance slider + AF toggle | Lens position slider + AF toggle |
| Torch / Flash | Toggle during streaming | Toggle during streaming |
| Camera flip | Front/rear switch | Physical lens selection or automatic rear switching |
| White balance | AUTO, Incandescent, Fluorescent, Daylight, Cloudy | Auto and supported color temperature presets |
| Color filters | MONO, NEGATIVE, SOLARIZE, SEPIA, POSTERIZE | N/A |
| Edge enhancement | Hardware sharpness control | N/A |
| Distortion correction | Camera2 hardware mode | N/A |
| Stabilization | One switch, prefers OIS over EIS | Standard stabilization or off |

### Streaming Configuration

- **GOP control** — Adjustable keyframe interval (1–120 frames)
- **Dynamic bitrate** — 1–60 Mbps, adjustable mid-stream without restart
- **Recommended profiles** — Endurance, Balanced and Sports select codec, bitrate, GOP and queue for the chosen size and frame rate
- **Multi-camera console** — Connect up to eight Android or iOS cameras on a trusted LAN or hotspot. Discover a camera or enter its IPv4 address. View two previews per page or turn off previews and keep controls active. Monitor battery and thermal status, adjust camera settings, control individual RTSP streams and schedule a shared MP4 recording start. Set a camera name on each phone and enter a match name in the console to save recordings as `Match name/Camera name.mp4`. See [setup and controls](API.md#多机控制台).
- **LAN access** — When the camera starts its [HTTP control service](API.md#局域网直连) on TCP port 9124, it displays a notice and accepts requests immediately. Any reachable device with a private or link-local IPv4 address can view thumbnails, read recording status and storage space, change settings, and start or stop streaming and recording. HTTP is unencrypted and requires no authentication. Use a trusted, isolated network and keep this port off the public internet.
- **Offline MP4 recording** — Select Output in the camera menu to record H.264 or HEVC to the phone or an authorized folder on a connected drive. RTSP and MP4 remember independent video targets. Select the MP4 bitrate before recording, up to 200 Mbps on supported configurations. Choose a single file or split at keyframes by time or size (default 2 GB). [HTTP recording controls](API.md#本地与外接存储录制) include split settings. In both RTSP and MP4 modes, the foreground camera reports available and total space when the recording volume supports it.
- **Camera discovery** — [GET /v1/capabilities](API.md#一次查询所有镜头能力) lists all lenses, bilingual names, exposure controls and frame rates by resolution, codec and HDR mode without switching inputs.
- **Remote streaming** — [GET and PUT /v1/stream](API.md#推流启停和参数) list supported formats, start or stop the RTSP server, and adjust FPS, bitrate, GOP and adaptive bitrate. Stop streaming before changing resolution. Keep the app in the foreground on a trusted LAN.
- **Remote camera controls** — Query lens IDs and capabilities, switch lenses and adjust zoom, focus or white balance via [GET and PUT /v1/camera](ios/SYNC.md#远程相机控制).
- **Clock interface for multi-camera setups** — A PC sets the time or NTP server of each phone over HTTP; frames then carry their capture time
- **Codec selection** — H.264 or H.265, configurable before starting
- **Audio** — AAC-LC 44.1 kHz (optional, disable before starting)
- **Network** — Configurable RTSP port and path
- **Language** — English / Chinese / Auto (runtime switching, no restart)

### RTSP Server

- Full RTSP 1.0 state machine: `OPTIONS → DESCRIBE → SETUP → PLAY → TEARDOWN`
- SDP generation with extracted SPS/PPS/VPS parameter sets
- Each stream accepts one active player. A second player requesting the same stream gets 453. Complete track setup before PLAY. Both platforms return 455 for SETUP during playback.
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
- **Waiting for players** — Both apps briefly encode the main stream to prepare SDP. The preview encoder starts only on preview PLAY. Preview-only playback skips full-size encoding after warmup. The microphone runs only for a main player that set up audio or for local recording with audio enabled. Local preview and console thumbnails work independently.
- **Android idle mode** — The app holds CPU and low-latency Wi-Fi locks while either stream is playing. Once the encoder supplies configuration or a frame, two consecutive idle checks detach CameraX from the encoder. The GPU relay can stop drawing to the main encoder sooner. The codec stays configured and its output thread sleeps after draining. PLAY resumes capture and requests a keyframe. A console preview request can wake the standby analyzer without rebuilding the camera session.
- **iOS idle mode** — SDP warmup ends when the codec supplies its parameter sets or after three seconds. The app then disables video sample delivery until a player, recording, console viewfinder or lens change needs frames. The capture session and independent local preview stay ready.
- **Lost connections** — Each RTSP control connection uses TCP keepalive, including when RTP uses UDP. A transport failure releases that player's resources. A quiet player can stay connected without sending RTCP reports. Android 10+ and iOS target roughly one minute for a nonresponsive peer. Older Android versions use system keepalive defaults.
- **iOS packetization** — The encoder checks NAL lengths before counting output. A damaged access unit triggers a keyframe request and dependent frames are skipped until recovery. The sender reuses the validated NAL slices and appends any sender report before handing the TCP buffer to the writer.
- **Low-latency queue** — The default video queue holds five frames at 30 FPS. Overflow requests a keyframe. During short socket stalls, Android Sports mode permits up to half a second of queued TCP video within the 8 MiB budget. Synchronized TCP sessions can buffer up to two seconds of frames within the byte budget, recalculated on FPS changes.
- **Adaptive bitrate** — The sender lowers the bitrate on RTCP loss reports or TCP congestion and probes for recovery when delivery stabilizes.
- **Dynamic parameters** — Bitrate, FPS and GOP can change during playback. On Android, changing FPS or increasing the GOP beyond the hardware configuration restarts the encoder while keeping the RTSP connection open. This can briefly interrupt video.
- **Frame-level backpressure** — iOS limits frames in flight to four per sender. Android uses bounded queues with interruptible waits and synchronous socket writes.
- **iOS memory bounds** — Immutable encoded frames share storage. The video queue holds up to five frames at 24–30 FPS or ten at 60–120 FPS, always capped at 8 MiB, the audio queue up to 12 packets or 64 KiB. Each sender permits four frames in flight until network completion.

## Getting Started

The first launch screen shows the app version and GitHub repository. In camera mode, open **Settings → General** to find them again. **Help** includes the build number. During streaming or recording, tapping GitHub copies the URL so the camera stays in the foreground. In the multi-camera console, tap **ⓘ** at the top left to see the local version, build number, network addresses and repository URL.

For streaming from several phones (Android, iPhone or both), the PC client does the synchronizing. There is nothing to configure in the app: see the [HTTP clock interface and RTP timestamps](ios/SYNC.md).

### Android

Use JDK 17, Android SDK 36 and an Android 7.0+ (API 24) device. On macOS and Linux, run the Gradle wrapper with Bash. On Windows, use `gradlew.bat`.

```bash
cd android
bash gradlew assembleDebug          # Build debug APK
bash gradlew :app:assembleRelease   # Build release APK (ProGuard + shrink)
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

### Capture orientation

Before starting, choose **Settings → Capture orientation** on Android or **More → Capture orientation** on iOS. In the multi-camera console, open **Settings → Video** for one camera or **Adjust all → Video** for a group. Each camera saves its own setting.

- **Landscape** is the default. **Portrait** swaps the output width and height. For example, 1080p portrait produces 1080 × 1920 pixels.
- **Auto** follows the camera phone's orientation while idle. Brief movements and laying the phone flat leave the last stable orientation in effect. Check the preview before starting.
- Starting the RTSP server or recording an MP4 locks the direction until you stop. The lock stays in effect while the server waits for players. With Auto selected, the camera resumes following the phone after you stop.

The main stream, RTSP preview and MP4 encode the selected orientation into the pixels. The local viewfinder and console thumbnails preserve image proportions. Use the decoded frame dimensions in players and fit the image to the available space. The [HTTP API](API.md#拍摄方向) reports the actual output dimensions separately from the format ID.

Hardware limits vary by device, resolution, frame rate and codec. On Android, use SDR for portrait and for Auto when the phone is in reverse landscape. HLG requires the standard landscape orientation.

### iOS preview stream and horizon level

On iOS 17.4 or later, starting the server also makes `rtsp://<phone-ip>:9527/preview` available. Use **Network Settings** before starting to change either path or turn the preview stream off. While streaming, open the same panel to copy the two URLs and check whether the preview player is connected. Both paths use the same network interface and RTSP port.

The original stream keeps its configured encoder and audio settings. The preview is video only, preserves the aspect ratio with a long edge of up to 640 pixels, and targets 15 fps and 1 Mbps. It uses H.264 for SDR and HEVC Main 10 for HLG. The second hardware encoder starts on preview PLAY and is released on disconnect. Each path negotiates TCP or UDP separately. UDP video uses ports 50000–50001 for the original stream and 50004–50005 for the preview.

If iOS reports serious heat, the camera is under high pressure, memory is low, or capture is persistently slow, the app closes the preview first. The preview path returns 503 until conditions have been stable for 15 seconds. Reconnect the preview player after recovery. Critical heat stops both streams.

The **Horizon level** switch in **More → Shooting tools** controls the phone display only. The line turns green within 0.5° of level and hides when pointing nearly straight up or down. Auto orientation can still use motion readings while the local viewfinder is hidden. Neither stream includes the overlay.

### Android controls and diagnostics

| Control | Behavior |
|---|---|
| Setup / 配置 | Endurance, Balanced and Sports target 20/25/40 Mbps at 4K60 HEVC SDR with GOP 60/30/5 respectively. The profiles enable network adaptation, turn off stabilization and select the queue depth. Editing a managed value retains the settings in manual mode. |
| Capture | Each lens is checked against normal Camera2 output sizes, frame durations, AE ranges and the selected encoder. Constrained high-speed and vendor-only combinations are excluded. |
| Image | Sports holds 1/500 s at all frame rates with automatic ISO. Android uses exposure-time priority where available and meters brightness on manual sensors. Lenses without a compatible shutter fall back to a sports scene or automatic exposure. For fixed exposure without priority support, choose both shutter and ISO. Anti-flicker settings apply to automatic exposure. |
| Image → HDR / Low light | HLG requires compatible camera output and a hardware HEVC Main 10 encoder. Low-light boost requires camera support, automatic exposure and SDR at 30 FPS or below. The level guide is a phone overlay only. |
| Video & network → Adaptive bitrate | More than 5% loss reduces the target by 25%, down to 20% of the setting. 15 seconds of clean reports raise it by 10%. Reports are read over UDP and TCP. |
| Video & network → Send queue | Main RTSP video only. Recommended modes use five slots at 30 FPS and ten at 60 FPS. The sender drains immediately. Larger queues tolerate longer stalls but can accumulate more delay. |
| Network | Select the listening interface or all IPv4 addresses, port and paths. Open the address list during streaming to copy a full URL. |
| Optional preview stream | Android 10+ SDR. Enable before starting and use `/live` and `/preview` on the same RTSP port. A GPU relay shares one camera input. Preview PLAY starts a video-only H.264 hardware encoder with a long edge of up to 640 pixels, 15 FPS and 1 Mbps. Disconnect releases it. Heat, memory pressure and sustained slow capture suspend preview first. The local preview switch is independent. |
| Thermal protection (Android 10+) | At severe heat with the frame rate below 90%, the target drops to 75% after 10 seconds and 50% after 45 seconds. Every 30 stable seconds restores 25 points. Streaming stops at the emergency level, where Android closes the camera. |
| HUD | Settings → Status & monitoring → Performance shows battery temperature in °C from the latest Android battery broadcast alongside the system thermal state. The temperature may lag the battery sensor or show as unavailable. Thermal protection uses the system state and frame rate. Drop Q/TX counts queue discards and write failures separately. Gap estimates missing frames from encoder timestamps. P marks an active preview player. A heat cap is a percentage of the configured bitrate, independent of network adaptation. RTP is the video RTP rate. TX is capture to local socket write. Loss is shown once a receiver report arrives. |
| Warnings | Heat, low frame rate, low memory, battery saver, and battery at or below 20% while not charging. |
| Recovery | When the foreground camera is expected to produce video, a stall triggers one encoder restart per outage. The timeout is ten seconds before the first frame and four seconds thereafter. A second timeout stops the stream and reports the failure. Reconnecting a player cannot reset an ongoing stall. Startup has a separate 25-second deadline. |

### iOS controls and diagnostics

| Control | Behavior |
|---|---|
| Camera IP and Network | The top bar shows the camera IP and port above the transport and receiver. Tap it to open Network before starting or to copy the main URL during streaming. In Network, each interface has separate copy buttons for the original and preview URLs. Auto listens on all interfaces. Choose a specific IPv4 address to restrict the listener. |
| More | Choose Shooting tools for the horizon and torch, Status & monitoring for diagnostics, and General for the camera name and language. The microphone is on the top bar. |
| Lens | The default is the rear wide camera. Select Auto to let iOS switch physical cameras based on zoom, focus and light. While streaming, incompatible lenses are disabled. |
| Setup / 配置 | Choose Endurance, Balanced, Sports or Manual. The menu shows targets for the current resolution, FPS and HDR. The three auto modes enable H.265 and adaptive bitrate, disable stabilization and keep thermal protection. Manual keeps current settings. Editing RTSP bitrate, codec, GOP, rate mode, stabilization or shutter switches to Manual. The MP4 bitrate preserves the selected mode. Stop H.264 streaming before selecting an auto mode. |
| Endurance / 长效 | 4K60 uses 20 Mbps (24 Mbps HLG), GOP 60 and auto exposure. At lower frame rates the interval is one second. |
| Balanced / 均衡 | 4K60 uses 25 Mbps (30 Mbps HLG), GOP 30 and auto exposure. Previous versions with recommendations enabled use this mode after upgrade. |
| Sports / 高速运动 | 4K60 uses 40 Mbps (45 Mbps HLG) and GOP 5. The shutter stays at 1/500 s across frame rates. ISO follows the [metered exposure offset](https://developer.apple.com/documentation/avfoundation/avcapturedevice/exposuretargetoffset) within sensor limits. Add light if the picture is dark at maximum ISO. |
| RES, FPS, Video & network → GOP | Choose a resolution before connecting a player. FPS is filtered by exact lens format. FPS and GOP can change during playback. |
| Image → More → HDR | Before streaming, choose H.265 and a lens, resolution and FPS that expose 10-bit HLG. This session-only option uses HEVC Main 10, BT.2020 and HLG. Disable HDR before changing the codec or resolution. Use an HLG-aware player. This is not a Dolby Vision stream. |
| Image → Sports | Limit automatic exposure to 1/250, 1/500, 1/1000 or 1/2000 s. The [iOS autoexposure limit](https://developer.apple.com/documentation/avfoundation/avcapturedevice/activemaxexposureduration) lets the camera use shorter exposures and adjust ISO. Start at 1/500 s for running and add light before trying faster speeds. |
| Image → Fixed | Fast and Standard group the shutter presets. A selection compensates ISO once within sensor limits and then [locks exposure time and ISO](https://developer.apple.com/documentation/avfoundation/avcapturedevice/setexposuremodecustom(duration:iso:completionhandler:)). Check the measured duration and ISO in the header. Auto exposure clears the lock and the sports limit. |
| Image → Flicker | The 50 and 60 Hz buttons apply fixed 1/100 and 1/120 s shutters. Speeds that exceed the frame period are unavailable. High-speed motion may blur at these settings. For dimmed LEDs, start near the measured flicker frequency, adjust the denominator and tap Apply while watching for bands. This is manual tuning. See [lighting and shutter guidance](https://www.sony.com/electronics/support/e-mount-body-ilce-5000-series/articles/00122281). |
| Image → More → Low light | Requests continuous auto exposure at +0.5 EV and native low-light boost where supported. This can lengthen exposure. Change frame rate separately with FPS. |
| Power | Toggle the eye icon to stop local preview without affecting the stream. Preview-only mode disables video data delivery to the encoder. The app requests power-efficient VideoToolbox encoding and lossless packed HDR buffers when the camera supports them. GOP is a frame-count limit. Encoders can insert earlier keyframes. |
| Image → More → STAB / 防抖 | Uses standard video stabilization to reduce camera shake. For subject motion, choose a shorter exposure under Image → Sports. |
| Video & network → Adaptive bitrate | Adaptive (ABR) reduces the current target by 25% when a receiver reports more than 5% loss, with a floor of 20% of the user setting. After 15 seconds of clean reports it increases the network target by 10%. Target ignores network loss for bitrate control. |
| Thermal protection | Both iOS modes keep the full user ceiling at nominal and fair. Serious heat pauses local preview. Sustained camera pressure beyond system temperature alone or slow encoding below 90% of requested FPS while serious caps the target at 75% after 10 seconds and 50% after 45 seconds. Every 30 stable seconds restores 25 percentage points. Cooling to fair or nominal restores the full ceiling. Critical heat stops streaming and capture. Retry after cooling. The encoder targets an average bitrate. It cannot guarantee constant output. |
| Image → More → Rotate video 180° / 画面旋转 180° | Correct an inverted mount on iOS. The setting persists across launches and lenses. It applies to the local preview and both RTSP streams. On iOS 16 and later, live changes use VideoToolbox when supported. |
| Synchronized TCP on iOS | In Adaptive mode, Wi-Fi starts at up to 13 Mbps per camera. The app probes for available bandwidth and backs off when writes stall, even without RTCP feedback. See [clock and queue behavior](ios/SYNC.md). |
| HUD | More → Status & monitoring → Performance shows the iOS thermal level even before streaming and during cooldown. A heat cap is a percentage of the configured bitrate, independent of network adaptation. RTP is the video RTP rate. TX measures capture to local send completion, excluding receiver buffering and display. LOSS is unavailable until an RTCP report arrives. DROP estimates upstream losses using the larger of camera and encoded timestamp gap counts, then adds queue drops. |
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
- `DirectorTest.kt` — Multi-camera scheduling, clock estimates and viewfinder fallback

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
