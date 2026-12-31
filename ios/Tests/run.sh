#!/bin/bash
# Run on a Mac with Xcode. No camera, phone or signing identity needed.
set -euo pipefail
cd "$(dirname "$0")"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
xcrun swiftc ../RTSPCamera/{FrameProvider,ConsoleClient,Director,MovieRecorder,H264Encoder,AudioEncoder,ThermalPolicy,StreamProfile,SyncClock,CameraControl,SyncService,RTPSender,SimpleRTSPServer,Exposure,LensSettings,HorizonLevel,PreviewStream,Utils,Localization,CapturePresets}.swift main.swift -o "$work/check"
"$work/check"
