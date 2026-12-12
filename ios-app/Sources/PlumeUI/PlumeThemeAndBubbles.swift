//
//  PlumeThemeAndBubbles.swift
//  PlumeUI —— 设计体系与气泡组件
//
//  视觉基调：暖纸白画布 + 纯白气泡 + 曜石黑主墨色。没有阴影堆叠、没有渐变装饰，
//  信息层级只靠「底色 / 字重 / 极细边框」三样东西建立。
//
//  跨平台约束（Package.swift: .iOS(.v16), .macOS(.v13)）：
//  本文件里所有 API 在 iOS 与 macOS 上都存在；iOS 独占能力（触感反馈）一律包在
//  `#if os(iOS)` 里，避免 macOS 编译报错。
//

import SwiftUI
import PlumeCore
import PlumeEngine

#if os(iOS)
import UIKit
#endif

/// 丢弃任意返回值（含 Void）而不产生编译告警：`exportSrt()` 这类接口的返回类型
/// 由 PlumeEngine 决定，UI 层不该对此做假设。
@inline(__always)
func plumeIgnore<T>(_ value: T) {}

// MARK: - 设计 Token

public enum PlumeTheme {

    // 颜色（对应 Android `res/values/colors.xml` 的暖纸白体系）
    public static let canvas = plumeColor(0xF7F7F5)
    public static let surface = plumeColor(0xFFFFFF)
    public static let surfaceMuted = plumeColor(0xFAFAF9)
    public static let ink = plumeColor(0x18181B)
    public static let inkSecondary = plumeColor(0x71717A)
    public static let inkTertiary = plumeColor(0xA1A1AA)
    public static let hairline = plumeColor(0xE4E4E7)
    public static let recordStop = plumeColor(0xDC2626)
    public static let recordStopSoft = plumeColor(0xFEE2E2)
    public static let accentSoft = plumeColor(0xF4F4F5)

    // 圆角 / 间距
    public static let radiusCard: CGFloat = 16
    public static let radiusBubble: CGFloat = 20
    public static let radiusPill: CGFloat = 999

    public static let gutter: CGFloat = 16
    public static let tight: CGFloat = 8
    public static let loose: CGFloat = 20

    /// 阅读区最大宽度（iPad / Mac 上不让一行文字拉得过长）。
    public static let readableWidth: CGFloat = 720

    // 字体
    public static func font(_ size: CGFloat, weight: Font.Weight = .regular) -> Font {
        .system(size: size, weight: weight)
    }

    public static let title = font(20, weight: .semibold)
    public static let sectionTitle = font(13, weight: .semibold)
    public static let body = font(15)
    public static let bodyStrong = font(15, weight: .medium)
    public static let caption = font(12)
    public static let micro = font(11, weight: .medium)

    /// 语言短名：`fr` → `法语`（UI 里不重复显示语言码）。
    public static func langShort(_ code: String) -> String {
        let label = LangPolicy.label(code)
        return label.split(separator: " ").first.map(String.init) ?? code
    }
}

/// 私有色值构造：不扩展 `Color`，避免与其它模块的同名 `init(hex:)` 冲突。
private func plumeColor(_ hex: UInt32, opacity: Double = 1) -> Color {
    let red = Double((hex >> 16) & 0xFF) / 255.0
    let green = Double((hex >> 8) & 0xFF) / 255.0
    let blue = Double(hex & 0xFF) / 255.0
    return Color(.sRGB, red: red, green: green, blue: blue, opacity: opacity)
}

// MARK: - 通用小组件

/// 说话人标签胶囊：`S1` / `S2`。
public struct SpeakerTagView: View {
    public let label: String
    public let side: SpeakerSide?

    public init(label: String, side: SpeakerSide? = nil) {
        self.label = label
        self.side = side
    }

    public var body: some View {
        Text(label)
            .font(PlumeTheme.micro)
            .foregroundColor(side == .b ? PlumeTheme.ink : PlumeTheme.surface)
            .padding(.horizontal, 8)
            .padding(.vertical, 3)
            .background(
                Capsule(style: .continuous)
                    .fill(side == .b ? PlumeTheme.surface : PlumeTheme.ink)
            )
            .overlay(
                Capsule(style: .continuous)
                    .stroke(PlumeTheme.ink, lineWidth: side == .b ? 1 : 0)
            )
    }
}

/// 极细描边胶囊（模型 tagline / 标签页用）。
public struct PlumeTagView: View {
    public let text: String
    public let highlighted: Bool

    public init(_ text: String, highlighted: Bool = false) {
        self.text = text
        self.highlighted = highlighted
    }

    public var body: some View {
        Text(text)
            .font(PlumeTheme.micro)
            .foregroundColor(highlighted ? PlumeTheme.surface : PlumeTheme.inkSecondary)
            .padding(.horizontal, 8)
            .padding(.vertical, 3)
            .background(
                Capsule(style: .continuous)
                    .fill(highlighted ? PlumeTheme.ink : PlumeTheme.accentSoft)
            )
    }
}

