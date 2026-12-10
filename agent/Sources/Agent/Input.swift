import CoreGraphics
import Foundation

/// Turns client JSON messages into CGEvents on the virtual display.
/// Coordinates are normalized 0...1 over the display. Every message may carry
/// "m": ["cmd","opt","ctrl","shift"] — modifiers applied to that event.
final class Input {
    var bounds: CGRect = .zero
    private var buttonDown = [false, false]
    private var lastDown = (time: 0.0, point: CGPoint.zero, button: -1, clicks: 0)

    func handle(_ m: [String: Any]) {
        let flags = Self.flags(m["m"])
        switch m["t"] as? String {
        case "mv":
            let type: CGEventType = buttonDown[0] ? .leftMouseDragged : buttonDown[1] ? .rightMouseDragged : .mouseMoved
            mouse(type, point(m), button: buttonDown[1] ? .right : .left, flags: flags)
        case "dn":
            let b = button(m), p = point(m), now = Date().timeIntervalSince1970
            let isRepeat = b == lastDown.button && now - lastDown.time < 0.4 && hypot(p.x - lastDown.point.x, p.y - lastDown.point.y) < 10
            lastDown = (now, p, b, isRepeat ? lastDown.clicks + 1 : 1)
            buttonDown[b] = true
            mouse(b == 0 ? .leftMouseDown : .rightMouseDown, p, button: b == 0 ? .left : .right, clicks: lastDown.clicks, flags: flags)
        case "up":
            let b = button(m)
            buttonDown[b] = false
            mouse(b == 0 ? .leftMouseUp : .rightMouseUp, point(m), button: b == 0 ? .left : .right, clicks: lastDown.clicks, flags: flags)
        case "sc":
            mouse(.mouseMoved, point(m), button: .left, flags: flags)
            let dx = Int32(m["dx"] as? Double ?? 0), dy = Int32(m["dy"] as? Double ?? 0)
            let e = CGEvent(scrollWheelEvent2Source: nil, units: .pixel, wheelCount: 2, wheel1: dy, wheel2: dx, wheel3: 0)
            e?.flags = flags
            e?.post(tap: .cghidEventTap)
        case "txt":
            typeText(m["s"] as? String ?? "")
        case "key":
            key(m, flags: flags)
        default:
            break
        }
    }

    // MARK: keyboard

    /// {"k": name} or {"c": char}; "d": true/false = single down/up (physical keyboards),
    /// absent = full press, wrapped in modifier presses so shortcuts like ⌘Tab really switch apps.
    private func key(_ m: [String: Any], flags: CGEventFlags) {
        let code: CGKeyCode? = (m["k"] as? String).flatMap { Keys.named[$0] } ?? (m["c"] as? String).flatMap { Keys.chars[$0.lowercased()] }
        guard let code else {
            if let c = m["c"] as? String { typeText(c) }  // not on a US keyboard (é, emoji…): type it as text
            return
        }
        if let down = m["d"] as? Bool {
            post(code, down, flags)
            return
        }
        let mods = Keys.modifierCodes.filter { flags.contains($0.flag) }
        var held: CGEventFlags = []
        for mod in mods { held.insert(mod.flag); post(mod.code, true, held) }
        post(code, true, flags)
        post(code, false, flags)
        for mod in mods.reversed() { held.remove(mod.flag); post(mod.code, false, held) }
    }

    private func post(_ code: CGKeyCode, _ down: Bool, _ flags: CGEventFlags) {
        let e = CGEvent(keyboardEventSource: nil, virtualKey: code, keyDown: down)
        e?.flags = flags
        e?.post(tap: .cghidEventTap)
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

    // MARK: mouse

    private func button(_ m: [String: Any]) -> Int { min(max(m["b"] as? Int ?? 0, 0), 1) }

    private func point(_ m: [String: Any]) -> CGPoint {
        let x = min(max(m["x"] as? Double ?? 0, 0), 1), y = min(max(m["y"] as? Double ?? 0, 0), 1)
        return CGPoint(x: bounds.minX + x * bounds.width, y: bounds.minY + y * bounds.height)
    }

    private func mouse(_ type: CGEventType, _ p: CGPoint, button: CGMouseButton, clicks: Int = 1, flags: CGEventFlags) {
        guard let e = CGEvent(mouseEventSource: nil, mouseType: type, mouseCursorPosition: p, mouseButton: button) else { return }
        e.setIntegerValueField(.mouseEventClickState, value: Int64(clicks))
        e.flags = flags
        e.post(tap: .cghidEventTap)
    }

    private static func flags(_ raw: Any?) -> CGEventFlags {
        var f: CGEventFlags = []
        for name in raw as? [String] ?? [] {
            if let mod = Keys.modifierCodes.first(where: { $0.name == name }) { f.insert(mod.flag) }
        }
        return f
    }
}

/// macOS virtual key codes (ANSI layout).
enum Keys {
    static let modifierCodes: [(name: String, code: CGKeyCode, flag: CGEventFlags)] = [
        ("ctrl", 59, .maskControl), ("opt", 58, .maskAlternate), ("shift", 56, .maskShift), ("cmd", 55, .maskCommand),
    ]

    static let named: [String: CGKeyCode] = [
        "enter": 36, "tab": 48, "space": 49, "back": 51, "esc": 53, "del": 117,
        "cmd": 55, "shift": 56, "caps": 57, "opt": 58, "ctrl": 59,
        "left": 123, "right": 124, "down": 125, "up": 126,
        "home": 115, "end": 119, "pgup": 116, "pgdn": 121,
        "f1": 122, "f2": 120, "f3": 99, "f4": 118, "f5": 96, "f6": 97,
        "f7": 98, "f8": 100, "f9": 101, "f10": 109, "f11": 103, "f12": 111,
    ]

    static let chars: [String: CGKeyCode] = [
        "a": 0, "s": 1, "d": 2, "f": 3, "h": 4, "g": 5, "z": 6, "x": 7, "c": 8, "v": 9,
        "b": 11, "q": 12, "w": 13, "e": 14, "r": 15, "y": 16, "t": 17,
        "1": 18, "2": 19, "3": 20, "4": 21, "6": 22, "5": 23, "=": 24, "9": 25, "7": 26, "-": 27, "8": 28, "0": 29,
        "]": 30, "o": 31, "u": 32, "[": 33, "i": 34, "p": 35, "l": 37, "j": 38, "'": 39, "k": 40, ";": 41,
        "\\": 42, ",": 43, "/": 44, "n": 45, "m": 46, ".": 47, "`": 50, " ": 49,
    ]
}
