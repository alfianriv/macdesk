#!/bin/sh
# Builds MacDesk Agent.app (menu bar app, no Dock icon) from the Swift package.
# Usage: ./make-app.sh [version]   -> build/MacDesk Agent.app
set -eu
cd "$(dirname "$0")"
VERSION="${1:-0.0.0}"
APP="build/MacDesk Agent.app"

swift build -c release --arch arm64 --arch x86_64
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS"
cp .build/apple/Products/Release/macdesk-agent "$APP/Contents/MacOS/macdesk-agent"
cat > "$APP/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleIdentifier</key><string>dev.alfianriv.macdesk.agent</string>
    <key>CFBundleName</key><string>MacDesk Agent</string>
    <key>CFBundleExecutable</key><string>macdesk-agent</string>
    <key>CFBundlePackageType</key><string>APPL</string>
    <key>CFBundleShortVersionString</key><string>${VERSION}</string>
    <key>CFBundleVersion</key><string>${VERSION}</string>
    <key>LSMinimumSystemVersion</key><string>13.0</string>
    <key>LSUIElement</key><true/>
</dict>
</plist>
PLIST
# Ad-hoc signature: enough for Screen Recording / Accessibility grants to attach to the bundle id.
codesign --force --sign - "$APP"
echo "built $APP"
