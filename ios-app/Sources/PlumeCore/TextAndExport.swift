//
//  TextAndExport.swift
//  PlumeCore —— 识别结果后处理与字幕导出（纯 Foundation，可单测）
//
//  两条完全不同的后处理路线（原因见 Android `core/TextNormalize.kt`）：
//  - Cohere 自带 `usePunct`，标点与大小写都是它算出来的 → **原样透传，一个字都不改**；
//  - Canary / Whisper / Qwen / Zipformer 常吐「没有标点的裸文本」，或 `100 %`、`14 h 30`
//    这类空格错位 → 做轻量化清理：空白折叠、标点规范化、法语窄空格、句首大写。
//
//  注意：本实现**不补终止标点**（不加句号）。Cohere / Canary 的原生输出就是产品文案，
//  多补一个 `.` 会污染下游翻译与字幕时间轴对齐。
//

import Foundation

// MARK: - 文本规范化

public enum TextNormalize {

    /// 后处理一条识别结果。
    ///
    /// - Parameters:
    ///   - text: 原始识别文本（可带换行 / 多空格，内部会压缩）。
    ///   - lang: 语言码（`fr` / `zh` / `ja` …），空串表示未知。
    ///   - kind: 产出这条文本的模型；`.cohere` 走原样透传分支。
    /// - Returns: 规范化后的文本；输入为空白时返回空串。
    public static func normalize(_ text: String, lang: String, kind: ModelKind) -> String {
        // Cohere：只做「安全空白清理」之外什么都不做 —— 需求是原样透传。
        if kind == .cohere {
            return text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "" : text
        }

        var s = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !s.isEmpty else { return "" }

        s = collapseSpaces(s)
        let base = LangPolicy.normalizeCode(lang)
        let cjk = isCjkDominant(s, lang: base)

        s = removeCjkSpaces(s)
        s = tightenPunctuation(s)
        s = normalizeNumbers(s, lang: base)

        if cjk {
            s = fullWidthNearCjk(s)
            // 半角转全角之后可能又露出「全角标点 + 空格 + 汉字」，再收一次。
            s = tightenFullWidthCjk(s)
        } else if base == "fr" {
            s = applyFrenchSpacing(s)
        }

        if !cjk {
            s = capitalizeStart(s)
        }
        return s.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// 是否「中日文为主」：语言码是 `zh` / `ja` 直接算；否则看字数。
    public static func isCjkDominant(_ text: String, lang: String = "") -> Bool {
        let base = LangPolicy.normalizeCode(lang)
        if base == "zh" || base == "ja" { return true }
        var cjk = 0
        var latin = 0
        for scalar in text.unicodeScalars {
            if isCjk(scalar) {
                cjk += 1
            } else if scalar.properties.isAlphabetic {
                latin += 1
            }
        }
        return cjk > 0 && cjk >= latin
    }

    // MARK: 内部实现

    private static func isCjk(_ scalar: Unicode.Scalar) -> Bool {
        switch scalar.value {
        case 0x3005...0x3007, 0x3040...0x30FF, 0x31F0...0x31FF,
             0x3400...0x4DBF, 0x4E00...0x9FFF, 0xF900...0xFAFF:
            return true
        default:
            return false
        }
    }

    /// 连续空白（含全角不换行空格、窄不换行空格）压成一个半角空格。
    private static func collapseSpaces(_ text: String) -> String {
        var out = ""
        out.reserveCapacity(text.count)
        var pendingSpace = false
        for ch in text {
            if ch == " " || ch == "\t" || ch == "\n" || ch == "\r"
                || ch == "\u{00A0}" || ch == "\u{202F}" || ch == "\u{3000}" {
                pendingSpace = true
            } else {
                if pendingSpace && !out.isEmpty { out.append(" ") }
                pendingSpace = false
                out.append(ch)
            }
        }
        return out
    }

    /// 去掉两个汉字之间的空格：「你 好 世 界」→「你好世界」，与拉丁词相邻的空格保留。
    private static func removeCjkSpaces(_ text: String) -> String {
        guard text.contains(" ") else { return text }
        var out = ""
        out.reserveCapacity(text.count)
        let chars = Array(text)
        for (index, ch) in chars.enumerated() {
            if ch == " " {
                let prev = out.last
                let next: Character? = index + 1 < chars.count ? chars[index + 1] : nil
                if let prev, let next,
                   let a = prev.unicodeScalars.first, let b = next.unicodeScalars.first,
                   isCjk(a), isCjk(b) {
                    continue
                }
            }
            out.append(ch)
        }
        return out
    }

    /// `.` `,` `;` `:` `!` `?` 前面不留空格（全角半角都在内，只删空格不换字符）。
    private static func tightenPunctuation(_ text: String) -> String {
        var out = ""
        out.reserveCapacity(text.count)
        var pendingSpace = false
        for ch in text {
            if ch == " " {
                pendingSpace = true
                continue
            }
            if pendingSpace {
                if !isTightPunctuation(ch) { out.append(" ") }
                pendingSpace = false
            }
            out.append(ch)
        }
        return out
    }

    private static func isTightPunctuation(_ ch: Character) -> Bool {
        ",.;:!?，。、；：？！".contains(ch)
    }

    /// 数字与单位的空格归一（法语多一条「14 h 30」→「14h30」）。
    private static func normalizeNumbers(_ text: String, lang: String) -> String {
        var s = text
        s = s.replacingOccurrences(
            of: "(\\d)\\s+(?=[%‰°€$£¥])",
            with: "$1",
            options: .regularExpression
        )
        s = s.replacingOccurrences(
            of: "(\\d)\\s*,\\s*(?=\\d)",
            with: "$1,",
            options: .regularExpression
        )
        s = s.replacingOccurrences(
            of: "(\\d)\\s*\\.\\s*(?=\\d)",
            with: "$1.",
            options: .regularExpression
        )
        if lang == "fr" {
            s = s.replacingOccurrences(
                of: "(\\d)\\s+([hH])\\s+(\\d)",
                with: "$1$2$3",
                options: .regularExpression
            )
        }
        return s
    }

    /// 法语：`? ! ; :` 前留一个**窄不换行空格**（U+202F，NARROW NO-BREAK SPACE）。
    /// 排除 `http://` 这类协议冒号，也排除数字后面（「14:30」）。
    private static func applyFrenchSpacing(_ text: String) -> String {
        text.replacingOccurrences(
            of: "(?<=[^\\s\\d])\\s*([?!;:])(?![/\\\\])",
            with: "\u{202F}$1",
            options: .regularExpression
        )
    }

    /// 中日文为主时，把紧贴汉字的半角 `, ? !`（以及句末的 `.`）换成全角。
    /// 数字之间的 `.` `,`（`3.14`、`1,000`）不动。
    private static func fullWidthNearCjk(_ text: String) -> String {
        let chars = Array(text)
        var out = ""
        out.reserveCapacity(text.count)
        for (index, ch) in chars.enumerated() {
            guard ch == "," || ch == "?" || ch == "!" || ch == "." else {
                out.append(ch)
                continue
            }
            let prev = neighbor(chars, index, step: -1)
            let next = neighbor(chars, index, step: 1)
            if let prev, let next, prev.isNumber, next.isNumber {
                out.append(ch)
                continue
            }
            let nearCjk: Bool
            if let prev, let s = prev.unicodeScalars.first, isCjk(s) {
                nearCjk = true
            } else if let next, let s = next.unicodeScalars.first, isCjk(s) {
                nearCjk = true
            } else {
                nearCjk = false
            }
            guard nearCjk else {
                out.append(ch)
                continue
            }
            switch ch {
            case ",": out.append("，")
            case "?": out.append("？")
            case "!": out.append("！")
            default:
                // 句号：只在后面不再是字母 / 数字时转（避免毁掉 a.b@c.com 这类残留）。
                let tailOk = next == nil || !(next!.isLetter || next!.isNumber)
                out.append(tailOk ? "。" : ch)
            }
        }
        return out
    }

    /// 全角标点与汉字之间的空格一律去掉：「你好， 世界」→「你好，世界」。
    private static func tightenFullWidthCjk(_ text: String) -> String {
        guard text.contains(" ") else { return text }
        let chars = Array(text)
        var out = ""
        out.reserveCapacity(text.count)
        for (index, ch) in chars.enumerated() {
            if ch == " " {
                let prev = out.last
                let prevIsFullWidth = prev?.unicodeScalars.first.map { isFullWidthPunctuation($0) } ?? false
                let next = neighbor(chars, index, step: 1)
                let nextIsCjk = next?.unicodeScalars.first.map { isCjk($0) } ?? false
                if prevIsFullWidth && nextIsCjk { continue }
            }
            out.append(ch)
        }
        return out
    }

    private static func isFullWidthPunctuation(_ scalar: Unicode.Scalar) -> Bool {
        switch scalar.value {
        case 0x3001...0x3002, 0xFF01...0xFF1F, 0x300C...0x300F, 0x3010...0x3011:
            return true
        default:
            return false
        }
    }

    private static func neighbor(_ chars: [Character], _ index: Int, step: Int) -> Character? {        var i = index + step
        while i >= 0 && i < chars.count {
            let ch = chars[i]
            if ch != " " { return ch }
            i += step
        }
        return nil
    }

    /// 句首大写（拉丁文为主时；法语重音 `é` `à` `ç` 也要能变 `É` `À` `Ç`）。
    private static func capitalizeStart(_ text: String) -> String {
        guard let index = text.firstIndex(where: { $0.isLetter }) else { return text }
        let prefix = text[text.startIndex..<index]
        if prefix.contains(where: { $0.isNumber }) { return text }

        let ch = text[index]
        guard let scalar = ch.unicodeScalars.first, isLatinLetter(scalar) else { return text }
        guard CharacterSet.lowercaseLetters.contains(scalar) else { return text }

        let upper = String(ch).uppercased()
        guard upper != String(ch) else { return text }

        var out = text
        out.replaceSubrange(index...index, with: upper)
        return out
    }

    private static func isLatinLetter(_ scalar: Unicode.Scalar) -> Bool {
        switch scalar.value {
        case 0x0041...0x005A, 0x0061...0x007A, 0x00C0...0x024F, 0x1E00...0x1EFF:
            return true
        default:
            return false
        }
    }
}

// MARK: - 字幕 / 文本导出

public enum SrtExport {

