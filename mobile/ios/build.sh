#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p build
xcrun swiftc -swift-version 5 -parse-as-library Sources.swift Account.swift ../tests/CoreTests.swift -o build/CoreTests
./build/CoreTests
xcodebuild -project MusicDock.xcodeproj -scheme MusicDock -configuration Release \
  -destination 'generic/platform=iOS Simulator' -derivedDataPath build/DerivedData \
  CODE_SIGNING_ALLOWED=NO build
app=build/DerivedData/Build/Products/Release-iphonesimulator/MusicDock.app
test -f "$app/MusicDock"
test -f "$app/liquid.frag"
test -f "$app/tide.lrc"
test -f "$app/tide.jpg"
test -f "$app/accounts.json"
test -f "$app/account-ui.js"
ditto -c -k --keepParent "$app" build/MusicDock-iOS-simulator.zip
du -sh "$app" build/MusicDock-iOS-simulator.zip
