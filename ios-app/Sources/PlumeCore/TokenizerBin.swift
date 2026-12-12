//
//  TokenizerBin.swift
//  PlumeCore —— 端侧翻译分词器的二进制读取器
//
//  严格实现 `docs/TOKENIZER_BIN_FORMAT.md` v1（小端、紧打包、36 字节 header）：
//  - `nllb_tok.bin`  magic = "NLLB"：offsets + UTF-8 pool + merges（BPE）
//  - `spm_tok.bin`   magic = "SPMU"：offsets + UTF-8 pool + scores(f32) + vocabIds(i32)
//
//  ## 两套 ID 空间（Android `docs/PITFALLS.md` #4 / #8，踩过的坑）
//  SentencePiece 的 piece 下标 `i`（0..pieceCount-1）**不是**模型 embedding 用的 id。
//  实测 Marian 只有 2 个位置碰巧相同：`▁Bonjour` 的 sp 下标是 4252，而模型要的是 8703。
//  所以：
//  - `encode()` 必须输出 `vIds[i]`（`v < 0` 时输出 `unkId`），**绝不用 `i` 兜底**；
//  - `decode()` 必须用 `idToPiece[v]` 反查（长度 `max(nVocab, maxVid + 1)`）。
//  用错就是整段乱码（`喜,欢迎 来到这本笔录`），而 PC 上用 HF tokenizer 完全正常，极难查。
//

import Foundation

// MARK: - 错误

public enum TokenizerBinError: Error, Equatable, Sendable {
    /// 文件短于 36 字节 header（半截文件 / 空文件）。
    case tooShort(actual: Int, minimum: Int)
    /// magic 不符（不是本格式，通常是拿错了文件）。
    case badMagic(expected: String, actual: String)
    /// 版本号不是 1（未来格式，暂不支持）。
    case unsupportedVersion(found: UInt32)
    /// 期望长度与实际长度不符（半截文件或尾随脏数据）。
    case badLength(expected: Int, actual: Int)
    /// offsets 不是从 0 开始、不是单调递增，或超出 UTF-8 池长度。
    case badOffsets(index: Int)
    /// merge 表里出现超出词表的 id。
    case badMerge(index: Int)
    /// SPM 的 `vIds[i]` 超出 `nVocab`（或小于 -1）。
    case badVocabId(index: Int, value: Int32, nVocab: Int)
}

// MARK: - 小端读取（不依赖内存对齐，跨平台安全）

@inline(__always)
private func loadU32(_ bytes: [UInt8], _ offset: Int) -> UInt32 {
    UInt32(bytes[offset])
        | (UInt32(bytes[offset + 1]) << 8)
        | (UInt32(bytes[offset + 2]) << 16)
        | (UInt32(bytes[offset + 3]) << 24)
}

@inline(__always)
private func loadI32(_ bytes: [UInt8], _ offset: Int) -> Int32 {
    Int32(bitPattern: loadU32(bytes, offset))
}

@inline(__always)
private func loadF32(_ bytes: [UInt8], _ offset: Int) -> Float {
    Float(bitPattern: loadU32(bytes, offset))
}

@inline(__always)
private func magicText(_ bytes: [UInt8], _ offset: Int, _ length: Int) -> String {
    guard offset + length <= bytes.count else { return "" }
    return String(decoding: bytes[offset..<(offset + length)], as: UTF8.self)
}

@inline(__always)
private func mix(_ key: UInt64) -> Int {
    var x = key
    x ^= x >> 33
    x = x &* 0xFF51_AFD7_ED55_8CCD
    x ^= x >> 33
    x = x &* 0xC4CE_B9FE_1A85_EC53
    x ^= x >> 33
    return Int(truncatingIfNeeded: x)
}

// MARK: - NLLB-200 BPE

/// `nllb_tok.bin` 读取器（NLLB-200 的 BPE 词表 + 合并表）。
public struct NllbBinTokenizer: Sendable {

    public let version: UInt32
    public let vocabSize: Int
    public let mergeCount: Int
    public let unkId: Int32
    public let bosId: Int32
    public let eosId: Int32
    public let padId: Int32
    public let utf8BytesLen: Int

    private let pieces: [String]
    private let idOf: [String: Int32]

