#!/usr/bin/env bash
# End-to-end smoke test on an Android emulator (run by CI inside android-emulator-runner).
# Installs the debug APK, starts streaming via the debug-only autostart extra, then pulls
# the RTSP stream over TCP with ffmpeg twice (the second pull checks that a new client is
# accepted after the first one disconnects). Fails if too few video frames arrive.
set -uo pipefail

APK="${1:-android/app/build/outputs/apk/debug/app-debug.apk}"
PKG=com.gld.rtsp_camera
PORT=9527
URL="rtsp://127.0.0.1:${PORT}/live"
OUT=smoke-out
MIN_FRAMES=30
mkdir -p "$OUT"

fail() {
  echo "::error::$1"
  adb exec-out screencap -p > "$OUT/screen.png" 2>/dev/null || true
  adb logcat -d > "$OUT/logcat.txt" 2>/dev/null || true
  exit 1
}

adb wait-for-device
adb install -r -g "$APK" || fail "APK install failed"
adb shell appops set "$PKG" RUN_IN_BACKGROUND allow || true
adb logcat -c || true
adb forward "tcp:${PORT}" "tcp:${PORT}" || fail "adb forward failed"

adb shell am start -W -n "$PKG/.MainActivity" --ez com.gld.rtsp_camera.AUTOSTART true \
  || fail "Activity did not start"

# Wait for the RTSP server to answer OPTIONS (up to ~60 s)
ready=0
for i in $(seq 1 30); do
  if printf 'OPTIONS %s RTSP/1.0\r\nCSeq: 1\r\n\r\n' "$URL" | timeout 3 nc 127.0.0.1 "$PORT" 2>/dev/null | grep -q "RTSP/1.0 200"; then
    ready=1; break
  fi
  sleep 2
done
[ "$ready" = 1 ] || fail "RTSP server never answered OPTIONS on port $PORT"
echo "RTSP server is up"
sleep 2
adb exec-out screencap -p > "$OUT/screen-streaming.png" 2>/dev/null || true

