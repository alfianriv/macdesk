import AppKit
import ApplicationServices
import CoreGraphics
import Foundation
import Network

// Wire protocol (single TCP connection):
//   handshake: client 32 random bytes -> agent 32 random bytes; then every message is a
//   SecureChannel frame [u32 BE len][AES-GCM ciphertext+tag] (see Secure.swift).
//   client -> agent : one JSON object per frame
//       {"t":"hello","w":1440,"h":3120,"scale":2,"fps":120,"q":1.0,"codecs":["hevc","h264"],"lc":true}
//           (re-sent on rotate/resize; q = encode-size fraction, lc = client draws the cursor)
//       {"t":"mv|dn|up","x":0..1,"y":0..1,"b":0|1,"m":[..]} {"t":"sc",..} {"t":"txt","s"} {"t":"key",..}
//       {"t":"pong","ts":<echo of ping>}  {"t":"clip","s":text}
//       {"t":"file","id","name","size"} ... binary frames [0x01][u32 id][bytes] ... {"t":"file_end","id"}
//       {"t":"got","id"}  (phone saved a Mac -> phone file)
//   agent -> client : frame plaintext = [u8 flags][payload]
//       flags 1 = codec config, 2 = keyframe, 0 = delta frame (Annex-B video)
//       flags 4 = ping (u64 BE ms), 8 = JSON (stream info, stats, cursor, clip, mac, file, file_end, saved)
//       flags 16 = audio (48 kHz stereo s16le), 32 = file chunk [u32 id][bytes]

let args = CommandLine.arguments
let port = args.firstIndex(of: "--port").flatMap { UInt16(args[$0 + 1]) } ?? 7070
var mirrorMain = !args.contains("--extend")  // toggled from the menu bar

let secret = loadSecret()
let hostName = Host.current().localizedName ?? "Mac"

enum Flag {
    static let config: UInt8 = 1, key: UInt8 = 2, ping: UInt8 = 4, json: UInt8 = 8, audio: UInt8 = 16, file: UInt8 = 32
}

final class Session {
    private let conn: NWConnection
    private let input = Input()
    private let cursor = CursorWatcher()
    private let clipboard = ClipboardSync()
    private let inbox = FileInbox()
    private let outbox = FileOutbox()
    private var display: VirtualDisplay?
    private var streamer: Streamer?
    private var buffer = Data()
    private var channel: SecureChannel?
    private var authed = false
    private var timer: DispatchSourceTimer?
    private var lastHello: [String: Any]?
    /// Menu bar status: peer description while a phone has a display, nil when gone.
    var onPeer: ((String?) -> Void)?

    // send queue state (touched from the streamer queue and NWConnection callbacks)
    private let lock = NSLock()
    private var pending = 0
    private var dropping = false
    private var droppedSinceProbe = false

    // rate control
    private var minRtt = Double.infinity
    private var lastRtt = 0.0
    private var maxBitrate = 0

    init(_ conn: NWConnection) { self.conn = conn }

    func start() {
        conn.start(queue: .main)
        receive()
    }

    /// Mirror/extend changed: rebuild the virtual display with the same phone size.
    func rebuild() {
        if let h = lastHello { setup(h) }
    }

    func close() {
        if lastHello != nil { onPeer?(nil) }
        lastHello = nil
        teardown()
        clipboard.stop()
        outbox.stop()
        inbox.cancelAll()
        conn.cancel()
    }

    /// Per-connection services that don't need a display (a share-sheet upload connects without hello).
    private func startServices() {
        if let mac = macAddress() { sendJSON(["mac": mac]) }  // lets the phone Wake-on-LAN us later
        clipboard.start { [weak self] in self?.sendJSON(["clip": $0]) }
    }

    /// Mac -> phone files only for a real session (hello); a share-sheet upload connection can't save them.
    private func startOutbox() {
        outbox.start(.init(
            json: { [weak self] in self?.sendJSON($0) },
            chunk: { [weak self] in self?.send(Flag.file, $0) },
            canSend: { [weak self] in
                guard let self else { return false }
                lock.lock(); defer { lock.unlock() }
                return pending <= 2
            }))
    }

    private func teardown() {
        timer?.cancel()
        timer = nil
        cursor.stop()
        streamer?.stop()
        streamer = nil
        display = nil
    }

