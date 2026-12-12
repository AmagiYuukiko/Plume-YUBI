import AVFoundation
import Foundation
import XCTest
import PlumeCore
@testable import PlumeEngine

private actor MockAudioCapture: AudioCaptureProtocol {
    private(set) var isCapturing: Bool = false

    func startCapture(
        onSamples16k: @escaping @Sendable ([Float]) -> Void,
        onLevel: (@Sendable (AudioLevelEvent) -> Void)?
    ) async throws {
        isCapturing = true
    }

    func stopCapture() async {
        isCapturing = false
    }

    func decodeFile(at url: URL) async throws -> DecodedAudioFile {
        DecodedAudioFile(samples16k: [], sourceSampleRate: 16_000, sourceChannels: 1, durationSec: 0)
    }
}

final class EngineTests: XCTestCase {

    // MARK: - StreamingResampler & AudioDSP

    func testResamplerPassthroughAndSliceWhenRatesMatch() {
        let resampler = StreamingResampler(fromRate: 16_000, toRate: 16_000)
        let input: [Float] = [0.1, -0.2, 0.3, -0.4]
        XCTAssertEqual(resampler.process(input), input)
        XCTAssertEqual(resampler.process(input, offset: 1, length: 2), [-0.2, 0.3])
    }

    func testResamplerPreservesPhaseContinuityAcrossIrregularChunks() {
        for rate in [44_100, 48_000] {
            let signal = (0 ..< rate).map { i in
                Float(sin(2.0 * Double.pi * 440.0 * Double(i) / Double(rate)))
            }
            let whole = AudioDSP.resample(signal, fromRate: rate, toRate: 16_000)

            let resampler = StreamingResampler(fromRate: rate, toRate: 16_000)
            var chunked: [Float] = []
            chunked.reserveCapacity(16_500)
            let chunkSizes = [1, 17, 313, 1024, 4410]
            var offset = 0
            var step = 0
            while offset < signal.count {
                let len = min(chunkSizes[step % chunkSizes.count], signal.count - offset)
                chunked.append(contentsOf: resampler.process(signal, offset: offset, length: len))
                offset += len
                step += 1
            }

            XCTAssertEqual(whole.count, chunked.count, "Sample count mismatch at \(rate) Hz")
            var maxDiff: Float = 0
            for i in whole.indices {
                maxDiff = max(maxDiff, abs(whole[i] - chunked[i]))
            }
            XCTAssertLessThan(maxDiff, 1e-4, "Phase continuity error too large at \(rate) Hz: \(maxDiff)")
        }
    }

    func testResamplerResetAndUpsamplingSmoothness() {
        let up = StreamingResampler(fromRate: 16_000, toRate: 48_000)
        let src = (0 ..< 32).map { i in
            Float(sin(2.0 * Double.pi * 500.0 * Double(i) / 16_000.0))
        }

        var first: [Float] = []
        for i in src.indices {
            first.append(contentsOf: up.process(src, offset: i, length: 1))
        }
        XCTAssertGreaterThanOrEqual(first.count, 90)
        for i in 1 ..< first.count {
            XCTAssertLessThan(abs(first[i] - first[i - 1]), 0.1)
        }

        up.reset()
        var second: [Float] = []
        for i in src.indices {
            second.append(contentsOf: up.process(src, offset: i, length: 1))
        }
        XCTAssertEqual(first, second)
    }

    func testStereoDownmixAndRmsDbfsCalculations() {
        // 立体声下混：L=+0.6, R=-0.2 → mono=+0.2
        let interleaved: [Float] = (0 ..< 200).map { $0 % 2 == 0 ? 0.6 : -0.2 }
        let mono = AudioDSP.downmixToMono(interleaved, channels: 2)
        XCTAssertEqual(mono.count, 100)
        for sample in mono {
            XCTAssertEqual(sample, 0.2, accuracy: 1e-5)
        }

        let planar = AudioDSP.downmixPlanarToMono([
            [Float](repeating: 0.8, count: 50),
            [Float](repeating: -0.2, count: 50)
        ])
        XCTAssertEqual(planar.count, 50)
        XCTAssertEqual(planar[25], 0.3, accuracy: 1e-5)

        // 正弦波 RMS ≈ amplitude / sqrt(2)
        let amp: Float = 0.5
        let sine = (0 ..< 16_000).map { i in
            amp * Float(sin(2.0 * Double.pi * 400.0 * Double(i) / 16_000.0))
        }
        let rms = AudioDSP.rms(sine)
        let expectedRms = amp / sqrt(2.0)
        XCTAssertEqual(rms, expectedRms, accuracy: 1e-3)

        let db = AudioDSP.dbfs(sine)
        XCTAssertEqual(db, 20.0 * log10f(expectedRms), accuracy: 0.05)

        let silence = [Float](repeating: 0.0, count: 512)
        XCTAssertEqual(AudioDSP.rms(silence), 0.0, accuracy: 1e-7)
        XCTAssertEqual(AudioDSP.dbfs(silence, floorDb: -80.0), -80.0, accuracy: 1e-5)
    }

