import SwiftUI
import UIKit
import AVFoundation
import CoreMedia
import VideoToolbox

/// Hardware-accelerated 60 FPS H.264 Annex-B decoder & compositor backed by AVSampleBufferDisplayLayer.
/// Zero UIImage allocations and zero SwiftUI body re-renders per frame.
final class H264MirrorDecoder {
    static let shared = H264MirrorDecoder()

    weak var displayLayer: AVSampleBufferDisplayLayer? {
        didSet {
            if let layer = displayLayer {
                configureLayer(layer)
                queue.async { [weak self] in
                    guard let self, let cached = self.lastKeyframeData else { return }
                    self.decodeAndEnqueue(cached)
                }
            }
        }
    }

    private let queue = DispatchQueue(label: "com.trrn.relay.mirror.h264", qos: .userInteractive)
    private var formatDesc: CMVideoFormatDescription?
    private var lastSps: Data?
    private var lastPps: Data?
    private var lastKeyframeData: Data?

    private init() {}

    private func configureLayer(_ layer: AVSampleBufferDisplayLayer) {
        layer.videoGravity = .resizeAspect
        layer.backgroundColor = UIColor.black.cgColor
        var timebase: CMTimebase?
        let status = CMTimebaseCreateWithSourceClock(
            allocator: kCFAllocatorDefault,
            sourceClock: CMClockGetHostTimeClock(),
            timebaseOut: &timebase
        )
        if status == noErr, let tb = timebase {
            CMTimebaseSetRate(tb, rate: 1.0)
            layer.controlTimebase = tb
        }
    }

    func reset() {
        queue.async { [weak self] in
            guard let self else { return }
            self.formatDesc = nil
            self.lastSps = nil
            self.lastPps = nil
            self.lastKeyframeData = nil
            DispatchQueue.main.async {
                self.displayLayer?.flushAndRemoveImage()
            }
        }
    }

    func enqueueAnnexBFrame(_ data: Data, isKeyframe: Bool = false) {
        queue.async { [weak self] in
            guard let self else { return }
            if isKeyframe {
                self.lastKeyframeData = data
            }
            self.decodeAndEnqueue(data)
        }
    }

    private func decodeAndEnqueue(_ data: Data) {
        let nals = splitAnnexBNals(data)
        guard !nals.isEmpty else { return }

        var avccData = Data()
        avccData.reserveCapacity(data.count + 16)
        var spsChanged = false
        var ppsChanged = false
        var hasVideoSlice = false

        for nal in nals {
            guard !nal.isEmpty else { continue }
            let nalType = nal[0] & 0x1F
            switch nalType {
            case 7: // SPS
                if lastSps != nal {
                    lastSps = nal
                    spsChanged = true
                }
            case 8: // PPS
                if lastPps != nal {
                    lastPps = nal
                    ppsChanged = true
                }
            case 1, 5: // Non-IDR or IDR slice
                var lenBE = UInt32(nal.count).bigEndian
                withUnsafeBytes(of: &lenBE) { avccData.append(contentsOf: $0) }
                avccData.append(nal)
                hasVideoSlice = true
            default:
                break
            }
        }

        if (spsChanged || ppsChanged || formatDesc == nil),
           let sps = lastSps, let pps = lastPps {
            formatDesc = makeFormatDescription(sps: sps, pps: pps)
        }

        guard hasVideoSlice, let desc = formatDesc, !avccData.isEmpty else { return }

        guard let sampleBuffer = makeSampleBuffer(avccData: avccData, formatDesc: desc) else { return }

        DispatchQueue.main.async { [weak self] in
            guard let layer = self?.displayLayer else { return }
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            if layer.status == .failed {
                layer.flush()
            }
            if layer.isReadyForMoreMediaData {
                layer.enqueue(sampleBuffer)
            } else {
                // Force immediate flush only if severely stalled to keep latency ultra-low
                layer.flush()
                layer.enqueue(sampleBuffer)
            }
            CATransaction.commit()
        }
    }

    private func makeFormatDescription(sps: Data, pps: Data) -> CMVideoFormatDescription? {
        var desc: CMVideoFormatDescription?
        let spsBytes = [UInt8](sps)
        let ppsBytes = [UInt8](pps)
        guard !spsBytes.isEmpty, !ppsBytes.isEmpty else { return nil }
        let status: OSStatus = spsBytes.withUnsafeBufferPointer { spsBuf in
            guard let spsPtr = spsBuf.baseAddress else { return OSStatus(-1) }
            return ppsBytes.withUnsafeBufferPointer { ppsBuf in
                guard let ppsPtr = ppsBuf.baseAddress else { return OSStatus(-1) }
                let pointers: [UnsafePointer<UInt8>] = [spsPtr, ppsPtr]
                let sizes: [Int] = [spsBytes.count, ppsBytes.count]
                return pointers.withUnsafeBufferPointer { ptrBuf in
                    guard let ptrBase = ptrBuf.baseAddress else { return OSStatus(-1) }
                    return sizes.withUnsafeBufferPointer { sizeBuf in
                        guard let sizeBase = sizeBuf.baseAddress else { return OSStatus(-1) }
                        return CMVideoFormatDescriptionCreateFromH264ParameterSets(
                            allocator: kCFAllocatorDefault,
                            parameterSetCount: 2,
                            parameterSetPointers: ptrBase,
                            parameterSetSizes: sizeBase,
                            nalUnitHeaderLength: 4,
                            formatDescriptionOut: &desc
                        )
                    }
                }
            }
        }
        return status == noErr ? desc : nil
    }

