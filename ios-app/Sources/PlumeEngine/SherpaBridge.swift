import Foundation
import PlumeCore

// MARK: - 引擎协议与结果类型

/// 单次离线推理结果：文本、耗时（ms）、模型上报的语种码（如支持）。
public struct TranscriptionResult: Equatable, Sendable {
    public let text: String
    public let inferMs: Int64
    public let detectedLang: String

    public init(text: String, inferMs: Int64, detectedLang: String = "") {
        self.text = text
        self.inferMs = inferMs
        self.detectedLang = detectedLang
    }
}

/// 单次在线流式推理结果：当前累积文本、是否命中端点、本次步进耗时（ms）。
public struct OnlineStepResult: Equatable, Sendable {
    public let text: String
    public let isEndpoint: Bool
    public let inferMs: Int64

    public init(text: String, isEndpoint: Bool, inferMs: Int64) {
        self.text = text
        self.isEndpoint = isEndpoint
        self.inferMs = inferMs
    }
}

/// 加载 ASR 引擎的完整配置。
public struct AsrEngineConfig: Equatable, Sendable {
    public let modelId: String
    public let kind: ModelKind
    public let modelsDirectory: URL
    public let threads: Int
    public let language: String
    public let hotwords: String

    public init(
        modelId: String,
        kind: ModelKind,
        modelsDirectory: URL,
        threads: Int = 4,
        language: String = "",
        hotwords: String = ""
    ) {
        self.modelId = modelId
        self.kind = kind
        self.modelsDirectory = modelsDirectory
        self.threads = threads
        self.language = language
        self.hotwords = hotwords
    }
}

/// 加载说话人分离引擎的配置。
public struct DiarizerConfig: Equatable, Sendable {
    public let modelsDirectory: URL
    public let threads: Int
    public let numClusters: Int
    public let threshold: Float
    public let minDurationOn: Float
    public let minDurationOff: Float

    public init(
        modelsDirectory: URL,
        threads: Int = 2,
        numClusters: Int = 0,
        threshold: Float = 0.5,
        minDurationOn: Float = 0.3,
        minDurationOff: Float = 0.5
    ) {
        self.modelsDirectory = modelsDirectory
        self.threads = threads
        self.numClusters = numClusters
        self.threshold = threshold
        self.minDurationOn = minDurationOn
        self.minDurationOff = minDurationOff
    }
}

public enum SherpaEngineError: Error, LocalizedError, Sendable {
    case modelNotInstalled(String)
    case modelLoadFailed(String)
    case notLoaded
    case nativeLibraryUnavailable
    case diarizationFailed(String)

    public var errorDescription: String? {
        switch self {
        case .modelNotInstalled(let msg): return "模型未安装或缺少文件：\(msg)"
        case .modelLoadFailed(let msg): return "模型加载失败：\(msg)"
        case .notLoaded: return "识别引擎尚未加载模型"
        case .nativeLibraryUnavailable: return "当前构建未包含 sherpa-onnx XCFramework（使用占位实现）"
        case .diarizationFailed(let msg): return "说话人分离失败：\(msg)"
        }
    }
}

/// ASR 推理引擎统一抽象（真实 sherpa-onnx C 桥与无 framework 兜底实现均遵循此协议）。
public protocol AsrEngineProtocol: Sendable {
    var isLoaded: Bool { get async }
    var isStreaming: Bool { get async }
    var loadedModelId: String? { get async }

    func load(config: AsrEngineConfig) async throws
    func transcribe(samples16k: [Float], languageOverride: String?) async throws -> TranscriptionResult
    func stepStreaming(samples16k: [Float]) async throws -> OnlineStepResult
    func flushStreaming() async throws -> TranscriptionResult
    func resetStreaming() async
    func unload() async
}

public extension AsrEngineProtocol {
    func transcribe(samples16k: [Float]) async throws -> TranscriptionResult {
        try await transcribe(samples16k: samples16k, languageOverride: nil)
    }
}

/// 说话人分离推理引擎统一抽象。
public protocol DiarizerEngineProtocol: Sendable {
    var isLoaded: Bool { get async }

