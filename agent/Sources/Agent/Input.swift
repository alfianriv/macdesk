import CoreGraphics
import Foundation

/// Turns client JSON messages into CGEvents on the virtual display.
/// Coordinates from the client are normalized 0...1 over the display.
final class Input {
    var bounds: CGRect = .zero
    private var buttonDown = [false, false]
    private var lastDown = (time: 0.0, point: CGPoint.zero, button: -1, clicks: 0)

    private static let keyCodes: [String: CGKeyCode] = [
        "enter": 36, "tab": 48, "back": 51, "esc": 53, "del": 117,
        "left": 123, "right": 124, "down": 125, "up": 126,
    ]

    func handle(_ m: [String: Any]) {
        switch m["t"] as? String {
        case "mv":
            let p = point(m)
            let type: CGEventType = buttonDown[0] ? .leftMouseDragged : buttonDown[1] ? .rightMouseDragged : .mouseMoved
            mouse(type, p, button: buttonDown[1] ? .right : .left)
        case "dn":
            let b = m["b"] as? Int ?? 0, p = point(m), now = Date().timeIntervalSince1970
            let isRepeat = b == lastDown.button && now - lastDown.time < 0.4 && hypot(p.x - lastDown.point.x, p.y - lastDown.point.y) < 10
            lastDown = (now, p, b, isRepeat ? lastDown.clicks + 1 : 1)
            buttonDown[b] = true
            mouse(b == 0 ? .leftMouseDown : .rightMouseDown, p, button: b == 0 ? .left : .right, clicks: lastDown.clicks)
        case "up":
            let b = m["b"] as? Int ?? 0
            buttonDown[b] = false
            mouse(b == 0 ? .leftMouseUp : .rightMouseUp, point(m), button: b == 0 ? .left : .right, clicks: lastDown.clicks)
        case "sc":
            mouse(.mouseMoved, point(m), button: .left)
            let dx = Int32(m["dx"] as? Double ?? 0), dy = Int32(m["dy"] as? Double ?? 0)
            CGEvent(scrollWheelEvent2Source: nil, units: .pixel, wheelCount: 2, wheel1: dy, wheel2: dx, wheel3: 0)?
                .post(tap: .cghidEventTap)
        case "txt":
            typeText(m["s"] as? String ?? "")
        case "key":
            if let code = Self.keyCodes[m["k"] as? String ?? ""] {
                for down in [true, false] { CGEvent(keyboardEventSource: nil, virtualKey: code, keyDown: down)?.post(tap: .cghidEventTap) }
            }
        default:
            break
        }
    }

    private func point(_ m: [String: Any]) -> CGPoint {
        let x = min(max(m["x"] as? Double ?? 0, 0), 1), y = min(max(m["y"] as? Double ?? 0, 0), 1)
        return CGPoint(x: bounds.minX + x * bounds.width, y: bounds.minY + y * bounds.height)
    }

    private func mouse(_ type: CGEventType, _ p: CGPoint, button: CGMouseButton, clicks: Int = 1) {
        guard let e = CGEvent(mouseEventSource: nil, mouseType: type, mouseCursorPosition: p, mouseButton: button) else { return }
        e.setIntegerValueField(.mouseEventClickState, value: Int64(clicks))
        e.post(tap: .cghidEventTap)
    }

    /// Types arbitrary unicode (works for any keyboard layout / IME output).
    private func typeText(_ s: String) {
        let units = Array(s.utf16)
        for start in stride(from: 0, to: units.count, by: 20) {  // CGEvent caps unicode strings at 20 units
            let chunk = Array(units[start..<min(start + 20, units.count)])
            for down in [true, false] {
                let e = CGEvent(keyboardEventSource: nil, virtualKey: 0, keyDown: down)
                e?.keyboardSetUnicodeString(stringLength: chunk.count, unicodeString: chunk)
                e?.post(tap: .cghidEventTap)
            }
        }
    }
}