    /// 开放寻址哈希表：`mergeKeys` + `mergeRanks`（`rank >= 0` 表示槽位被占用，零装箱）。
    private let mergeKeys: [UInt64]
    private let mergeRanks: [Int32]
    private let mergeMask: Int

    /// 单次 encode 的合并迭代上限系数（防止病态输入死循环）。
    private static let mergeIterationFactor = 8

    public init(data: Data) throws {
        let bytes = [UInt8](data)
        try NllbBinTokenizer.validateHeader(bytes)

        let vocab = Int(loadU32(bytes, 8))
        let merges = Int(loadU32(bytes, 12))
        let unk = loadI32(bytes, 16)
        let bos = loadI32(bytes, 20)
        let eos = loadI32(bytes, 24)
        let pad = loadI32(bytes, 28)
        let poolLen = Int(loadU32(bytes, 32))

        guard vocab > 0, poolLen >= 0, merges >= 0 else {
            throw TokenizerBinError.badLength(expected: 36, actual: bytes.count)
        }

        let expected = 36 + (vocab + 1) * 4 + poolLen + merges * 8
        guard bytes.count == expected else {
            throw TokenizerBinError.badLength(expected: expected, actual: bytes.count)
        }

        let offsetsBase = 36
        let poolBase = offsetsBase + (vocab + 1) * 4
        let mergesBase = poolBase + poolLen

        // offsets 完整性：从 0 开始、单调不减、末端等于池长度。
        var offsets = [Int](repeating: 0, count: vocab + 1)
        for i in 0...vocab {
            let raw = loadU32(bytes, offsetsBase + i * 4)
            guard raw <= UInt32(Int32.max) else {
                throw TokenizerBinError.badOffsets(index: i)
            }
            offsets[i] = Int(raw)
        }
        guard offsets[0] == 0, offsets[vocab] == poolLen else {
            throw TokenizerBinError.badOffsets(index: offsets[0] == 0 ? vocab : 0)
        }
        for i in 0..<vocab where offsets[i] > offsets[i + 1] || offsets[i + 1] > poolLen {
            throw TokenizerBinError.badOffsets(index: i)
        }

        var pieceList = [String](repeating: "", count: vocab)
        var lookup = [String: Int32](minimumCapacity: vocab)
        for i in 0..<vocab {
            let start = poolBase + offsets[i]
            let end = poolBase + offsets[i + 1]
            let piece = String(decoding: bytes[start..<end], as: UTF8.self)
            pieceList[i] = piece
            if !piece.isEmpty, lookup[piece] == nil {
                lookup[piece] = Int32(i)
            }
        }

        // 合并表：容量取 ≥ 2 倍条目数的 2 的幂。
        var capacity = 16
        while capacity < max(16, merges * 2) { capacity <<= 1 }
        var keys = [UInt64](repeating: 0, count: capacity)
        var ranks = [Int32](repeating: -1, count: capacity)
        let mask = capacity - 1

        for rank in 0..<merges {
            let left = loadI32(bytes, mergesBase + rank * 8)
            let right = loadI32(bytes, mergesBase + rank * 8 + 4)
            guard left >= 0, right >= 0, Int(left) < vocab, Int(right) < vocab else {
                throw TokenizerBinError.badMerge(index: rank)
            }
            let key = (UInt64(UInt32(bitPattern: left)) << 32) | UInt64(UInt32(bitPattern: right))
            var slot = mix(key) & mask
            var placed = false
            while ranks[slot] >= 0 {
                if keys[slot] == key {
                    placed = true      // 重复规则：保留更靠前的 rank
                    break
                }
                slot = (slot + 1) & mask
            }
            if !placed {
                keys[slot] = key
                ranks[slot] = Int32(rank)
            }
        }

        self.version = 1
        self.vocabSize = vocab
        self.mergeCount = merges
        self.unkId = unk
        self.bosId = bos
        self.eosId = eos
        self.padId = pad
        self.utf8BytesLen = poolLen
        self.pieces = pieceList
        self.idOf = lookup
        self.mergeKeys = keys
        self.mergeRanks = ranks
        self.mergeMask = mask
    }

    // MARK: 编解码

