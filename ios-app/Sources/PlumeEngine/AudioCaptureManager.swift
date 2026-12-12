import Foundation

#if canImport(AVFoundation)
@preconcurrency import AVFoundation
#endif

/// 实时采集音量事件。
public struct AudioLevelEvent: Equatable, Sendable {
    public let rms: Float
    public let dbfs: Float
    public let peak: Float

    public init(rms: Float, dbfs: Float, peak: Float) {
        self.rms = rms
        self.dbfs = dbfs
        self.peak = peak
    }
}

/// 离线音频文件解码结果（已下混并重采样到 16 kHz 单声道 Float32）。
public struct DecodedAudioFile: Equatable, Sendable {
    public let samples16k: [Float]
    public let sourceSampleRate: Int
    public let sourceChannels: Int
    public let durationSec: Double

    public init(
        samples16k: [Float],
        sourceSampleRate: Int,
        sourceChannels: Int,
        durationSec: Double
    ) {
        self.samples16k = samples16k
        self.sourceSampleRate = sourceSampleRate
        self.sourceChannels = sourceChannels
        self.durationSec = durationSec
    }
}

public enum AudioCaptureError: Error, LocalizedError, Sendable {
    case permissionDenied
    case invalidFormat
    case alreadyRunning
    case engineStartFailed(String)
    case fileReadFailed(String)
    case avFoundationUnavailable

    public var errorDescription: String? {
        switch self {
        case .permissionDenied: return "未获得麦克风录音权限"
        case .invalidFormat: return "无效的音频采集格式"
        case .alreadyRunning: return "录音采集已在运行中"
        case .engineStartFailed(let msg): return "启动音频引擎失败：\(msg)"
        case .fileReadFailed(let msg): return "读取音频文件失败：\(msg)"
        case .avFoundationUnavailable: return "当前平台不支持 AVFoundation"
        }
    }
}

/// 音频采集与离线文件解码抽象（方便 SessionController 与单测解耦）。
public protocol AudioCaptureProtocol: Sendable {
    var isCapturing: Bool { get async }

    func startCapture(
        onSamples16k: @escaping @Sendable ([Float]) -> Void,
        onLevel: (@Sendable (AudioLevelEvent) -> Void)?
    ) async throws

    func stopCapture() async

    func decodeFile(at url: URL) async throws -> DecodedAudioFile
}

/// 基于 `AVAudioEngine`（实时采集）与 `AVAudioFile`（离线解码）的音频管理器，
/// 统一经 `StreamingResampler` 输出 16 kHz 单声道 Float32 流。
public final class AudioCaptureManager: AudioCaptureProtocol, @unchecked Sendable {

    public static let targetSampleRate: Int = 16_000

    private let lock = NSLock()
    private var capturing: Bool = false

    #if canImport(AVFoundation)
    private var engine: AVAudioEngine?
    #endif

    public init() {}

    public var isCapturing: Bool {
        get async {
            lock.withLock { capturing }
        }
    }

    public func startCapture(
        onSamples16k: @escaping @Sendable ([Float]) -> Void,
        onLevel: (@Sendable (AudioLevelEvent) -> Void)? = nil
    ) async throws {
        #if canImport(AVFoundation)
        let already = lock.withLock { capturing }
        if already {
            throw AudioCaptureError.alreadyRunning
        }

        #if os(iOS)
        let granted = await requestRecordPermission()
        guard granted else {
            throw AudioCaptureError.permissionDenied
        }
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(.record, mode: .measurement, options: [])
        try session.setActive(true, options: [])
        #endif

        let audioEngine = AVAudioEngine()
        let inputNode = audioEngine.inputNode
        let inputFormat = inputNode.outputFormat(forBus: 0)
        let sourceRate = Int(inputFormat.sampleRate.rounded())
        guard sourceRate > 0, inputFormat.channelCount > 0 else {
            throw AudioCaptureError.invalidFormat
        }

        let resampler = StreamingResampler(fromRate: sourceRate, toRate: Self.targetSampleRate)
        inputNode.removeTap(onBus: 0)
        inputNode.installTap(onBus: 0, bufferSize: 4096, format: inputFormat) { buffer, _ in
            let mono16k = Self.convertBufferTo16kMono(buffer, resampler: resampler)
            guard !mono16k.isEmpty else { return }
            if let onLevel {
                let event = AudioLevelEvent(
                    rms: AudioDSP.rms(mono16k),
                    dbfs: AudioDSP.dbfs(mono16k),
                    peak: AudioDSP.peak(mono16k)
                )
                onLevel(event)
            }
            onSamples16k(mono16k)
        }

        do {
            audioEngine.prepare()
            try audioEngine.start()
        } catch {
            inputNode.removeTap(onBus: 0)
            throw AudioCaptureError.engineStartFailed(error.localizedDescription)
        }

        lock.withLock {
            self.engine = audioEngine
            self.capturing = true
        }
        #else
        throw AudioCaptureError.avFoundationUnavailable
        #endif
    }

