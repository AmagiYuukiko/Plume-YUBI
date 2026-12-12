//
//  PlumeModels.swift
//  PlumeCore —— 与 UI / 引擎解耦的纯值类型层（Swift 5.9 / Swift 6 兼容）
//
//  设计约束：
//  1. 所有值类型标注 `Sendable`（Swift 6 严格并发下可跨 actor 传递）；
//  2. 与 Android 端 `core/ModelSpecs.kt` / `core/LangPolicy.kt` / `core/AsrSettings.kt`
//     保持字段级对齐，行为一致（体积、内存、语言锁规则、双语路由）；
//  3. 零平台依赖：只 import Foundation，可在 iOS 16+ / macOS 13+ / Linux 上编译与测试。
//

import Foundation

// MARK: - 模型种类

/// ASR 模型家族。语言作用方式、是否支持提示词、是否流式都由它决定。
public enum ModelKind: String, Codable, CaseIterable, Sendable {
    case cohere
    case whisper
    case qwen
    case canary
    case zipformerStream

    /// 该模型是否原生支持「锁定语言」（Qwen / Zipformer 流式只能自动检测）。
    public var supportsLanguageLock: Bool {
        switch self {
        case .cohere, .whisper, .canary: return true
        case .qwen, .zipformerStream: return false
        }
    }

    /// 该模型能否在同一进程内即时切换语种（false = 需重建 recognizer）。
    public var locksAtBuildTime: Bool {
        self == .canary
    }

    /// 便于 UI 直接展示的短名。
    public var displayName: String {
        switch self {
        case .cohere: return "Cohere"
        case .whisper: return "Whisper"
        case .qwen: return "Qwen3-ASR"
        case .canary: return "Canary"
        case .zipformerStream: return "Zipformer 流式"
        }
    }
}

// MARK: - 模型描述

/// 一个可下载 / 可加载的 ASR 模型。模型不进 App 包，放在 App 支持目录下。
public struct ModelSpec: Identifiable, Equatable, Hashable, Codable, Sendable {
    public let id: String
    public let label: String
    public let short: String
    public let kind: ModelKind
    /// 目录候选名（老版本目录名在前、新版本在后，按顺序探测）。
    public let dirNames: [String]
    /// 目录内必需文件（目录类条目只要求存在，文件类要求非空）。
    public let required: [String]
    public let packedMb: Int
    public let unpackedMb: Int
    public let ramMb: Int
    public let lockedLanguages: Bool
    /// `"full"` / `"partial"` / `"none"`
    public let promptSupport: String
    public let note: String
    public let tagline: String
    public let tags: [String]
    public let streaming: Bool

    public init(
        id: String,
        label: String,
        short: String,
        kind: ModelKind,
        dirNames: [String],
        required: [String],
        packedMb: Int,
        unpackedMb: Int,
        ramMb: Int,
        lockedLanguages: Bool,
        promptSupport: String,
        note: String,
        tagline: String,
        tags: [String] = [],
        streaming: Bool = false
    ) {
        self.id = id
        self.label = label
        self.short = short
        self.kind = kind
        self.dirNames = dirNames
        self.required = required
        self.packedMb = packedMb
        self.unpackedMb = unpackedMb
        self.ramMb = ramMb
        self.lockedLanguages = lockedLanguages
        self.promptSupport = promptSupport
        self.note = note
        self.tagline = tagline
        self.tags = tags
        self.streaming = streaming
    }

    /// 首选目录名。
    public var dirName: String { dirNames.first ?? id }

    /// 收起状态的一行摘要：`1.6 GB · 3.5 GB 内存 · 可锁语言`
    public func summaryText() -> String {
        let size = ModelSpec.sizeText(packedMb)
        let ram = ramMb >= 1000
            ? String(format: "%.1f GB 内存", Double(ramMb) / 1000.0)
            : "\(ramMb) MB 内存"
        let lang = lockedLanguages ? "可锁语言" : "自动识别语种"
        return "\(size) · \(ram) · \(lang)"
    }

    /// 口语化内存提示：`占用内存约 3.5 GB`
    public func ramText() -> String {
        ramMb >= 1000
            ? String(format: "占用内存约 %.1f GB", Double(ramMb) / 1000.0)
            : "占用内存约 \(ramMb) MB"
    }

    /// 体积文本：`压缩 1.6 GB / 解压 ~2.9 GB`
    public func sizeText() -> String {
        "压缩 \(ModelSpec.sizeText(packedMb)) / 解压 ~\(ModelSpec.sizeText(unpackedMb))"
    }

    /// 语言锁 + 提示词能力，一行说清。
    public func abilityText() -> String {
        let lang = lockedLanguages ? "可锁定语言" : "不支持锁定语言（自动判断语种）"
        let prompt: String
        switch promptSupport {
        case "full": prompt = "支持本地提示词热词"
        case "partial": prompt = "部分支持提示词（改热词需重载）"
        default: prompt = "不支持提示词热词"
        }
        return "\(lang) · \(prompt)"
    }