# Use the emulator's own LAN address. An adb port forward would originate
# from loopback, which the LAN-only control listener intentionally rejects.
ip=$(adb shell ip -4 addr show | awk '/inet (10\.|192\.168\.|172\.(1[6-9]|2[0-9]|3[01])\.)/ {split($2,a,"/"); print a[1]; exit}')
[ -n "$ip" ] || fail "No emulator LAN address"
control() {
  local method=$1 route=$2 body=${3:-} response
  response=$(timeout 6 adb shell -T "printf '%b' '$method /v1/$route HTTP/1.1\r\nHost: $ip\r\nContent-Length: ${#body}\r\n\r\n$body' | toybox nc $ip 9124") || return 1
  if [[ $# == 4 ]]; then
    [[ "$response" == "HTTP/1.1 $4 "* ]] || return 1
  else
    [[ "$response" == HTTP/1.1\ 20[02]* ]] || return 1
  fi
  printf '%s' "${response#*$'\r\n\r\n'}"
}
control GET recording | jq -e '.controlAccess == "lan" and .consolePaired and .totalBytes > 0 and .freeBytes >= 0' >/dev/null \
  || fail "LAN recording status or RTSP storage unavailable"
control GET stream | jq -e '.main.available and (.main.playing|not) and (.preview.playing|not) and .rtspPort == 9527' >/dev/null \
  || fail "Dual stream diagnostics unavailable"
control GET director | jq -e 'has("heat") and has("battery")' >/dev/null || fail "LAN device status unavailable"
control GET probe | jq -e 'has("tick")' >/dev/null || fail "LAN time probe unavailable"
control GET preview | jq -e 'has("stamp") and has("jpeg")' >/dev/null || fail "LAN viewfinder unavailable"
# Idempotent while already listening. Do not change the format or start a second stream.
control PUT stream '{"streaming":true}' >/dev/null || fail "LAN stream control unavailable"
control PUT stream '{"mode":"sports"}' 409 >/dev/null || fail "Mode write not blocked during RTSP"
echo "LAN camera controls passed without a pairing handshake"

pull() {
  local n=$1
  timeout 90 ffmpeg -hide_banner -loglevel warning -rtsp_transport tcp -i "$URL" \
    -t 10 -map 0:v:0 -c copy -y "$OUT/pull$n.mkv" || fail "ffmpeg pull #$n failed"
  local frames
  frames=$(ffprobe -v error -select_streams v:0 -count_packets \
    -show_entries stream=codec_name,width,height,nb_read_packets -of csv=p=0 "$OUT/pull$n.mkv")
  echo "Pull #$n: codec,width,height,frames = $frames"
  local count=${frames##*,}
  [ "${count:-0}" -ge "$MIN_FRAMES" ] || fail "Pull #$n received only ${count:-0} video frames"
}

# Screenshot the app while a viewer is connected, halfway through the first pull
( sleep 5; adb exec-out screencap -p > "$OUT/screen-viewer.png" 2>/dev/null ) &
pull 1
wait
# One decoded frame of what the viewer actually received
ffmpeg -hide_banner -loglevel error -i "$OUT/pull1.mkv" -frames:v 1 -y "$OUT/stream-frame.png" || true
sleep 3
pull 2

# A live session must retain its original geometry, even when it has no viewers.
control GET stream | jq -e '.orientation == "landscape" and .outputWidth > .outputHeight' >/dev/null \
  || fail "Unexpected default orientation"
if control PUT camera '{"orientation":"portrait"}' >/dev/null; then
  fail "Direction changed without stopping the stream"
fi
control PUT stream '{"streaming":false}' >/dev/null || fail "Could not stop landscape session"
wait_for_state() {
  for _ in $(seq 1 30); do
    if control GET "$1" | jq -e "$2" >/dev/null; then return 0; fi
    sleep 1
  done
  fail "Timed out waiting for $1: $2"
}
wait_for_state camera '.ready and (.streaming | not)'
control PUT camera '{"orientation":"portrait"}' >/dev/null || fail "Cannot select portrait"
wait_for_state camera '.ready and .effectiveOrientation == "portrait"'
control PUT stream '{"streaming":true}' >/dev/null || fail "Could not start portrait session"
wait_for_state stream '.streaming and .outputWidth < .outputHeight'
pull 3
expected=$(control GET stream | jq -r '[.outputWidth,.outputHeight] | join("x")')
actual=$(ffprobe -v error -select_streams v:0 -show_entries stream=width,height -of csv=p=0:s=x "$OUT/pull3.mkv")
[ "$actual" = "$expected" ] || fail "Portrait RTSP is $actual, API reported $expected"
ffmpeg -hide_banner -loglevel error -i "$OUT/pull3.mkv" -frames:v 1 -y "$OUT/portrait-frame.png" \
  || fail "Cannot decode portrait stream"
adb exec-out screencap -p > "$OUT/screen-portrait.png" 2>/dev/null || true

# Verify the on-device recording directly through adb.
control PUT stream '{"streaming":false}' >/dev/null || fail "Could not stop portrait session"
wait_for_state camera '.ready and (.streaming | not)'
control PUT stream '{"previewEnabled":true}' >/dev/null || fail "Cannot enable preview"
wait_for_state preflight '.ready and (.errors | length == 0)'
if control PUT recording '{"recording":true,"matchName":"../bad"}' >/dev/null; then fail "Invalid match accepted"; fi
control PUT recording '{"recording":true,"matchName":"Cup-final"}' >/dev/null || fail "MP4 was refused"
wait_for_state recording '.recording and (.takeID | length > 0) and .matchName == "Cup-final" and .cameraName == .cameraID'
take=$(control GET recording | jq -er .takeID) || fail "Missing take ID"
wait_for_state stream '.recording and (.streaming | not) and .previewEnabled and (.main.enabled | not) and .main.reason == "recording"'
if control PUT recording '{"recording":false,"takeID":"wrong"}' >/dev/null; then fail "Wrong take stopped recording"; fi
control PUT stream '{"mode":"manual"}' 409 >/dev/null || fail "Mode write not blocked during recording"
sleep 4
control PUT recording "{\"recording\":false,\"takeID\":\"$take\"}" >/dev/null || fail "Cannot stop matching take"
wait_for_state recording '(.recording or .stopping | not) and .savedBytes > 0 and .durationMs > 0 and .error == ""'
saved=$(control GET recording) || fail "Missing recording status"
jq -e --arg take "$take" '.takeID == $take and .matchName == "Cup-final" and .file == (.cameraName + ".mp4")' <<<"$saved" >/dev/null || fail "Wrong recording names"
adb pull "/sdcard/Movies/RTSPCamera/Cup-final/$(jq -r .file <<<"$saved")" "$OUT/recording.mp4" || fail "Match file not saved"
ffmpeg -hide_banner -loglevel error -xerror -i "$OUT/recording.mp4" -map 0:v -f null - || fail "Cannot decode local MP4"
echo "Local MP4, match naming and take guard passed"
for route in files files/00000000-0000-0000-0000-000000000000; do
  response=$(timeout 6 adb shell -T "printf '%b' 'GET /v1/$route HTTP/1.1\r\nHost: $ip\r\nRange: bytes=0-1023\r\n\r\n' | toybox nc $ip 9124")
  [[ "$response" == HTTP/1.1\ 404* ]] || fail "Expected 404 for retired route $route"
done

# Check recommendations after the media tests so a codec change cannot affect them.
wait_for_state camera '.ready'
wait_for_state stream '.ready and .modeWritable and (.recording or .stopping or .streaming | not)'
control PUT stream '{"mode":"sports","fps":30}' 400 >/dev/null || fail "Mixed mode update accepted"
for mode in endurance balanced sports; do
  control PUT stream "{\"mode\":\"$mode\"}" >/dev/null || fail "Cannot select $mode"
  wait_for_state stream ".ready and .mode == \"$mode\" and .adaptiveBitrate"
done
control PUT stream '{"mode":"sports"}' 200 >/dev/null || fail "Mode selection not idempotent"
params='[.resolution,.fps,.codec,.bitrate,.recordingBitrate,.gop,.adaptiveBitrate,.output]'
before=$(control GET stream | jq -ce "select(.gop == 5) | $params") || fail "Unexpected sports settings"
image=$(control GET director | jq -ce '[.shutterDenominator,.stabilization]') || fail "No image settings"
control PUT stream '{"mode":"manual"}' 202 >/dev/null || fail "Cannot select manual"
wait_for_state stream ".ready and .mode == \"manual\" and $params == $before"
wait_for_state director "[.shutterDenominator,.stabilization] == $image"
echo "Stream mode control passed"

adb logcat -d > "$OUT/logcat.txt" || true
echo "Smoke test passed"
