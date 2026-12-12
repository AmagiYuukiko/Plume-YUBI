import Foundation

/// 有状态的流式线性重采样器：跨分块保持连续相位（`phase`）与上一块末尾样本（`prevSample`/`hasPrev`），
/// 确保分块重采样与整段重采样相位连续、无拼接爆音或掉点（精准对齐 Android `Dsp.StreamingResampler`）。
public final class StreamingResampler: @unchecked Sendable {

    public let fromRate: Int
    public let toRate: Int

    private let lock = NSLock()
    private var phase: Double = 0.0
    private var prevSample: Float = 0.0
    private var hasPrev: Bool = false

    public init(fromRate: Int, toRate: Int) {
        precondition(fromRate > 0, "fromRate must be > 0, got \(fromRate)")
        precondition(toRate > 0, "toRate must be > 0, got \(toRate)")
        self.fromRate = fromRate
        self.toRate = toRate
    }

    public func reset() {
        lock.lock()
        defer { lock.unlock() }
        phase = 0.0
        prevSample = 0.0
        hasPrev = false
    }

    public func process(_ input: [Float], offset: Int = 0, length: Int? = nil) -> [Float] {
        let len = length ?? (input.count - offset)
        precondition(
            offset >= 0 && len >= 0 && offset + len <= input.count,
            "invalid slice offset=\(offset) length=\(len) count=\(input.count)"
        )
        if len == 0 { return [] }
        if fromRate == toRate {
            if offset == 0 && len == input.count {
                return input
            }
            return Array(input[offset ..< (offset + len)])
        }

        lock.lock()
        defer { lock.unlock() }

        let ratio = Double(fromRate) / Double(toRate)
        let limit = Double(len - 1)
        var pos = phase
        if pos >= limit {
            prevSample = input[offset + len - 1]
            hasPrev = true
            phase = max(-1.0, pos - Double(len))
            return []
        }

        let est = max(1, Int(ceil((limit - pos) / ratio)))
        var out: [Float] = []
        out.reserveCapacity(est)
        var count = 0

        while true {
            pos = phase + Double(count) * ratio
            if pos >= limit { break }
            var i0 = Int(floor(pos))
            if i0 < 0 && !hasPrev { i0 = 0 }
            if i0 < -1 { i0 = -1 }
            let i1 = min(i0 + 1, len - 1)
            let frac = Float(pos - Double(i0))
            let s0 = i0 < 0 ? prevSample : input[offset + i0]
            let s1 = input[offset + i1]
            out.append(s0 * (1.0 - frac) + s1 * frac)
            count += 1
        }

        prevSample = input[offset + len - 1]
        hasPrev = true
        phase = max(-1.0, pos - Double(len))
        return out
    }
}

/// 音频基础 DSP 工具：整段线性重采样、立体声/多声道下混、PCM16 互转与 RMS / dBFS 电平计算。
public enum AudioDSP: Sendable {

    public static func resample(_ input: [Float], fromRate: Int, toRate: Int) -> [Float] {
        if fromRate <= 0 || toRate <= 0 || fromRate == toRate || input.isEmpty {
            return input
        }
        let ratio = Double(fromRate) / Double(toRate)
        let outLen = max(1, Int(Double(input.count) / ratio))
        var out = [Float](repeating: 0, count: outLen)
        for i in 0 ..< outLen {
            let pos = Double(i) * ratio
            let i0 = min(max(Int(pos), 0), input.count - 1)
            let i1 = min(i0 + 1, input.count - 1)
            let frac = Float(pos - Double(i0))
            out[i] = input[i0] * (1.0 - frac) + input[i1] * frac
        }
        return out
    }

    /// 交织多声道音频下混为单声道。
    public static func downmixToMono(_ interleaved: [Float], channels: Int) -> [Float] {
        if channels <= 1 || interleaved.isEmpty { return interleaved }
        let frames = interleaved.count / channels
        guard frames > 0 else { return [] }
        var out = [Float](repeating: 0, count: frames)
        let inv = 1.0 / Float(channels)
        for f in 0 ..< frames {
            var acc: Float = 0.0
            let base = f * channels
            for c in 0 ..< channels {
                acc += interleaved[base + c]
            }
            out[f] = acc * inv
        }
        return out
    }

    /// 非交织（planar）多声道缓冲区下混为单声道。
    public static func downmixPlanarToMono(_ channelsData: [[Float]]) -> [Float] {
        guard let first = channelsData.first else { return [] }
        if channelsData.count == 1 { return first }
        let frames = channelsData.map(\.count).min() ?? 0
        guard frames > 0 else { return [] }
        var out = [Float](repeating: 0, count: frames)
        let inv = 1.0 / Float(channelsData.count)
        for f in 0 ..< frames {
            var acc: Float = 0.0
            for ch in channelsData {
                acc += ch[f]
            }
            out[f] = acc * inv
        }
        return out
    }

    public static func pcm16ToFloat(_ samples: [Int16]) -> [Float] {
        samples.map { Float($0) / 32768.0 }
    }

    public static func floatToPcm16(_ samples: [Float]) -> [Int16] {
        samples.map { sample in
            let scaled = min(max(sample * 32767.0, -32768.0), 32767.0)
            return Int16(scaled)
        }
    }

    public static func normalize(_ input: [Float], target: Float = 0.85) -> [Float] {
        let p = peak(input)
        if p < 1e-4 { return input }
        let gain = min(target / p, 8.0)
        return input.map { min(max($0 * gain, -1.0), 1.0) }
    }

    public static func rms(_ samples: [Float]) -> Float {
        guard !samples.isEmpty else { return 0.0 }
        var sumSq: Double = 0.0
        for s in samples {
            let d = Double(s)
            sumSq += d * d
        }
        return Float(sqrt(sumSq / Double(samples.count)))
    }

    public static func peak(_ samples: [Float]) -> Float {
        var maxVal: Float = 0.0
        for s in samples {
            let a = abs(s)
            if a > maxVal { maxVal = a }
        }
        return maxVal
    }

    public static func dbfs(_ samples: [Float], floorDb: Float = -80.0) -> Float {
        let r = rms(samples)
        if r <= 1e-9 { return floorDb }
        let db = 20.0 * log10f(r)
        return max(floorDb, db)
    }
}