    public func promptText() -> String {
        switch promptSupport {
        case "full": return "本地提示词：完全支持（热词即时生效）"
        case "partial": return "本地提示词：部分支持（热词需重建模型）"
        default: return "本地提示词：不支持（仅用于云端纠错）"
        }
    }

    private static func sizeText(_ mb: Int) -> String {
        mb >= 1000 ? String(format: "%.1f GB", Double(mb) / 1000.0) : "\(mb) MB"
    }
}

// MARK: - 模型注册表

/// 与 Android `ModelSpecs.kt` 对齐的静态注册表（体积 / 内存 / 能力逐项一致）。
public enum ModelSpecs {

    public static let canary = ModelSpec(
        id: "canary-180m",
        label: "NVIDIA Canary 180M Flash INT8",
        short: "Canary",
        kind: .canary,
        dirNames: ["sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8"],
        required: ["encoder.int8.onnx", "decoder.int8.onnx", "tokens.txt"],
        packedMb: 147,
        unpackedMb: 200,
        ramMb: 480,
        lockedLanguages: true,
        promptSupport: "none",
        note: "四语（法 / 英 / 西 / 德）可锁定；体积只有 Cohere 的 1/11，准确度略低一档",
        tagline: "最省：147 MB、内存约 480 MB，法语能锁定语种；出门随手记、长时间录音都扛得住",
        tags: ["最省", "锁语言", "480MB"]
    )

    public static let qwen = ModelSpec(
        id: "qwen3-asr",
        label: "Qwen3-ASR 0.6B INT8",
        short: "Qwen3-ASR",
        kind: .qwen,
        dirNames: [
            "sherpa-onnx-qwen3-asr-1.7B-int8",
            "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25"
        ],
        required: ["conv_frontend.onnx", "encoder.int8.onnx", "decoder.int8.onnx", "tokenizer"],
        packedMb: 838,
        unpackedMb: 900,
        ramMb: 1700,
        lockedLanguages: false,
        promptSupport: "full",
        note: "支持本地热词提示词；放入 1.7B 文件可自动识别为大模型",
        tagline: "认术语：把会议里的专业词写进提示词就能被读对，热词改完立即生效；速度中上",
        tags: ["术语", "1.7GB"]
    )

    public static let whisper = ModelSpec(
        id: "whisper-turbo",
        label: "Whisper Large-v3-Turbo INT8",
        short: "Whisper",
        kind: .whisper,
        dirNames: ["sherpa-onnx-whisper-turbo"],
        required: ["turbo-encoder.int8.onnx", "turbo-decoder.int8.onnx", "turbo-tokens.txt"],
        packedMb: 538,
        unpackedMb: 680,
        ramMb: 1700,
        lockedLanguages: true,
        promptSupport: "none",
        note: "支持锁定语言或自动检测；速度较慢，适合定稿",
        tagline: "最稳但最慢：能锁定语种也能自动检测，约 1 倍实时，适合事后整理录音",
        tags: ["最稳", "锁语言", "1.7GB"]
    )

    public static let cohere = ModelSpec(
        id: "cohere-2b",
        label: "Cohere Transcribe 2B INT8",
        short: "Cohere",
        kind: .cohere,
        dirNames: ["sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01"],
        required: ["encoder.int8.onnx", "encoder.int8.onnx.data", "decoder.int8.onnx", "tokens.txt"],
        packedMb: 1621,
        unpackedMb: 2900,
        ramMb: 3500,
        lockedLanguages: true,
        promptSupport: "none",
        note: "法语最强，必须指定语言；内存占用大，建议 12GB 以上机型",
        tagline: "法语最准：2B 大模型，适合正式会议与术语多的场合；占内存大，8GB 手机慎用",
        tags: ["最准", "锁语言", "3.5GB"]
    )

    public static let zipformerStream = ModelSpec(
        id: "zipformer-stream",
        label: "Zipformer Bilingual Streaming INT8",
        short: "Zipformer流式",
        kind: .zipformerStream,
        dirNames: ["sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20"],
        required: [
            "encoder-epoch-99-avg-1.int8.onnx",
            "decoder-epoch-99-avg-1.int8.onnx",
            "joiner-epoch-99-avg-1.int8.onnx",
            "tokens.txt"
        ],
        packedMb: 186,
        unpackedMb: 210,
        ramMb: 350,
        lockedLanguages: false,
        promptSupport: "none",
        note: "中英双语在线流式模型，约 0.2s 首字出字；不支持法语与语言锁",
        tagline: "极速流式：186 MB、内存约 350 MB，中英双语边说边出字（约 0.2s 首字延迟）",
        tags: ["极速流式", "0.2s延迟", "350MB"],
        streaming: true
    )

    /// 展示顺序与 Android 一致：Cohere（最准）→ Whisper → Qwen → Canary → Zipformer。
    public static let all: [ModelSpec] = [cohere, whisper, qwen, canary, zipformerStream]

    public static let defaultId = "cohere-2b"

    /// 按 id 取模型，找不到时回落到默认模型（绝不返回 nil，UI 可以放心直接用）。
    public static func byId(_ id: String?) -> ModelSpec {
        byIdOrNull(id) ?? cohere
    }