/// 白底细边卡片容器。
public struct PlumeCard<Content: View>: View {
    private let content: Content

    public init(@ViewBuilder content: () -> Content) {
        self.content = content()
    }

    public var body: some View {
        content
            .padding(14)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(
                RoundedRectangle(cornerRadius: PlumeTheme.radiusCard, style: .continuous)
                    .fill(PlumeTheme.surface)
            )
            .overlay(
                RoundedRectangle(cornerRadius: PlumeTheme.radiusCard, style: .continuous)
                    .stroke(PlumeTheme.hairline, lineWidth: 1)
            )
    }
}

// MARK: - 定稿气泡

/// 一条定稿。两种形态：
/// - `single`：单语全宽卡（左对齐，占满阅读宽度）；
/// - `bilingual`：双语左右对话气泡（A 靠左 / B 靠右，中间留 40pt 呼吸位）。
public struct ChatBubbleView: View {

    public enum Layout: Sendable, Equatable {
        case single
        case bilingual
    }

    public let line: FinalLine
    public let layout: Layout
    public let side: SpeakerSide?

    public init(line: FinalLine, layout: Layout = .single, side: SpeakerSide? = nil) {
        self.line = line
        self.layout = layout
        self.side = side ?? ChatBubbleView.inferSide(line)
    }

    public var body: some View {
        switch layout {
        case .single:
            singleCard
        case .bilingual:
            bilingualBubble
        }
    }

    // MARK: 单语卡

