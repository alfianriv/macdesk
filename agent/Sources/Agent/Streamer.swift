import CoreMedia
import Foundation
import ScreenCaptureKit
import VideoToolbox

/// ScreenCaptureKit -> VideoToolbox H.264 (low-latency) -> Annex-B packets.
/// Packet flags: bit0 = codec config (SPS/PPS), bit1 = keyframe.
final class Streamer: NSObject, SCStreamOutput {
    enum Flag { static let config: UInt8 = 1, key: UInt8 = 2 }

    private let displayID: CGDirectDisplayID
    private let width: Int, height: Int
    private let queue = DispatchQueue(label: "macdesk.stream")
    private let send: (UInt8, Data) -> Void
    private var stream: SCStream?
    private var encoder: VTCompressionSession?
    /// Set by the session when it had to drop frames; next frame is forced to a keyframe.
    var forceKeyframe = false

    init(displayID: CGDirectDisplayID, width: Int, height: Int, send: @escaping (UInt8, Data) -> Void) {
        self.displayID = displayID
        self.width = width
        self.height = height
        self.send = send
    }

    func start() async throws {
        // A freshly created virtual display takes a moment to show up in ScreenCaptureKit.
        var scDisplay: SCDisplay?
        for _ in 0..<30 {
            let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
            scDisplay = content.displays.first { $0.displayID == displayID }
            if scDisplay != nil { break }
            try await Task.sleep(nanoseconds: 100_000_000)
        }
        guard let scDisplay else { throw NSError(domain: "macdesk", code: 1, userInfo: [NSLocalizedDescriptionKey: "display not found in ScreenCaptureKit"]) }

        try makeEncoder()

        let cfg = SCStreamConfiguration()
        cfg.width = width
        cfg.height = height
        cfg.minimumFrameInterval = CMTime(value: 1, timescale: 60)
        cfg.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        cfg.showsCursor = true
        cfg.queueDepth = 3

        let s = SCStream(filter: SCContentFilter(display: scDisplay, excludingWindows: []), configuration: cfg, delegate: nil)
        try s.addStreamOutput(self, type: .screen, sampleHandlerQueue: queue)
        try await s.startCapture()
        stream = s
    }

    func stop() {
        stream?.stopCapture { _ in }
        stream = nil
        if let e = encoder { VTCompressionSessionInvalidate(e) }
        encoder = nil
    }

    private func makeEncoder() throws {
        var session: VTCompressionSession?
        let spec = [kVTVideoEncoderSpecification_EnableLowLatencyRateControl: kCFBooleanTrue] as CFDictionary
        let status = VTCompressionSessionCreate(
            allocator: nil, width: Int32(width), height: Int32(height), codecType: kCMVideoCodecType_H264,
            encoderSpecification: spec, imageBufferAttributes: nil, compressedDataAllocator: nil,
            outputCallback: nil, refcon: nil, compressionSessionOut: &session)
        guard status == noErr, let session else { throw NSError(domain: "macdesk", code: Int(status)) }

        let props: [CFString: CFTypeRef] = [
            kVTCompressionPropertyKey_RealTime: kCFBooleanTrue,
            kVTCompressionPropertyKey_AllowFrameReordering: kCFBooleanFalse,
            kVTCompressionPropertyKey_ProfileLevel: kVTProfileLevel_H264_High_AutoLevel,
            kVTCompressionPropertyKey_AverageBitRate: NSNumber(value: 15_000_000),
            kVTCompressionPropertyKey_ExpectedFrameRate: NSNumber(value: 60),
            // Screen content is mostly static; keyframes are forced on demand instead.
            kVTCompressionPropertyKey_MaxKeyFrameInterval: NSNumber(value: 600),
        ]
        for (k, v) in props { VTSessionSetProperty(session, key: k, value: v) }
        VTCompressionSessionPrepareToEncodeFrames(session)
        encoder = session
    }

    func stream(_ stream: SCStream, didOutputSampleBuffer sb: CMSampleBuffer, of type: SCStreamOutputType) {
        guard type == .screen, sb.isValid, let encoder,
              let info = (CMSampleBufferGetSampleAttachmentsArray(sb, createIfNecessary: false) as? [[SCStreamFrameInfo: Any]])?.first,
              let raw = info[.status] as? Int, SCFrameStatus(rawValue: raw) == .complete,
              let pixels = CMSampleBufferGetImageBuffer(sb)
        else { return }  // idle frames (nothing changed) are skipped

        var frameProps: CFDictionary?
        if forceKeyframe {
            forceKeyframe = false
            frameProps = [kVTEncodeFrameOptionKey_ForceKeyFrame: kCFBooleanTrue] as CFDictionary
        }
        VTCompressionSessionEncodeFrame(encoder, imageBuffer: pixels, presentationTimeStamp: sb.presentationTimeStamp,
                                        duration: .invalid, frameProperties: frameProps, infoFlagsOut: nil) { [weak self] status, _, out in
            guard status == noErr, let out else { return }
            self?.queue.async { self?.emit(out) }
        }
    }

    private func emit(_ sb: CMSampleBuffer) {
        let notSync = (CMSampleBufferGetSampleAttachmentsArray(sb, createIfNecessary: false) as? [[CFString: Any]])?
            .first?[kCMSampleAttachmentKey_NotSync] as? Bool ?? false
        let isKey = !notSync
        let startCode: [UInt8] = [0, 0, 0, 1]

        if isKey, let fmt = CMSampleBufferGetFormatDescription(sb) {
            var count = 0
            CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fmt, parameterSetIndex: 0, parameterSetPointerOut: nil,
                                                               parameterSetSizeOut: nil, parameterSetCountOut: &count, nalUnitHeaderLengthOut: nil)
            var config = Data()
            for i in 0..<count {
                var ptr: UnsafePointer<UInt8>?
                var size = 0
                CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fmt, parameterSetIndex: i, parameterSetPointerOut: &ptr,
                                                                   parameterSetSizeOut: &size, parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil)
                if let ptr { config.append(contentsOf: startCode); config.append(ptr, count: size) }
            }
            send(Flag.config, config)
        }

        guard let block = CMSampleBufferGetDataBuffer(sb) else { return }
        var data = Data(count: CMBlockBufferGetDataLength(block))
        data.withUnsafeMutableBytes { _ = CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: $0.count, destination: $0.baseAddress!) }

        // AVCC (4-byte big-endian lengths) -> Annex-B (start codes), in place.
        var i = 0
        while i + 4 <= data.count {
            let len = Int(data[i]) << 24 | Int(data[i + 1]) << 16 | Int(data[i + 2]) << 8 | Int(data[i + 3])
            data.replaceSubrange(i..<i + 4, with: startCode)
            i += 4 + len
        }
        send(isKey ? Flag.key : 0, data)
    }
}