    /// 文本 → token id 序列（NLLB BPE）。
    public func encode(_ text: String) -> [Int32] {
        let normalized = NllbBinTokenizer.normalizeForBPE(text)
        guard !normalized.isEmpty else { return [] }

        var symbols: [String] = normalized.map { String($0) }
        guard symbols.count > 1 else {
            return symbols.map { idOf[$0] ?? unkId }
        }

        let limit = symbols.count * NllbBinTokenizer.mergeIterationFactor + 32
        var iterations = 0
        while symbols.count > 1 && iterations < limit {
            var bestRank = Int.max
            var bestIndex = -1
            for i in 0..<(symbols.count - 1) {
                guard let left = idOf[symbols[i]], let right = idOf[symbols[i + 1]] else { continue }
                guard let rank = rankOf(left, right), rank < bestRank else { continue }
                bestRank = rank
                bestIndex = i
            }
            guard bestIndex >= 0 else { break }
            symbols[bestIndex] = symbols[bestIndex] + symbols[bestIndex + 1]
            symbols.remove(at: bestIndex + 1)
            iterations += 1
        }

        return symbols.map { idOf[$0] ?? unkId }
    }

    /// token id 序列 → 文本（`▁` 还原成空格）。
    public func decode(_ ids: [Int32]) -> String {
        var out = ""
        for id in ids {
            if id == unkId || id == bosId || id == eosId || id == padId { continue }
            let index = Int(id)
            guard index >= 0, index < pieces.count else { continue }
            out += pieces[index]
        }
        out = out.replacingOccurrences(of: "\u{2581}", with: " ")
        return out.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// 词表内是否存在某个 piece（调试 / 校验用）。
    public func id(forPiece piece: String) -> Int32? { idOf[piece] }

    /// 当前词表的 piece 总数（= `vocabSize`）。
    public var count: Int { pieces.count }

    // MARK: 内部

    private func rankOf(_ left: Int32, _ right: Int32) -> Int? {
        let key = (UInt64(UInt32(bitPattern: left)) << 32) | UInt64(UInt32(bitPattern: right))
        var slot = mix(key) & mergeMask
        while mergeRanks[slot] >= 0 {
            if mergeKeys[slot] == key { return Int(mergeRanks[slot]) }
            slot = (slot + 1) & mergeMask
        }
        return nil
    }

    /// NFKC → 空白折叠 → 加前缀 `▁` → 空格转 `▁`（与 Android `NllbBpe` 的 v1 规范一致）。
    static func normalizeForBPE(_ text: String) -> String {
        var s = text.precomposedStringWithCompatibilityMapping
        s = s.replacingOccurrences(of: "\u{00A0}", with: " ")
        s = s.replacingOccurrences(of: "\u{3000}", with: " ")
        s = s.replacingOccurrences(of: "\\s+", with: " ", options: .regularExpression)
        s = s.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !s.isEmpty else { return "" }
        return "\u{2581}" + s.replacingOccurrences(of: " ", with: "\u{2581}")
    }

    private static func validateHeader(_ bytes: [UInt8]) throws {
        guard bytes.count >= 36 else {
            throw TokenizerBinError.tooShort(actual: bytes.count, minimum: 36)
        }
        let magic = magicText(bytes, 0, 4)
        guard magic == "NLLB" else {
            throw TokenizerBinError.badMagic(expected: "NLLB", actual: magic)
        }
        let version = loadU32(bytes, 4)
        guard version == 1 else {
            throw TokenizerBinError.unsupportedVersion(found: version)
        }
    }
}

// MARK: - SentencePiece Unigram（Marian / OPUS-MT）

/// `spm_tok.bin` 读取器（SentencePiece Unigram + 模型 vocab id 映射）。
public struct SpmBinTokenizer: Sendable {

    public let version: UInt32
    public let pieceCount: Int
    public let nVocab: Int
    public let unkId: Int32
    public let bosId: Int32
    public let eosId: Int32
    public let padId: Int32
    public let utf8BytesLen: Int

    private let pieces: [String]
    private let scores: [Float]
    private let vIds: [Int32]
    private let idToPiece: [String?]

    /// 首字符 → 候选 piece 下标（Viterbi 用，避免每次全表扫描）。
    private let candidates: [Character: [Int]]