    private var singleCard: some View {
        VStack(alignment: .leading, spacing: PlumeTheme.tight) {
            header
            sourceText
            if hasTranslation {
                Divider().background(PlumeTheme.hairline)
                translationText
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(
            RoundedRectangle(cornerRadius: PlumeTheme.radiusCard, style: .continuous)
                .fill(PlumeTheme.surface)
        )
        .overlay(
            RoundedRectangle(cornerRadius: PlumeTheme.radiusCard, style: .continuous)
                .stroke(PlumeTheme.hairline, lineWidth: 1)
        )
    }

    // MARK: 双语气泡

    private var bilingualBubble: some View {
        HStack(alignment: .bottom, spacing: 0) {
            if isTrailing { Spacer(minLength: 44) }
            VStack(alignment: .leading, spacing: 6) {
                header
                sourceText
                if hasTranslation {
                    Divider().background(PlumeTheme.hairline)
                    translationText
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 12)
            .background(
                RoundedRectangle(cornerRadius: PlumeTheme.radiusBubble, style: .continuous)
                    .fill(PlumeTheme.surface)
            )
            .overlay(
                RoundedRectangle(cornerRadius: PlumeTheme.radiusBubble, style: .continuous)
                    .stroke(PlumeTheme.hairline, lineWidth: 1)
            )
            if !isTrailing { Spacer(minLength: 44) }
        }
        .frame(maxWidth: .infinity)
    }

    // MARK: 片段

    private var header: some View {
        HStack(spacing: 6) {
            if !line.speakerLabel.isEmpty {
                SpeakerTagView(label: line.speakerLabel, side: side)
            }
            Text(SrtExport.clock(line.startSec))
                .font(PlumeTheme.micro)
                .foregroundColor(PlumeTheme.inkTertiary)
            if layout == .bilingual, side == .b, !line.targetLang.isEmpty {
                Text(PlumeTheme.langShort(line.targetLang))
                    .font(PlumeTheme.micro)
                    .foregroundColor(PlumeTheme.inkTertiary)
            }
            Spacer(minLength: 8)
            if !line.model.isEmpty {
                Text(line.model + (line.language.isEmpty ? "" : " · " + line.language))
                    .font(PlumeTheme.micro)
                    .foregroundColor(PlumeTheme.inkTertiary)
                    .lineLimit(1)
            }
        }
    }

    private var sourceText: some View {
        Text(line.displaySource)
            .font(PlumeTheme.body)
            .foregroundColor(PlumeTheme.ink)
            .fixedSize(horizontal: false, vertical: true)
            .textSelection(.enabled)
    }

    private var translationText: some View {
        Text(line.translation)
            .font(PlumeTheme.body)
            .foregroundColor(PlumeTheme.inkSecondary)
            .fixedSize(horizontal: false, vertical: true)
            .textSelection(.enabled)
    }

    private var hasTranslation: Bool {
        !line.translation.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    private var isTrailing: Bool {
        side == .b
    }

    static func inferSide(_ line: FinalLine) -> SpeakerSide? {
        switch line.speakerSide.uppercased() {
        case "A": return .a
        case "B": return .b
        default: return nil
        }
    }
}

// MARK: - 草稿气泡

/// 实时草稿：虚线描边 + 呼吸点，明示「这句话还会变」。
public struct DraftBubbleView: View {
    public let text: String
    public let isRecording: Bool

    public init(text: String, isRecording: Bool) {
        self.text = text
        self.isRecording = isRecording
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 6) {
                Circle()
                    .fill(isRecording ? PlumeTheme.recordStop : PlumeTheme.inkTertiary)
                    .frame(width: 6, height: 6)
                Text(isRecording ? "正在听…" : "草稿")
                    .font(PlumeTheme.micro)
                    .foregroundColor(PlumeTheme.inkSecondary)
                Spacer(minLength: 0)
            }
            Text(text.isEmpty ? "（无内容）" : text)
                .font(PlumeTheme.body)
                .foregroundColor(text.isEmpty ? PlumeTheme.inkTertiary : PlumeTheme.inkSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(
            RoundedRectangle(cornerRadius: PlumeTheme.radiusBubble, style: .continuous)
                .fill(PlumeTheme.surface)
        )
        .overlay(
            RoundedRectangle(cornerRadius: PlumeTheme.radiusBubble, style: .continuous)
                .strokeBorder(
                    PlumeTheme.hairline,
                    style: StrokeStyle(lineWidth: 1, dash: [4, 3])
                )
        )
    }
}

// MARK: - 录音坞

/// 底部录音坞：一颗圆按钮 + 双语 A/B 切换胶囊。
public struct RecordDockView: View {

    @ObservedObject private var controller: SessionController
    @State private var pulse = false

    public init(controller: SessionController) {
        self.controller = controller
    }

    public var body: some View {
        VStack(spacing: 8) {
            HStack(spacing: 12) {
                if isBilingual {
                    sidePill(.a)
                }

                recordButton

                if isBilingual {
                    sidePill(.b)
                }
            }

            Text(hintText)
                .font(PlumeTheme.micro)
                .foregroundColor(PlumeTheme.inkTertiary)
                .lineLimit(2)
                .multilineTextAlignment(.center)
                .padding(.horizontal, PlumeTheme.gutter)
        }
        .padding(.horizontal, PlumeTheme.gutter)
        .padding(.top, 10)
        .padding(.bottom, 6)
        .frame(maxWidth: .infinity)
        .background(PlumeTheme.canvas)
    }

    // MARK: 组件

    private var recordButton: some View {
        Button(action: {
            hapticTap()
            controller.toggleRecording()
        }) {
            ZStack {
                Circle()
                    .fill(controller.isRecording ? PlumeTheme.recordStop : PlumeTheme.ink)
                    .frame(width: 60, height: 60)
                if controller.isRecording {
                    Circle()
                        .stroke(PlumeTheme.recordStop.opacity(0.35), lineWidth: 3)
                        .frame(width: pulse ? 78 : 60, height: pulse ? 78 : 60)
                        .animation(
                            .easeOut(duration: 1.1).repeatForever(autoreverses: false),
                            value: pulse
                        )
                }
                Image(systemName: controller.isRecording ? "stop.fill" : "mic.fill")
                    .font(.system(size: 22, weight: .semibold))
                    .foregroundColor(PlumeTheme.surface)
            }
            .frame(width: 80, height: 80)
            .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .onAppear { pulse = true }
        .help(controller.isRecording ? "停止录音" : "开始录音")
    }

    private func sidePill(_ side: SpeakerSide) -> some View {
        let active = controller.activeSpeakerSide == side
        let code = side == .a ? controller.settings.bilingualLangA : controller.settings.bilingualLangB
        return Button(action: {
            hapticTap()
            controller.switchSpeaker(side)
        }) {
            VStack(spacing: 2) {
                Text(side.rawValue)
                    .font(PlumeTheme.micro)
                    .foregroundColor(active ? PlumeTheme.surface : PlumeTheme.inkTertiary)
                Text(PlumeTheme.langShort(code))
                    .font(PlumeTheme.caption)
                    .foregroundColor(active ? PlumeTheme.surface : PlumeTheme.inkSecondary)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .frame(minWidth: 62)
            .background(
                Capsule(style: .continuous)
                    .fill(active ? PlumeTheme.ink : PlumeTheme.surface)
            )
            .overlay(
                Capsule(style: .continuous)
                    .stroke(PlumeTheme.hairline, lineWidth: active ? 0 : 1)
            )
        }
        .buttonStyle(.plain)
        .help("切到 \(side.rawValue) 侧（\(PlumeTheme.langShort(code))）")
    }

    // MARK: 状态

    private var isBilingual: Bool {
        controller.settings.bilingualMode
    }

    private var hintText: String {
        if controller.diarizationRunning { return "正在分离说话人…" }
        if !controller.statusMessage.isEmpty { return controller.statusMessage }
        if !controller.isModelLoaded { return "还没有加载模型，去「工作台 → 模型」选一个" }
        if controller.isRecording { return "正在录音，全部识别都在本机完成" }
        return isBilingual ? "谁说话就按谁的按钮" : "点一下开始录音，再点一下停止"
    }
}

// MARK: - 触感反馈（仅 iOS）

func hapticTap() {
    #if os(iOS)
    let generator = UIImpactFeedbackGenerator(style: .light)
    generator.impactOccurred()
    #endif
}
