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

/// 系统音频会话事件（供上层暂停/恢复/结束录音）。
public enum AudioCaptureEvent: Equatable, Sendable {
    case interrupted
    case interruptionEnded(shouldResume: Bool)
    case routeChanged
    case mediaServicesReset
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

    func setEventHandler(_ handler: (@Sendable (AudioCaptureEvent) -> Void)?)
}

public extension AudioCaptureProtocol {
    func setEventHandler(_ handler: (@Sendable (AudioCaptureEvent) -> Void)?) {}
}

/// 基于 `AVAudioEngine`（实时采集）与 `AVAudioFile`（离线解码）的音频管理器，
/// 统一经 `StreamingResampler` 输出 16 kHz 单声道 Float32 流。
public final class AudioCaptureManager: AudioCaptureProtocol, @unchecked Sendable {

    public static let targetSampleRate: Int = 16_000

    private enum CaptureState {
        case idle
        case starting(UInt64)
        case running
    }

    private let lock = NSLock()
    private var state: CaptureState = .idle
    private var nextStartToken: UInt64 = 0
    private var cancelStarting: Bool = false
    private var eventHandler: (@Sendable (AudioCaptureEvent) -> Void)?

    #if canImport(AVFoundation)
    private var engine: AVAudioEngine?
    #endif
    #if os(iOS)
    private var sessionObservers: [NSObjectProtocol] = []
    #endif

    public init() {}

    public var isCapturing: Bool {
        get async {
            lock.withLock {
                if case .running = state { return true }
                return false
            }
        }
    }

    public func setEventHandler(_ handler: (@Sendable (AudioCaptureEvent) -> Void)?) {
        lock.withLock { eventHandler = handler }
    }

    public func startCapture(
        onSamples16k: @escaping @Sendable ([Float]) -> Void,
        onLevel: (@Sendable (AudioLevelEvent) -> Void)? = nil
    ) async throws {
        #if canImport(AVFoundation)
        let startToken: UInt64 = try lock.withLock {
            if case .idle = state {
                nextStartToken &+= 1
                cancelStarting = false
                state = .starting(nextStartToken)
                return nextStartToken
            }
            throw AudioCaptureError.alreadyRunning
        }

        var didCommit = false
        var sessionActivated = false
        #if os(iOS)
        var localObservers: [NSObjectProtocol] = []
        #endif
        defer {
            if !didCommit {
                lock.withLock {
                    if case .starting(let activeToken) = state, activeToken == startToken {
                        state = .idle
                        cancelStarting = false
                    }
                }
                #if os(iOS)
                if !localObservers.isEmpty {
                    let center = NotificationCenter.default
                    for observer in localObservers {
                        center.removeObserver(observer)
                    }
                }
                if sessionActivated {
                    try? AVAudioSession.sharedInstance().setActive(
                        false,
                        options: [.notifyOthersOnDeactivation]
                    )
                }
                #endif
            }
        }

        #if os(iOS)
        let granted = await requestRecordPermission()
        try ensureStartNotCancelled(token: startToken)
        guard granted else {
            throw AudioCaptureError.permissionDenied
        }
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(.record, mode: .measurement, options: [])
        try session.setActive(true, options: [])
        sessionActivated = true
        #endif

        try ensureStartNotCancelled(token: startToken)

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

        #if os(iOS)
        localObservers = makeSessionObservers()
        #endif

        do {
            audioEngine.prepare()
            try audioEngine.start()
        } catch {
            inputNode.removeTap(onBus: 0)
            throw AudioCaptureError.engineStartFailed(error.localizedDescription)
        }

        let committed: Bool = lock.withLock {
            guard case .starting(let activeToken) = state,
                  activeToken == startToken,
                  !cancelStarting else {
                return false
            }
            self.engine = audioEngine
            state = .running
            cancelStarting = false
            #if os(iOS)
            self.sessionObservers = localObservers
            #endif
            return true
        }
        guard committed else {
            inputNode.removeTap(onBus: 0)
            audioEngine.stop()
            throw AudioCaptureError.engineStartFailed("启动已取消")
        }
        didCommit = true
        #if os(iOS)
        localObservers = []
        #endif
        #else
        throw AudioCaptureError.avFoundationUnavailable
        #endif
    }

    public func stopCapture() async {
        #if canImport(AVFoundation)
        let activeEngine: AVAudioEngine? = lock.withLock {
            switch state {
            case .starting:
                cancelStarting = true
                return nil
            case .running, .idle:
                cancelStarting = false
                let e = self.engine
                self.engine = nil
                state = .idle
                return e
            }
        }
        #if os(iOS)
        unregisterSessionObservers()
        #endif
        if let activeEngine {
            activeEngine.inputNode.removeTap(onBus: 0)
            activeEngine.stop()
        }
        #if os(iOS)
        try? AVAudioSession.sharedInstance().setActive(false, options: [.notifyOthersOnDeactivation])
        #endif
        #else
        lock.withLock {
            state = .idle
            cancelStarting = false
        }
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

    private func ensureStartNotCancelled(token: UInt64) throws {
        let cancelled: Bool = lock.withLock {
            if case .starting(let activeToken) = state, activeToken == token {
                return cancelStarting
            }
            return true
        }
        if cancelled {
            throw AudioCaptureError.engineStartFailed("启动已取消")
        }
    }

    private func emitEvent(_ event: AudioCaptureEvent) {
        let handler = lock.withLock { eventHandler }
        handler?(event)
    }

    #if os(iOS)
    private func makeSessionObservers() -> [NSObjectProtocol] {
        let center = NotificationCenter.default
        let session = AVAudioSession.sharedInstance()
        var observers: [NSObjectProtocol] = []
        observers.append(
            center.addObserver(
                forName: AVAudioSession.interruptionNotification,
                object: session,
                queue: nil
            ) { [weak self] notification in
                self?.handleInterruption(notification)
            }
        )
        observers.append(
            center.addObserver(
                forName: AVAudioSession.routeChangeNotification,
                object: session,
                queue: nil
            ) { [weak self] notification in
                self?.handleRouteChange(notification)
            }
        )
        observers.append(
            center.addObserver(
                forName: AVAudioSession.mediaServicesWereResetNotification,
                object: session,
                queue: nil
            ) { [weak self] notification in
                self?.handleMediaServicesReset(notification)
            }
        )
        return observers
    }

    private func unregisterSessionObservers() {
        let observers: [NSObjectProtocol] = lock.withLock {
            let current = sessionObservers
            sessionObservers = []
            return current
        }
        guard !observers.isEmpty else { return }
        let center = NotificationCenter.default
        for observer in observers {
            center.removeObserver(observer)
        }
    }

    private func handleInterruption(_ notification: Notification) {
        guard let info = notification.userInfo,
              let rawType = info[AVAudioSessionInterruptionTypeKey] as? UInt,
              let type = AVAudioSession.InterruptionType(rawValue: rawType) else {
            return
        }
        switch type {
        case .began:
            emitEvent(.interrupted)
        case .ended:
            let rawOptions = info[AVAudioSessionInterruptionOptionKey] as? UInt ?? 0
            let options = AVAudioSession.InterruptionOptions(rawValue: rawOptions)
            emitEvent(.interruptionEnded(shouldResume: options.contains(.shouldResume)))
        @unknown default:
            break
        }
    }

    private func handleRouteChange(_ notification: Notification) {
        emitEvent(.routeChanged)
    }

    private func handleMediaServicesReset(_ notification: Notification) {
        Task { [weak self] in
            guard let self else { return }
            await self.stopCapture()
            self.emitEvent(.mediaServicesReset)
        }
    }
    #endif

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
