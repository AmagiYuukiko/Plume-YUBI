//
//  PlumeCoreTests.swift
//  PlumeCoreTests —— PlumeCore 的完整单测（不依赖任何 UI / 平台框架）
//
//  覆盖：模型注册表、语言策略、设置净化与 Codable、双语路由、说话人分配、
//  文本规范化、SRT/TXT 导出、首启引导、两份分词器二进制的解析与编解码。
//

import XCTest
import PlumeCore

// MARK: - 模型 / 语言 / 设置

final class PlumeCoreTests: XCTestCase {

    // MARK: ModelSpecs

    func testModelRegistryMatchesAndroidCatalog() {
        XCTAssertEqual(ModelSpecs.all.count, 5)
        XCTAssertEqual(ModelSpecs.all.map(\.id), [
            "cohere-2b", "whisper-turbo", "qwen3-asr", "canary-180m", "zipformer-stream"
        ])
        XCTAssertEqual(Set(ModelSpecs.all.map(\.kind)).count, ModelKind.allCases.count)

        XCTAssertEqual(ModelSpecs.defaultId, "cohere-2b")
        XCTAssertEqual(ModelSpecs.byId(nil).id, "cohere-2b")
        XCTAssertEqual(ModelSpecs.byId("不存在的模型").id, "cohere-2b")
        XCTAssertNil(ModelSpecs.byIdOrNull("nope"))
        XCTAssertEqual(ModelSpecs.byIdOrNull("canary-180m")?.short, "Canary")
    }

    func testModelSizesAndCapabilities() {
        XCTAssertEqual(ModelSpecs.canary.packedMb, 147)
        XCTAssertEqual(ModelSpecs.zipformerStream.packedMb, 186)
        XCTAssertTrue(ModelSpecs.zipformerStream.streaming)
        XCTAssertFalse(ModelSpecs.cohere.streaming)
        XCTAssertEqual(ModelSpecs.cohere.kind, .cohere)
        XCTAssertEqual(ModelSpecs.qwen.promptSupport, "full")
        XCTAssertFalse(ModelSpecs.qwen.lockedLanguages)
        XCTAssertTrue(ModelSpecs.whisper.lockedLanguages)

        // summaryText / ramText 是 UI 直接展示的文案，必须稳定
        XCTAssertEqual(ModelSpecs.cohere.summaryText(), "1.6 GB · 3.5 GB 内存 · 可锁语言")
        XCTAssertEqual(ModelSpecs.canary.summaryText(), "147 MB · 480 MB 内存 · 可锁语言")
        XCTAssertEqual(ModelSpecs.canary.ramText(), "占用内存约 480 MB")
        XCTAssertEqual(ModelSpecs.cohere.ramText(), "占用内存约 3.5 GB")
        XCTAssertEqual(ModelSpecs.zipformerStream.ramText(), "占用内存约 350 MB")
    }

    func testModelSpecIsValueTypeAndCodable() throws {
        let a = ModelSpecs.cohere
        let b = a
        XCTAssertEqual(a, b)
        XCTAssertEqual(a.hashValue, b.hashValue)

        let data = try JSONEncoder().encode(a)
        let back = try JSONDecoder().decode(ModelSpec.self, from: data)
        XCTAssertEqual(back, a)
        XCTAssertEqual(back.tags, ["最准", "锁语言", "3.5GB"])
    }

    // MARK: LangPolicy

    func testLanguagePolicyContract() {
        XCTAssertEqual(LangPolicy.supportedLangs, [
            "fr", "zh", "en", "es", "de", "ja", "ko", "it", "pt", "ru", "ar", "nl", "pl", "vi"
        ])
        XCTAssertEqual(LangPolicy.label("fr"), "法语 fr")
        XCTAssertEqual(LangPolicy.label("zh"), "中文 zh")
        XCTAssertEqual(LangPolicy.label("xx"), "xx")
        XCTAssertEqual(LangPolicy.label(""), "未指定")
    }

