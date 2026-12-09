# MacDesk

Control a Mac from an Android phone — like Microsoft's Windows App, but the Mac's screen is
rebuilt to match the phone's exact resolution and aspect ratio, so there's no letterboxing.

```
Android (Kotlin)                           Mac agent (Swift)
SurfaceView size ──hello{w,h,scale}──▶     CGVirtualDisplay @ phone size (HiDPI)
                                           (real screen mirrored into it)
MediaCodec  ◀──H.264 Annex-B / TCP──       ScreenCaptureKit → VideoToolbox (low-latency)
touch/keys  ──JSON lines──────────▶        CGEvent mouse / scroll / keyboard
```

Rotating the phone sends a new `hello`; the agent rebuilds the virtual display at the new size.

## Mac agent

Requires macOS 13+ and Xcode command line tools.

```sh
cd agent
swift build -c release
.build/release/macdesk-agent            # mirror mode (default): your real screen appears on the phone
.build/release/macdesk-agent --extend   # extra empty display instead of mirroring
.build/release/macdesk-agent --port 7070
```

First run asks for **Screen Recording** and **Accessibility** for the terminal you run it from
(System Settings → Privacy & Security). Restart the agent after granting.

The agent prints a token (stored in `~/.macdesk-token`, override with `MACDESK_TOKEN`). The phone needs it
to connect. Traffic is **not encrypted**: use it on a trusted LAN or over Tailscale.

`CGVirtualDisplay` is a private API: fine for personal use, not App Store safe.

## Android client

```sh
cd android
gradle assembleDebug          # or open the folder in Android Studio
adb install app/build/outputs/apk/debug/app-debug.apk
```

Enter the Mac IP (or Tailscale name), port, token and scale (2 = Retina) → Connect. Back disconnects.

| Gesture | Mac action |
| --- | --- |
| Tap / double-tap | Click / double-click |
| Drag | Left-drag (select, move windows) |
| Long-press or 2-finger tap | Right click |
| 2-finger drag | Scroll |
| 3-finger tap | Toggle keyboard |

## Status

F0 spike. Not yet: trackpad (relative cursor) mode, pinch zoom, modifier keys (⌘/⌥/⌃), clipboard sync,
audio, encryption, Bonjour discovery.