    /// `HH:MM:SS,mmm`（NaN / 负值按 0 处理；四舍五入到毫秒）。
    public static func ts(_ sec: Double) -> String {
        let safe = (sec.isFinite && sec > 0) ? sec : 0
        let totalMs = Int((safe * 1000.0).rounded())
        let hours = totalMs / 3_600_000
        let minutes = (totalMs % 3_600_000) / 60_000
        let seconds = (totalMs % 60_000) / 1000
        let millis = totalMs % 1000
        return "\(pad(hours, 2)):\(pad(minutes, 2)):\(pad(seconds, 2)),\(pad(millis, 3))"
    }

    /// 双语字幕：原文一行、译文一行（无译文时只出原文）。
    /// 有 `speakerLabel` 时原文前加 `[S1] `。
    public static func toSrt(_ lines: [FinalLine], bilingual: Bool = true) -> String {
        var out = ""
        var index = 0
        for line in lines {
            let source = line.displaySource.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !source.isEmpty else { continue }
            index += 1
            out += "\(index)\n"
            out += "\(ts(line.startSec)) --> \(ts(line.endSec))\n"
            out += line.speakerPrefix + source + "\n"
            let translation = line.translation.trimmingCharacters(in: .whitespacesAndNewlines)
            if bilingual && !translation.isEmpty {
                out += translation + "\n"
            }
            out += "\n"
        }
        return out
    }