    func testEffectiveLanguagePerModelKind() {
        // Cohere：恒锁定，忽略开关
        let cohere = LangPolicy.effective(kind: .cohere, lock: false, lang: "en")
        XCTAssertEqual(cohere.language, "en")
        XCTAssertTrue(cohere.locked)

        // Whisper：看开关
        let whisperOff = LangPolicy.effective(kind: .whisper, lock: false, lang: "en")
        XCTAssertEqual(whisperOff.language, "")
        XCTAssertFalse(whisperOff.locked)

        let whisperOn = LangPolicy.effective(kind: .whisper, lock: true, lang: "en")
        XCTAssertEqual(whisperOn.language, "en")
        XCTAssertTrue(whisperOn.locked)

        // Canary：四语，超出回落 fr
        XCTAssertEqual(LangPolicy.effective(kind: .canary, lock: true, lang: "de").language, "de")
        let canaryFallback = LangPolicy.effective(kind: .canary, lock: true, lang: "zh")
        XCTAssertEqual(canaryFallback.language, "fr")
        XCTAssertTrue(canaryFallback.locked)

        // Qwen / Zipformer：恒自动
        XCTAssertEqual(LangPolicy.effective(kind: .qwen, lock: true, lang: "fr").language, "")
        XCTAssertEqual(LangPolicy.effective(kind: .zipformerStream, lock: true, lang: "fr").language, "")
        XCTAssertEqual(LangPolicy.effective(kind: .qwen, lock: true, lang: "fr").locked, false)

        // 空语言回落 fr（Cohere 必须给一个）
        XCTAssertEqual(LangPolicy.effective(kind: .cohere, lock: true, lang: "").language, "fr")
        // 区域码归一化
        XCTAssertEqual(LangPolicy.effective(kind: .cohere, lock: true, lang: "zh-Hans").language, "zh")
    }

    func testLanguageChipsFollowModelCapability() {
        XCTAssertEqual(LangPolicy.langsFor(kind: .canary), ["fr", "en", "es", "de"])
        XCTAssertTrue(LangPolicy.langsFor(kind: .qwen).isEmpty)
        XCTAssertEqual(LangPolicy.quickFor(kind: .cohere), ["fr", "en", "zh"])
        XCTAssertEqual(LangPolicy.quickFor(kind: .canary), ["fr", "en"])
        XCTAssertTrue(LangPolicy.quickFor(kind: .zipformerStream).isEmpty)
    }

    // MARK: AsrSettings

    func testSettingsDefaults() {
        let s = AsrSettings()
        XCTAssertEqual(s.modelId, ModelSpecs.defaultId)
        XCTAssertEqual(s.threads, 4)
        XCTAssertTrue(s.rollingPreview)
        XCTAssertTrue(s.languageLock)
        XCTAssertEqual(s.language, "fr")
        XCTAssertEqual(s.prompt, "")
        XCTAssertFalse(s.autoTranslate)
        XCTAssertEqual(s.targetLang, "zh")
        XCTAssertFalse(s.bilingualMode)
        XCTAssertEqual(s.bilingualLangA, "zh")
        XCTAssertEqual(s.bilingualLangB, "fr")
        XCTAssertFalse(s.diarizationEnabled)
        XCTAssertEqual(s.diarizationNumClusters, 0)
        XCTAssertEqual(s.diarizationThreshold, 0.5, accuracy: 0.0001)
        XCTAssertEqual(s.model.id, "cohere-2b")
        XCTAssertEqual(s.kind, .cohere)
    }

    func testSettingsSanitizedPullsEverythingBackInRange() {
        var raw = AsrSettings()
        raw.modelId = "ghost-model"
        raw.threads = 5
        raw.language = "xx"
        raw.targetLang = "klingon"
        raw.bilingualLangA = "zh"
        raw.bilingualLangB = "zh"
        raw.diarizationNumClusters = 99
        raw.diarizationThreshold = 3.0
        raw.prompt = String(repeating: "a", count: 5000)

        let s = raw.sanitized()
        XCTAssertEqual(s.modelId, "cohere-2b")
        XCTAssertEqual(s.threads, 4)              // 5 与 4 / 6 等距，取靠前的 4
        XCTAssertEqual(s.language, "fr")
        XCTAssertEqual(s.targetLang, "zh")
        XCTAssertEqual(s.bilingualLangA, "zh")
        XCTAssertEqual(s.bilingualLangB, "fr")    // A == B 时自动换一个
        XCTAssertEqual(s.diarizationNumClusters, 12)
        XCTAssertEqual(s.diarizationThreshold, 0.9, accuracy: 0.0001)
        XCTAssertEqual(s.prompt.count, 4000)

        XCTAssertEqual(AsrSettings(threads: 20).sanitized().threads, 8)
        XCTAssertEqual(AsrSettings(threads: 0).sanitized().threads, 1)
        XCTAssertEqual(AsrSettings(diarizationThreshold: -5).sanitized().diarizationThreshold, 0.1, accuracy: 0.0001)
    }

