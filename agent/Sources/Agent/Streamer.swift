import CoreMedia
import Foundation
import ScreenCaptureKit
import VideoToolbox

/// ScreenCaptureKit -> VideoToolbox (HEVC or H.264, low-latency) -> Annex-B packets.
final class Streamer: NSObject, SCStreamOutput {
    enum Codec: String { case hevc, h264 }

    struct Config {
        var width: Int       // encoded size (may be below the display size: "quality" preset)
        var height: Int
        var fps: Int
        var codec: Codec
        var showsCursor: Bool
        var bitrate: Int
        var audio: Bool
    }

    private let displayID: CGDirectDisplayID
    private(set) var config: Config
    private let queue = DispatchQueue(label: "macdesk.stream")
    private let audioQueue = DispatchQueue(label: "macdesk.audio")
    /// 48 kHz stereo s16le interleaved PCM chunks (when config.audio).
    var onAudio: ((Data) -> Void)?
    /// (isConfig, isKey, Annex-B payload)
    private let output: (Bool, Bool, Data) -> Void
    private var stream: SCStream?
    private var encoder: VTCompressionSession?
    private var frames = 0

    /// Set when frames had to be dropped; next frame is forced to a keyframe.
    var forceKeyframe = false

    init(displayID: CGDirectDisplayID, config: Config, output: @escaping (Bool, Bool, Data) -> Void) {
        self.displayID = displayID
        self.config = config
        self.output = output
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

        let cfg = SCStreamConfiguration()
        cfg.width = config.width
        cfg.height = config.height
        cfg.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(config.fps))
        cfg.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        cfg.showsCursor = config.showsCursor
        cfg.queueDepth = 3
        if config.audio {
            // whole-system audio (all apps), not just this display
            cfg.capturesAudio = true
            cfg.sampleRate = 48000
            cfg.channelCount = 2
            cfg.excludesCurrentProcessAudio = true
        }