    func load(config: DiarizerConfig) async throws
    func diarize(
        samples16k: [Float],
        onProgress: (@Sendable (Int, Int) -> Void)?
    ) async throws -> [DiarizationSegment]
    func unload() async
}

public extension DiarizerEngineProtocol {
    func diarize(samples16k: [Float]) async throws -> [DiarizationSegment] {
        try await diarize(samples16k: samples16k, onProgress: nil)
    }
}

// MARK: - 模型路径与语言策略辅助

public enum SherpaModelPaths: Sendable {

    public static let diarizationSegDir = "sherpa-onnx-pyannote-segmentation-3-0"
    public static let diarizationEmbFile = "3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx"

    public struct StreamingFiles: Equatable, Sendable {
        public let encoder: URL
        public let decoder: URL
        public let joiner: URL
        public let tokens: URL
    }

    public struct DiarizationFiles: Equatable, Sendable {
        public let segmentationModel: URL
        public let embeddingModel: URL
    }

    public static func resolveAsrModelDirectory(
        modelId: String,
        in modelsRoot: URL
    ) -> URL? {
        let spec = ModelSpecs.byId(modelId)
        let fm = FileManager.default
        for dirName in spec.dirNames {
            let candidate = modelsRoot.appendingPathComponent(dirName, isDirectory: true)
            var isDir: ObjCBool = false
            guard fm.fileExists(atPath: candidate.path, isDirectory: &isDir), isDir.boolValue else {
                continue
            }
            let exactOk = spec.required.allSatisfy { name in
                let target = candidate.appendingPathComponent(name)
                var subIsDir: ObjCBool = false
                guard fm.fileExists(atPath: target.path, isDirectory: &subIsDir) else {
                    return false
                }
                if subIsDir.boolValue { return true }
                let attrs = try? fm.attributesOfItem(atPath: target.path)
                let size = (attrs?[.size] as? NSNumber)?.int64Value ?? 0
                return size > 0
            }
            if exactOk { return candidate }
            if spec.streaming, resolveStreamingFiles(in: candidate) != nil {
                return candidate
            }
        }
        return nil
    }

    public static func resolveStreamingFiles(in directory: URL) -> StreamingFiles? {
        let fm = FileManager.default
        let tokens = directory.appendingPathComponent("tokens.txt")
        guard nonEmptyFile(tokens, fm: fm) else { return nil }
        guard let entries = try? fm.contentsOfDirectory(
            at: directory,
            includingPropertiesForKeys: [.fileSizeKey, .isRegularFileKey],
            options: [.skipsHiddenFiles]
        ) else {
            return nil
        }
        let nonEmptyOnnx = entries.filter { url in
            url.pathExtension == "onnx" && nonEmptyFile(url, fm: fm)
        }

        func pick(prefix: String, preferred: String) -> URL? {
            let exact = directory.appendingPathComponent(preferred)
            if nonEmptyFile(exact, fm: fm) { return exact }
            return nonEmptyOnnx
                .filter { $0.lastPathComponent.hasPrefix(prefix) }
                .sorted { lhs, rhs in
                    let lInt8 = lhs.lastPathComponent.hasSuffix(".int8.onnx")
                    let rInt8 = rhs.lastPathComponent.hasSuffix(".int8.onnx")
                    if lInt8 != rInt8 { return lInt8 }
                    return lhs.lastPathComponent < rhs.lastPathComponent
                }
                .first
        }

        guard let encoder = pick(prefix: "encoder", preferred: "encoder-epoch-99-avg-1.int8.onnx"),
              let decoder = pick(prefix: "decoder", preferred: "decoder-epoch-99-avg-1.int8.onnx"),
              let joiner = pick(prefix: "joiner", preferred: "joiner-epoch-99-avg-1.int8.onnx") else {
            return nil
        }
        return StreamingFiles(encoder: encoder, decoder: decoder, joiner: joiner, tokens: tokens)
    }