    func testSettingsCodableRoundTrip() throws {
        var s = AsrSettings()
        s.modelId = "qwen3-asr"
        s.bilingualMode = true
        s.bilingualLangA = "zh"
        s.bilingualLangB = "fr"
        s.prompt = "Sherpa-ONNX, Cohere"
        s.diarizationEnabled = true
        s.diarizationNumClusters = 2
        s.diarizationThreshold = 0.42
        s.threads = 6

        let data = try JSONEncoder().encode(s)
        let back = try JSONDecoder().decode(AsrSettings.self, from: data)
        XCTAssertEqual(back, s)
        XCTAssertEqual(back.model.id, "qwen3-asr")
        XCTAssertEqual(back.hotwords, ["Sherpa-ONNX", "Cohere"])

        let lineData = try JSONEncoder().encode(
            FinalLine(id: "x", startSec: 0, endSec: 1, text: "Bonjour", translation: "你好",
                      model: "Cohere", language: "fr", inferMs: 120,
                      targetLang: "zh", speakerSide: "A", speakerLabel: "S1")
        )
        let line = try JSONDecoder().decode(FinalLine.self, from: lineData)
        XCTAssertEqual(line.speakerLabel, "S1")
        XCTAssertEqual(line.displaySource, "Bonjour")
        XCTAssertEqual(line.speakerPrefix, "[S1] ")
    }

    // MARK: BilingualRouter

    func testRouterAutoDetectsChineseAgainstFrench() {
        let config = BilingualConfig(enabled: true, langA: "zh", langB: "fr")
        // 模型把这段中文误判成 fr：文字体系必须赢
        let decision = BilingualRouter.route(
            text: "今天下午三点开会",
            modelDetectedLang: "fr",
            config: config,
            activeSide: .b,
            autoDetectModel: true
        )
        XCTAssertEqual(decision.side, .a)
        XCTAssertEqual(decision.detectedLang, "zh")
        XCTAssertEqual(decision.targetLang, "fr")
    }

    func testRouterAutoDetectsFrenchAgainstChinese() {
        let config = BilingualConfig(enabled: true, langA: "zh", langB: "fr")
        let decision = BilingualRouter.route(
            text: "Bonjour, je voudrais réserver une table pour deux personnes",
            modelDetectedLang: nil,
            config: config,
            activeSide: .a,
            autoDetectModel: true
        )
        XCTAssertEqual(decision.side, .b)
        XCTAssertEqual(decision.detectedLang, "fr")
        XCTAssertEqual(decision.targetLang, "zh")
    }

    func testRouterHandlesMixedScriptAndWrappedLanguageCodes() {
        let config = BilingualConfig(enabled: true, langA: "zh", langB: "fr")
        // 中英混排仍应判成中文
        XCTAssertEqual(
            BilingualRouter.route(
                text: "我用 iPhone 录音", modelDetectedLang: nil, config: config,
                activeSide: .a, autoDetectModel: true
            ).detectedLang,
            "zh"
        )
        // sherpa 有时给 "<|fr|>"，中文文本仍由文字体系定胜负
        XCTAssertEqual(
            BilingualRouter.route(
                text: "会议记录准备好了", modelDetectedLang: "<|fr|>", config: config,
                activeSide: .a, autoDetectModel: true
            ).detectedLang,
            "zh"
        )
        XCTAssertEqual(BilingualRouter.normalizeDetected("Chinese"), "zh")
        XCTAssertEqual(BilingualRouter.normalizeDetected("ENG"), "en")
        XCTAssertEqual(BilingualRouter.normalizeDetected("fr-FR"), "fr")
        XCTAssertEqual(BilingualRouter.normalizeDetected("auto"), "")
    }

    func testRouterDualButtonFollowsActiveSide() {
        let config = BilingualConfig(enabled: true, langA: "zh", langB: "fr")
        let onB = BilingualRouter.route(
            text: "这段文本内容不重要", modelDetectedLang: nil, config: config,
            activeSide: .b, autoDetectModel: false
        )
        XCTAssertEqual(onB.side, .b)
        XCTAssertEqual(onB.detectedLang, "fr")
        XCTAssertEqual(onB.targetLang, "zh")

        let onA = BilingualRouter.route(
            text: "Bonjour", modelDetectedLang: nil, config: config,
            activeSide: .a, autoDetectModel: false
        )
        XCTAssertEqual(onA.side, .a)
        XCTAssertEqual(onA.detectedLang, "zh")
        XCTAssertEqual(onA.targetLang, "fr")
    }

    func testRouterSameScriptPairFallsBackToLexical() {
        // fr ↔ en 同属拉丁：靠变音符号与停用词
        XCTAssertEqual(
            BilingualRouter.detectLang(text: "the meeting is at three", langA: "fr", langB: "en"),
            "en"
        )
        XCTAssertEqual(
            BilingualRouter.detectLang(text: "la réunion est à trois heures", langA: "fr", langB: "en"),
            "fr"
        )
    }

    // MARK: SpeakerAssigner

