import Combine
import Foundation
import PlumeCore

/// 实时草稿状态快照（含文本、发声状态、双语说话人侧别与当前片段时长）。
public struct DraftTranscript: Equatable, Sendable {
    public let text: String
    public let speaking: Bool
    public let speakerSide: SpeakerSide?
    public let speakerLang: String?
    public let audioSec: Double

    public init(
        text: String,
        speaking: Bool = false,
        speakerSide: SpeakerSide? = nil,
        speakerLang: String? = nil,
        audioSec: Double = 0.0
    ) {
        self.text = text
        self.speaking = speaking
        self.speakerSide = speakerSide
        self.speakerLang = speakerLang
        self.audioSec = audioSec
    }
}

/// iOS / macOS 会话主控制器：协调音频采集、ASR 推理、双语路由、说话人分离与字幕导出。
@MainActor
public final class SessionController: ObservableObject {

    @Published public private(set) var settings: AsrSettings
    @Published public private(set) var lines: [FinalLine] = []
    @Published public private(set) var draft: String = ""
    @Published public private(set) var draftTranscript: DraftTranscript? = nil
    @Published public private(set) var isRecording: Bool = false
    @Published public private(set) var isModelLoaded: Bool = false
    @Published public private(set) var statusMessage: String = ""
    @Published public private(set) var activeSpeakerSide: SpeakerSide = .a
    @Published public private(set) var diarizationRunning: Bool = false
    @Published public private(set) var audioLevel: Float = 0.0

    public let modelsDirectory: URL

    private let engine: any AsrEngineProtocol
    private let diarizer: any DiarizerEngineProtocol
    private let captureManager: any AudioCaptureProtocol

    private var recordedSamples16k: [Float] = []
    private var utteranceBuffer: [Float] = []
    private var utteranceStartSec: Double = 0.0
    private var silenceRunSamples: Int = 0
    private var speechDetectedInUtterance: Bool = false
    private var nextLineSeq: Int = 0
    private var recordingTask: Task<Void, Never>?
    private var diarizationTask: Task<Void, Never>?
    private var speakerFlushTask: Task<Void, Never>?
    private var modelGeneration: UInt64 = 0
    private var diarizerGeneration: UInt64 = 0

    private static let sampleRate: Double = 16_000.0
    private static let speechPeakThreshold: Float = 0.015
    private static let minUtteranceSamples: Int = 3_200 // 0.2 s @ 16 kHz
    private static let maxUtteranceSamples: Int = 15 * 16_000
    private static let endSilenceSamples: Int = 8_000 // 0.5 s @ 16 kHz

    public init(
        settings: AsrSettings = AsrSettings(),
        engine: (any AsrEngineProtocol)? = nil,
        diarizer: (any DiarizerEngineProtocol)? = nil,
        captureManager: (any AudioCaptureProtocol)? = nil,
        modelsDirectory: URL? = nil
    ) {
        self.settings = settings.sanitized()
        self.engine = engine ?? SherpaEngineFactory.makeAsrEngine()
        self.diarizer = diarizer ?? SherpaEngineFactory.makeDiarizerEngine()
        self.captureManager = captureManager ?? AudioCaptureManager()
        self.modelsDirectory = modelsDirectory ?? Self.defaultModelsDirectory()
        self.captureManager.setEventHandler { [weak self] event in
            Task { @MainActor [weak self] in
                self?.handleCaptureEvent(event)
            }
        }
    }

    // MARK: - 录音控制

    /// 供 SwiftUI 按钮直接调用的同步入口（内部调度异步任务）。
    public func toggleRecording() {
        recordingTask?.cancel()
        recordingTask = Task { @MainActor [weak self] in
            await self?.toggleRecording()
        }
    }

    /// 异步切换录音状态（便于单测确定性等待完成）。
    public func toggleRecording() async {
        if isRecording {
            await stopRecordingInternal()
        } else {
            await startRecordingInternal()
        }
    }

    /// 显式加载当前选中模型（失败时更新 `statusMessage` 与 `isModelLoaded`）。
    @discardableResult
    public func loadModel() async -> Bool {
        modelGeneration &+= 1
        let generation = modelGeneration
        let cfg = makeAsrConfig(for: settings)
        do {
            try await engine.load(config: cfg)
            guard generation == modelGeneration else {
                return false
            }
            isModelLoaded = await engine.isLoaded
            guard generation == modelGeneration else {
                return false
            }
            if isModelLoaded {
                statusMessage = "\(settings.model.short) 已就绪"
            }
            return isModelLoaded
        } catch {
            guard generation == modelGeneration else {
                return false
            }
            isModelLoaded = false
            statusMessage = error.localizedDescription
            return false
        }
    }