    public static func byIdOrNull(_ id: String?) -> ModelSpec? {
        guard let id, !id.isEmpty else { return nil }
        return all.first { $0.id == id }
    }

    /// 支持语言锁的模型 id 集合。
    public static var lockableIds: [String] { all.filter(\.lockedLanguages).map(\.id) }
}

// MARK: - 语言策略

/// 语言锁规则（与 Android `LangPolicy.kt` / 桌面端 `effective_language` 一致）：
/// - Cohere：原生必须指定语言，恒锁定，忽略开关；
/// - Whisper：开关打开 → 锁定所选语言，关闭 → 自动检测；
/// - Canary：四语（法 / 英 / 西 / 德）构建期锁定，超出范围回落 `fr`；
/// - Qwen / Zipformer 流式：原生自动检测，开关无效。
public enum LangPolicy {

    public static let supportedLangs: [String] = [
        "fr", "zh", "en", "es", "de", "ja", "ko", "it", "pt", "ru", "ar", "nl", "pl", "vi"
    ]

    /// Cohere / Whisper 可选的 14 语（与 `supportedLangs` 同一集合）。
    public static let cohereLangs: [String] = supportedLangs

    /// Canary 只认这四种。
    public static let canaryLangs: [String] = ["fr", "en", "es", "de"]

    /// 首页快捷 chip 的候选，按模型能力取交集。
    public static let quickLangs: [String] = ["fr", "en", "zh"]

    public static func label(_ code: String) -> String {
        switch code {
        case "fr": return "法语 fr"
        case "en": return "英语 en"
        case "zh": return "中文 zh"
        case "de": return "德语 de"
        case "es": return "西语 es"
        case "it": return "意语 it"
        case "pt": return "葡语 pt"
        case "ru": return "俄语 ru"
        case "nl": return "荷语 nl"
        case "pl": return "波语 pl"
        case "ja": return "日语 ja"
        case "ko": return "韩语 ko"
        case "vi": return "越语 vi"
        case "ar": return "阿语 ar"
        case "": return "未指定"
        default: return code
        }
    }

    /// 当前模型可选的语言；空数组表示该模型不支持锁定语言。
    public static func langsFor(kind: ModelKind) -> [String] {
        switch kind {
        case .cohere, .whisper: return cohereLangs
        case .canary: return canaryLangs
        case .qwen, .zipformerStream: return []
        }
    }

    /// 首页快捷 chip：跟模型支持的语言取交集，不足两条就用模型自己的前两个。
    public static func quickFor(kind: ModelKind) -> [String] {
        let langs = langsFor(kind: kind)
        if langs.isEmpty { return [] }
        let hit = quickLangs.filter { langs.contains($0) }
        return hit.count >= 2 ? hit : Array(langs.prefix(2))
    }

    public static func lockSupported(kind: ModelKind) -> Bool {
        kind.supportsLanguageLock
    }

    /// 一次推理真正要传给引擎的语言参数。
    /// - Returns: `language` 为空串表示「交给模型自动检测」；`locked` 表示这次是强制锁定。
    public static func effective(
        kind: ModelKind,
        lock: Bool,
        lang: String
    ) -> (language: String, locked: Bool) {
        let normalized = normalizeCode(lang)
        let base = normalized.isEmpty ? "fr" : normalized
        switch kind {
        case .cohere:
            // Cohere 原生要求指定语言，开关无效。
            return (base, true)
        case .whisper:
            return lock ? (base, true) : ("", false)
        case .canary:
            return (canaryLangs.contains(base) ? base : "fr", true)
        case .qwen, .zipformerStream:
            return ("", false)
        }
    }

    /// 语言码归一化：`zh-Hans` / `pt_BR` / `FR` → `zh` / `pt` / `fr`。
    public static func normalizeCode(_ raw: String) -> String {
        let clean = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if clean.isEmpty { return "" }
        return String(clean.split(whereSeparator: { $0 == "-" || $0 == "_" }).first ?? "")
    }
}

// MARK: - 双语对话

/// 说话人一侧：A = `BilingualConfig.langA`，B = `BilingualConfig.langB`。
public enum SpeakerSide: String, Codable, Equatable, Hashable, Sendable {
    case a = "A"
    case b = "B"

    public var other: SpeakerSide { self == .a ? .b : .a }

    /// 界面上的对侧提示：`A → B`
    public var displayName: String { rawValue }
}

/// 双语对话配置（默认 中文 ↔ 法语）。
public struct BilingualConfig: Equatable, Codable, Sendable {
    public var enabled: Bool
    public var langA: String
    public var langB: String

    public init(enabled: Bool = false, langA: String = "zh", langB: String = "fr") {
        self.enabled = enabled
        self.langA = langA
        self.langB = langB
    }

    /// 某一侧使用的语言码。
    public func lang(for side: SpeakerSide) -> String {
        side == .a ? langA : langB
    }

    /// 对侧语言码（= 该侧的翻译目标）。
    public func target(for side: SpeakerSide) -> String {
        side == .a ? langB : langA
    }
}