        let s = SCStream(filter: SCContentFilter(display: scDisplay, excludingWindows: []), configuration: cfg, delegate: nil)
        try s.addStreamOutput(self, type: .screen, sampleHandlerQueue: queue)
        if config.audio { try s.addStreamOutput(self, type: .audio, sampleHandlerQueue: audioQueue) }
        try await s.startCapture()
        stream = s
    }

    func stop() {
        stream?.stopCapture { _ in }
        stream = nil
        if let e = encoder { VTCompressionSessionInvalidate(e) }
        encoder = nil
    }

    func setBitrate(_ bps: Int) {
        config.bitrate = bps
        guard let encoder else { return }
        VTSessionSetProperty(encoder, key: kVTCompressionPropertyKey_AverageBitRate, value: NSNumber(value: bps))
        // cap bursts (keyframes) at 1.5x the average over one second
        VTSessionSetProperty(encoder, key: kVTCompressionPropertyKey_DataRateLimits, value: [NSNumber(value: bps * 3 / 16), NSNumber(value: 1)] as CFArray)
    }

    /// Encoded frames since the last call.
    func takeFrameCount() -> Int { queue.sync { defer { frames = 0 }; return frames } }

    /// Creates the encoder (call before start). Picks the codec actually used: see `config.codec`.
    func prepare() throws {
        // HEVC first if asked; fall back to H.264 when this Mac can't do low-latency HEVC.
        for codec in config.codec == .hevc ? [Codec.hevc, .h264] : [.h264] {
            var session: VTCompressionSession?
            let spec = [kVTVideoEncoderSpecification_EnableLowLatencyRateControl: kCFBooleanTrue] as CFDictionary
            let status = VTCompressionSessionCreate(
                allocator: nil, width: Int32(config.width), height: Int32(config.height),
                codecType: codec == .hevc ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264,
                encoderSpecification: spec, imageBufferAttributes: nil, compressedDataAllocator: nil,
                outputCallback: nil, refcon: nil, compressionSessionOut: &session)
            guard status == noErr, let session else { continue }

            let props: [CFString: CFTypeRef] = [
                kVTCompressionPropertyKey_RealTime: kCFBooleanTrue,
                kVTCompressionPropertyKey_AllowFrameReordering: kCFBooleanFalse,
                kVTCompressionPropertyKey_ProfileLevel: codec == .hevc ? kVTProfileLevel_HEVC_Main_AutoLevel : kVTProfileLevel_H264_High_AutoLevel,
                kVTCompressionPropertyKey_ExpectedFrameRate: NSNumber(value: config.fps),
                // Screen content is mostly static; keyframes are forced on demand instead.
                kVTCompressionPropertyKey_MaxKeyFrameInterval: NSNumber(value: 600),
            ]
            for (k, v) in props { VTSessionSetProperty(session, key: k, value: v) }
            VTCompressionSessionPrepareToEncodeFrames(session)
            encoder = session
            config.codec = codec
            setBitrate(config.bitrate)
            return
        }
        throw NSError(domain: "macdesk", code: 2, userInfo: [NSLocalizedDescriptionKey: "no usable video encoder"])
    }

    func stream(_ stream: SCStream, didOutputSampleBuffer sb: CMSampleBuffer, of type: SCStreamOutputType) {
        if type == .audio { return emitAudio(sb) }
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
        frames += 1
        let notSync = (CMSampleBufferGetSampleAttachmentsArray(sb, createIfNecessary: false) as? [[CFString: Any]])?
            .first?[kCMSampleAttachmentKey_NotSync] as? Bool ?? false
        let isKey = !notSync

        if isKey, let fmt = CMSampleBufferGetFormatDescription(sb) {
            output(true, false, parameterSets(fmt))
        }

        guard let block = CMSampleBufferGetDataBuffer(sb) else { return }
        var data = Data(count: CMBlockBufferGetDataLength(block))
        data.withUnsafeMutableBytes { _ = CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: $0.count, destination: $0.baseAddress!) }

        // AVCC/HVCC (4-byte big-endian lengths) -> Annex-B (start codes), in place.
        var i = 0
        while i + 4 <= data.count {
            let len = Int(data[i]) << 24 | Int(data[i + 1]) << 16 | Int(data[i + 2]) << 8 | Int(data[i + 3])
            data.replaceSubrange(i..<i + 4, with: Self.startCode)
            i += 4 + len
        }
        output(false, isKey, data)
    }

    /// Float32 (interleaved or planar) -> s16le interleaved stereo.
    // ponytail: raw PCM is ~1.5 Mbps; switch to Opus/AAC if audio bandwidth ever matters next to video
    private func emitAudio(_ sb: CMSampleBuffer) {
        guard let onAudio, sb.isValid,
              let fmt = CMSampleBufferGetFormatDescription(sb),
              let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(fmt)?.pointee,
              asbd.mFormatID == kAudioFormatLinearPCM, asbd.mFormatFlags & kAudioFormatFlagIsFloat != 0, asbd.mBitsPerChannel == 32
        else { return }
        let frames = CMSampleBufferGetNumSamples(sb)
        let channels = Int(asbd.mChannelsPerFrame)
        let planar = asbd.mFormatFlags & kAudioFormatFlagIsNonInterleaved != 0
        guard frames > 0, channels > 0 else { return }

        var out = Data(count: frames * 4)
        try? sb.withAudioBufferList { abl, _ in
            out.withUnsafeMutableBytes { raw in
                let dst = raw.bindMemory(to: Int16.self)
                for c in 0..<2 {
                    let src = min(c, channels - 1)  // mono source -> both channels
                    for f in 0..<frames {
                        let sample: Float = planar
                            ? abl[src].mData!.assumingMemoryBound(to: Float.self)[f]
                            : abl[0].mData!.assumingMemoryBound(to: Float.self)[f * channels + src]
                        dst[f * 2 + c] = Int16(max(-1, min(1, sample)) * 32767).littleEndian
                    }
                }
            }
        }
        onAudio(out)
    }

    /// SPS/PPS (H.264) or VPS/SPS/PPS (HEVC) as Annex-B.
    private func parameterSets(_ fmt: CMFormatDescription) -> Data {
        let hevc = config.codec == .hevc
        func get(_ i: Int, _ ptr: UnsafeMutablePointer<UnsafePointer<UInt8>?>?, _ size: UnsafeMutablePointer<Int>?, _ count: UnsafeMutablePointer<Int>?) {
            if hevc {
                CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(fmt, parameterSetIndex: i, parameterSetPointerOut: ptr, parameterSetSizeOut: size, parameterSetCountOut: count, nalUnitHeaderLengthOut: nil)
            } else {
                CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fmt, parameterSetIndex: i, parameterSetPointerOut: ptr, parameterSetSizeOut: size, parameterSetCountOut: count, nalUnitHeaderLengthOut: nil)
            }
        }
        var count = 0
        get(0, nil, nil, &count)
        var out = Data()
        for i in 0..<count {
            var ptr: UnsafePointer<UInt8>?
            var size = 0
            get(i, &ptr, &size, nil)
            if let ptr { out.append(contentsOf: Self.startCode); out.append(ptr, count: size) }
        }
        return out
    }

    private static let startCode: [UInt8] = [0, 0, 0, 1]
}