    private func makeSampleBuffer(avccData: Data, formatDesc: CMVideoFormatDescription) -> CMSampleBuffer? {
        var blockBuffer: CMBlockBuffer?
        let count = avccData.count
        var status = CMBlockBufferCreateWithMemoryBlock(
            allocator: kCFAllocatorDefault,
            memoryBlock: nil,
            blockLength: count,
            blockAllocator: kCFAllocatorDefault,
            customBlockSource: nil,
            offsetToData: 0,
            dataLength: count,
            flags: 0,
            blockBufferOut: &blockBuffer
        )
        guard status == kCMBlockBufferNoErr, let block = blockBuffer else { return nil }

        status = avccData.withUnsafeBytes { rawBuf in
            guard let base = rawBuf.baseAddress else { return OSStatus(-1) }
            return CMBlockBufferReplaceDataBytes(
                with: base,
                blockBuffer: block,
                offsetIntoDestination: 0,
                dataLength: count
            )
        }
        guard status == kCMBlockBufferNoErr else { return nil }

        var sampleBuffer: CMSampleBuffer?
        var sampleSize = count
        var timing = CMSampleTimingInfo(
            duration: .invalid,
            presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()),
            decodeTimeStamp: .invalid
        )
        status = CMSampleBufferCreateReady(
            allocator: kCFAllocatorDefault,
            dataBuffer: block,
            formatDescription: formatDesc,
            sampleCount: 1,
            sampleTimingEntryCount: 1,
            sampleTimingArray: &timing,
            sampleSizeEntryCount: 1,
            sampleSizeArray: &sampleSize,
            sampleBufferOut: &sampleBuffer
        )
        guard status == noErr, let sb = sampleBuffer else { return nil }

        if let attachments = CMSampleBufferGetSampleAttachmentsArray(sb, createIfNecessary: true),
           CFArrayGetCount(attachments) > 0,
           let rawDict = CFArrayGetValueAtIndex(attachments, 0),
           let displayImmediately = kCFBooleanTrue {
            let dict = Unmanaged<CFMutableDictionary>.fromOpaque(rawDict).takeUnretainedValue()
            CFDictionarySetValue(
                dict,
                Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(),
                Unmanaged.passUnretained(displayImmediately).toOpaque()
            )
        }
        return sb
    }

    private func splitAnnexBNals(_ data: Data) -> [Data] {
        var result: [Data] = []
        let count = data.count
        guard count > 4 else { return result }
        data.withUnsafeBytes { raw in
            guard let ptr = raw.bindMemory(to: UInt8.self).baseAddress else { return }
            var i = 0
            var nalStart = -1
            while i < count - 2 {
                var scLen = 0
                if ptr[i] == 0 && ptr[i + 1] == 0 {
                    if ptr[i + 2] == 1 {
                        scLen = 3
                    } else if i + 3 < count && ptr[i + 2] == 0 && ptr[i + 3] == 1 {
                        scLen = 4
                    }
                }
                if scLen > 0 {
                    if nalStart >= 0 && i > nalStart {
                        result.append(Data(bytes: ptr + nalStart, count: i - nalStart))
                    }
                    nalStart = i + scLen
                    i += scLen
                } else {
                    i += 1
                }
            }
            if nalStart >= 0 && nalStart < count {
                result.append(Data(bytes: ptr + nalStart, count: count - nalStart))
            }
        }
        return result
    }
}

final class H264DisplayUIView: UIView {
    override class var layerClass: AnyClass { AVSampleBufferDisplayLayer.self }

    var sampleBufferLayer: AVSampleBufferDisplayLayer {
        layer as! AVSampleBufferDisplayLayer
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        isUserInteractionEnabled = false
        H264MirrorDecoder.shared.displayLayer = sampleBufferLayer
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }
}

struct H264MirrorRepresentable: UIViewRepresentable {
    func makeUIView(context: Context) -> H264DisplayUIView {
        let v = H264DisplayUIView()
        H264MirrorDecoder.shared.displayLayer = v.sampleBufferLayer
        return v
    }

    func updateUIView(_ uiView: H264DisplayUIView, context: Context) {
        if H264MirrorDecoder.shared.displayLayer !== uiView.sampleBufferLayer {
            H264MirrorDecoder.shared.displayLayer = uiView.sampleBufferLayer
        }
    }
}