/// 一次路由决策：这句归哪一侧、原文是什么语言、要译成什么语言。
public struct RouteDecision: Equatable, Codable, Sendable {
    public var side: SpeakerSide
    public var detectedLang: String
    public var targetLang: String

    public init(side: SpeakerSide, detectedLang: String, targetLang: String) {
        self.side = side
        self.detectedLang = detectedLang
        self.targetLang = targetLang
    }
}

/// 双语双向对话的纯逻辑路由层。
///
/// 两种交互形态由模型能力决定：
/// - **自动检测**（Qwen / Whisper / Zipformer 流式）：持续听，逐句判别语种后路由；
/// - **双按钮**（Cohere / Canary）：同一时间只能锁单语，谁说话就按谁的按钮。
public enum BilingualRouter {

    /// 该模型是否走「自动检测」形态。
    public static func autoDetects(kind: ModelKind) -> Bool {
        switch kind {
        case .qwen, .whisper, .zipformerStream: return true
        case .cohere, .canary: return false
        }
    }

    /// 双语路由。
    ///
    /// - Parameters:
    ///   - text: 这一句的识别原文。
    ///   - modelDetectedLang: ASR 自带的语种（Qwen / Whisper 可能给 `"fr"` / `"<|zh|>"` / `"Chinese"`）。
    ///   - config: 双语配置（A / B 两种语言）。
    ///   - activeSide: 双按钮模式下用户按下的按钮；自动检测模式下仅作为兜底。
    ///   - autoDetectModel: 模型是否支持多语自动检测。
    /// - Returns: 侧别 + 检测到的语种 + 翻译目标语种。
    public static func route(
        text: String,
        modelDetectedLang: String?,
        config: BilingualConfig,
        activeSide: SpeakerSide,
        autoDetectModel: Bool
    ) -> RouteDecision {
        let a = fallback(config.langA, "zh")
        let b = fallback(config.langB, "fr")

        // 双按钮：语种由按钮决定，不看文本也不看模型。
        guard autoDetectModel else {
            let side = activeSide
            return RouteDecision(
                side: side,
                detectedLang: side == .a ? a : b,
                targetLang: side == .a ? b : a
            )
        }

        let detected = detectLang(
            text: text,
            langA: a,
            langB: b,
            modelDetectedLang: modelDetectedLang
        )
        let side: SpeakerSide = (b != a && detected == b) ? .b : .a
        return RouteDecision(
            side: side,
            detectedLang: detected,
            targetLang: side == .a ? b : a
        )
    }

    /// 在两种语言之间判别一段文本（不涉及 UI 状态，便于单测）。
    ///
    /// 优先级：跨文字体系时以文字体系为准（中文 vs 拉丁永远判得出来）→ 采信 ASR 语种 →
    /// 拉丁词法（变音符号 + 停用词）→ 回落 A。
    public static func detectLang(
        text: String,
        langA: String,
        langB: String,
        modelDetectedLang: String? = nil
    ) -> String {
        let a = fallback(langA, "zh")
        let b = fallback(langB, "fr")
        if a == b { return a }

        if let byScript = pickByScript(text: text, a: a, b: b) { return byScript }

        let asr = normalizeDetected(modelDetectedLang)
        if !asr.isEmpty, asr == a || asr == b { return asr }

        if let byLexical = pickByLexical(text: text, a: a, b: b) { return byLexical }
        return a
    }

    // MARK: 内部实现

    private enum ScriptFamily {
        case han, kana, hangul, arabic, greek, latin, other
    }

    private struct ScriptCounts {
        var han = 0
        var kana = 0
        var hangul = 0
        var arabic = 0
        var greek = 0
        var latin = 0
        var total: Int { han + kana + hangul + arabic + greek + latin }
    }

    private static func fallback(_ raw: String, _ def: String) -> String {
        let code = LangPolicy.normalizeCode(raw)
        if !code.isEmpty { return code }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return trimmed.isEmpty ? def : trimmed
    }

    /// 把 `"<|fr|>"` / `"fr-FR"` / `"French"` / `"ENG"` 归一成 ISO 639-1。
    public static func normalizeDetected(_ raw: String?) -> String {
        guard let raw else { return "" }
        let lower = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if lower.isEmpty { return "" }
        let runs = lower.split(whereSeparator: { !$0.isLetter }).map(String.init)
        guard !runs.isEmpty else { return "" }
        for run in runs {
            if LangPolicy.supportedLangs.contains(run) { return run }
            if let three = alpha3[run] { return three }
        }
        for run in runs {
            if let name = langNames[run] { return name }
        }
        return ""
    }

    private static let alpha3: [String: String] = [
        "fra": "fr", "fre": "fr", "eng": "en", "zho": "zh", "chi": "zh",
        "deu": "de", "ger": "de", "spa": "es", "ita": "it", "por": "pt",
        "rus": "ru", "nld": "nl", "dut": "nl", "pol": "pl", "jpn": "ja",
        "kor": "ko", "vie": "vi", "ara": "ar"
    ]