    /// 注入 16 kHz 单声道音频切片（实时采集回调或测试用）。
    public func ingestAudioChunk16k(_ samples: [Float]) async {
        guard isRecording, !samples.isEmpty else { return }
        recordedSamples16k.append(contentsOf: samples)

        if await engine.isStreaming {
            let capturedSide = activeSpeakerSide
            do {
                let step = try await engine.stepStreaming(samples16k: samples)
                let endSec = Double(recordedSamples16k.count) / Self.sampleRate
                let segDur = max(0.0, endSec - utteranceStartSec)
                if step.isEndpoint {
                    if !step.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        commitFinalLine(
                            rawText: step.text,
                            startSec: utteranceStartSec,
                            endSec: endSec,
                            inferMs: step.inferMs,
                            detectedLang: "",
                            capturedSide: capturedSide
                        )
                    }
                    utteranceStartSec = endSec
                    setDraft(nil)
                } else if settings.rollingPreview, !step.text.isEmpty {
                    let lang = currentDraftLang()
                    setDraft(
                        DraftTranscript(
                            text: step.text,
                            speaking: true,
                            speakerSide: settings.bilingualMode ? activeSpeakerSide : nil,
                            speakerLang: lang,
                            audioSec: segDur
                        )
                    )
                }
            } catch {
                statusMessage = "流式识别失败：\(error.localizedDescription)"
            }
            return
        }

        let peak = AudioDSP.peak(samples)
        let isSpeaking = peak >= Self.speechPeakThreshold
        if utteranceBuffer.isEmpty && !isSpeaking {
            return
        }
        if utteranceBuffer.isEmpty {
            utteranceStartSec = max(0.0, Double(recordedSamples16k.count - samples.count) / Self.sampleRate)
            silenceRunSamples = 0
            speechDetectedInUtterance = true
        }
        utteranceBuffer.append(contentsOf: samples)
        if isSpeaking {
            silenceRunSamples = 0
        } else {
            silenceRunSamples += samples.count
        }

        let segDur = Double(utteranceBuffer.count) / Self.sampleRate
        if settings.rollingPreview, isSpeaking, utteranceBuffer.count >= Self.minUtteranceSamples {
            let previewSnapshot = Array(utteranceBuffer.suffix(6 * 16_000))
            let langOverride = activeLanguageOverride()
            if let preview = try? await engine.transcribe(samples16k: previewSnapshot, languageOverride: langOverride),
               !preview.text.isEmpty, isRecording {
                setDraft(
                    DraftTranscript(
                        text: preview.text,
                        speaking: true,
                        speakerSide: settings.bilingualMode ? activeSpeakerSide : nil,
                        speakerLang: currentDraftLang(),
                        audioSec: segDur
                    )
                )
            }
        }

