import CGVirtualDisplay
import CoreGraphics
import Foundation

/// A virtual screen sized exactly to the phone. Released (and un-mirrored) on deinit.
final class VirtualDisplay {
    private let display: CGVirtualDisplay
    private let mirroredPhysical: CGDirectDisplayID?
    var id: CGDirectDisplayID { display.displayID }

    /// pixelW/pixelH = phone pixels, scale = backing scale (2 => HiDPI).
    init?(pixelW: Int, pixelH: Int, scale: Int, refreshRate: Int, mirrorMain: Bool) {
        let pointW = pixelW / scale, pointH = pixelH / scale
        let physical = CGMainDisplayID()

        let desc = CGVirtualDisplayDescriptor()
        desc.setDispatchQueue(DispatchQueue.main)
        desc.name = "MacDesk"
        desc.maxPixelsWide = UInt32(pixelW)
        desc.maxPixelsHigh = UInt32(pixelH)
        // ~110 ppi in points; only affects what macOS reports as physical size.
        desc.sizeInMillimeters = CGSize(width: Double(pointW) * 25.4 / 110, height: Double(pointH) * 25.4 / 110)
        desc.vendorID = 0x4D44  // "MD"
        desc.productID = 0x0001
        desc.serialNum = 1

        guard let d = CGVirtualDisplay(descriptor: desc) else { return nil }
        let settings = CGVirtualDisplaySettings()
        settings.hiDPI = scale > 1 ? 1 : 0
        settings.modes = [CGVirtualDisplayMode(width: UInt32(pointW), height: UInt32(pointH), refreshRate: Double(refreshRate))]
        guard d.apply(settings) else { return nil }
        display = d

        // Pick the HiDPI variant (points = pixels/scale) explicitly; macOS may default to the 1x one.
        let opts = [kCGDisplayShowDuplicateLowResolutionModes: kCFBooleanTrue] as CFDictionary
        if let modes = CGDisplayCopyAllDisplayModes(d.displayID, opts) as? [CGDisplayMode],
           let mode = modes.first(where: { $0.width == pointW && $0.pixelWidth == pixelW }) {
            CGDisplaySetDisplayMode(d.displayID, mode, nil)
        }

        // Mirror the real screen into the virtual one so existing windows show up on the phone.
        if mirrorMain, physical != d.displayID {
            Self.configure { CGConfigureDisplayMirrorOfDisplay($0, physical, d.displayID) }
            mirroredPhysical = physical
        } else {
            mirroredPhysical = nil
        }
    }

    deinit {
        if let p = mirroredPhysical {
            Self.configure { CGConfigureDisplayMirrorOfDisplay($0, p, kCGNullDirectDisplay) }
        }
    }

    /// Global-space rect of the virtual display, for mapping normalized touch coords.
    var bounds: CGRect { CGDisplayBounds(id) }

    private static func configure(_ body: (CGDisplayConfigRef?) -> CGError) {
        var cfg: CGDisplayConfigRef?
        guard CGBeginDisplayConfiguration(&cfg) == .success else { return }
        if body(cfg) == .success {
            CGCompleteDisplayConfiguration(cfg, .forSession)
        } else {
            CGCancelDisplayConfiguration(cfg)
        }
    }
}