    private static let langNames: [String: String] = [
        "french": "fr", "francais": "fr", "français": "fr",
        "english": "en",
        "chinese": "zh", "mandarin": "zh", "中文": "zh",
        "german": "de", "deutsch": "de",
        "spanish": "es", "espanol": "es", "español": "es",
        "italian": "it", "italiano": "it",
        "portuguese": "pt", "portugues": "pt",
        "russian": "ru", "dutch": "nl", "polish": "pl",
        "japanese": "ja", "korean": "ko", "vietnamese": "vi", "arabic": "ar"
    ]

    private static func family(of lang: String) -> ScriptFamily {
        switch lang {
        case "zh": return .han
        case "ja": return .kana
        case "ko": return .hangul
        case "ar": return .arabic
        case "fr", "en", "de", "es", "it", "pt", "nl", "pl", "vi", "ru": return .latin
        default: return .other
        }
    }

    private static func countScripts(_ text: String) -> ScriptCounts {
        var c = ScriptCounts()
        for scalar in text.unicodeScalars where scalar.properties.isAlphabetic {
            switch scalar.value {
            case 0x3040...0x30FF, 0x31F0...0x31FF:
                c.kana += 1
            case 0x3400...0x4DBF, 0x4E00...0x9FFF, 0xF900...0xFAFF, 0x3005...0x3007:
                c.han += 1
            case 0xAC00...0xD7AF:
                c.hangul += 1
            case 0x0600...0x06FF:
                c.arabic += 1
            case 0x0370...0x03FF:
                c.greek += 1
            case 0x0041...0x005A, 0x0061...0x007A, 0x00C0...0x024F, 0x1E00...0x1EFF:
                c.latin += 1
            default:
                break
            }
        }
        return c
    }

    private static func score(_ family: ScriptFamily, _ c: ScriptCounts) -> Int {
        switch family {
        case .han: return c.han * 3
        case .kana: return c.kana * 4 + c.han * 3
        case .hangul: return c.hangul * 3
        case .arabic: return c.arabic * 3
        case .greek: return c.greek * 3
        case .latin: return c.latin
        case .other: return 0
        }
    }

    private static func pickByScript(text: String, a: String, b: String) -> String? {
        let fa = family(of: a)
        let fb = family(of: b)
        if fa == .other || fb == .other { return nil }
        // 同一文字体系（fr↔en、fr↔de）交给词法打分。
        if fa == fb { return nil }
        let counts = countScripts(text)
        if counts.total == 0 { return nil }
        let sa = score(fa, counts)
        let sb = score(fb, counts)
        if sa == 0 && sb == 0 { return nil }
        if sa != sb { return sa > sb ? a : b }
        // 平手：只有汉字没有假名时更像中文。
        if fa == .han && fb == .kana { return a }
        if fb == .han && fa == .kana { return b }
        return nil
    }