    func testSpeakerAssignerUsesLargestOverlapAndRenumbers() {
        let lines = [
            FinalLine(id: "1", startSec: 0.0, endSec: 2.0, text: "premier"),
            FinalLine(id: "2", startSec: 2.2, endSec: 4.0, text: "deuxième"),
            FinalLine(id: "3", startSec: 10.0, endSec: 11.0, text: "troisième")
        ]
        let segments = [
            DiarizationSegment(startSec: 0.0, endSec: 2.5, speaker: 7),
            DiarizationSegment(startSec: 2.1, endSec: 4.2, speaker: 3),
            DiarizationSegment(startSec: 9.8, endSec: 11.2, speaker: 7)
        ]

        let assigned = SpeakerAssigner.assign(lines: lines, segments: segments)
        XCTAssertEqual(assigned.map(\.speakerLabel), ["S1", "S2", "S1"])
        XCTAssertEqual(assigned.map(\.id), ["1", "2", "3"])
        // 原文与时间轴不受影响
        XCTAssertEqual(assigned[1].text, "deuxième")
        XCTAssertEqual(assigned[1].endSec, 4.0)
    }

    func testSpeakerAssignerFallsBackToNearbySegmentWithinGap() {
        let lines = [
            FinalLine(id: "1", startSec: 5.0, endSec: 6.0, text: "proche"),
            FinalLine(id: "2", startSec: 40.0, endSec: 41.0, text: "loin")
        ]
        let segments = [
            DiarizationSegment(startSec: 6.2, endSec: 7.4, speaker: 2)   // gap 0.2 ≤ 0.5
        ]

        let assigned = SpeakerAssigner.assign(lines: lines, segments: segments)
        XCTAssertEqual(assigned[0].speakerLabel, "S1")
        XCTAssertEqual(assigned[1].speakerLabel, "")   // gap 33 s，不硬套
    }

    func testSpeakerAssignerRespectsMinOverlapRatio() {
        // 重叠只占 10%（< 0.15），走回退逻辑；两段 gap 都是 0，取更早的 S1
        let lines = [FinalLine(id: "1", startSec: 0.0, endSec: 10.0, text: "long")]
        let segments = [
            DiarizationSegment(startSec: 0.0, endSec: 1.0, speaker: 11),
            DiarizationSegment(startSec: 9.0, endSec: 10.0, speaker: 22)
        ]
        let assigned = SpeakerAssigner.assign(lines: lines, segments: segments)
        XCTAssertEqual(assigned[0].speakerLabel, "S1")

        // 空输入原样返回
        XCTAssertEqual(SpeakerAssigner.assign(lines: lines, segments: []).count, 1)
        XCTAssertTrue(SpeakerAssigner.assign(lines: lines, segments: []).first?.speakerLabel == "")
    }

    // MARK: Onboarding

    func testOnboardingFlowAdvancesThroughThreeSteps() {
        XCTAssertEqual(OnboardingStep.allCases.count, 3)
        XCTAssertEqual(OnboardingStep.downloadModel.rawValue, 0)
        XCTAssertEqual(OnboardingStep.trySample.rawValue, 1)
        XCTAssertEqual(OnboardingStep.readyToSpeak.rawValue, 2)

        XCTAssertTrue(OnboardingFlow.shouldShow(completed: false, hasInstalledModel: false))
        XCTAssertFalse(OnboardingFlow.shouldShow(completed: true, hasInstalledModel: false))
        XCTAssertFalse(OnboardingFlow.shouldShow(completed: false, hasInstalledModel: true))

        XCTAssertEqual(OnboardingFlow.nextStep(from: .downloadModel), .trySample)
        XCTAssertEqual(OnboardingFlow.nextStep(from: .trySample), .readyToSpeak)
        XCTAssertNil(OnboardingFlow.nextStep(from: .readyToSpeak))
        XCTAssertEqual(OnboardingFlow.previousStep(from: .trySample), .downloadModel)
        XCTAssertNil(OnboardingFlow.previousStep(from: .downloadModel))

        XCTAssertEqual(OnboardingFlow.initialStep(hasInstalledModel: true), .trySample)
        XCTAssertEqual(OnboardingFlow.initialStep(hasInstalledModel: false), .downloadModel)
        XCTAssertEqual(OnboardingStep.readyToSpeak.number, 3)
    }

    // MARK: TextNormalize

    func testTextNormalizePassesCohereThroughUntouched() {
        let raw = "Bonjour ,  le monde ?"
        XCTAssertEqual(TextNormalize.normalize(raw, lang: "fr", kind: .cohere), raw)
        XCTAssertEqual(TextNormalize.normalize("   ", lang: "fr", kind: .cohere), "")
        // Cohere 的中文结果也不能被改写（它自己会出标点）
        let chinese = "你好 ，世界 ！"
        XCTAssertEqual(TextNormalize.normalize(chinese, lang: "zh", kind: .cohere), chinese)
    }