    public static func resolveDiarizationFiles(in modelsRoot: URL) -> DiarizationFiles? {
        let fm = FileManager.default
        let roots = [
            modelsRoot.appendingPathComponent("diarization", isDirectory: true),
            modelsRoot
        ]

        var segURL: URL?
        for root in roots {
            let segDir = root.appendingPathComponent(diarizationSegDir, isDirectory: true)
            for name in ["model.onnx", "model.int8.onnx"] {
                let candidate = segDir.appendingPathComponent(name)
                if nonEmptyFile(candidate, fm: fm) {
                    segURL = candidate
                    break
                }
            }
            if segURL != nil { break }
        }
        guard let segmentation = segURL else { return nil }

        var embURL: URL?
        for root in roots {
            let candidate = root.appendingPathComponent(diarizationEmbFile)
            if nonEmptyFile(candidate, fm: fm) {
                embURL = candidate
                break
            }
        }
        guard let embedding = embURL else { return nil }

        return DiarizationFiles(segmentationModel: segmentation, embeddingModel: embedding)
    }

    /// 构建期语言参数（对齐 Android `SherpaEngine.buildTimeLanguage`）。
    public static func buildTimeLanguage(kind: ModelKind, language: String) -> String {
        switch kind {
        case .whisper, .qwen, .zipformerStream:
            return ""
        case .cohere, .canary:
            let trimmed = language.trimmingCharacters(in: .whitespacesAndNewlines)
            return trimmed.isEmpty ? "fr" : trimmed
        }
    }

    /// 单次推理写进 stream option 的语言参数；`nil` 表示不写。
    public static func resolveLanguageOption(
        kind: ModelKind,
        configuredLanguage: String,
        languageOverride: String?
    ) -> String? {
        guard kind == .cohere || kind == .whisper else { return nil }
        let chosen = (languageOverride ?? configuredLanguage).trimmingCharacters(in: .whitespacesAndNewlines)
        if kind == .cohere {
            let fallback = configuredLanguage.trimmingCharacters(in: .whitespacesAndNewlines)
            let effective = chosen.isEmpty ? fallback : chosen
            return effective.isEmpty ? nil : effective
        }
        return chosen
    }

    private static func nonEmptyFile(_ url: URL, fm: FileManager) -> Bool {
        var isDir: ObjCBool = false
        guard fm.fileExists(atPath: url.path, isDirectory: &isDir), !isDir.boolValue else {
            return false
        }
        let attrs = try? fm.attributesOfItem(atPath: url.path)
        let size = (attrs?[.size] as? NSNumber)?.int64Value ?? 0
        return size > 0
    }
}

// MARK: - 无 XCFramework 兜底实现（同时供单测注入）

/// 占位 ASR 引擎：在尚未引入 `sherpa-onnx.xcframework` 或纯测试场景下提供干净的异步状态与可控返回。
public actor StubAsrEngine: AsrEngineProtocol {
    public private(set) var isLoaded: Bool = false
    public private(set) var isStreaming: Bool = false
    public private(set) var loadedModelId: String? = nil
    public private(set) var lastConfig: AsrEngineConfig? = nil

    private var cannedText: String
    private var cannedLang: String
    private var shouldFailLoad: Bool

    public init(
        cannedText: String = "",
        cannedLang: String = "",
        shouldFailLoad: Bool = false
    ) {
        self.cannedText = cannedText
        self.cannedLang = cannedLang
        self.shouldFailLoad = shouldFailLoad
    }

    public func setCannedResponse(text: String, lang: String = "") {
        self.cannedText = text
        self.cannedLang = lang
    }

    public func load(config: AsrEngineConfig) async throws {
        if shouldFailLoad {
            throw SherpaEngineError.modelLoadFailed("stub configured to fail")
        }
        lastConfig = config
        loadedModelId = config.modelId
        isStreaming = (config.kind == .zipformerStream)
        isLoaded = true
    }

    public func transcribe(
        samples16k: [Float],
        languageOverride: String?
    ) async throws -> TranscriptionResult {
        guard isLoaded else { throw SherpaEngineError.notLoaded }
        guard !samples16k.isEmpty else {
            return TranscriptionResult(text: "", inferMs: 0, detectedLang: "")
        }
        let lang = languageOverride?.isEmpty == false ? (languageOverride ?? "") : cannedLang
        return TranscriptionResult(text: cannedText, inferMs: 12, detectedLang: lang)
    }

    public func stepStreaming(samples16k: [Float]) async throws -> OnlineStepResult {
        guard isLoaded else { throw SherpaEngineError.notLoaded }
        guard !samples16k.isEmpty else {
            return OnlineStepResult(text: "", isEndpoint: false, inferMs: 0)
        }
        return OnlineStepResult(text: cannedText, isEndpoint: false, inferMs: 5)
    }

    public func flushStreaming() async throws -> TranscriptionResult {
        guard isLoaded else { throw SherpaEngineError.notLoaded }
        return TranscriptionResult(text: cannedText, inferMs: 5, detectedLang: cannedLang)
    }

    public func resetStreaming() async {}

    public func unload() async {
        isLoaded = false
        isStreaming = false
        loadedModelId = nil
        lastConfig = nil
    }
}