    private func receive() {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [weak self] data, _, done, err in
            guard let self else { return }
            if let data {
                buffer.append(data)
                guard process() else { close(); return }
            }
            if done || err != nil { close(); return }
            receive()
        }
    }

    /// Handshake, then decrypt frames. false = protocol/auth failure: drop the client.
    private func process() -> Bool {
        if channel == nil {
            guard buffer.count >= 32 else { return true }
            let serverNonce = randomBytes(32)
            channel = SecureChannel(secret: secret, clientNonce: Data(buffer.prefix(32)), serverNonce: serverNonce, isServer: true)
            buffer = Data(buffer.dropFirst(32))
            conn.send(content: serverNonce, completion: .contentProcessed { _ in })
        }
        while buffer.count >= 4 {
            let len = buffer.prefix(4).reduce(0) { $0 << 8 | Int($1) }
            guard len <= 1 << 20 else { return false }
            guard buffer.count >= 4 + len else { break }
            let frame = Data(buffer.dropFirst(4).prefix(len))
            buffer = Data(buffer.dropFirst(4 + len))
            guard let plain = try? channel?.open(frame) else {
                print("rejected client: bad key (wrong token?)")
                return false
            }
            if !authed {
                authed = true  // decrypting at all proves the client holds the secret
                startServices()
            }
            if plain.first == 1 {  // file chunk: [0x01][u32 id][bytes]
                guard plain.count >= 5 else { return false }
                let id = plain.dropFirst().prefix(4).reduce(0) { $0 << 8 | Int($1) }
                guard inbox.chunk(id: id, data: Data(plain.dropFirst(5))) else { sendJSON(["saved": "", "id": id]); continue }
            } else if let m = try? JSONSerialization.jsonObject(with: plain) as? [String: Any] {
                handle(m)
            }
        }
        return true
    }

    private func handle(_ m: [String: Any]) {
        switch m["t"] as? String {
        case "hello":
            lastHello = m
            setup(m)
            startOutbox()
            if case .hostPort(let host, _) = conn.endpoint { onPeer?("\(host)") }
        case "got":
            outbox.acknowledged(m["id"] as? Int ?? 0)
        case "pong":
            if let ts = m["ts"] as? Double { onRtt(now() - ts) }
        case "clip":
            if let text = m["s"] as? String { clipboard.set(text) }
        case "file":
            inbox.begin(id: m["id"] as? Int ?? 0, name: m["name"] as? String ?? "file", size: m["size"] as? Int ?? 0)
        case "file_end":
            let id = m["id"] as? Int ?? 0
            let saved = inbox.end(id: id)
            if let saved { print("received ~/Downloads/MacDesk/\(saved)") }
            sendJSON(["saved": saved ?? "", "id": id])  // "" = failed/incomplete
        default:
            guard authed, let display else { return }
            input.bounds = display.bounds
            input.handle(m)
        }
    }

    private func setup(_ m: [String: Any]) {
        teardown()

        let scale = min(max(m["scale"] as? Int ?? 2, 1), 3)
        let fps = min(max(m["fps"] as? Int ?? 60, 30), 120)
        let quality = min(max(m["q"] as? Double ?? 1, 0.5), 1)
        let wantsHevc = (m["codecs"] as? [String])?.contains("hevc") ?? false
        let localCursor = m["lc"] as? Bool ?? false
        let audio = m["audio"] as? Bool ?? false

        // Point size must be whole and even; trims at most a few pixels off the phone size.
        let align = scale * 2
        let w = m["w"] as? Int ?? 0, h = m["h"] as? Int ?? 0
        let pw = w / align * align, ph = h / align * align
        guard pw >= 320, ph >= 320,
              let d = VirtualDisplay(pixelW: pw, pixelH: ph, scale: scale, refreshRate: fps, mirrorMain: mirrorMain)
        else {
            print("could not create virtual display \(w)x\(h)")
            return
        }
        display = d

        // "quality" shrinks only the encoded video; the client scales it back up to full screen.
        let ew = Int(Double(pw) * quality) / 2 * 2, eh = Int(Double(ph) * quality) / 2 * 2
        // ponytail: bits-per-pixel heuristic for the ceiling; AIMD below finds the real rate
        maxBitrate = min(max(Int(Double(ew * eh * fps) * (wantsHevc ? 0.06 : 0.09)), 4_000_000), 60_000_000)
        minRtt = .infinity

        let s = Streamer(
            displayID: d.id,
            config: .init(width: ew, height: eh, fps: fps, codec: wantsHevc ? .hevc : .h264,
                          showsCursor: !localCursor, bitrate: maxBitrate / 2, audio: audio)
        ) { [weak self] isConfig, isKey, data in
            self?.send(isConfig ? Flag.config : isKey ? Flag.key : 0, data)
        }
        s.onAudio = { [weak self] in self?.send(Flag.audio, $0) }
        do { try s.prepare() } catch { print("encoder failed: \(error.localizedDescription)"); return }
        streamer = s
        print("virtual display \(d.id): \(pw)x\(ph) px @\(scale)x \(fps)Hz, encode \(ew)x\(eh) \(s.config.codec.rawValue)")

        // Info goes out before the first frame so the client picks the right decoder.
        sendJSON(["codec": s.config.codec.rawValue, "w": ew, "h": eh, "fps": fps])
        Task {
            do { try await s.start() } catch { print("capture failed: \(error.localizedDescription)") }
        }

        if localCursor {
            cursor.start(bounds: { [weak self] in self?.display?.bounds }) { [weak self] in self?.sendJSON($0) }
        }

        // Ping rides the video queue, so its RTT includes any backlog: that's the congestion signal.
        var tick = 0
        let t = DispatchSource.makeTimerSource(queue: .main)
        t.schedule(deadline: .now() + 0.5, repeating: 0.5)
        t.setEventHandler { [weak self] in
            guard let self, let s = streamer else { return }
            withUnsafeBytes(of: UInt64(now()).bigEndian) { self.send(Flag.ping, Data($0)) }
            tick += 1
            if tick % 2 == 0 {
                sendJSON(["rtt": Int(lastRtt), "kbps": s.config.bitrate / 1000, "efps": s.takeFrameCount(), "codec": s.config.codec.rawValue])
            }
        }
        t.resume()
        timer = t
    }

    /// AIMD: back off fast when queueing delay or drops show up, creep back up when the link is clear.
    private func onRtt(_ rtt: Double) {
        guard let s = streamer else { return }
        lastRtt = rtt
        minRtt = min(minRtt, rtt)  // ponytail: never decays within a session; add a slow decay if routes change mid-session
        lock.lock()
        let dropped = droppedSinceProbe
        droppedSinceProbe = false
        lock.unlock()

        let current = s.config.bitrate
        var next = current
        if dropped || rtt > minRtt + 60 {
            next = max(current * 3 / 4, 1_000_000)
        } else if rtt < minRtt + 25 {
            next = min(current * 108 / 100, maxBitrate)
        }
        if next != current { s.setBitrate(next) }
    }

    private func sendJSON(_ obj: [String: Any]) {
        if let data = try? JSONSerialization.data(withJSONObject: obj) { send(Flag.json, data) }
    }

    /// Called on the streamer queue. Drops delta frames when the link is backed up,
    /// then asks for a keyframe so the client recovers cleanly.
    private func send(_ flags: UInt8, _ payload: Data) {
        lock.lock()
        if flags == Flag.audio && pending > 4 {  // stale audio is worse than a gap
            lock.unlock()
            return
        }
        if flags == 0 && (dropping || pending > 4) {
            dropping = true
            droppedSinceProbe = true
            lock.unlock()
            streamer?.forceKeyframe = true
            return
        }
        if flags & Flag.key != 0 { dropping = false }
        pending += 1
        defer { lock.unlock() }  // seal + enqueue under the lock: frame counters must match wire order

        var plain = Data(capacity: payload.count + 1)
        plain.append(flags)
        plain.append(payload)
        guard let channel, let sealed = try? channel.seal(plain) else { pending -= 1; return }
        var packet = Data(capacity: sealed.count + 4)
        withUnsafeBytes(of: UInt32(sealed.count).bigEndian) { packet.append(contentsOf: $0) }
        packet.append(sealed)
        conn.send(content: packet, completion: .contentProcessed { [weak self] _ in
            guard let self else { return }
            lock.lock(); pending -= 1; lock.unlock()
        })
    }
}