    private static func pickByLexical(text: String, a: String, b: String) -> String? {
        guard family(of: a) == .latin, family(of: b) == .latin else { return nil }
        let low = text.lowercased()
        if low.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return nil }
        let tokens = low.split(whereSeparator: { !($0.isLetter || $0 == "'") }).map(String.init)
        let sa = lexicalScore(low, tokens, a)
        let sb = lexicalScore(low, tokens, b)
        if sa == sb { return nil }
        return sa > sb ? a : b
    }

    private static func lexicalScore(_ low: String, _ tokens: [String], _ lang: String) -> Int {
        var score = 0
        let marks = marksByLang[lang] ?? ""
        if !marks.isEmpty {
            for ch in low where marks.contains(ch) { score += 3 }
        }
        guard let stops = stopwords[lang] else { return score }
        for token in tokens where stops.contains(token) { score += 2 }
        return score
    }

    /// 特色变音符号（彼此尽量不重叠）。
    private static let marksByLang: [String: String] = [
        "fr": "éèêëçàâùûôîïœÿ",
        "de": "äöüß",
        "es": "ñ¿¡",
        "it": "ìò",
        "pt": "ãõ",
        "pl": "ąćęłńśźż",
        "vi": "ăđơưạảấầẩẫậắằẳẵặẹẻẽếềểễệỉịọỏốồổỗộớờởỡợụủứừửữựỳỵỷỹ",
        "ru": "ыэёъ"
    ]

    /// 高频停用词（刻意剔除了跨语言同形词：on / a / or / but / me / an / will …）。
    private static let stopwords: [String: Set<String>] = [
        "fr": [
            "le", "la", "les", "un", "une", "des", "du", "de", "et", "est", "que", "qui",
            "pour", "dans", "avec", "sur", "pas", "je", "tu", "il", "elle", "nous", "vous",
            "ils", "elles", "ce", "cette", "ces", "mais", "au", "aux", "se", "ne", "sa",
            "mon", "ma", "mes", "notre", "votre", "être", "avoir", "fait", "faire", "très",
            "tout", "tous", "bien", "oui", "non", "bonjour", "bonsoir", "merci", "salut",
            "pourquoi", "quand", "où", "aussi", "donc", "comme", "sans", "sous", "entre",
            "encore", "déjà", "toujours", "jamais", "beaucoup", "voudrais", "peux", "peut",
            "suis", "êtes", "sont", "était"
        ],
        "en": [
            "the", "and", "of", "to", "in", "at", "for", "with", "is", "are", "was", "were",
            "be", "been", "being", "am", "you", "he", "she", "it", "we", "they", "him",
            "her", "us", "them", "my", "your", "his", "its", "our", "their", "this", "that",
            "these", "those", "do", "does", "did", "have", "has", "had", "not", "yes",
            "so", "if", "what", "when", "where", "why", "how", "who", "from", "by", "about",
            "like", "please", "hello", "hi", "thanks", "thank", "good", "morning", "evening",
            "sorry", "want", "would", "can", "could", "should", "just", "very", "more"
        ],
        "de": [
            "der", "die", "das", "den", "dem", "des", "ein", "eine", "und", "oder", "aber",
            "ist", "sind", "war", "waren", "ich", "du", "er", "sie", "es", "wir", "ihr",
            "nicht", "kein", "keine", "mit", "für", "von", "zu", "zum", "zur", "auf", "im",
            "am", "bei", "nach", "vor", "über", "unter", "aus", "dass", "weil", "wenn"
        ],
        "es": [
            "el", "la", "los", "las", "una", "unos", "unas", "del", "pero", "son", "era",
            "fue", "ser", "estar", "está", "estoy", "que", "qué", "como", "cómo", "por",
            "para", "con", "sin", "en", "al", "sus", "mis", "nuestro", "yo", "tú", "él",
            "ella", "nosotros", "ellos", "usted", "ustedes", "muy", "más", "también"
        ],
        "it": [
            "il", "lo", "gli", "una", "uno", "del", "della", "sono", "che", "chi", "per",
            "con", "senza", "su", "non", "io", "tu", "lui", "lei", "noi", "voi", "loro",
            "questo", "questa", "questi", "molto", "anche", "perché", "quando", "dove"
        ],
        "pt": [
            "os", "as", "uma", "do", "da", "dos", "das", "ou", "mas", "são", "era", "foi",
            "ser", "estar", "está", "que", "como", "por", "para", "com", "sem", "em", "no",
            "na", "seu", "sua", "meu", "minha", "eu", "tu", "ele", "ela", "nós", "eles"
        ],
        "nl": [
            "het", "een", "of", "maar", "zijn", "was", "waren", "ik", "jij", "hij", "zij",
            "wij", "jullie", "niet", "geen", "met", "voor", "van", "op", "bij", "naar",
            "uit", "dat", "dit", "deze", "die", "wat", "wie", "waar", "waarom", "hoe"
        ],
        "pl": [
            "na", "do", "nie", "się", "jest", "są", "był", "była", "było", "ten", "ta",
            "te", "ja", "ty", "on", "ona", "my", "wy", "oni", "ale", "lub", "że", "jak",
            "co", "kto", "gdzie", "kiedy", "dlaczego", "dla", "przez", "bez", "pod", "nad"
        ],
        "vi": [
            "và", "của", "là", "không", "tôi", "bạn", "có", "được", "những", "các", "một",
            "cho", "với", "trong", "này", "đó", "thì", "mà", "như", "rất", "cũng", "đã",
            "sẽ", "đang", "ở", "ra", "vào", "lên", "xuống", "chào", "cảm", "ơn"
        ]
    ]
}

// MARK: - 设置

/// 全部可调参数（与 Android `AsrSettings` 的可迁移子集对齐）。
public struct AsrSettings: Equatable, Codable, Sendable {
    public var modelId: String
    public var threads: Int
    public var rollingPreview: Bool
    public var languageLock: Bool
    public var language: String
    public var prompt: String
    public var autoTranslate: Bool
    public var targetLang: String
    public var bilingualMode: Bool
    public var bilingualLangA: String
    public var bilingualLangB: String
    public var diarizationEnabled: Bool
    public var diarizationNumClusters: Int
    public var diarizationThreshold: Float

    public init(
        modelId: String = ModelSpecs.defaultId,
        threads: Int = 4,
        rollingPreview: Bool = true,
        languageLock: Bool = true,
        language: String = "fr",
        prompt: String = "",
        autoTranslate: Bool = false,
        targetLang: String = "zh",
        bilingualMode: Bool = false,
        bilingualLangA: String = "zh",
        bilingualLangB: String = "fr",
        diarizationEnabled: Bool = false,
        diarizationNumClusters: Int = 0,
        diarizationThreshold: Float = 0.5
    ) {
        self.modelId = modelId
        self.threads = threads
        self.rollingPreview = rollingPreview
        self.languageLock = languageLock
        self.language = language
        self.prompt = prompt
        self.autoTranslate = autoTranslate
        self.targetLang = targetLang
        self.bilingualMode = bilingualMode
        self.bilingualLangA = bilingualLangA
        self.bilingualLangB = bilingualLangB
        self.diarizationEnabled = diarizationEnabled
        self.diarizationNumClusters = diarizationNumClusters
        self.diarizationThreshold = diarizationThreshold
    }

    /// 当前模型（id 非法时自动回落默认模型）。
    public var model: ModelSpec { ModelSpecs.byId(modelId) }

    public var kind: ModelKind { model.kind }