/// 占位说话人分离引擎：可预设返回片段以便端到端测试。
public actor StubDiarizerEngine: DiarizerEngineProtocol {
    public private(set) var isLoaded: Bool = false
    public private(set) var lastConfig: DiarizerConfig? = nil

    private var presetSegments: [DiarizationSegment]
    private var shouldFailLoad: Bool

    public init(
        segments: [DiarizationSegment] = [],
        shouldFailLoad: Bool = false
    ) {
        self.presetSegments = segments
        self.shouldFailLoad = shouldFailLoad
    }

    public func setPresetSegments(_ segments: [DiarizationSegment]) {
        self.presetSegments = segments
    }

    public func load(config: DiarizerConfig) async throws {
        if shouldFailLoad {
            throw SherpaEngineError.modelLoadFailed("stub diarizer configured to fail")
        }
        lastConfig = config
        isLoaded = true
    }

    public func diarize(
        samples16k: [Float],
        onProgress: (@Sendable (Int, Int) -> Void)?
    ) async throws -> [DiarizationSegment] {
        guard isLoaded else { throw SherpaEngineError.notLoaded }
        guard !samples16k.isEmpty else { return [] }
        onProgress?(1, 1)
        return presetSegments.sorted { $0.startSec < $1.startSec }
    }

    public func unload() async {
        isLoaded = false
        lastConfig = nil
    }
}

// MARK: - 原生 sherpa-onnx C API 桥接（仅在集成 XCFramework 时编译）

#if canImport(sherpa_onnx)
import sherpa_onnx

private final class CStringArena {
    private var allocations: [UnsafeMutablePointer<CChar>] = []

    func ptr(_ string: String) -> UnsafePointer<CChar>? {
        guard let dup = strdup(string) else { return nil }
        allocations.append(dup)
        return UnsafePointer(dup)
    }

    deinit {
        for p in allocations {
            free(p)
        }
    }
}

private final class OfflineRecognizerBox: @unchecked Sendable {
    var ptr: OpaquePointer?
    init(_ ptr: OpaquePointer?) { self.ptr = ptr }
    deinit {
        if let ptr { SherpaOnnxDestroyOfflineRecognizer(ptr) }
    }
}

private final class OnlineRecognizerBox: @unchecked Sendable {
    var ptr: OpaquePointer?
    var stream: OpaquePointer?
    init(_ ptr: OpaquePointer?, stream: OpaquePointer?) {
        self.ptr = ptr
        self.stream = stream
    }
    deinit {
        if let stream { SherpaOnnxDestroyOnlineStream(stream) }
        if let ptr { SherpaOnnxDestroyOnlineRecognizer(ptr) }
    }
}

private final class DiarizerHandleBox: @unchecked Sendable {
    var ptr: OpaquePointer?
    init(_ ptr: OpaquePointer?) { self.ptr = ptr }
    deinit {
        if let ptr { SherpaOnnxDestroyOfflineSpeakerDiarization(ptr) }
    }
}

