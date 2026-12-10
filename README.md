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

Two input modes, switched from the toolbar (**3-finger tap** shows/hides it):

| Gesture | Touch mode | Trackpad mode |
| --- | --- | --- |
| Tap | Click where you tap | Click at cursor |
| Double-tap | Double-click | Double-click |
| Drag | Left-drag | Move cursor |
| Tap, then drag | — | Left-drag |
| Long-press / 2-finger tap | Right click | Right click |
| 2-finger drag | Scroll | Scroll |
| Pinch | Local zoom (1:1 button resets) | Local zoom, follows cursor |

Toolbar: mode, keyboard, sticky ⌘ ⌥ ⌃ ⇧ (one-shot: apply to the next key or click), esc, tab, arrows,
⌘Tab, Mission Control, Spotlight, zoom reset.

Bluetooth / DeX keyboard and mouse are passed through: hover, left/right click, wheel, and keys with
modifiers (Win/Meta key = ⌘, Alt = ⌥). Keys are sent as US-layout key codes.

## Roadmap

- **F0** spike: virtual display at phone size, H.264 stream, basic touch ✅
- **F1** input: trackpad mode, modifier toolbar, pinch zoom, Bluetooth/DeX keyboard + mouse ✅
- **F2** stream for remote/VPN: adaptive bitrate, HEVC, 120 Hz, local cursor, stats overlay, scale presets
- **F3** connection: saved hosts (LAN first, then VPN), auto-reconnect, QR pairing, Bonjour, TLS
- **F4** integration: clipboard sync, audio, file transfer, Wake-on-LAN
- **F5** polish: menu bar app + login item, Android UI, DeX/tablet layout, CI builds
