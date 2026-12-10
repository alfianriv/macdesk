import AppKit

/// Two-way text clipboard. Polls NSPasteboard.changeCount (there is no change notification).
final class ClipboardSync {
    private var timer: DispatchSourceTimer?
    private var lastCount = NSPasteboard.general.changeCount

    func start(send: @escaping (String) -> Void) {
        lastCount = NSPasteboard.general.changeCount  // don't push whatever was copied before connecting
        let t = DispatchSource.makeTimerSource(queue: .main)
        t.schedule(deadline: .now() + 0.5, repeating: 0.5)
        t.setEventHandler { [weak self] in
            guard let self else { return }
            let pb = NSPasteboard.general
            guard pb.changeCount != lastCount else { return }
            lastCount = pb.changeCount
            // ponytail: text only; images/files on the clipboard are skipped
            if let s = pb.string(forType: .string), s.utf8.count <= 1 << 20 { send(s) }
        }
        t.resume()
        timer = t
    }

    /// From the phone. Remember the new changeCount so it isn't echoed back.
    func set(_ s: String) {
        let pb = NSPasteboard.general
        pb.clearContents()
        pb.setString(s, forType: .string)
        lastCount = pb.changeCount
    }

    func stop() {
        timer?.cancel()
        timer = nil
    }
}