public actor SherpaAsrEngine: AsrEngineProtocol {
    private var offlineBox: OfflineRecognizerBox?
    private var onlineBox: OnlineRecognizerBox?
    private var currentConfig: AsrEngineConfig?

    public var isLoaded: Bool { offlineBox?.ptr != nil || onlineBox?.ptr != nil }
    public var isStreaming: Bool { onlineBox?.ptr != nil }
    public var loadedModelId: String? { currentConfig?.modelId }

    public init() {}

    public func load(config: AsrEngineConfig) async throws {
        guard let modelDir = SherpaModelPaths.resolveAsrModelDirectory(
            modelId: config.modelId,
            in: config.modelsDirectory
        ) else {
            throw SherpaEngineError.modelNotInstalled(config.modelId)
        }

        unloadSync()

        if config.kind == .zipformerStream {
            guard let files = SherpaModelPaths.resolveStreamingFiles(in: modelDir) else {
                throw SherpaEngineError.modelNotInstalled(config.modelId)
            }
            let arena = CStringArena()
            var cCfg = SherpaOnnxOnlineRecognizerConfig()
            cCfg.feat_config.sample_rate = 16000
            cCfg.feat_config.feature_dim = 80
            cCfg.model_config.transducer.encoder = arena.ptr(files.encoder.path)
            cCfg.model_config.transducer.decoder = arena.ptr(files.decoder.path)
            cCfg.model_config.transducer.joiner = arena.ptr(files.joiner.path)
            cCfg.model_config.tokens = arena.ptr(files.tokens.path)
            cCfg.model_config.num_threads = Int32(max(1, min(config.threads, 8)))
            cCfg.model_config.debug = 0
            cCfg.model_config.provider = arena.ptr("cpu")
            cCfg.decoding_method = arena.ptr("greedy_search")
            cCfg.max_active_paths = 4
            cCfg.enable_endpoint = 1
            cCfg.rule1_min_trailing_silence = 2.4
            cCfg.rule2_min_trailing_silence = 1.2
            cCfg.rule3_min_utterance_length = 20.0

            guard let rec = SherpaOnnxCreateOnlineRecognizer(&cCfg) else {
                throw SherpaEngineError.modelLoadFailed(config.modelId)
            }
            guard let stream = SherpaOnnxCreateOnlineStream(rec) else {
                SherpaOnnxDestroyOnlineRecognizer(rec)
                throw SherpaEngineError.modelLoadFailed("\(config.modelId): failed to create online stream")
            }
            onlineBox = OnlineRecognizerBox(rec, stream: stream)
            currentConfig = config
            return
        }

        let arena = CStringArena()
        var cCfg = SherpaOnnxOfflineRecognizerConfig()
        cCfg.feat_config.sample_rate = 16000
        cCfg.feat_config.feature_dim = config.kind == .qwen ? 128 : 80
        cCfg.decoding_method = arena.ptr("greedy_search")
        cCfg.max_active_paths = 4
        cCfg.model_config.num_threads = Int32(max(1, min(config.threads, 8)))
        cCfg.model_config.debug = 0
        cCfg.model_config.provider = arena.ptr("cpu")

        let buildLang = SherpaModelPaths.buildTimeLanguage(kind: config.kind, language: config.language)
        func path(_ name: String) -> String { modelDir.appendingPathComponent(name).path }

        switch config.kind {
        case .cohere:
            cCfg.model_config.cohere_transcribe.encoder = arena.ptr(path("encoder.int8.onnx"))
            cCfg.model_config.cohere_transcribe.decoder = arena.ptr(path("decoder.int8.onnx"))
            cCfg.model_config.cohere_transcribe.language = arena.ptr(buildLang)
            cCfg.model_config.cohere_transcribe.use_punct = 1
            cCfg.model_config.cohere_transcribe.use_itn = 1
            cCfg.model_config.tokens = arena.ptr(path("tokens.txt"))
        case .whisper:
            cCfg.model_config.whisper.encoder = arena.ptr(path("turbo-encoder.int8.onnx"))
            cCfg.model_config.whisper.decoder = arena.ptr(path("turbo-decoder.int8.onnx"))
            cCfg.model_config.whisper.language = arena.ptr(buildLang)
            cCfg.model_config.whisper.task = arena.ptr("transcribe")
            cCfg.model_config.whisper.tail_paddings = -1
            cCfg.model_config.tokens = arena.ptr(path("turbo-tokens.txt"))
        case .qwen:
            cCfg.model_config.qwen3_asr.conv_frontend = arena.ptr(path("conv_frontend.onnx"))
            cCfg.model_config.qwen3_asr.encoder = arena.ptr(path("encoder.int8.onnx"))
            cCfg.model_config.qwen3_asr.decoder = arena.ptr(path("decoder.int8.onnx"))
            cCfg.model_config.qwen3_asr.tokenizer = arena.ptr(path("tokenizer"))
            cCfg.model_config.qwen3_asr.hotwords = arena.ptr("")
            cCfg.model_config.tokens = arena.ptr("")
        case .canary:
            cCfg.model_config.canary.encoder = arena.ptr(path("encoder.int8.onnx"))
            cCfg.model_config.canary.decoder = arena.ptr(path("decoder.int8.onnx"))
            cCfg.model_config.canary.src_lang = arena.ptr(buildLang)
            cCfg.model_config.canary.tgt_lang = arena.ptr(buildLang)
            cCfg.model_config.canary.use_pnc = 1
            cCfg.model_config.tokens = arena.ptr(path("tokens.txt"))
        case .zipformerStream:
            break
        }

        guard let rec = SherpaOnnxCreateOfflineRecognizer(&cCfg) else {
            throw SherpaEngineError.modelLoadFailed(config.modelId)
        }
        offlineBox = OfflineRecognizerBox(rec)
        currentConfig = config
    }

    public func transcribe(
        samples16k: [Float],
        languageOverride: String?
    ) async throws -> TranscriptionResult {
        guard !samples16k.isEmpty else {
            return TranscriptionResult(text: "", inferMs: 0, detectedLang: "")
        }

        if let online = onlineBox, let rec = online.ptr {
            let t0 = DispatchTime.now().uptimeNanoseconds
            guard let stream = SherpaOnnxCreateOnlineStream(rec) else {
                throw SherpaEngineError.notLoaded
            }
            defer { SherpaOnnxDestroyOnlineStream(stream) }
            samples16k.withUnsafeBufferPointer { buf in
                if let base = buf.baseAddress {
                    SherpaOnnxOnlineStreamAcceptWaveform(stream, 16000, base, Int32(buf.count))
                }
            }
            let tail = [Float](repeating: 0, count: 4800)
            tail.withUnsafeBufferPointer { buf in
                if let base = buf.baseAddress {
                    SherpaOnnxOnlineStreamAcceptWaveform(stream, 16000, base, Int32(buf.count))
                }
            }
            SherpaOnnxOnlineStreamInputFinished(stream)
            while SherpaOnnxIsOnlineStreamReady(rec, stream) != 0 {
                SherpaOnnxDecodeOnlineStream(rec, stream)
            }
            let resPtr = SherpaOnnxGetOnlineStreamResult(rec, stream)
            defer { if let resPtr { SherpaOnnxDestroyOnlineRecognizerResult(resPtr) } }
            let text = resPtr?.pointee.text.map { String(cString: $0) }?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let ms = Int64((DispatchTime.now().uptimeNanoseconds - t0) / 1_000_000)
            return TranscriptionResult(text: text, inferMs: ms, detectedLang: "")
        }

        guard let rec = offlineBox?.ptr, let config = currentConfig else {
            throw SherpaEngineError.notLoaded
        }
        let t0 = DispatchTime.now().uptimeNanoseconds
        guard let stream = SherpaOnnxCreateOfflineStream(rec) else {
            throw SherpaEngineError.notLoaded
        }
        defer { SherpaOnnxDestroyOfflineStream(stream) }

        if let langOpt = SherpaModelPaths.resolveLanguageOption(
            kind: config.kind,
            configuredLanguage: config.language,
            languageOverride: languageOverride
        ), !langOpt.isEmpty {
            "language".withCString { k in
                langOpt.withCString { v in
                    SherpaOnnxOfflineStreamSetOption(stream, k, v)
                }
            }
        }
        if config.kind == .qwen, !config.hotwords.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            let hw = config.hotwords.trimmingCharacters(in: .whitespacesAndNewlines)
            "hotwords".withCString { k in
                hw.withCString { v in
                    SherpaOnnxOfflineStreamSetOption(stream, k, v)
                }
            }
        }

        samples16k.withUnsafeBufferPointer { buf in
            if let base = buf.baseAddress {
                SherpaOnnxAcceptWaveformOffline(stream, 16000, base, Int32(buf.count))
            }
        }
        SherpaOnnxDecodeOfflineStream(rec, stream)
        let resPtr = SherpaOnnxGetOfflineStreamResult(stream)
        defer { if let resPtr { SherpaOnnxDestroyOfflineRecognizerResult(resPtr) } }

        let text = resPtr?.pointee.text.map { String(cString: $0) }?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let lang = resPtr?.pointee.lang.map { String(cString: $0) }?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let ms = Int64((DispatchTime.now().uptimeNanoseconds - t0) / 1_000_000)
        return TranscriptionResult(text: text, inferMs: ms, detectedLang: lang)
    }

    public func stepStreaming(samples16k: [Float]) async throws -> OnlineStepResult {
        guard let box = onlineBox, let rec = box.ptr, let stream = box.stream else {
            throw SherpaEngineError.notLoaded
        }
        guard !samples16k.isEmpty else {
            return OnlineStepResult(text: "", isEndpoint: false, inferMs: 0)
        }
        let t0 = DispatchTime.now().uptimeNanoseconds
        samples16k.withUnsafeBufferPointer { buf in
            if let base = buf.baseAddress {
                SherpaOnnxOnlineStreamAcceptWaveform(stream, 16000, base, Int32(buf.count))
            }
        }
        while SherpaOnnxIsOnlineStreamReady(rec, stream) != 0 {
            SherpaOnnxDecodeOnlineStream(rec, stream)
        }
        let resPtr = SherpaOnnxGetOnlineStreamResult(rec, stream)
        defer { if let resPtr { SherpaOnnxDestroyOnlineRecognizerResult(resPtr) } }
        let text = resPtr?.pointee.text.map { String(cString: $0) }?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let endpoint = SherpaOnnxOnlineStreamIsEndpoint(rec, stream) != 0
        if endpoint {
            SherpaOnnxOnlineStreamReset(rec, stream)
        }
        let ms = Int64((DispatchTime.now().uptimeNanoseconds - t0) / 1_000_000)
        return OnlineStepResult(text: text, isEndpoint: endpoint, inferMs: ms)
    }

    public func flushStreaming() async throws -> TranscriptionResult {
        guard let box = onlineBox, let rec = box.ptr, let stream = box.stream else {
            throw SherpaEngineError.notLoaded
        }
        let t0 = DispatchTime.now().uptimeNanoseconds
        let tail = [Float](repeating: 0, count: 4800)
        tail.withUnsafeBufferPointer { buf in
            if let base = buf.baseAddress {
                SherpaOnnxOnlineStreamAcceptWaveform(stream, 16000, base, Int32(buf.count))
            }
        }
        SherpaOnnxOnlineStreamInputFinished(stream)
        while SherpaOnnxIsOnlineStreamReady(rec, stream) != 0 {
            SherpaOnnxDecodeOnlineStream(rec, stream)
        }
        let resPtr = SherpaOnnxGetOnlineStreamResult(rec, stream)
        defer { if let resPtr { SherpaOnnxDestroyOnlineRecognizerResult(resPtr) } }
        let text = resPtr?.pointee.text.map { String(cString: $0) }?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        SherpaOnnxOnlineStreamReset(rec, stream)
        let ms = Int64((DispatchTime.now().uptimeNanoseconds - t0) / 1_000_000)
        return TranscriptionResult(text: text, inferMs: ms, detectedLang: "")
    }

    public func resetStreaming() async {
        if let box = onlineBox, let rec = box.ptr, let stream = box.stream {
            SherpaOnnxOnlineStreamReset(rec, stream)
        }
    }

    public func unload() async {
        unloadSync()
    }

    private func unloadSync() {
        offlineBox = nil
        onlineBox = nil
        currentConfig = nil
    }
}