func now() -> Double { Date().timeIntervalSince1970 * 1000 }

// Permissions: Screen Recording (capture) + Accessibility (input injection).
if !CGPreflightScreenCaptureAccess() { CGRequestScreenCaptureAccess() }
_ = AXIsProcessTrustedWithOptions([kAXTrustedCheckOptionPrompt.takeUnretainedValue(): true] as CFDictionary)

let tcp = NWProtocolTCP.Options()
tcp.noDelay = true
let listener = try NWListener(using: NWParameters(tls: nil, tcp: tcp), on: NWEndpoint.Port(rawValue: port)!)
// Bonjour: lets the phone find the current LAN address; "id" matches it to a paired host.
listener.service = NWListener.Service(name: hostName, type: "_macdesk._tcp", domain: nil,
                                      txtRecord: NWTXTRecord(["id": hostId(secret)]).data)
var current: Session?  // ponytail: one client at a time; a new connection replaces the old one
var menuBar: MenuBar?
listener.newConnectionHandler = { conn in
    current?.close()
    let s = Session(conn)
    s.onPeer = { menuBar?.setPeer($0) }
    current = s
    s.start()
}
listener.start(queue: .main)
let addresses = localAddresses()
let pairURL = pairingURL(name: hostName, addresses: addresses, port: port, secret: secret)
print("macdesk-agent on :\(port)  [\(addresses.joined(separator: ", "))]  mode: \(mirrorMain ? "mirror" : "extend")")
var showPairing = false
let shownMarker = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent(".macdesk/qr-shown").path
if args.contains("--pair") || !FileManager.default.fileExists(atPath: shownMarker) {
    print("\nScan with the phone camera to pair (or paste the link into MacDesk):")
    printQR(pairURL)
    print(pairURL + "\n")
    print("Shown on first run and with --pair. Treat it like a password.")
    FileManager.default.createFile(atPath: shownMarker, contents: nil)
    showPairing = true
}

// Menu bar app (no Dock icon). The main run loop also drives the listener and timers on .main.
let app = NSApplication.shared
app.setActivationPolicy(.accessory)
let bar = MenuBar(pairURL: pairURL, mirror: mirrorMain)
bar.onMirrorChange = { on in
    mirrorMain = on
    current?.rebuild()
}
menuBar = bar
if showPairing { bar.showQR() }
app.run()
