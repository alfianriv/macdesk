import ApplicationServices
import CoreGraphics
import Foundation
import Network

// Wire protocol (single TCP connection):
//   client -> agent : newline-delimited JSON
//       {"t":"hello","token":"..","w":1440,"h":3120,"scale":2}  (re-sent on rotate/resize)
//       {"t":"mv|dn|up","x":0..1,"y":0..1,"b":0|1} {"t":"sc","x","y","dx","dy"} {"t":"txt","s"} {"t":"key","k"}
//   agent -> client : [u32 BE payload length][u8 flags][Annex-B H.264 payload]

let args = CommandLine.arguments
let port = args.firstIndex(of: "--port").flatMap { UInt16(args[$0 + 1]) } ?? 7070
let mirrorMain = !args.contains("--extend")

// Shared secret so random LAN devices can't drive the Mac. Persisted so the phone only enters it once.
let tokenFile = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent(".macdesk-token")
let token: String = {
    if let t = ProcessInfo.processInfo.environment["MACDESK_TOKEN"] { return t }
    if let t = try? String(contentsOf: tokenFile).trimmingCharacters(in: .whitespacesAndNewlines), !t.isEmpty { return t }
    let t = String(UUID().uuidString.prefix(8)).lowercased()
    try? t.write(to: tokenFile, atomically: true, encoding: .utf8)
    try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: tokenFile.path)
    return t
}()

final class Session {
    private let conn: NWConnection
    private let input = Input()
    private var display: VirtualDisplay?
    private var streamer: Streamer?
    private var buffer = Data()
    private var authed = false

    private let lock = NSLock()
    private var pending = 0
    private var dropping = false

    init(_ conn: NWConnection) { self.conn = conn }

    func start() {
        conn.start(queue: .main)
        receive()
    }

    func close() {
        streamer?.stop()
        streamer = nil
        display = nil
        conn.cancel()
    }

    private func receive() {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [weak self] data, _, done, err in
            guard let self else { return }
            if let data {
                buffer.append(data)
                while let nl = buffer.firstIndex(of: 10) {
                    let line = buffer[buffer.startIndex..<nl]
                    buffer = Data(buffer[(nl + 1)...])
                    if let m = try? JSONSerialization.jsonObject(with: line) as? [String: Any] { handle(m) }
                }
            }
            if done || err != nil { close(); return }
            receive()
        }
    }

    private func handle(_ m: [String: Any]) {
        if m["t"] as? String == "hello" {
            guard m["token"] as? String == token else { print("bad token, dropping client"); close(); return }
            authed = true
            setup(w: m["w"] as? Int ?? 0, h: m["h"] as? Int ?? 0, scale: m["scale"] as? Int ?? 2)
            return
        }
        guard authed, let display else { return }
        input.bounds = display.bounds
        input.handle(m)
    }

    private func setup(w: Int, h: Int, scale: Int) {
        streamer?.stop()
        streamer = nil
        display = nil

        let scale = min(max(scale, 1), 3)
        // Point size must be whole and even; trims at most a few pixels off the phone size.
        let align = scale * 2
        let pw = w / align * align, ph = h / align * align
        guard pw >= 320, ph >= 320, let d = VirtualDisplay(pixelW: pw, pixelH: ph, scale: scale, mirrorMain: mirrorMain) else {
            print("could not create virtual display \(w)x\(h)")
            return
        }
        display = d
        print("virtual display \(d.id): \(pw)x\(ph) px @\(scale)x")

        let s = Streamer(displayID: d.id, width: pw, height: ph) { [weak self] flags, data in self?.send(flags, data) }
        streamer = s
        Task {
            do { try await s.start() } catch { print("capture failed: \(error.localizedDescription)") }
        }
    }

    /// Called on the streamer queue. Drops delta frames when the link is backed up,
    /// then asks for a keyframe so the client recovers cleanly.
    private func send(_ flags: UInt8, _ payload: Data) {
        lock.lock()
        if flags == 0 && (dropping || pending > 4) {
            dropping = true
            lock.unlock()
            streamer?.forceKeyframe = true
            return
        }
        if flags & Streamer.Flag.key != 0 { dropping = false }
        pending += 1
        lock.unlock()

        var packet = Data(capacity: payload.count + 5)
        withUnsafeBytes(of: UInt32(payload.count).bigEndian) { packet.append(contentsOf: $0) }
        packet.append(flags)
        packet.append(payload)
        conn.send(content: packet, completion: .contentProcessed { [weak self] _ in
            guard let self else { return }
            lock.lock(); pending -= 1; lock.unlock()
        })
    }
}

// Permissions: Screen Recording (capture) + Accessibility (input injection).
if !CGPreflightScreenCaptureAccess() { CGRequestScreenCaptureAccess() }
_ = AXIsProcessTrustedWithOptions([kAXTrustedCheckOptionPrompt.takeUnretainedValue(): true] as CFDictionary)

let tcp = NWProtocolTCP.Options()
tcp.noDelay = true
let listener = try NWListener(using: NWParameters(tls: nil, tcp: tcp), on: NWEndpoint.Port(rawValue: port)!)
var current: Session?  // ponytail: one client at a time; a new connection replaces the old one
listener.newConnectionHandler = { conn in
    current?.close()
    let s = Session(conn)
    current = s
    s.start()
}
listener.start(queue: .main)
print("macdesk-agent listening on :\(port)  token: \(token)  mode: \(mirrorMain ? "mirror" : "extend")")
dispatchMain()
