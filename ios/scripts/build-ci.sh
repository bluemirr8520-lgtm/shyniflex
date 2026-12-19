#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
output="$PWD/build"
mkdir -p "$output"
derived="$output/DerivedData"
project=(-project Shyniflex.xcodeproj -scheme Shyniflex -derivedDataPath "$derived")
xcodebuild -version
plutil -lint Info.plist Shyniflex/PrivacyInfo.xcprivacy
stage="${1:-all}"
case "$stage" in
    all|simulator|device) ;;
    *) echo "Usage: build-ci.sh [all|simulator|device]" >&2; exit 2 ;;
esac
if [[ "$stage" != device ]]; then
# Prefer the installed SDK over a newer runtime meant for another Xcode.
sdk="$(xcrun --sdk iphonesimulator --show-sdk-version)"
simulator() {
    xcrun simctl list devices available -j | python3 -c '
import sys, json
devices = json.load(sys.stdin)["devices"]
keys = sorted((k for k in devices if ".iOS-" in k), key=lambda k: tuple(map(int,k.split(".iOS-")[1].split("-"))), reverse=True)
preferred="com.apple.CoreSimulator.SimRuntime.iOS-"+sys.argv[2].replace(".","-")
keys.sort(key=lambda key: key != preferred)
matches = [d for key in keys for d in devices[key] if d.get("isAvailable") and d["name"].startswith(sys.argv[1])]
if not matches: raise SystemExit("No simulator: " + sys.argv[1])
print(matches[0]["udid"])' "$1" "$sdk"
}

phone="$(simulator iPhone)"
tablet="$(simulator iPad)"
echo "Simulator SDK $sdk"
xcodebuild "${project[@]}" -configuration Debug -destination "platform=iOS Simulator,id=$phone" \
    -parallel-testing-enabled NO -resultBundlePath "$output/Tests.xcresult" -quiet test
xcrun xcresulttool get test-results summary --path "$output/Tests.xcresult" > "$output/tests.json"
python3 -c 'import json; d=json.load(open("build/tests.json"));print(d);assert d["passedTests"]>0 and not d["failedTests"]'

smoke() {
    local device="$1" target="$2"
    xcrun simctl bootstatus "$device" -b
    xcrun simctl install "$device" "$derived/Build/Products/Debug-iphonesimulator/Shyniflex.app"
    xcrun simctl launch --terminate-running-process "$device" io.mirr.shyniflex.ios
    sleep 5
    xcrun simctl io "$device" screenshot "$output/$target.png"
    xcrun simctl terminate "$device" io.mirr.shyniflex.ios
    xcrun simctl shutdown "$device"
}
smoke "$phone" iPhone
smoke "$tablet" iPad
fi

if [[ "$stage" != simulator ]]; then
# Produce a device build; no development team, certificate, profile or signing secret is used.
xcodebuild "${project[@]}" -configuration Release -sdk iphoneos -destination 'generic/platform=iOS' \
    CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO -quiet build
app="$derived/Build/Products/Release-iphoneos/Shyniflex.app"
test "$(plutil -extract CFBundleIdentifier raw -o - "$app/Info.plist")" = io.mirr.shyniflex.ios
test "$(plutil -extract DTPlatformName raw -o - "$app/Info.plist")" = iphoneos
test "$(xcrun lipo -archs "$app/Shyniflex")" = arm64
test ! -e "$app/embedded.mobileprovision"
test ! -e "$app/playback-sample.mp4"
mkdir -p "$output/Payload"
ditto "$app" "$output/Payload/Shyniflex.app"
version="$(plutil -extract CFBundleShortVersionString raw -o - "$app/Info.plist")"
cd "$output"
zip -qry "Shyniflex-$version-unsigned.ipa" Payload
unzip -tq "Shyniflex-$version-unsigned.ipa"
git -C ../.. archive --format=zip -o "$output/Shyniflex-$version-source.zip" HEAD -- ios LICENSE THIRD_PARTY_NOTICES.md .github/workflows/ios-shyniflex.yml
git rev-parse HEAD > commit.txt
shasum -a 256 *.ipa *.zip > SHA256SUMS.txt
cat SHA256SUMS.txt
fi