    /// 未登录字符的惩罚分（远大于任何真实 piece 的分数差）。
    private static let unknownPenalty: Float = -100.0

    public init(data: Data) throws {
        let bytes = [UInt8](data)
        guard bytes.count >= 36 else {
            throw TokenizerBinError.tooShort(actual: bytes.count, minimum: 36)
        }
        let magic = magicText(bytes, 0, 4)
        guard magic == "SPMU" else {
            throw TokenizerBinError.badMagic(expected: "SPMU", actual: magic)
        }
        let version = loadU32(bytes, 4)
        guard version == 1 else {
            throw TokenizerBinError.unsupportedVersion(found: version)
        }

        let count = Int(loadU32(bytes, 8))
        let vocabBound = Int(loadU32(bytes, 12))
        let unk = loadI32(bytes, 16)
        let bos = loadI32(bytes, 20)
        let eos = loadI32(bytes, 24)
        let pad = loadI32(bytes, 28)
        let poolLen = Int(loadU32(bytes, 32))

        guard count > 0, vocabBound > 0, poolLen >= 0 else {
            throw TokenizerBinError.badLength(expected: 36, actual: bytes.count)
        }

        let expected = 36 + (count + 1) * 4 + poolLen + count * 8
        guard bytes.count == expected else {
            throw TokenizerBinError.badLength(expected: expected, actual: bytes.count)
        }

        let offsetsBase = 36
        let poolBase = offsetsBase + (count + 1) * 4
        let scoresBase = poolBase + poolLen
        let idsBase = scoresBase + count * 4

        var offsets = [Int](repeating: 0, count: count + 1)
        for i in 0...count {
            let raw = loadU32(bytes, offsetsBase + i * 4)
            guard raw <= UInt32(Int32.max) else {
                throw TokenizerBinError.badOffsets(index: i)
            }
            offsets[i] = Int(raw)
        }
        guard offsets[0] == 0, offsets[count] == poolLen else {
            throw TokenizerBinError.badOffsets(index: offsets[0] == 0 ? count : 0)
        }
        for i in 0..<count where offsets[i] > offsets[i + 1] || offsets[i + 1] > poolLen {
            throw TokenizerBinError.badOffsets(index: i)
        }

        var pieceList = [String](repeating: "", count: count)
        var charCandidates: [Character: [Int]] = [:]
        for i in 0..<count {
            let start = poolBase + offsets[i]
            let end = poolBase + offsets[i + 1]
            let piece = String(decoding: bytes[start..<end], as: UTF8.self)
            pieceList[i] = piece
            if let first = piece.first {
                charCandidates[first, default: []].append(i)
            }
        }

        var scoreList = [Float](repeating: 0, count: count)
        var vocabIds = [Int32](repeating: 0, count: count)
        var maxVid = -1
        for i in 0..<count {
            scoreList[i] = loadF32(bytes, scoresBase + i * 4)
            let value = loadI32(bytes, idsBase + i * 4)
            guard value >= -1, value < Int32(vocabBound) else {
                throw TokenizerBinError.badVocabId(index: i, value: value, nVocab: vocabBound)
            }
            vocabIds[i] = value
            if value > Int32(maxVid) { maxVid = Int(value) }
        }

        // 双 ID 空间：反查表长度取 max(nVocab, maxVid + 1)。
        let lookupSize = max(vocabBound, maxVid + 1)
        var lookup = [String?](repeating: nil, count: lookupSize)
        for i in 0..<count {
            let value = vocabIds[i]
            guard value >= 0 else { continue }         // v == -1：不写反查表
            let slot = Int(value)
            guard slot < lookupSize else { continue }
            if lookup[slot] == nil { lookup[slot] = pieceList[i] }
        }

        self.version = 1
        self.pieceCount = count
        self.nVocab = vocabBound
        self.unkId = unk
        self.bosId = bos
        self.eosId = eos
        self.padId = pad
        self.utf8BytesLen = poolLen
        self.pieces = pieceList
        self.scores = scoreList
        self.vIds = vocabIds
        self.idToPiece = lookup
        self.candidates = charCandidates
    }

    // MARK: 编解码

