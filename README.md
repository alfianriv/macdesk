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

Requires macOS 13+. Download `MacDesk-Agent.zip` from a GitHub release (or the latest CI run), unzip,
move **MacDesk Agent.app** to Applications and open it (first time: right-click → Open, it's ad-hoc signed).
It lives in the menu bar:

- status (which phone is connected), **Pair a phone…** (QR window), **Mirror main screen** on/off,
  **Open Send folder**, **Start at login**, Quit.

First run asks for **Screen Recording** and **Accessibility** (System Settings → Privacy & Security).
Quit and reopen the agent after granting.

Build it yourself (Xcode command line tools):

```sh
cd agent
./make-app.sh                           # -> build/MacDesk Agent.app (universal, ad-hoc signed)
swift build -c release && .build/release/macdesk-agent [--extend] [--port 7070] [--pair]   # or run the bare binary
```

On first run (and with `--pair`) the agent prints a **pairing QR code**. Scan it with the phone camera:
it opens MacDesk and saves the Mac (name, LAN + VPN addresses, port, secret). The secret lives in
`~/.macdesk/secret` (override with `MACDESK_TOKEN`); treat the QR like a password.

### Security

Every connection is encrypted and mutually authenticated with the paired 256-bit secret:
both sides exchange 32 random bytes, derive per-connection keys with HKDF-SHA256, and send AES-256-GCM
frames with implicit sequential nonces (replays and reordering fail). The secret itself never crosses
the network. `android/app/src/test/.../SecureChannelTest.kt` pins the wire format against RFC 5869 and
reference frames. A VPN (Tailscale/WireGuard) on top is still recommended for remote use; keep it updated.

`CGVirtualDisplay` is a private API: fine for personal use, not App Store safe.

## Android client

Download `MacDesk.apk` from a release (or `gradle assembleDebug` in `android/`, or open it in Android Studio).
Works on phones, tablets, split-screen and Samsung DeX: the Mac display follows the window size
(resizes settle for 300 ms first), and UI size **Auto** picks Retina on phones and native 1x on DeX/monitors.

Tap a paired Mac to connect (or add one manually / paste a pairing link). Long-press to forget it.
Back disconnects.

- Addresses are raced in order (LAN first, VPN 400 ms later); a Bonjour hit for that Mac goes in front,
  so a new DHCP address on the LAN is picked up automatically.
- Drops (no data for 3 s, Wi-Fi ↔ mobile switch) reconnect automatically with backoff; the Mac display
  and your zoom stay as they were.

Stream options:

- **UI scale**: 2 = Retina, 3 = bigger UI (less desktop space)
- **Quality %**: encodes at a fraction of the screen size and scales up on the phone (50 = light for slow links)
- **Max FPS**: defaults to the phone's refresh rate (120 on 120 Hz panels)
- **Draw cursor locally**: the Mac sends cursor shape + position; the phone draws it, so pointing feels instant over VPN

Bitrate adapts on its own: the agent pings through the video queue, so the RTT includes any backlog;
it backs off fast (×0.75) when queueing shows up and creeps back (×1.08) when the link is clear.
HEVC is used when the phone has a hardware HEVC decoder and the Mac can encode it, else H.264.
Toolbar 📊 shows codec, decoded/encoded fps, RTT and bitrate.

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

## Clipboard, audio, files, wake

- **Clipboard**: text syncs both ways while connected. Sharing text to MacDesk puts it on the Mac clipboard.
- **Audio**: Mac system audio plays on the phone (48 kHz stereo PCM, ~1.5 Mbps; toggle in Stream settings).
  The Mac keeps playing locally too: mute its output if you only want it on the phone.
- **Phone → Mac**: share any file(s) to MacDesk → `~/Downloads/MacDesk` (works without opening a session).
- **Mac → phone**: drop files into `~/MacDesk/Send` (e.g. dragged in Finder over the remote session) →
  phone `Download/MacDesk`. Files move to `~/MacDesk/Sent` after the phone confirms; unconfirmed ones resend.
- **Wake-on-LAN**: the Mac's MAC comes with pairing (or the first connection). Every connect sends a magic
  packet; long-press a Mac → Wake. Needs "Wake for network access" on the Mac and the phone on the same LAN.

## Releases

CI (`.github/workflows/build.yml`) tests and builds both sides on every push; pushing a `v*` tag publishes
a GitHub release with `MacDesk.apk` and `MacDesk-Agent.zip`. For APKs that update over each other, add a
stable signing key once:

```sh
keytool -genkeypair -keystore release.jks -alias macdesk -keyalg RSA -keysize 4096 -validity 10000
base64 -i release.jks | pbcopy   # -> repo secret ANDROID_KEYSTORE_B64; password -> ANDROID_KEYSTORE_PASSWORD
```

## Roadmap

- **F0** spike: virtual display at phone size, H.264 stream, basic touch ✅
- **F1** input: trackpad mode, modifier toolbar, pinch zoom, Bluetooth/DeX keyboard + mouse ✅
- **F2** stream for remote/VPN: adaptive bitrate, HEVC, 120 Hz, local cursor, stats overlay, quality presets ✅
- **F3** connection: QR pairing, saved hosts (LAN first, then VPN), Bonjour, auto-reconnect, encrypted channel ✅
- **F4** integration: clipboard sync, audio, file transfer, Wake-on-LAN ✅
- **F5** polish: menu bar app + login item, Android UI, DeX/tablet layout, CI builds + releases ✅