    /// 纯文本导出：`[MM:SS - MM:SS] [S1] 原文  (模型 · 语种)` + 下一行 `    → 译文`。
    public static func toTxt(
        _ lines: [FinalLine],
        bilingual: Bool = true,
        header: String = ""
    ) -> String {
        var out = ""
        let trimmedHeader = header.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmedHeader.isEmpty {
            out += trimmedHeader + "\n"
            out += String(repeating: "-", count: 48) + "\n"
        }

        var written = 0
        for line in lines {
            let source = line.displaySource.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !source.isEmpty else { continue }
            written += 1
            out += "[\(clock(line.startSec)) - \(clock(line.endSec))] "
            out += line.speakerPrefix
            out += source
            if !line.model.isEmpty {
                out += "  (\(line.model) · \(line.language))"
            }
            out += "\n"
            let translation = line.translation.trimmingCharacters(in: .whitespacesAndNewlines)
            if bilingual && !translation.isEmpty {
                out += "    → " + translation + "\n"
            }
        }
        if written == 0 {
            out += "(空)\n"
        }
        return out
    }

    /// `MM:SS`（取自 `ts()` 的 `HH:MM:SS,mmm` 中间五位）。
    public static func clock(_ sec: Double) -> String {
        let full = ts(sec)
        return String(full.prefix(8).suffix(5))
    }

    private static func pad(_ value: Int, _ width: Int) -> String {
        let digits = String(value)
        if digits.count >= width { return digits }
        return String(repeating: "0", count: width - digits.count) + digits
    }
}