    func testTextNormalizeCleansOtherModels() {
        XCTAssertEqual(
            TextNormalize.normalize("bonjour ,  le monde ?", lang: "fr", kind: .canary),
            "Bonjour, le monde\u{202F}?"
        )
        XCTAssertEqual(
            TextNormalize.normalize("今天 天气 不错 , 我们 出去 走走", lang: "zh", kind: .whisper),
            "今天天气不错，我们出去走走"
        )
        XCTAssertEqual(
            TextNormalize.normalize("100 % de 3 , 14", lang: "fr", kind: .qwen),
            "100% de 3,14"
        )
        // 法语钟点：14 h 30 → 14h30
        XCTAssertEqual(
            TextNormalize.normalize("rendez-vous à 14 h 30", lang: "fr", kind: .canary),
            "Rendez-vous à 14h30"
        )
        // 非法语不加窄空格
        XCTAssertEqual(
            TextNormalize.normalize("really ?  ok", lang: "en", kind: .whisper),
            "Really? ok"
        )
        XCTAssertEqual(TextNormalize.normalize("\n\n", lang: "fr", kind: .canary), "")
    }

    func testTextNormalizeIsIdempotentForFrench() {
        let once = TextNormalize.normalize("bonjour , comment ça va ?", lang: "fr", kind: .canary)
        let twice = TextNormalize.normalize(once, lang: "fr", kind: .canary)
        XCTAssertEqual(once, twice)
        XCTAssertEqual(once, "Bonjour, comment ça va\u{202F}?")
    }

    // MARK: SrtExport

    func testSrtTimestampFormat() {
        XCTAssertEqual(SrtExport.ts(0), "00:00:00,000")
        XCTAssertEqual(SrtExport.ts(3725.5), "01:02:05,500")
        XCTAssertEqual(SrtExport.ts(0.9996), "00:00:01,000")
        XCTAssertEqual(SrtExport.ts(-3), "00:00:00,000")
        XCTAssertEqual(SrtExport.clock(3725.5), "02:05")
    }

    func testSrtExportWithAndWithoutSpeakerLabels() {
        let lines = [
            FinalLine(id: "1", startSec: 0, endSec: 1.5, text: "Bonjour",
                      translation: "你好", model: "Cohere", language: "fr",
                      targetLang: "zh", speakerSide: "A", speakerLabel: "S1"),
            FinalLine(id: "2", startSec: 1.6, endSec: 3.0, text: "Salut",
                      translation: "", speakerLabel: "")
        ]

        let bilingual = SrtExport.toSrt(lines)
        XCTAssertTrue(bilingual.contains("1\n00:00:00,000 --> 00:00:01,500\n[S1] Bonjour\n你好\n"))
        XCTAssertTrue(bilingual.contains("2\n00:00:01,600 --> 00:00:03,000\nSalut\n"))
        XCTAssertFalse(bilingual.contains("[S1] Salut"))

        let sourceOnly = SrtExport.toSrt(lines, bilingual: false)
        XCTAssertFalse(sourceOnly.contains("你好"))
        XCTAssertTrue(sourceOnly.contains("[S1] Bonjour"))

        // 空行被跳过，序号连续
        let spaced = SrtExport.toSrt([
            FinalLine(id: "a", startSec: 0, endSec: 1, text: "   "),
            FinalLine(id: "b", startSec: 1, endSec: 2, text: "Deux")
        ])
        XCTAssertTrue(spaced.hasPrefix("1\n"))
        XCTAssertFalse(spaced.contains("2\n"))
    }

    func testTxtExportHeaderSpeakerAndTranslation() {
        let lines = [
            FinalLine(id: "1", startSec: 0, endSec: 61.5, text: "Bonjour",
                      translation: "你好", model: "Cohere", language: "fr",
                      speakerLabel: "S1")
        ]
        let txt = SrtExport.toTxt(lines, bilingual: true, header: "会议记录")
        let expected = """
        会议记录
        ------------------------------------------------
        [00:00 - 01:01] [S1] Bonjour  (Cohere · fr)
            → 你好

        """
        XCTAssertEqual(txt, expected)

        let plain = SrtExport.toTxt(lines, bilingual: false, header: "")
        XCTAssertFalse(plain.contains("→"))
        XCTAssertFalse(plain.contains("----"))
        XCTAssertTrue(plain.hasPrefix("[00:00 - 01:01] [S1] Bonjour"))

        XCTAssertEqual(SrtExport.toTxt([], bilingual: true, header: ""), "(空)\n")
    }
}

// MARK: - 分词器二进制