    /// 文本 → **模型 vocab 空间**的 token id 序列。
    ///
    /// 输出恒为 `vIds[i]`；`v < 0` 时输出 `unkId`。**不会**输出 piece 下标 `i`。
    public func encode(_ text: String) -> [Int32] {
        let normalized = SpmBinTokenizer.normalizeForUnigram(text)
        guard !normalized.isEmpty else { return [] }

        let chars = Array(normalized)
        let n = chars.count
        let negativeInfinity = -Float.infinity

        var best = [Float](repeating: negativeInfinity, count: n + 1)
        var backPiece = [Int](repeating: -1, count: n + 1)   // -1 = 未登录单字
        var backLength = [Int](repeating: 0, count: n + 1)
        best[0] = 0

        for i in 0..<n {
            guard best[i] > negativeInfinity else { continue }

            // 未登录单字兜底（保证任何文本都能被覆盖）。
            let unknownScore = best[i] + SpmBinTokenizer.unknownPenalty
            if unknownScore > best[i + 1] {
                best[i + 1] = unknownScore
                backPiece[i + 1] = -1
                backLength[i + 1] = 1
            }

            guard let indices = candidates[chars[i]] else { continue }
            for pieceIndex in indices {
                let pieceChars = pieces[pieceIndex]
                let length = pieceChars.count
                guard length > 0, i + length <= n else { continue }
                var matches = true
                var offset = 0
                for ch in pieceChars {
                    if chars[i + offset] != ch {
                        matches = false
                        break
                    }
                    offset += 1
                }
                guard matches else { continue }

                let score = best[i] + scores[pieceIndex]
                let target = i + length
                let current = best[target]
                // 同分时长 piece 优先（SentencePiece 的确定性 tie-break）。
                if score > current + 1e-6
                    || (abs(score - current) <= 1e-6 && length > backLength[target]) {
                    best[target] = score
                    backPiece[target] = pieceIndex
                    backLength[target] = length
                }
            }
        }

        var out: [Int32] = []
        out.reserveCapacity(n)
        var cursor = n
        while cursor > 0 {
            let length = backLength[cursor]
            if length <= 0 { break }
            let pieceIndex = backPiece[cursor]
            if pieceIndex >= 0 {
                let value = vIds[pieceIndex]
                out.append(value >= 0 ? value : unkId)
            } else {
                out.append(unkId)
            }
            cursor -= length
        }
        return Array(out.reversed())
    }

    /// **模型 vocab 空间**的 token id → 文本。未知 id、`v == -1` 的条目直接跳过。
    public func decode(_ ids: [Int32]) -> String {
        var out = ""
        for id in ids {
            guard id >= 0 else { continue }
            if id == unkId || id == bosId || id == eosId || id == padId { continue }
            let index = Int(id)
            guard index < idToPiece.count, let piece = idToPiece[index] else { continue }
            out += piece
        }
        out = out.replacingOccurrences(of: "\u{2581}", with: " ")
        return out.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// 模型 vocab id 对应的 piece（反查表命中）。
    public func piece(forVocabId id: Int32) -> String? {
        guard id >= 0 else { return nil }
        let index = Int(id)
        guard index < idToPiece.count else { return nil }
        return idToPiece[index]
    }

    /// piece 下标对应的模型 vocab id（`v == -1` 时返回 `nil`）。
    public func vocabId(at index: Int) -> Int32? {
        guard index >= 0, index < vIds.count else { return nil }
        let value = vIds[index]
        return value >= 0 ? value : nil
    }

    public var count: Int { pieces.count }

    // MARK: 内部

    /// NFKC → 空白折叠 → 加 dummy prefix `▁` → 空格转 `▁`。
    static func normalizeForUnigram(_ text: String) -> String {
        var s = text.precomposedStringWithCompatibilityMapping
        s = s.replacingOccurrences(of: "\u{00A0}", with: " ")
        s = s.replacingOccurrences(of: "\u{3000}", with: " ")
        s = s.replacingOccurrences(of: "\\s+", with: " ", options: .regularExpression)
        s = s.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !s.isEmpty else { return "" }
        return "\u{2581}" + s.replacingOccurrences(of: " ", with: "\u{2581}")
    }
}