public actor SherpaDiarizerEngine: DiarizerEngineProtocol {
    private var handleBox: DiarizerHandleBox?

    public var isLoaded: Bool { handleBox?.ptr != nil }

    public init() {}

    public func load(config: DiarizerConfig) async throws {
        guard let files = SherpaModelPaths.resolveDiarizationFiles(in: config.modelsDirectory) else {
            throw SherpaEngineError.modelNotInstalled("speaker-diarization")
        }
        handleBox = nil

        let arena = CStringArena()
        var cCfg = SherpaOnnxOfflineSpeakerDiarizationConfig()
        cCfg.segmentation.pyannote.model = arena.ptr(files.segmentationModel.path)
        cCfg.segmentation.num_threads = Int32(max(1, min(config.threads, 8)))
        cCfg.segmentation.debug = 0
        cCfg.segmentation.provider = arena.ptr("cpu")

        cCfg.embedding.model = arena.ptr(files.embeddingModel.path)
        cCfg.embedding.num_threads = Int32(max(1, min(config.threads, 8)))
        cCfg.embedding.debug = 0
        cCfg.embedding.provider = arena.ptr("cpu")

        cCfg.clustering.num_clusters = config.numClusters <= 0 ? -1 : Int32(min(max(config.numClusters, 2), 8))
        cCfg.clustering.threshold = min(max(config.threshold, 0.2), 0.9)
        cCfg.min_duration_on = max(config.minDurationOn, 0.05)
        cCfg.min_duration_off = max(config.minDurationOff, 0.05)

        guard let ptr = SherpaOnnxCreateOfflineSpeakerDiarization(&cCfg) else {
            throw SherpaEngineError.modelLoadFailed("SherpaOnnxCreateOfflineSpeakerDiarization returned nil")
        }
        handleBox = DiarizerHandleBox(ptr)
    }

    public func diarize(
        samples16k: [Float],
        onProgress: (@Sendable (Int, Int) -> Void)?
    ) async throws -> [DiarizationSegment] {
        guard let sd = handleBox?.ptr else { throw SherpaEngineError.notLoaded }
        guard !samples16k.isEmpty else { return [] }

        let result = samples16k.withUnsafeBufferPointer { buf -> OpaquePointer? in
            guard let base = buf.baseAddress else { return nil }
            return SherpaOnnxOfflineSpeakerDiarizationProcess(sd, base, Int32(buf.count))
        }
        guard let result else {
            throw SherpaEngineError.diarizationFailed("process returned nil")
        }
        defer { SherpaOnnxOfflineSpeakerDiarizationDestroyResult(result) }

        let count = Int(SherpaOnnxOfflineSpeakerDiarizationResultGetNumSegments(result))
        guard count > 0 else {
            onProgress?(1, 1)
            return []
        }
        guard let segsPtr = SherpaOnnxOfflineSpeakerDiarizationResultSortByStartTime(result) else {
            return []
        }
        defer { SherpaOnnxOfflineSpeakerDiarizationDestroySegment(segsPtr) }

        var out: [DiarizationSegment] = []
        out.reserveCapacity(count)
        for i in 0 ..< count {
            let s = segsPtr[i]
            out.append(
                DiarizationSegment(
                    startSec: Double(s.start),
                    endSec: Double(s.end),
                    speaker: Int(s.speaker),
                    confidence: 1.0
                )
            )
        }
        onProgress?(1, 1)
        return out
    }

    public func unload() async {
        handleBox = nil
    }
}
#endif

// MARK: - 引擎工厂

public enum SherpaEngineFactory: Sendable {
    public static var isNativeAvailable: Bool {
        #if canImport(sherpa_onnx)
        return true
        #else
        return false
        #endif
    }

    public static func makeAsrEngine() -> any AsrEngineProtocol {
        #if canImport(sherpa_onnx)
        return SherpaAsrEngine()
        #else
        return StubAsrEngine()
        #endif
    }

    public static func makeDiarizerEngine() -> any DiarizerEngineProtocol {
        #if canImport(sherpa_onnx)
        return SherpaDiarizerEngine()
        #else
        return StubDiarizerEngine()
        #endif
    }
}