final class TokenizerBinTests: XCTestCase {

    // MARK: NLLB

    /// 小词表：`<unk> <s> </s> <pad> ▁ h e l l o he hel hell hello ▁hello`
    private func nllbFixture() -> Data {
        BinFixture.nllb(
            pieces: [
                "<unk>", "<s>", "</s>", "<pad>", "\u{2581}",
                "h", "e", "l", "o",
                "he", "hel", "hell", "hello", "\u{2581}hello"
            ],
            merges: [(5, 6), (9, 7), (10, 7), (11, 8), (4, 12)]
        )
    }

    func testNllbParseAndRoundTrip() throws {
        let tok = try NllbBinTokenizer(data: nllbFixture())
        XCTAssertEqual(tok.vocabSize, 14)
        XCTAssertEqual(tok.mergeCount, 5)
        XCTAssertEqual(tok.unkId, 0)
        XCTAssertEqual(tok.bosId, 1)
        XCTAssertEqual(tok.eosId, 2)
        XCTAssertEqual(tok.padId, 3)

        XCTAssertEqual(tok.encode("hello"), [13])
        XCTAssertEqual(tok.decode([13]), "hello")
        XCTAssertEqual(tok.decode(tok.encode("hello")), "hello")
        XCTAssertEqual(tok.encode("").count, 0)
        XCTAssertEqual(tok.id(forPiece: "\u{2581}hello"), 13)
        XCTAssertNil(tok.id(forPiece: "不存在"))
    }

    func testNllbUnknownCharactersFallBackToUnkId() throws {
        let tok = try NllbBinTokenizer(data: nllbFixture())
        let ids = tok.encode("hello \u{1F600}")
        XCTAssertFalse(ids.isEmpty)
        XCTAssertTrue(ids.contains(tok.unkId), "词表外的字符必须落到 unkId，id 序列=\(ids)")
        XCTAssertEqual(tok.decode([0, 1, 2, 3]), "")   // 特殊 token 解码为空
    }

    func testNllbRejectsBrokenFiles() {
        let valid = nllbFixture()

        XCTAssertThrowsError(try NllbBinTokenizer(data: Data(valid.prefix(10)))) { error in
            guard case TokenizerBinError.tooShort(let actual, let minimum) = error else {
                return XCTFail("期望 tooShort，实际 \(error)")
            }
            XCTAssertEqual(actual, 10)
            XCTAssertEqual(minimum, 36)
        }

        XCTAssertThrowsError(try NllbBinTokenizer(data: Data(valid.dropLast(1)))) { error in
            guard case TokenizerBinError.badLength = error else {
                return XCTFail("期望 badLength，实际 \(error)")
            }
        }

        var tamperedMagic = [UInt8](valid)
        tamperedMagic[0] = 0x58   // "XLLB"
        XCTAssertThrowsError(try NllbBinTokenizer(data: Data(tamperedMagic))) { error in
            guard case TokenizerBinError.badMagic(let expected, let actual) = error else {
                return XCTFail("期望 badMagic，实际 \(error)")
            }
            XCTAssertEqual(expected, "NLLB")
            XCTAssertEqual(actual, "XLLB")
        }

        var tamperedVersion = [UInt8](valid)
        tamperedVersion[4] = 2
        XCTAssertThrowsError(try NllbBinTokenizer(data: Data(tamperedVersion))) { error in
            guard case TokenizerBinError.unsupportedVersion(let found) = error else {
                return XCTFail("期望 unsupportedVersion，实际 \(error)")
            }
            XCTAssertEqual(found, 2)
        }

        // offsets 下降（0, 3, 1, …）：长度不变，必须被 offsets 校验抓住
        let badOffsets = BinFixture.nllb(
            pieces: ["a", "b", "c"],
            merges: [],
            offsetOverride: [0, 3, 1, 3]
        )
        XCTAssertThrowsError(try NllbBinTokenizer(data: badOffsets)) { error in
            guard case TokenizerBinError.badOffsets = error else {
                return XCTFail("期望 badOffsets，实际 \(error)")
            }
        }

        // merge 指向词表外
        let badMerge = BinFixture.nllb(pieces: ["a", "b"], merges: [(0, 99)])
        XCTAssertThrowsError(try NllbBinTokenizer(data: badMerge)) { error in
            guard case TokenizerBinError.badMerge = error else {
                return XCTFail("期望 badMerge，实际 \(error)")
            }
        }
    }

    // MARK: SPM

