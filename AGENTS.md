# AGENTS.md

## Project Overview

Native Android and iOS RTSP camera streaming apps. Converts phones into RTSP servers supporting up to 4K/60FPS with hardware-accelerated H.264 encoding.

- **Android**: Kotlin, package `com.gld.rtsp_camera`
- **iOS**: Swift, project `RTSPCamera`

## Build Commands

### Android
Run from `android/` directory:

```bash
gradlew.bat assembleDebug              # Build debug APK
gradlew.bat :app:assembleDebug         # Same, explicit module
gradlew.bat :app:compileDebugKotlin    # Compile Kotlin only
gradlew.bat :app:testDebugUnitTest     # Run all unit tests
gradlew.bat :app:testDebugUnitTest --tests "com.gld.rtsp_camera.RTPSenderTest"  # Single test class
```

### iOS
Build from repository root:

```bash
xcodebuild -project ios/RTSPCamera.xcodeproj -scheme RTSPCamera -sdk iphonesimulator -configuration Debug build
```

## Architecture

Data pipeline: `Camera2 → Surface → MediaCodec (H264Encoder) → H264FrameProvider → RTPSender → UDP/TCP → RTSP Client`

### Layer Responsibilities

- **Activity/UI**: `MainActivity` (lifecycle, permissions), `UiController` (popups, ruler wheel, status), `MainEventHandlers` (callback wiring), `RulerWheelView` (custom scroll wheel)
- **Camera**: `CameraManager` (CameraX binding of preview + encoder Surface, Camera2 interop, binding-error reporting), `CameraCapabilities` (hardware feature data class)
- **Encoding**: `H264Encoder` / `H265Encoder` (MediaCodec, Surface input, dynamic bitrate), `EncoderTuning` (level, low-latency keys, encoder selection), `AudioEncoder` (AAC-LC at 44.1kHz), `H264FrameProvider` / `AudioFrameProvider` (zero-allocation frame pools with blocking queues)
- **Streaming**: `StreamManager` (pipeline orchestration, WakeLock, session lifecycle), `SimpleRTSPServer` (RTSP protocol, SDP generation, single-client), `RTPSender` / `AudioRTPSender` / `RTCPSender` (RTP packetization, FU-A fragmentation, RTCP SR)
- **Config**: `SettingsManager` (SharedPreferences singleton, value migration), `Utils` (IP detection, locale wrapping)

### Key Design Patterns

- **Frame pool**: Pre-allocated buffer pools (10 × 2MB video, 50 × 4KB audio) avoid GC pressure during streaming
- **Low-latency queue**: H264FrameProvider uses capacity-5 queue (~167ms at 30fps); overflow triggers keyframe request
- **Adaptive bitrate**: RTCP Receiver Reports drive ABR (step down on >5% loss, step back up after ~15 s clean); the user bitrate is the ceiling
- **Thermal protection**: the phone's thermal status (Android 10+ `PowerManager`, iOS `ProcessInfo.thermalState`) lowers the ABR ceiling to 75/50/30% of the user bitrate while hot
- **Encoder tuning** (`EncoderTuning`): codec level computed from resolution/fps/bitrate, CBR with VBR fallback, realtime priority, no B-frames, SPS/PPS on every keyframe; configure() retries without these keys for encoders that reject them
- **Growable frame buffers**: `NativeFrame.ensureCapacity` grows a pool buffer (up to 16 MB) instead of dropping large 4K keyframes
- **Dynamic parameters**: Bitrate, FPS, GOP adjustable during active stream without restart
- **Single client**: RTSP server rejects additional clients with "453 Not Enough Bandwidth", unless the current session has not reached PLAY yet or has been idle (no RTSP request, RTCP report or TCP delivery) for 60 s, in which case the new client replaces it

## Build Configuration

- Build files use Groovy DSL (`.gradle`), not Kotlin DSL (`.gradle.kts`)
- Gradle 8.13, AGP 8.13.2, Kotlin 2.0.21
- Compile SDK 36, Min SDK 24, Target SDK 35, JVM target 17
- ABI filters: `armeabi-v7a`, `arm64-v8a`
- ProGuard enabled for release (`minifyEnabled`, `shrinkResources`)
- `unitTests.returnDefaultValues = true` for JVM tests
- CameraX extensions intentionally excluded (contains unaligned `libimage_processing_util_jni.so`)
- 16KB page alignment enabled via `jniLibs.useLegacyPackaging = true` (Android 15+ compatibility)

## Testing

- **Android**: JUnit 4 in `android/app/src/test/kotlin/com/gld/rtsp_camera/`
  - `RTPSenderTest.kt` - NAL/FU-A packetization
  - `H264EncoderTest.kt` - Color conversion
  - `SettingsManagerTest.kt` - Migration logic
  - `H264FrameProviderTest.kt` - Pool/SPS handling
  - `AudioFrameProviderTest.kt` - Audio pool
- **iOS**: No unit tests configured yet

## CI/CD

GitHub Actions workflow (`.github/workflows/build.yml`):
- **Android**: Runs unit tests, then builds a signed release APK on pushes (debug APK for pull requests or when signing secrets are missing)
- **iOS**: Builds an unsigned IPA on macos-15 (default Xcode) by target
- **Versioning**: the release tag sets the app version (`v1.2.3` → `1.2.3`; other builds get `<last tag>-dev.<run>`), see `.github/scripts/app-version.sh`; the run number is the build number (Android `versionCode`, iOS `CFBundleVersion`)
- **Release**: Pushing a `v*` tag creates a GitHub release with whichever of the APK/IPA built successfully

## i18n

English and Chinese. Language switching uses `Utils.wrapContext()` for runtime locale override.