    public func stopCapture() async {
        #if canImport(AVFoundation)
        let activeEngine: AVAudioEngine? = lock.withLock {
            let e = self.engine
            self.engine = nil
            self.capturing = false
            return e
        }
        if let activeEngine {
            activeEngine.inputNode.removeTap(onBus: 0)
            activeEngine.stop()
        }
        #if os(iOS)
        try? AVAudioSession.sharedInstance().setActive(false, options: [.notifyOthersOnDeactivation])
        #endif
        #else
        lock.withLock { self.capturing = false }
        #endif
    }

    public func decodeFile(at url: URL) async throws -> DecodedAudioFile {
        #if canImport(AVFoundation)
        return try await Task.detached(priority: .userInitiated) {
            try Self.decodeFileSync(at: url)
        }.value
        #else
        throw AudioCaptureError.avFoundationUnavailable
        #endif
    }

    #if canImport(AVFoundation)
    private static func decodeFileSync(at url: URL) throws -> DecodedAudioFile {
        let file: AVAudioFile
        do {
            file = try AVAudioFile(forReading: url)
        } catch {
            throw AudioCaptureError.fileReadFailed(error.localizedDescription)
        }

        let format = file.processingFormat
        let sourceRate = Int(format.sampleRate.rounded())
        let sourceChannels = Int(format.channelCount)
        guard sourceRate > 0, sourceChannels > 0 else {
            throw AudioCaptureError.invalidFormat
        }

        let chunkFrames: AVAudioFrameCount = 8192
        guard let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: chunkFrames) else {
            throw AudioCaptureError.invalidFormat
        }

        let resampler = StreamingResampler(fromRate: sourceRate, toRate: targetSampleRate)
        var samples16k: [Float] = []
        let expectedFrames = max(0, Int(file.length))
        if expectedFrames > 0 {
            let estOut = Int(Double(expectedFrames) * Double(targetSampleRate) / Double(sourceRate)) + 16
            samples16k.reserveCapacity(estOut)
        }

        while true {
            do {
                buffer.frameLength = 0
                try file.read(into: buffer, frameCount: chunkFrames)
            } catch {
                throw AudioCaptureError.fileReadFailed(error.localizedDescription)
            }
            if buffer.frameLength == 0 { break }
            let outChunk = convertBufferTo16kMono(buffer, resampler: resampler)
            if !outChunk.isEmpty {
                samples16k.append(contentsOf: outChunk)
            }
        }

        return DecodedAudioFile(
            samples16k: samples16k,
            sourceSampleRate: sourceRate,
            sourceChannels: sourceChannels,
            durationSec: Double(samples16k.count) / Double(targetSampleRate)
        )
    }

    /// 将 `AVAudioPCMBuffer`（支持 Float32 / Int16、交织或 Planar 多声道）下混并重采样至 16 kHz mono。
    public static func convertBufferTo16kMono(
        _ buffer: AVAudioPCMBuffer,
        resampler: StreamingResampler
    ) -> [Float] {
        let frames = Int(buffer.frameLength)
        guard frames > 0 else { return [] }
        let format = buffer.format
        let channels = max(1, Int(format.channelCount))
        let mono: [Float]

        switch format.commonFormat {
        case .pcmFormatFloat32:
            guard let floatData = buffer.floatChannelData else { return [] }
            if format.isInterleaved {
                let total = frames * channels
                let buf = UnsafeBufferPointer(start: floatData[0], count: total)
                mono = AudioDSP.downmixToMono(Array(buf), channels: channels)
            } else if channels == 1 {
                let buf = UnsafeBufferPointer(start: floatData[0], count: frames)
                mono = Array(buf)
            } else {
                var planar: [[Float]] = []
                planar.reserveCapacity(channels)
                for ch in 0 ..< channels {
                    let buf = UnsafeBufferPointer(start: floatData[ch], count: frames)
                    planar.append(Array(buf))
                }
                mono = AudioDSP.downmixPlanarToMono(planar)
            }
        case .pcmFormatInt16:
            guard let int16Data = buffer.int16ChannelData else { return [] }
            if format.isInterleaved {
                let total = frames * channels
                let buf = UnsafeBufferPointer(start: int16Data[0], count: total)
                let floats = buf.map { Float($0) / 32768.0 }
                mono = AudioDSP.downmixToMono(floats, channels: channels)
            } else if channels == 1 {
                let buf = UnsafeBufferPointer(start: int16Data[0], count: frames)
                mono = buf.map { Float($0) / 32768.0 }
            } else {
                var planar: [[Float]] = []
                planar.reserveCapacity(channels)
                for ch in 0 ..< channels {
                    let buf = UnsafeBufferPointer(start: int16Data[ch], count: frames)
                    planar.append(buf.map { Float($0) / 32768.0 })
                }
                mono = AudioDSP.downmixPlanarToMono(planar)
            }
        default:
            return []
        }

        return resampler.process(mono)
    }

    #if os(iOS)
    private func requestRecordPermission() async -> Bool {
        await withCheckedContinuation { continuation in
            AVAudioSession.sharedInstance().requestRecordPermission { allowed in
                continuation.resume(returning: allowed)
            }
        }
    }
    #endif
    #endif
}

private extension NSLock {
    func withLock<T>(_ body: () throws -> T) rethrows -> T {
        lock()
        defer { unlock() }
        return try body()
    }
}