    /// piece 下标 `i` 与模型 vocab id `v` 刻意错开（`v = 40 + i`）；
    /// `▁zzz` 的 `v == -1`，用于验证「映射到 unkId，绝不用下标兜底」。
    private func spmFixture(nVocab: Int = 64, extraVidOverride: (Int, Int32)? = nil) -> Data {
        var vIds: [Int32] = [0, 1, 2, 3, 40, 41, 42, 43, 44, 45, -1, 46]
        if let (index, value) = extraVidOverride { vIds[index] = value }
        return BinFixture.spm(
            pieces: [
                "<unk>", "<s>", "</s>", "<pad>", "\u{2581}",
                "\u{2581}hel", "\u{2581}hell", "\u{2581}hello",
                "lo", "\u{2581}world", "\u{2581}zzz", "h"
            ],
            scores: [0, 0, 0, 0, -3.5, -2.5, -2.0, -1.0, -2.5, -1.2, -1.0, -2.0],
            vIds: vIds,
            nVocab: nVocab
        )
    }

    func testSpmEncodesIntoModelVocabSpace() throws {
        let tok = try SpmBinTokenizer(data: spmFixture())
        XCTAssertEqual(tok.pieceCount, 12)
        XCTAssertEqual(tok.nVocab, 64)
        XCTAssertEqual(tok.unkId, 0)

        let ids = tok.encode("hello")
        XCTAssertEqual(ids, [43])
        XCTAssertNotEqual(ids, [7], "输出必须是 vIds[i]（43），绝不能是 piece 下标 7")
        XCTAssertTrue(ids.allSatisfy { $0 >= 40 }, "内容 id 必须落在模型 vocab 空间：\(ids)")

        XCTAssertEqual(tok.decode([43]), "hello")
        XCTAssertEqual(tok.decode(tok.encode("hello")), "hello")
        XCTAssertEqual(tok.encode("world"), [45])
        XCTAssertEqual(tok.decode([45]), "world")
        XCTAssertEqual(tok.piece(forVocabId: 43), "\u{2581}hello")
        XCTAssertEqual(tok.vocabId(at: 7), 43)
        XCTAssertNil(tok.vocabId(at: 10))
    }

    func testSpmMissingVocabIdMapsToUnkId() throws {
        let tok = try SpmBinTokenizer(data: spmFixture())
        // ▁zzz 的 v == -1 → 输出 unkId，不是下标 10
        XCTAssertEqual(tok.encode("zzz"), [tok.unkId])
        XCTAssertEqual(tok.encode("zzz"), [0])
    }

    func testSpmDecodeUsesReverseTableNotIndices() throws {
        let tok = try SpmBinTokenizer(data: spmFixture())
        // 7 在 piece 下标空间里是 "▁hello"，但在 vocab 空间里没有任何条目 → 必须为空
        XCTAssertEqual(tok.decode([7]), "")
        // 43 才是 "▁hello"
        XCTAssertEqual(tok.decode([43]), "hello")
        // 特殊 token 与未知 id 直接跳过
        XCTAssertEqual(tok.decode([0]), "")
        XCTAssertEqual(tok.decode([1, 2, 3]), "")
        XCTAssertEqual(tok.decode([999]), "")
        XCTAssertEqual(tok.decode([-1]), "")
        XCTAssertEqual(tok.decode([40, 44]), "lo")   // "▁" + "lo" → "▁lo" → 空格 + lo
    }

    func testSpmRejectsBrokenFiles() {
        let valid = spmFixture()

        XCTAssertThrowsError(try SpmBinTokenizer(data: Data(valid.prefix(4)))) { error in
            guard case TokenizerBinError.tooShort = error else {
                return XCTFail("期望 tooShort，实际 \(error)")
            }
        }

        XCTAssertThrowsError(try SpmBinTokenizer(data: Data(valid.dropLast(1)))) { error in
            guard case TokenizerBinError.badLength = error else {
                return XCTFail("期望 badLength，实际 \(error)")
            }
        }

        var tamperedMagic = [UInt8](valid)
        tamperedMagic[0] = 0x41
        XCTAssertThrowsError(try SpmBinTokenizer(data: Data(tamperedMagic))) { error in
            guard case TokenizerBinError.badMagic(let expected, _) = error else {
                return XCTFail("期望 badMagic，实际 \(error)")
            }
            XCTAssertEqual(expected, "SPMU")
        }

        var tamperedVersion = [UInt8](valid)
        tamperedVersion[4] = 9
        XCTAssertThrowsError(try SpmBinTokenizer(data: Data(tamperedVersion))) { error in
            guard case TokenizerBinError.unsupportedVersion(let found) = error else {
                return XCTFail("期望 unsupportedVersion，实际 \(error)")
            }
            XCTAssertEqual(found, 9)
        }

        // v 超出 nVocab
        let badVid = spmFixture(nVocab: 64, extraVidOverride: (7, 999))
        XCTAssertThrowsError(try SpmBinTokenizer(data: badVid)) { error in
            guard case TokenizerBinError.badVocabId(let index, let value, let bound) = error else {
                return XCTFail("期望 badVocabId，实际 \(error)")
            }
            XCTAssertEqual(index, 7)
            XCTAssertEqual(value, 999)
            XCTAssertEqual(bound, 64)
        }

        // v 小于 -1 同样非法（-1 是唯一的「无映射」哨兵）
        let negativeVid = spmFixture(extraVidOverride: (9, -2))
        XCTAssertThrowsError(try SpmBinTokenizer(data: negativeVid))

        // offsets 超出池长度
        let badOffsets = BinFixture.spm(
            pieces: ["a", "b"],
            scores: [0, 0],
            vIds: [0, 1],
            nVocab: 8,
            offsetOverride: [0, 2, 1]
        )
        XCTAssertThrowsError(try SpmBinTokenizer(data: badOffsets)) { error in
            guard case TokenizerBinError.badOffsets = error else {
                return XCTFail("期望 badOffsets，实际 \(error)")
            }
        }
    }
}

