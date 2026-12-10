import AppKit
import CoreImage
import ServiceManagement

/// Menu bar UI: connection status, pairing QR, mirror/extend, Send folder, start at login.
final class MenuBar: NSObject {
    private let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
    private let statusLine = NSMenuItem(title: "Waiting for phone…", action: nil, keyEquivalent: "")
    private let mirrorItem = NSMenuItem(title: "Mirror main screen", action: #selector(toggleMirror), keyEquivalent: "")
    private let loginItem = NSMenuItem(title: "Start at login", action: #selector(toggleLogin), keyEquivalent: "")
    private let pairURL: String
    private var qrWindow: NSWindow?
    /// Called with the new mirror setting; the current session rebuilds its display.
    var onMirrorChange: ((Bool) -> Void)?

    init(pairURL: String, mirror: Bool) {
        self.pairURL = pairURL
        super.init()
        let menu = NSMenu()
        statusLine.isEnabled = false
        menu.addItem(statusLine)
        menu.addItem(.separator())
        menu.addItem(withTitle: "Pair a phone…", action: #selector(showQR), keyEquivalent: "p").target = self
        mirrorItem.target = self
        mirrorItem.state = mirror ? .on : .off
        menu.addItem(mirrorItem)
        menu.addItem(withTitle: "Open Send folder", action: #selector(openSend), keyEquivalent: "").target = self
        menu.addItem(.separator())
        loginItem.target = self
        loginItem.state = SMAppService.mainApp.status == .enabled ? .on : .off
        menu.addItem(loginItem)
        menu.addItem(withTitle: "Quit MacDesk", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        item.menu = menu
        setPeer(nil)
    }

    /// nil = no phone connected.
    func setPeer(_ peer: String?) {
        statusLine.title = peer.map { "Connected: \($0)" } ?? "Waiting for phone…"
        let symbol = peer == nil ? "display" : "rectangle.inset.filled.and.person.filled"
        item.button?.image = NSImage(systemSymbolName: symbol, accessibilityDescription: "MacDesk")
    }

    @objc func showQR() {
        if qrWindow == nil {
            let size: CGFloat = 320
            let image = NSImageView(frame: NSRect(x: 20, y: 70, width: size, height: size))
            image.image = qrImage(pairURL, side: size)
            image.imageScaling = .scaleNone

            let note = NSTextField(labelWithString: "Scan with the phone camera. Treat it like a password.")
            note.frame = NSRect(x: 20, y: 40, width: size, height: 20)
            note.alignment = .center
            let copy = NSButton(title: "Copy link", target: self, action: #selector(copyLink))
            copy.frame = NSRect(x: 20 + size / 2 - 60, y: 8, width: 120, height: 28)

            let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: size + 40, height: size + 90),
                             styleMask: [.titled, .closable], backing: .buffered, defer: false)
            w.title = "Pair with MacDesk"
            w.isReleasedWhenClosed = false
            w.contentView?.addSubview(image)
            w.contentView?.addSubview(note)
            w.contentView?.addSubview(copy)
            w.center()
            qrWindow = w
        }
        NSApp.activate(ignoringOtherApps: true)
        qrWindow?.makeKeyAndOrderFront(nil)
    }

    @objc private func copyLink() {
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(pairURL, forType: .string)
    }

    @objc private func toggleMirror() {
        let on = mirrorItem.state != .on
        mirrorItem.state = on ? .on : .off
        onMirrorChange?(on)
    }

    @objc private func openSend() {
        try? FileManager.default.createDirectory(at: FileOutbox.sendDir, withIntermediateDirectories: true)
        NSWorkspace.shared.open(FileOutbox.sendDir)
    }

    @objc private func toggleLogin() {
        do {
            if SMAppService.mainApp.status == .enabled { try SMAppService.mainApp.unregister() } else { try SMAppService.mainApp.register() }
        } catch {
            let alert = NSAlert()
            alert.messageText = "Couldn't change the login item"
            alert.informativeText = "\(error.localizedDescription)\n\nThis only works from MacDesk Agent.app, not the bare binary."
            alert.runModal()
        }
        loginItem.state = SMAppService.mainApp.status == .enabled ? .on : .off
    }

    /// Crisp QR: generate at 1 px/module, scale by an integer factor without smoothing.
    private func qrImage(_ text: String, side: CGFloat) -> NSImage? {
        guard let f = CIFilter(name: "CIQRCodeGenerator") else { return nil }
        f.setValue(Data(text.utf8), forKey: "inputMessage")
        f.setValue("L", forKey: "inputCorrectionLevel")
        guard let out = f.outputImage else { return nil }
        let k = (side / out.extent.width).rounded(.down)
        let scaled = out.transformed(by: CGAffineTransform(scaleX: k, y: k))
        let rep = NSCIImageRep(ciImage: scaled)
        let img = NSImage(size: rep.size)
        img.addRepresentation(rep)
        return img
    }
}