    public var bilingualConfig: BilingualConfig {
        BilingualConfig(enabled: bilingualMode, langA: bilingualLangA, langB: bilingualLangB)
    }

    /// 单语模式下引擎真正使用的语言（空串 = 自动检测）。
    public var engineLanguage: String {
        LangPolicy.effective(kind: kind, lock: languageLock, lang: language).language
    }

    public var langDecision: (language: String, locked: Bool) {
        LangPolicy.effective(kind: kind, lock: languageLock, lang: language)
    }

    /// 热词提取：提示词里 `,` `，` `;` `\n` 分隔的短词。
    public var hotwords: [String] {
        prompt
            .split(whereSeparator: { ",，;；\n".contains($0) })
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }
    }

    /// 把越界字段拉回合法区间。**所有入口（磁盘读回、UI 写入、引导预设）都必须过一遍。**
    public func sanitized() -> AsrSettings {
        var copy = self
        copy.modelId = ModelSpecs.byIdOrNull(modelId) != nil ? modelId : ModelSpecs.defaultId
        copy.threads = AsrSettings.nearestThreads(threads)
        copy.language = LangPolicy.supportedLangs.contains(language) ? language : "fr"
        copy.targetLang = LangPolicy.supportedLangs.contains(targetLang) ? targetLang : "zh"
        copy.prompt = String(prompt.prefix(4000))

        let a = LangPolicy.supportedLangs.contains(bilingualLangA) ? bilingualLangA : "zh"
        var b = LangPolicy.supportedLangs.contains(bilingualLangB) ? bilingualLangB : "fr"
        if b == a { b = (a == "fr") ? "zh" : "fr" }
        copy.bilingualLangA = a
        copy.bilingualLangB = b

        copy.diarizationNumClusters = min(max(diarizationNumClusters, 0), 12)
        copy.diarizationThreshold = min(max(diarizationThreshold, 0.1), 0.9)
        return copy
    }

    private static let threadOptions = [1, 2, 4, 6, 8]

    private static func nearestThreads(_ value: Int) -> Int {
        var best = 4
        var bestDelta = Int.max
        for option in threadOptions {
            let delta = abs(option - value)
            if delta < bestDelta {
                bestDelta = delta
                best = option
            }
        }
        return best
    }
}

// MARK: - 定稿

/// 一条定稿（时间轴以整段录音起点为 0）。
public struct FinalLine: Identifiable, Equatable, Codable, Sendable {
    public var id: String
    public var startSec: Double
    public var endSec: Double
    public var text: String
    public var translation: String
    public var correctedSource: String
    public var model: String
    public var language: String
    public var inferMs: Int64
    /// 双语对话：这条译文的目标语种（空 = 单语模式）。
    public var targetLang: String
    /// 双语对话：说话人一侧，`"A"` / `"B"`（空 = 单语模式）。
    public var speakerSide: String
    /// 说话人分离结果：`"S1"` / `"S2"`…（空 = 未分离）。
    public var speakerLabel: String

    public init(
        id: String = UUID().uuidString,
        startSec: Double = 0,
        endSec: Double = 0,
        text: String = "",
        translation: String = "",
        correctedSource: String = "",
        model: String = "",
        language: String = "",
        inferMs: Int64 = 0,
        targetLang: String = "",
        speakerSide: String = "",
        speakerLabel: String = ""
    ) {
        self.id = id
        self.startSec = startSec
        self.endSec = endSec
        self.text = text
        self.translation = translation
        self.correctedSource = correctedSource
        self.model = model
        self.language = language
        self.inferMs = inferMs
        self.targetLang = targetLang
        self.speakerSide = speakerSide
        self.speakerLabel = speakerLabel
    }

    public var duration: Double { max(0, endSec - startSec) }

    /// 导出用原文：有校正稿优先用校正稿。
    public var displaySource: String {
        let corrected = correctedSource.trimmingCharacters(in: .whitespacesAndNewlines)
        return corrected.isEmpty ? text : corrected
    }

    /// 有说话人标签时的导出前缀：`[S1] `。
    public var speakerPrefix: String {
        let label = speakerLabel.trimmingCharacters(in: .whitespacesAndNewlines)
        return label.isEmpty ? "" : "[\(label)] "
    }
}

// MARK: - 说话人分离

/// 一段说话人分离结果（来自引擎，秒为单位，与录音起点对齐）。
public struct DiarizationSegment: Equatable, Codable, Sendable {
    public var startSec: Double
    public var endSec: Double
    public var speaker: Int
    public var confidence: Float

    public init(startSec: Double, endSec: Double, speaker: Int, confidence: Float = 1.0) {
        self.startSec = startSec
        self.endSec = endSec
        self.speaker = speaker
        self.confidence = confidence
    }

    public var duration: Double { max(0, endSec - startSec) }
}

/// 把分离结果落到定稿上：按最大时间重叠匹配，无重叠回退到最近的段（≤ `maxGapSec`），
/// 再按首次出现顺序归一化成 `S1` / `S2` …（保证 UI 上第一句永远是 S1）。
public enum SpeakerAssigner {