        let reachedSilence = silenceRunSamples >= Self.endSilenceSamples && utteranceBuffer.count >= Self.minUtteranceSamples
        let reachedMax = utteranceBuffer.count >= Self.maxUtteranceSamples
        if reachedSilence || reachedMax {
            await flushCurrentUtterance(capturedSide: activeSpeakerSide)
        }
    }

    // MARK: - 双语切换与转写记录

    /// 切换双语对话的说话人一侧；若录音中先定稿当前侧残留音频，避免异步串台。
    public func switchSpeaker(_ side: SpeakerSide) {
        let previousSide = activeSpeakerSide
        activeSpeakerSide = side
        if let currentDraft = draftTranscript {
            setDraft(
                DraftTranscript(
                    text: currentDraft.text,
                    speaking: currentDraft.speaking,
                    speakerSide: settings.bilingualMode ? side : nil,
                    speakerLang: currentDraftLang(),
                    audioSec: currentDraft.audioSec
                )
            )
        }
        if isRecording {
            scheduleSpeakerFlush(capturedSide: previousSide)
        }
    }

    public func clearTranscript() {
        lines.removeAll()
        recordedSamples16k.removeAll()
        utteranceBuffer.removeAll()
        utteranceStartSec = 0.0
        silenceRunSamples = 0
        speechDetectedInUtterance = false
        nextLineSeq = 0
        setDraft(nil)
        statusMessage = "已清空记录"
    }

    public func updateSettings(_ newSettings: AsrSettings) {
        let sanitized = newSettings.sanitized()
        let old = settings
        let asrNeedsReload = sanitized.modelId != old.modelId ||
            sanitized.threads != old.threads ||
            (sanitized.kind.locksAtBuildTime && sanitized.language != old.language)
        let diarizerNeedsReload = sanitized.diarizationNumClusters != old.diarizationNumClusters ||
            sanitized.diarizationThreshold != old.diarizationThreshold

        settings = sanitized
        if asrNeedsReload {
            modelGeneration &+= 1
            let generation = modelGeneration
            isModelLoaded = false
            scheduleAsrUnload(generation: generation)
        }
        if diarizerNeedsReload {
            diarizerGeneration &+= 1
            let generation = diarizerGeneration
            scheduleDiarizerUnload(generation: generation)
        }
    }

    /// 写入一条示例/演示识别结果（用于首次引导试跑或单测验证）。
    public func appendDemoUtterance(text: String, lang: String = "fr") {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        let startSec = lines.last?.endSec ?? 0.0
        let endSec = startSec + 2.0
        commitFinalLine(
            rawText: trimmed,
            startSec: startSec,
            endSec: endSec,
            inferMs: 0,
            detectedLang: lang,
            capturedSide: activeSpeakerSide
        )
        let neededSamples = Int((endSec * Self.sampleRate).rounded())
        if recordedSamples16k.count < neededSamples {
            recordedSamples16k.append(
                contentsOf: [Float](repeating: 0.0, count: neededSamples - recordedSamples16k.count)
            )
        }
        statusMessage = "已添加示例识别"
    }

    // MARK: - 说话人分离

    /// 供 SwiftUI 按钮直接调用的同步说话人分离入口。
    public func runDiarization() {
        guard !diarizationRunning else { return }
        diarizationTask?.cancel()
        diarizationTask = Task { @MainActor [weak self] in
            await self?.performDiarization()
        }
    }

    /// 异步执行说话人分离并刷新 `lines` 的 `speakerLabel`。
    public func runDiarization() async {
        await performDiarization()
    }

    // MARK: - 导出

    public func exportSrt() -> String {
        let bilingual = settings.bilingualMode || settings.autoTranslate
        return SrtExport.toSrt(lines, bilingual: bilingual)
    }

    public func exportTxt() -> String {
        let bilingual = settings.bilingualMode || settings.autoTranslate
        let header = "语笔转写 · \(settings.model.short)"
        return SrtExport.toTxt(lines, bilingual: bilingual, header: header)
    }

    /// 解码离线音频文件并运行识别（可选联动说话人分离）。
    public func transcribeAudioFile(at url: URL) async {
        if !(await engine.isLoaded) {
            let ok = await loadModel()
            guard ok else { return }
        }
        do {
            statusMessage = "正在解码音频文件…"
            let decoded = try await captureManager.decodeFile(at: url)
            guard !decoded.samples16k.isEmpty else {
                statusMessage = "音频文件为空"
                return
            }
            recordedSamples16k = decoded.samples16k
            let res = try await engine.transcribe(
                samples16k: decoded.samples16k,
                languageOverride: activeLanguageOverride()
            )
            if !res.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                let startSec = lines.last?.endSec ?? 0.0
                commitFinalLine(
                    rawText: res.text,
                    startSec: startSec,
                    endSec: startSec + decoded.durationSec,
                    inferMs: res.inferMs,
                    detectedLang: res.detectedLang,
                    capturedSide: activeSpeakerSide
                )
            }
            if settings.diarizationEnabled {
                await performDiarization()
            } else {
                statusMessage = "文件转写完成"
            }
        } catch {
            statusMessage = error.localizedDescription
        }
    }

    // MARK: - 内部实现

    private func startRecordingInternal() async {
        if !(await engine.isLoaded) {
            let loaded = await loadModel()
            guard loaded else {
                isRecording = false
                return
            }
        }
        utteranceBuffer.removeAll()
        silenceRunSamples = 0
        speechDetectedInUtterance = false
        utteranceStartSec = Double(recordedSamples16k.count) / Self.sampleRate
        isRecording = true
        statusMessage = "正在录音…"

        do {
            try await captureManager.startCapture(
                onSamples16k: { [weak self] samples in
                    Task { @MainActor [weak self] in
                        await self?.ingestAudioChunk16k(samples)
                    }
                },
                onLevel: { [weak self] event in
                    Task { @MainActor [weak self] in
                        self?.audioLevel = event.rms
                    }
                }
            )
        } catch {
            isRecording = false
            setDraft(nil)
            statusMessage = error.localizedDescription
        }
    }

    private func stopRecordingInternal(finalStatus: String? = nil) async {
        await captureManager.stopCapture()
        isRecording = false
        audioLevel = 0.0
        let pendingFlush = speakerFlushTask
        speakerFlushTask = nil
        await pendingFlush?.value
        await flushCurrentUtterance(capturedSide: activeSpeakerSide)
        setDraft(nil)
        if settings.diarizationEnabled && !lines.isEmpty {
            await performDiarization()
        } else if finalStatus == nil {
            statusMessage = "已停止录音"
        }
        if let finalStatus {
            statusMessage = finalStatus
        }
    }

    private func scheduleSpeakerFlush(capturedSide: SpeakerSide) {
        let previousTask = speakerFlushTask
        speakerFlushTask = Task { @MainActor [weak self] in
            await previousTask?.value
            guard let self, !Task.isCancelled else { return }
            await self.flushCurrentUtterance(capturedSide: capturedSide)
        }
    }

    private func scheduleAsrUnload(generation: UInt64) {
        let engine = self.engine
        Task { @MainActor [weak self] in
            guard let self, self.modelGeneration == generation else { return }
            await engine.unload()
            guard self.modelGeneration == generation else { return }
            self.isModelLoaded = false
        }
    }

    private func scheduleDiarizerUnload(generation: UInt64) {
        let diarizer = self.diarizer
        Task { @MainActor [weak self] in
            guard let self, self.diarizerGeneration == generation else { return }
            await diarizer.unload()
            guard self.diarizerGeneration == generation else { return }
        }
    }

    private func handleCaptureEvent(_ event: AudioCaptureEvent) {
        switch event {
        case .interrupted:
            guard isRecording else { return }
            Task { @MainActor [weak self] in
                guard let self, self.isRecording else { return }
                await self.stopRecordingInternal(finalStatus: "录音被系统中断，已保存当前内容")
            }
        case .interruptionEnded(let shouldResume):
            guard !isRecording else { return }
            if shouldResume {
                statusMessage = "系统音频中断结束，可继续录音"
            }
        case .routeChanged:
            if isRecording {
                statusMessage = "音频输入设备已变化"
            }
        case .mediaServicesReset:
            guard isRecording else { return }
            Task { @MainActor [weak self] in
                guard let self, self.isRecording else { return }
                await self.stopRecordingInternal(finalStatus: "系统音频服务已重置，录音已结束")
            }
        }
    }

    private func flushCurrentUtterance(capturedSide: SpeakerSide) async {
        if await engine.isStreaming {
            do {
                let res = try await engine.flushStreaming()
                let endSec = Double(recordedSamples16k.count) / Self.sampleRate
                if !res.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    commitFinalLine(
                        rawText: res.text,
                        startSec: utteranceStartSec,
                        endSec: max(utteranceStartSec, endSec),
                        inferMs: res.inferMs,
                        detectedLang: res.detectedLang,
                        capturedSide: capturedSide
                    )
                }
                utteranceStartSec = endSec
            } catch {
                statusMessage = "流式定稿失败：\(error.localizedDescription)"
            }
            setDraft(nil)
            return
        }

        guard !utteranceBuffer.isEmpty else { return }
        let samples = utteranceBuffer
        let startSec = utteranceStartSec
        let endSec = startSec + Double(samples.count) / Self.sampleRate
        utteranceBuffer.removeAll()
        silenceRunSamples = 0
        speechDetectedInUtterance = false
        setDraft(nil)

        guard samples.count >= Self.minUtteranceSamples else { return }
        let langOverride = activeLanguageOverride()
        do {
            let res = try await engine.transcribe(samples16k: samples, languageOverride: langOverride)
            if !res.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                commitFinalLine(
                    rawText: res.text,
                    startSec: startSec,
                    endSec: endSec,
                    inferMs: res.inferMs,
                    detectedLang: res.detectedLang,
                    capturedSide: capturedSide
                )
            }
        } catch {
            statusMessage = "识别失败：\(error.localizedDescription)"
        }
    }

    private func performDiarization() async {
        guard !diarizationRunning else { return }
        guard !lines.isEmpty else {
            statusMessage = "还没有可分离的文本"
            return
        }

        diarizationRunning = true
        defer { diarizationRunning = false }
        statusMessage = "正在分离说话人…"

        do {
            if !(await diarizer.isLoaded) {
                let dCfg = DiarizerConfig(
                    modelsDirectory: modelsDirectory,
                    threads: min(max(settings.threads, 1), 4),
                    numClusters: settings.diarizationNumClusters,
                    threshold: settings.diarizationThreshold
                )
                try await diarizer.load(config: dCfg)
            }

            var audio = recordedSamples16k
            if audio.isEmpty {
                let totalSec = max(1.0, lines.map(\.endSec).max() ?? 2.0)
                let count = min(Int((totalSec * Self.sampleRate).rounded()), 16_000 * 600)
                audio = [Float](repeating: 0.0, count: count)
            }

            let segments = try await diarizer.diarize(samples16k: audio)
            let updated = SpeakerAssigner.assign(
                lines: lines,
                segments: segments,
                minOverlapRatio: 0.15
            )
            lines = updated
            let speakerCount = Set(updated.map(\.speakerLabel).filter { !$0.isEmpty }).count
            statusMessage = speakerCount > 0 ? "已分离出 \(speakerCount) 位说话人" : "未检测到明确的说话人分段"
        } catch {
            statusMessage = "说话人分离失败：\(error.localizedDescription)"
        }
    }

    private func commitFinalLine(
        rawText: String,
        startSec: Double,
        endSec: Double,
        inferMs: Int64,
        detectedLang: String,
        capturedSide: SpeakerSide
    ) {
        let route: RouteDecision?
        if settings.bilingualMode {
            let autoDetect = BilingualRouter.autoDetects(kind: settings.kind)
            route = BilingualRouter.route(
                text: rawText,
                modelDetectedLang: detectedLang.isEmpty ? nil : detectedLang,
                config: settings.bilingualConfig,
                activeSide: capturedSide,
                autoDetectModel: autoDetect
            )
        } else {
            route = nil
        }

        let normLang: String
        if let routeLang = route?.detectedLang, !routeLang.isEmpty {
            normLang = routeLang
        } else if !detectedLang.isEmpty {
            normLang = detectedLang
        } else {
            normLang = settings.engineLanguage
        }

        let cleaned = TextNormalize.normalize(rawText, lang: normLang, kind: settings.kind)
        let finalText = cleaned.isEmpty ? rawText.trimmingCharacters(in: .whitespacesAndNewlines) : cleaned
        guard !finalText.isEmpty else { return }

        nextLineSeq += 1
        let lineLang: String
        if let route {
            lineLang = "\(route.detectedLang) → \(route.targetLang)"
        } else {
            lineLang = normLang.isEmpty ? "auto" : normLang
        }

        let line = FinalLine(
            id: "f\(nextLineSeq)",
            startSec: startSec,
            endSec: max(startSec, endSec),
            text: finalText,
            translation: "",
            correctedSource: "",
            model: settings.model.short,
            language: lineLang,
            inferMs: inferMs,
            targetLang: route?.targetLang ?? "",
            speakerSide: route?.side.rawValue ?? "",
            speakerLabel: ""
        )
        lines.append(line)
    }

    private func setDraft(_ next: DraftTranscript?) {
        draftTranscript = next
        draft = next?.text ?? ""
    }

    private func currentDraftLang() -> String {
        if settings.bilingualMode {
            return activeSpeakerSide == .a ? settings.bilingualLangA : settings.bilingualLangB
        }
        return settings.engineLanguage
    }

    private func activeLanguageOverride() -> String? {
        if settings.bilingualMode {
            if BilingualRouter.autoDetects(kind: settings.kind) {
                return settings.kind == .whisper ? "" : nil
            }
            return activeSpeakerSide == .a ? settings.bilingualLangA : settings.bilingualLangB
        }
        return settings.engineLanguage
    }

    private func makeAsrConfig(for s: AsrSettings) -> AsrEngineConfig {
        let buildLang: String
        if s.bilingualMode {
            if BilingualRouter.autoDetects(kind: s.kind) {
                buildLang = ""
            } else {
                buildLang = activeSpeakerSide == .a ? s.bilingualLangA : s.bilingualLangB
            }
        } else {
            buildLang = s.engineLanguage
        }
        return AsrEngineConfig(
            modelId: s.modelId,
            kind: s.kind,
            modelsDirectory: modelsDirectory,
            threads: s.threads,
            language: buildLang,
            hotwords: s.hotwords.joined(separator: "\n")
        )
    }

    public static func defaultModelsDirectory() -> URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return base
            .appendingPathComponent("PlumeYubi", isDirectory: true)
            .appendingPathComponent("models", isDirectory: true)
    }
}