// MARK: - 二进制构造器（按 docs/TOKENIZER_BIN_FORMAT.md v1 逐字节拼）

private enum BinFixture {

    static func u32(_ value: UInt32) -> [UInt8] {
        [
            UInt8(value & 0xFF),
            UInt8((value >> 8) & 0xFF),
            UInt8((value >> 16) & 0xFF),
            UInt8((value >> 24) & 0xFF)
        ]
    }

    static func i32(_ value: Int32) -> [UInt8] {
        u32(UInt32(bitPattern: value))
    }

    static func f32(_ value: Float) -> [UInt8] {
        u32(value.bitPattern)
    }

    /// `nllb_tok.bin`：36B header + offsets + UTF-8 pool + merges
    static func nllb(
        pieces: [String],
        merges: [(Int32, Int32)],
        unk: Int32 = 0,
        bos: Int32 = 1,
        eos: Int32 = 2,
        pad: Int32 = 3,
        version: UInt32 = 1,
        magic: String = "NLLB",
        offsetOverride: [UInt32]? = nil
    ) -> Data {
        var pool: [UInt8] = []
        var offsets: [UInt32] = [0]
        for piece in pieces {
            pool.append(contentsOf: Array(piece.utf8))
            offsets.append(UInt32(pool.count))
        }
        var out: [UInt8] = []
        out.append(contentsOf: Array(magic.utf8))
        out.append(contentsOf: u32(version))
        out.append(contentsOf: u32(UInt32(pieces.count)))
        out.append(contentsOf: u32(UInt32(merges.count)))
        out.append(contentsOf: i32(unk))
        out.append(contentsOf: i32(bos))
        out.append(contentsOf: i32(eos))
        out.append(contentsOf: i32(pad))
        out.append(contentsOf: u32(UInt32(pool.count)))
        for offset in (offsetOverride ?? offsets) {
            out.append(contentsOf: u32(offset))
        }
        out.append(contentsOf: pool)
        for (left, right) in merges {
            out.append(contentsOf: i32(left))
            out.append(contentsOf: i32(right))
        }
        return Data(out)
    }

    /// `spm_tok.bin`：36B header + offsets + UTF-8 pool + scores + vocabIds
    static func spm(
        pieces: [String],
        scores: [Float],
        vIds: [Int32],
        nVocab: Int,
        unk: Int32 = 0,
        bos: Int32 = 1,
        eos: Int32 = 2,
        pad: Int32 = 3,
        version: UInt32 = 1,
        magic: String = "SPMU",
        offsetOverride: [UInt32]? = nil
    ) -> Data {
        var pool: [UInt8] = []
        var offsets: [UInt32] = [0]
        for piece in pieces {
            pool.append(contentsOf: Array(piece.utf8))
            offsets.append(UInt32(pool.count))
        }
        var out: [UInt8] = []
        out.append(contentsOf: Array(magic.utf8))
        out.append(contentsOf: u32(version))
        out.append(contentsOf: u32(UInt32(pieces.count)))
        out.append(contentsOf: u32(UInt32(nVocab)))
        out.append(contentsOf: i32(unk))
        out.append(contentsOf: i32(bos))
        out.append(contentsOf: i32(eos))
        out.append(contentsOf: i32(pad))
        out.append(contentsOf: u32(UInt32(pool.count)))
        for offset in (offsetOverride ?? offsets) {
            out.append(contentsOf: u32(offset))
        }
        out.append(contentsOf: pool)
        for score in scores {
            out.append(contentsOf: f32(score))
        }
        for value in vIds {
            out.append(contentsOf: i32(value))
        }
        return Data(out)
    }
}