    func testConvertAVAudioPCMBufferStereo48kTo16kMono() throws {
        guard let format = AVAudioFormat(
            commonFormat: .pcmFormatFloat32,
            sampleRate: 48_000,
            channels: 2,
            interleaved: false
        ) else {
            XCTFail("Failed to create AVAudioFormat")
            return
        }
        let frames: AVAudioFrameCount = 4_800 // 0.1s @ 48kHz
        guard let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: frames) else {
            XCTFail("Failed to allocate AVAudioPCMBuffer")
            return
        }
        buffer.frameLength = frames
        if let channels = buffer.floatChannelData {
            for i in 0 ..< Int(frames) {
                channels[0][i] = 0.6
                channels[1][i] = -0.2
            }
        }
        let resampler = StreamingResampler(fromRate: 48_000, toRate: 16_000)
        let out = AudioCaptureManager.convertBufferTo16kMono(buffer, resampler: resampler)
        XCTAssertTrue((1598 ... 1601).contains(out.count), "Expected ~1600 samples, got \(out.count)")
        XCTAssertEqual(out[out.count / 2], 0.2, accuracy: 1e-4)
    }

    // MARK: - Model Path Helpers

    func testSherpaModelPathResolution() throws {
        let tempRoot = FileManager.default.temporaryDirectory
            .appendingPathComponent("plume_paths_\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempRoot, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempRoot) }

        XCTAssertNil(SherpaModelPaths.resolveDiarizationFiles(in: tempRoot))

        let diarSub = tempRoot.appendingPathComponent("diarization", isDirectory: true)
        let segDir = diarSub.appendingPathComponent(SherpaModelPaths.diarizationSegDir, isDirectory: true)
        try FileManager.default.createDirectory(at: segDir, withIntermediateDirectories: true)
        let segFile = segDir.appendingPathComponent("model.onnx")
        try Data("seg".utf8).write(to: segFile)
        let embFile = diarSub.appendingPathComponent(SherpaModelPaths.diarizationEmbFile)
        try Data("emb".utf8).write(to: embFile)

        let resolved = SherpaModelPaths.resolveDiarizationFiles(in: tempRoot)
        XCTAssertNotNil(resolved)
        XCTAssertEqual(resolved?.segmentationModel.lastPathComponent, "model.onnx")
        XCTAssertEqual(resolved?.embeddingModel.lastPathComponent, SherpaModelPaths.diarizationEmbFile)

        XCTAssertEqual(SherpaModelPaths.buildTimeLanguage(kind: .whisper, language: "fr"), "")
        XCTAssertEqual(SherpaModelPaths.buildTimeLanguage(kind: .cohere, language: ""), "fr")
        XCTAssertEqual(
            SherpaModelPaths.resolveLanguageOption(kind: .whisper, configuredLanguage: "fr", languageOverride: ""),
            ""
        )
    }

    // MARK: - SessionController

    @MainActor
    func testSessionControllerBilingualSwitchDemoDiarizeAndExport() async {
        let settings = AsrSettings(
            modelId: ModelSpecs.cohere.id,
            bilingualMode: true,
            bilingualLangA: "zh",
            bilingualLangB: "fr",
            diarizationEnabled: true
        )
        let asrStub = StubAsrEngine(cannedText: "Bonjour", cannedLang: "fr")
        let diarizerStub = StubDiarizerEngine(segments: [
            DiarizationSegment(startSec: 0.0, endSec: 2.0, speaker: 2, confidence: 0.92),
            DiarizationSegment(startSec: 2.0, endSec: 4.0, speaker: 0, confidence: 0.89),
            DiarizationSegment(startSec: 4.0, endSec: 6.0, speaker: 2, confidence: 0.95)
        ])
        let controller = SessionController(
            settings: settings,
            engine: asrStub,
            diarizer: diarizerStub,
            captureManager: MockAudioCapture()
        )

        XCTAssertEqual(controller.activeSpeakerSide, .a)
        controller.appendDemoUtterance(text: "你好，请问还有空桌吗？", lang: "zh")
        controller.switchSpeaker(.b)
        XCTAssertEqual(controller.activeSpeakerSide, .b)
        controller.appendDemoUtterance(text: "Bonjour, oui bien sûr.", lang: "fr")
        controller.switchSpeaker(.a)
        controller.appendDemoUtterance(text: "好的，两位谢谢。", lang: "zh")

        XCTAssertEqual(controller.lines.count, 3)
        XCTAssertEqual(controller.lines[0].speakerSide, "A")
        XCTAssertEqual(controller.lines[0].targetLang, "fr")
        XCTAssertEqual(controller.lines[1].speakerSide, "B")
        XCTAssertEqual(controller.lines[1].targetLang, "zh")
        XCTAssertEqual(controller.lines[2].speakerSide, "A")

        await controller.runDiarization()
        XCTAssertFalse(controller.diarizationRunning)
        XCTAssertEqual(controller.lines.map(\.speakerLabel), ["S1", "S2", "S1"])

        let srt = controller.exportSrt()
        XCTAssertTrue(srt.contains("[S1] 你好，请问还有空桌吗？"))
        XCTAssertTrue(srt.contains("[S2] Bonjour, oui bien sûr."))

        let txt = controller.exportTxt()
        XCTAssertTrue(txt.contains("语笔转写"))
        XCTAssertTrue(txt.contains("[S1] 你好，请问还有空桌吗？"))
        XCTAssertTrue(txt.contains("[S2] Bonjour, oui bien sûr."))

        controller.clearTranscript()
        XCTAssertTrue(controller.lines.isEmpty)
        XCTAssertTrue(controller.draft.isEmpty)
    }

    @MainActor
    func testSessionControllerRecordingDraftAndFinalizeFlow() async {
        let settings = AsrSettings(
            modelId: ModelSpecs.canary.id,
            rollingPreview: true,
            languageLock: true,
            language: "fr"
        )
        let asrStub = StubAsrEngine(cannedText: "bonjour tout le monde", cannedLang: "fr")
        let diarizerStub = StubDiarizerEngine(segments: [
            DiarizationSegment(startSec: 0.0, endSec: 2.0, speaker: 0, confidence: 0.9)
        ])
        let controller = SessionController(
            settings: settings,
            engine: asrStub,
            diarizer: diarizerStub,
            captureManager: MockAudioCapture()
        )

        await controller.toggleRecording()
        XCTAssertTrue(controller.isRecording)
        XCTAssertTrue(controller.isModelLoaded)

        // 喂入 0.5 秒有声波段触发滚动草稿，再喂 0.6 秒静音触发自动定稿
        let speechChunk = [Float](repeating: 0.25, count: 8_000)
        await controller.ingestAudioChunk16k(speechChunk)
        XCTAssertFalse(controller.draft.isEmpty)
        XCTAssertEqual(controller.draftTranscript?.speaking, true)

        let silenceChunk = [Float](repeating: 0.0, count: 9_600)
        await controller.ingestAudioChunk16k(silenceChunk)
        XCTAssertEqual(controller.lines.count, 1)
        XCTAssertEqual(controller.lines[0].text, "Bonjour tout le monde")
        XCTAssertTrue(controller.draft.isEmpty)

        await controller.toggleRecording()
        XCTAssertFalse(controller.isRecording)

        controller.updateSettings(
            AsrSettings(
                modelId: ModelSpecs.qwen.id,
                diarizationNumClusters: 20,
                diarizationThreshold: 0.99
            )
        )
        XCTAssertFalse(controller.isModelLoaded)
        XCTAssertEqual(controller.settings.diarizationNumClusters, 12)
        XCTAssertEqual(controller.settings.diarizationThreshold, 0.9, accuracy: 1e-6)
    }
}
