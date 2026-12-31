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
  [[ "$response" == HTTP/1.1\ 20[02]* ]] || return 1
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

# Exercise the production file catalog and range path, not a test-only file server.
control PUT stream '{"streaming":false}' >/dev/null || fail "Could not stop portrait session"
wait_for_state camera '.ready and (.streaming | not)'
control PUT stream '{"previewEnabled":true}' >/dev/null || fail "Cannot enable preview"
wait_for_state preflight '.ready and (.errors | length == 0)'
control PUT recording '{"recording":true}' >/dev/null || fail "MP4 was refused"
wait_for_state recording '.recording and (.takeID | length > 0)'
take=$(control GET recording | jq -er .takeID) || fail "Missing take ID"
wait_for_state stream '.recording and (.streaming | not) and .previewEnabled and (.main.enabled | not) and .main.reason == "recording"'
if control PUT recording '{"recording":false,"takeID":"wrong"}' >/dev/null; then fail "Wrong take stopped recording"; fi
sleep 4
control PUT recording "{\"recording\":false,\"takeID\":\"$take\"}" >/dev/null || fail "Cannot stop matching take"
wait_for_state recording '(.recording or .stopping | not) and .savedBytes > 0 and .durationMs > 0 and .error == ""'
wait_for_state files '.files | any((.sha256 | length) == 64)'
entry=$(control GET files | jq -cer --arg take "$take" '.files[] | select(.takeID == $take and .part == 1)') || fail "Take missing from catalog"
id=$(jq -r .id <<<"$entry")
[[ "$id" =~ ^[a-f0-9A-F-]{36}$ ]] || fail "Invalid file ID"
for bytes in 0-4095 4096-; do
  timeout 40 adb shell -T "printf '%b' 'GET /v1/files/$id HTTP/1.1\r\nHost: $ip\r\nRange: bytes=$bytes\r\n\r\n' | toybox nc $ip 9124" > "$OUT/$bytes.bin" || fail "Download failed"
done
python3 - "$entry" "$OUT" <<'PY' || fail "Resume, size or digest mismatch"
import hashlib, json, pathlib, sys
entry, root = json.loads(sys.argv[1]), pathlib.Path(sys.argv[2])
file = bytearray()
for name in ("0-4095", "4096-"):
    head, data = (root / (name + ".bin")).read_bytes().split(b"\r\n\r\n", 1)
    assert head.startswith(b"HTTP/1.1 206 "), head
    assert f"Content-Range: bytes {len(file)}-{len(file)+len(data)-1}/{entry['bytes']}".encode() in head
    file.extend(data)
assert len(file) == entry["bytes"] and hashlib.sha256(file).hexdigest() == entry["sha256"]
(root / "recording.mp4").write_bytes(file)
PY
ffmpeg -hide_banner -loglevel error -xerror -i "$OUT/recording.mp4" -map 0:v -f null - || fail "Cannot decode downloaded MP4"
echo "MP4, take guard, resume and SHA-256 passed"

adb logcat -d > "$OUT/logcat.txt" || true
echo "Smoke test passed"
