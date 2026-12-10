import AppKit

/// Feeds the client the Mac cursor so it can draw it locally (no video round trip).
/// Position at ~60 Hz when it changes; shape (PNG + hotspot, in points) when it changes.
final class CursorWatcher {
    private var timer: DispatchSourceTimer?
    private var lastPos = CGPoint(x: -1, y: -1)
    private var lastShape = Data()
    private var tick = 0

    func start(bounds: @escaping () -> CGRect?, send: @escaping ([String: Any]) -> Void) {
        let t = DispatchSource.makeTimerSource(queue: .main)
        t.schedule(deadline: .now(), repeating: .milliseconds(16))
        t.setEventHandler { [weak self] in
            guard let self, let b = bounds(), b.width > 0 else { return }

            if let p = CGEvent(source: nil)?.location, p != lastPos {
                lastPos = p
                // -1 = cursor is on another display (extend mode): client hides its cursor
                let inside = b.contains(p)
                send(["cx": inside ? (p.x - b.minX) / b.width : -1, "cy": inside ? (p.y - b.minY) / b.height : -1])
            }

            tick += 1
            guard tick % 6 == 0,  // shape changes are rare; ~10 Hz is plenty
                  let cursor = NSCursor.currentSystem,
                  let tiff = cursor.image.tiffRepresentation
            else { return }
            guard tiff != lastShape,
                  let png = NSBitmapImageRep(data: tiff)?.representation(using: .png, properties: [:])
            else { return }
            lastShape = tiff
            send(["cur": png.base64EncodedString(), "hx": cursor.hotSpot.x, "hy": cursor.hotSpot.y,
                  "cw": cursor.image.size.width, "ch": cursor.image.size.height])
        }
        t.resume()
        timer = t
    }

    func stop() {
        timer?.cancel()
        timer = nil
    }
}
