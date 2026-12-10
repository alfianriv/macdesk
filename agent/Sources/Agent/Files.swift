import Foundation

/// Phone -> Mac: files land in ~/Downloads/MacDesk (never overwriting).
final class FileInbox {
    private var open: [Int: (handle: FileHandle, url: URL, remaining: Int)] = [:]
    private let dir = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Downloads/MacDesk")

    func begin(id: Int, name: String, size: Int) {
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        // last path component only: a name like "../../.zshrc" must not escape the folder
        let safe = (name as NSString).lastPathComponent.replacingOccurrences(of: ":", with: "_")
        let url = unique(dir.appendingPathComponent(safe.isEmpty || safe.hasPrefix(".") ? "file-\(id)" : safe))
        guard FileManager.default.createFile(atPath: url.path, contents: nil),
              let h = try? FileHandle(forWritingTo: url) else { return }
        open[id] = (h, url, size)
    }

    /// Returns false when the phone sends more than it announced (drop the transfer).
    func chunk(id: Int, data: Data) -> Bool {
        guard var f = open[id] else { return true }
        f.remaining -= data.count
        guard f.remaining >= 0 else { cancel(id); return false }
        f.handle.write(data)
        open[id] = f
        return true
    }

    /// Returns the saved file name, nil if the transfer was incomplete (partial file removed).
    func end(id: Int) -> String? {
        guard let f = open.removeValue(forKey: id) else { return nil }
        try? f.handle.close()
        if f.remaining != 0 { try? FileManager.default.removeItem(at: f.url); return nil }
        return f.url.lastPathComponent
    }

    func cancelAll() { for id in Array(open.keys) { cancel(id) } }

    private func cancel(_ id: Int) {
        guard let f = open.removeValue(forKey: id) else { return }
        try? f.handle.close()
        try? FileManager.default.removeItem(at: f.url)
    }

    private func unique(_ url: URL) -> URL {
        var u = url
        var n = 2
        let base = url.deletingPathExtension().lastPathComponent, ext = url.pathExtension
        while FileManager.default.fileExists(atPath: u.path) {
            u = url.deletingLastPathComponent().appendingPathComponent(ext.isEmpty ? "\(base) \(n)" : "\(base) \(n).\(ext)")
            n += 1
        }
        return u
    }
}

/// Mac -> phone: anything dropped into ~/MacDesk/Send is sent, and moved to ~/MacDesk/Sent once the
/// phone confirms it saved it. Unconfirmed files stay in Send/ and go out again next connection.
final class FileOutbox {
    static let sendDir = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("MacDesk/Send")
    private let sentDir = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("MacDesk/Sent")
    private var timer: DispatchSourceTimer?
    private var current: (id: Int, url: URL, handle: FileHandle)?
    private var nextId = 1
    private var lastSizes: [URL: Int] = [:]
    private var awaitingAck: [Int: URL] = [:]
    private var started = false

    struct Hooks {
        let json: ([String: Any]) -> Void
        let chunk: (Data) -> Void
        let canSend: () -> Bool  // false while the link is backed up: video comes first
    }

    func start(_ hooks: Hooks) {
        guard !started else { return }
        started = true
        for d in [Self.sendDir, sentDir] { try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true) }
        let t = DispatchSource.makeTimerSource(queue: .main)
        t.schedule(deadline: .now() + 1, repeating: .milliseconds(10))
        var tick = 0
        t.setEventHandler { [weak self] in
            guard let self else { return }
            tick += 1
            if current == nil, awaitingAck.isEmpty, tick % 100 == 0 { pickNext(hooks) }  // ponytail: 1 s folder poll, FSEvents if it matters
            pump(hooks)
        }
        t.resume()
        timer = t
    }

    /// Phone saved file `id`.
    func acknowledged(_ id: Int) {
        guard let url = awaitingAck.removeValue(forKey: id) else { return }
        let dest = sentDir.appendingPathComponent(url.lastPathComponent)
        try? FileManager.default.removeItem(at: dest)
        try? FileManager.default.moveItem(at: url, to: dest)
        lastSizes[url] = nil
    }

    func stop() {
        started = false
        awaitingAck.removeAll()
        timer?.cancel()
        timer = nil
        try? current?.handle.close()
        current = nil  // file stays in Send/ and goes out next connection
    }

    private func pickNext(_ hooks: Hooks) {
        let files = (try? FileManager.default.contentsOfDirectory(at: Self.sendDir, includingPropertiesForKeys: [.fileSizeKey, .isRegularFileKey]))?
            .filter { !$0.lastPathComponent.hasPrefix(".") && (try? $0.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true }
            .sorted { $0.lastPathComponent < $1.lastPathComponent } ?? []
        for url in files {
            let size = (try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
            // still being copied in? wait until the size is stable for one poll
            defer { lastSizes[url] = size }
            guard lastSizes[url] == size, let h = try? FileHandle(forReadingFrom: url) else { continue }
            current = (nextId, url, h)
            hooks.json(["file": ["id": nextId, "name": url.lastPathComponent, "size": size]])
            nextId += 1
            return
        }
    }

    private func pump(_ hooks: Hooks) {
        guard let c = current else { return }
        while hooks.canSend() {
            let data = c.handle.readData(ofLength: 256 * 1024)
            if data.isEmpty {
                try? c.handle.close()
                hooks.json(["file_end": c.id])
                awaitingAck[c.id] = c.url
                current = nil
                return
            }
            var payload = Data()
            withUnsafeBytes(of: UInt32(c.id).bigEndian) { payload.append(contentsOf: $0) }
            payload.append(data)
            hooks.chunk(payload)
        }
    }
}