    public static func assign(
        lines: [FinalLine],
        segments: [DiarizationSegment],
        minOverlapRatio: Double = 0.15,
        maxGapSec: Double = 0.5
    ) -> [FinalLine] {
        guard !lines.isEmpty, !segments.isEmpty else { return lines }

        var picked: [Int?] = []
        picked.reserveCapacity(lines.count)
        for line in lines {
            picked.append(
                bestSpeaker(
                    for: line,
                    segments: segments,
                    minOverlapRatio: minOverlapRatio,
                    maxGapSec: maxGapSec
                )
            )
        }

        // 首次出现顺序 → S1 / S2 …
        var order: [Int] = []
        for speaker in picked {
            guard let speaker else { continue }
            if !order.contains(speaker) { order.append(speaker) }
        }

        var result: [FinalLine] = []
        result.reserveCapacity(lines.count)
        for (index, line) in lines.enumerated() {
            var copy = line
            if let speaker = picked[index], let slot = order.firstIndex(of: speaker) {
                copy.speakerLabel = "S\(slot + 1)"
            }
            result.append(copy)
        }
        return result
    }

    private static func bestSpeaker(
        for line: FinalLine,
        segments: [DiarizationSegment],
        minOverlapRatio: Double,
        maxGapSec: Double
    ) -> Int? {
        let lineStart = min(line.startSec, line.endSec)
        let lineEnd = max(line.startSec, line.endSec)
        let lineDuration = lineEnd - lineStart

        if lineDuration > 0.0001 {
            var bestSpeaker: Int?
            var bestOverlap = 0.0
            for segment in segments {
                let segStart = min(segment.startSec, segment.endSec)
                let segEnd = max(segment.startSec, segment.endSec)
                let overlap = max(0, min(lineEnd, segEnd) - max(lineStart, segStart))
                guard overlap > 0 else { continue }
                let ratio = overlap / lineDuration
                guard ratio >= minOverlapRatio else { continue }
                if overlap > bestOverlap {
                    bestOverlap = overlap
                    bestSpeaker = segment.speaker
                }
            }
            if let bestSpeaker { return bestSpeaker }
        }

        // 回退：时间上最近的段（间隔 ≤ maxGapSec）。同距离取更早的那一段。
        var nearestSpeaker: Int?
        var nearestGap = Double.infinity
        for segment in segments {
            let segStart = min(segment.startSec, segment.endSec)
            let segEnd = max(segment.startSec, segment.endSec)
            let gap: Double
            if segEnd < lineStart {
                gap = lineStart - segEnd
            } else if segStart > lineEnd {
                gap = segStart - lineEnd
            } else {
                gap = 0
            }
            guard gap <= maxGapSec else { continue }
            if gap < nearestGap {
                nearestGap = gap
                nearestSpeaker = segment.speaker
            }
        }
        return nearestSpeaker
    }
}

// MARK: - 首启引导

/// 首次启动三步引导：下载模型 → 试跑示例 → 开始说话。
public enum OnboardingStep: Int, CaseIterable, Sendable {
    case downloadModel = 0
    case trySample = 1
    case readyToSpeak = 2

    /// 界面角标用的序号（从 1 开始）。
    public var number: Int { rawValue + 1 }

    public static var totalSteps: Int { allCases.count }

    public var title: String {
        switch self {
        case .downloadModel: return "下载一个模型"
        case .trySample: return "先试一段示例"
        case .readyToSpeak: return "开始说话"
        }
    }

    public var detail: String {
        switch self {
        case .downloadModel:
            return "模型不进安装包。选「最省」的 Canary（147 MB）先跑起来，之后随时能换。"
        case .trySample:
            return "点内置示例，几秒钟就能看到草稿滚动、定稿出现，不用先对着麦克风说话。"
        case .readyToSpeak:
            return "戴上耳机或靠近麦克风，点一下录制按钮即可。全部识别都在本机完成。"
        }
    }

    public var systemImage: String {
        switch self {
        case .downloadModel: return "arrow.down.circle"
        case .trySample: return "play.circle"
        case .readyToSpeak: return "mic.circle"
        }
    }
}

/// 引导流程的纯逻辑（不依赖任何 UI / 平台类型，可直接单测）。
public enum OnboardingFlow {

    /// 启动时是否弹引导：走完过就不再弹；已经有可用模型的老用户也不打断。
    public static func shouldShow(completed: Bool, hasInstalledModel: Bool) -> Bool {
        !completed && !hasInstalledModel
    }

    /// 下一步；已经是最后一步则返回 `nil`（表示引导结束）。
    public static func nextStep(from current: OnboardingStep) -> OnboardingStep? {
        OnboardingStep(rawValue: current.rawValue + 1)
    }

    /// 上一步；第一步返回 `nil`。
    public static func previousStep(from current: OnboardingStep) -> OnboardingStep? {
        OnboardingStep(rawValue: current.rawValue - 1)
    }

    /// 有可用模型就直接从「试跑示例」开始，否则先下载。
    public static func initialStep(hasInstalledModel: Bool) -> OnboardingStep {
        hasInstalledModel ? .trySample : .downloadModel
    }
}
