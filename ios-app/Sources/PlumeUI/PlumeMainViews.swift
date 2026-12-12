//
//  PlumeMainViews.swift
//  PlumeUI —— 主界面、工作台、首启引导
//
//  三个入口：
//  - `ContentView`：主界面（顶栏 + 定稿流 + 录音坞）
//  - `WorkbenchSheetView`：模型 / 翻译与双语 / 识别与说话人 三页签
//  - `OnboardingSheetView`：首次启动三步引导
//
//  跨平台约束（.iOS(.v16), .macOS(.v13)）：
//  不使用 `.navigationBarTitleDisplayMode`、`UIColor`、`.keyboardType`、`.insetGrouped`
//  等 iOS 独占 API；触感反馈走 `hapticTap()`（内部已按平台条件编译）。
//

import SwiftUI
import PlumeCore
import PlumeEngine

// MARK: - 主界面

public struct ContentView: View {

    @ObservedObject private var controller: SessionController
    @AppStorage("plume.onboarding.completed") private var onboardingCompleted = false

    @State private var showWorkbench = false
    @State private var showOnboarding = false
    @State private var didEvaluateOnboarding = false

    public init(controller: SessionController) {
        self.controller = controller
    }

    public var body: some View {
        ZStack {
            PlumeTheme.canvas.ignoresSafeArea()
            VStack(spacing: 0) {
                topBar
                transcript
                RecordDockView(controller: controller)
            }
        }
        .sheet(isPresented: $showWorkbench) {
            WorkbenchSheetView(controller: controller)
        }
        .sheet(isPresented: $showOnboarding) {
            OnboardingSheetView(controller: controller) {
                onboardingCompleted = true
            }
        }
        .onAppear {
            guard !didEvaluateOnboarding else { return }
            didEvaluateOnboarding = true
            showOnboarding = OnboardingFlow.shouldShow(
                completed: onboardingCompleted,
                hasInstalledModel: controller.isModelLoaded
            )
        }
    }

    // MARK: 顶栏

    private var topBar: some View {
        HStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 2) {
                Text("语笔")
                    .font(PlumeTheme.title)
                    .foregroundColor(PlumeTheme.ink)
                Text(statusLine)
                    .font(PlumeTheme.micro)
                    .foregroundColor(PlumeTheme.inkSecondary)
                    .lineLimit(1)
            }

            Spacer(minLength: 8)

            circleButton("slider.horizontal.3", hint: "工作台") {
                showWorkbench = true
            }
            circleButton("trash", hint: "清空转写") {
                controller.clearTranscript()
            }

            Menu {
                Button("导出 SRT 字幕") { plumeIgnore(controller.exportSrt()) }
                Button("导出 TXT 文本") { plumeIgnore(controller.exportTxt()) }
                Divider()
                Button("重新分离说话人") { controller.runDiarization() }
                Button("重新看一遍新手引导") { showOnboarding = true }
            } label: {
                Image(systemName: "ellipsis.circle")
                    .font(.system(size: 17, weight: .regular))
                    .foregroundColor(PlumeTheme.ink)
                    .frame(width: 34, height: 34)
                    .contentShape(Circle())
            }
        }
        .padding(.horizontal, PlumeTheme.gutter)
        .padding(.vertical, 12)
        .background(PlumeTheme.canvas)
    }

    private var statusLine: String {
        var parts: [String] = []
        parts.append(controller.settings.model.short)
        if controller.isRecording {
            parts.append("录音中")
        } else if controller.diarizationRunning {
            parts.append("分离说话人中")
        } else if controller.isModelLoaded {
            parts.append("就绪")
        } else {
            parts.append("未加载模型")
        }
        if controller.settings.bilingualMode {
            let a = PlumeTheme.langShort(controller.settings.bilingualLangA)
            let b = PlumeTheme.langShort(controller.settings.bilingualLangB)
            parts.append("双语 \(a) ↔ \(b)")
        } else if !controller.statusMessage.isEmpty {
            parts.append(controller.statusMessage)
        }
        return parts.joined(separator: " · ")
    }

    private func circleButton(
        _ systemName: String,
        hint: String,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            Image(systemName: systemName)
                .font(.system(size: 14, weight: .medium))
                .foregroundColor(PlumeTheme.ink)
                .frame(width: 34, height: 34)
                .background(Circle().fill(PlumeTheme.surface))
                .overlay(Circle().stroke(PlumeTheme.hairline, lineWidth: 1))
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .help(hint)
    }

    // MARK: 定稿流

    private var transcript: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(spacing: 10) {
                    if controller.lines.isEmpty && controller.draft.isEmpty {
                        emptyState
                    }

                    ForEach(controller.lines) { line in
                        ChatBubbleView(
                            line: line,
                            layout: controller.settings.bilingualMode ? .bilingual : .single
                        )
                        .id(line.id)
                    }

                    if !controller.draft.isEmpty {
                        DraftBubbleView(text: controller.draft, isRecording: controller.isRecording)
                            .id("plume.draft")
                    }

                    Color.clear
                        .frame(height: 1)
                        .id("plume.bottom")
                }
                .padding(.horizontal, PlumeTheme.gutter)
                .padding(.vertical, 14)
                .frame(maxWidth: PlumeTheme.readableWidth)
                .frame(maxWidth: .infinity)
            }
            .onChange(of: controller.lines.count) { _ in
                withAnimation(.easeOut(duration: 0.2)) {
                    proxy.scrollTo("plume.bottom", anchor: .bottom)
                }
            }
            .onChange(of: controller.draft) { _ in
                proxy.scrollTo("plume.bottom", anchor: .bottom)
            }
        }
    }

    private var emptyState: some View {
        VStack(spacing: 12) {
            Image(systemName: "waveform")
                .font(.system(size: 34, weight: .light))
                .foregroundColor(PlumeTheme.inkTertiary)
            Text("还没有内容")
                .font(PlumeTheme.bodyStrong)
                .foregroundColor(PlumeTheme.ink)
            Text(controller.settings.bilingualMode
                 ? "谁说话就按谁的按钮，识别完自动互译。"
                 : "点下方圆按钮开始录音，或先跑一段内置示例。")
                .font(PlumeTheme.caption)
                .foregroundColor(PlumeTheme.inkSecondary)
                .multilineTextAlignment(.center)

            HStack(spacing: 8) {
                Button("试试内置示例") {
                    controller.appendDemoUtterance(
                        text: "Bonjour, je voudrais réserver une table pour deux personnes.",
                        lang: "fr"
                    )
                }
                .buttonStyle(.plain)
                .font(PlumeTheme.caption)
                .foregroundColor(PlumeTheme.surface)
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .background(Capsule(style: .continuous).fill(PlumeTheme.ink))

                Button("打开工作台") { showWorkbench = true }
                    .buttonStyle(.plain)
                    .font(PlumeTheme.caption)
                    .foregroundColor(PlumeTheme.ink)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(Capsule(style: .continuous).fill(PlumeTheme.surface))
                    .overlay(Capsule(style: .continuous).stroke(PlumeTheme.hairline, lineWidth: 1))
            }
            .padding(.top, 2)
        }
        .padding(28)
        .frame(maxWidth: .infinity)
        .background(
            RoundedRectangle(cornerRadius: PlumeTheme.radiusBubble, style: .continuous)
                .fill(PlumeTheme.surface.opacity(0.6))
        )
        .overlay(
            RoundedRectangle(cornerRadius: PlumeTheme.radiusBubble, style: .continuous)
                .strokeBorder(PlumeTheme.hairline, style: StrokeStyle(lineWidth: 1, dash: [5, 4]))
        )
    }
}

// MARK: - 工作台

public struct WorkbenchSheetView: View {

    @ObservedObject private var controller: SessionController
    @Environment(\.dismiss) private var dismiss
    @State private var tab = 0

    public init(controller: SessionController) {
        self.controller = controller
    }

    public var body: some View {
        VStack(spacing: 0) {
            sheetHeader

            Picker(selection: $tab) {
                Text("模型").tag(0)
                Text("翻译与双语").tag(1)
                Text("识别与说话人").tag(2)
            } label: {
                EmptyView()
            }
            .pickerStyle(.segmented)
            .padding(.horizontal, PlumeTheme.gutter)
            .padding(.bottom, 10)

            ScrollView {
                VStack(spacing: 12) {
                    switch tab {
                    case 0:
                        modelTab
                    case 1:
                        translationTab
                    default:
                        recognitionTab
                    }
                }
                .padding(.horizontal, PlumeTheme.gutter)
                .padding(.bottom, 28)
                .frame(maxWidth: 760)
                .frame(maxWidth: .infinity)
            }
        }
        .background(PlumeTheme.canvas.ignoresSafeArea())
    }

    // MARK: 头部

    private var sheetHeader: some View {
        HStack(alignment: .center) {
            VStack(alignment: .leading, spacing: 2) {
                Text("工作台")
                    .font(PlumeTheme.title)
                    .foregroundColor(PlumeTheme.ink)
                Text(controller.settings.model.label)
                    .font(PlumeTheme.micro)
                    .foregroundColor(PlumeTheme.inkSecondary)
                    .lineLimit(1)
            }
            Spacer(minLength: 12)
            Button("完成") { dismiss() }
                .buttonStyle(.plain)
                .font(PlumeTheme.bodyStrong)
                .foregroundColor(PlumeTheme.ink)
                .padding(.horizontal, 14)
                .padding(.vertical, 6)
                .background(Capsule(style: .continuous).fill(PlumeTheme.accentSoft))
        }
        .padding(PlumeTheme.gutter)
    }

    // MARK: 页签 1：模型

    private var modelTab: some View {
        VStack(spacing: 10) {
            ForEach(ModelSpecs.all) { spec in
                modelRow(spec)
            }
            Text("模型不进安装包：下载后放在 App 支持目录，切换即时生效。体积与内存数字来自官方发布物。")
                .font(PlumeTheme.micro)
                .foregroundColor(PlumeTheme.inkTertiary)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.top, 2)
        }
    }

    private func modelRow(_ spec: ModelSpec) -> some View {
        let selected = controller.settings.modelId == spec.id
        return VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Text(spec.label)
                    .font(PlumeTheme.bodyStrong)
                    .foregroundColor(PlumeTheme.ink)
                Spacer(minLength: 8)
                if selected {
                    HStack(spacing: 3) {
                        Image(systemName: "checkmark.circle.fill")
                            .font(.system(size: 11, weight: .semibold))
                        Text("使用中")
                            .font(PlumeTheme.micro)
                    }
                    .foregroundColor(PlumeTheme.ink)
                }
            }

            if !spec.tags.isEmpty {
                HStack(spacing: 6) {
                    ForEach(spec.tags, id: \.self) { tag in
                        PlumeTagView(tag, highlighted: selected)
                    }
                }
            }

            Text(spec.tagline)
                .font(PlumeTheme.caption)
                .foregroundColor(PlumeTheme.inkSecondary)
                .fixedSize(horizontal: false, vertical: true)

            Text(spec.summaryText())
                .font(PlumeTheme.micro)
                .foregroundColor(PlumeTheme.inkSecondary)
            Text(spec.abilityText())
                .font(PlumeTheme.micro)
                .foregroundColor(PlumeTheme.inkTertiary)

            Button(action: { selectModel(spec) }) {
                Text(selected ? "已选择" : "使用此模型")
                    .font(PlumeTheme.caption)
                    .foregroundColor(selected ? PlumeTheme.inkTertiary : PlumeTheme.surface)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(
                        Capsule(style: .continuous)
                            .fill(selected ? PlumeTheme.accentSoft : PlumeTheme.ink)
                    )
            }
            .buttonStyle(.plain)
            .disabled(selected)
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(
            RoundedRectangle(cornerRadius: PlumeTheme.radiusCard, style: .continuous)
                .fill(PlumeTheme.surface)
        )
        .overlay(
            RoundedRectangle(cornerRadius: PlumeTheme.radiusCard, style: .continuous)
                .stroke(selected ? PlumeTheme.ink : PlumeTheme.hairline, lineWidth: selected ? 1.5 : 1)
        )
    }

    private func selectModel(_ spec: ModelSpec) {
        apply { settings in
            settings.modelId = spec.id
            if spec.lockedLanguages {
                settings.languageLock = true
                if !LangPolicy.langsFor(kind: spec.kind).contains(settings.language) {
                    settings.language = LangPolicy.langsFor(kind: spec.kind).first ?? "fr"
                }
            }
        }
    }

    // MARK: 页签 2：翻译与双语

    private var translationTab: some View {
        VStack(spacing: 12) {
            PlumeCard {
                VStack(alignment: .leading, spacing: 10) {
                    toggleRow("定稿后自动翻译", isOn: binding(\.autoTranslate))
                    Text("默认关闭：语笔默认只在本机转写，不把任何文字发出去。打开后才会调用所选的翻译引擎。")
                        .font(PlumeTheme.micro)
                        .foregroundColor(PlumeTheme.inkTertiary)
                        .fixedSize(horizontal: false, vertical: true)
                    Divider().background(PlumeTheme.hairline)
                    languageRow(
                        "译文语言",
                        selection: binding(\.targetLang),
                        options: LangPolicy.supportedLangs
                    )
                }
            }

            PlumeCard {
                VStack(alignment: .leading, spacing: 10) {
                    toggleRow("双语双向对话", isOn: binding(\.bilingualMode))
                    Text("A / B 两侧各一种语言：说话人一句话说完，自动译成对侧语言。")
                        .font(PlumeTheme.micro)
                        .foregroundColor(PlumeTheme.inkTertiary)
                        .fixedSize(horizontal: false, vertical: true)

                    if controller.settings.bilingualMode {
                        Divider().background(PlumeTheme.hairline)
                        languageRow(
                            "A 侧语言",
                            selection: binding(\.bilingualLangA),
                            options: LangPolicy.supportedLangs
                        )
                        languageRow(
                            "B 侧语言",
                            selection: binding(\.bilingualLangB),
                            options: LangPolicy.supportedLangs
                        )
                        Text(interactionHint)
                            .font(PlumeTheme.micro)
                            .foregroundColor(PlumeTheme.inkSecondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
            }
        }
    }

    private var interactionHint: String {
        let kind = controller.settings.kind
        if BilingualRouter.autoDetects(kind: kind) {
            return "\(kind.displayName) 支持多语自动检测：一直听着就行，语种由模型判。"
        }
        return "\(kind.displayName) 同一时间只能锁一种语言：用底部的 A / B 胶囊手动切换。"
    }

    // MARK: 页签 3：识别与说话人

    private var recognitionTab: some View {
        VStack(spacing: 12) {
            PlumeCard {
                VStack(alignment: .leading, spacing: 10) {
                    HStack {
                        Text("线程数")
                            .font(PlumeTheme.body)
                            .foregroundColor(PlumeTheme.ink)
                        Spacer()
                        valueMenu(
                            title: "\(controller.settings.threads)",
                            options: threadOptions.map { PlumeOption(label: "\($0)", value: $0) },
                            current: controller.settings.threads
                        ) { value in
                            apply { $0.threads = value }
                        }
                    }

                    toggleRow("滚动草稿", isOn: binding(\.rollingPreview))

                    Divider().background(PlumeTheme.hairline)

                    HStack {
                        Text("语言锁")
                            .font(PlumeTheme.body)
                            .foregroundColor(PlumeTheme.ink)
                        Spacer()
                        Toggle("", isOn: binding(\.languageLock))
                            .labelsHidden()
                            .disabled(!controller.settings.kind.supportsLanguageLock)
                    }
                    if controller.settings.kind.supportsLanguageLock {
                        languageRow(
                            "识别语言",
                            selection: binding(\.language),
                            options: LangPolicy.langsFor(kind: controller.settings.kind)
                        )
                    } else {
                        Text("\(controller.settings.kind.displayName) 原生自动识别语种，无需也不支持锁定。")
                            .font(PlumeTheme.micro)
                            .foregroundColor(PlumeTheme.inkTertiary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
            }

            PlumeCard {
                VStack(alignment: .leading, spacing: 8) {
                    Text("提示词与热词")
                        .font(PlumeTheme.sectionTitle)
                        .foregroundColor(PlumeTheme.inkSecondary)
                    TextEditor(text: binding(\.prompt))
                        .font(PlumeTheme.body)
                        .frame(minHeight: 84)
                        .padding(6)
                        .background(
                            RoundedRectangle(cornerRadius: 10, style: .continuous)
                                .fill(PlumeTheme.surfaceMuted)
                        )
                        .overlay(
                            RoundedRectangle(cornerRadius: 10, style: .continuous)
                                .stroke(PlumeTheme.hairline, lineWidth: 1)
                        )
                    Text(controller.settings.model.promptText())
                        .font(PlumeTheme.micro)
                        .foregroundColor(PlumeTheme.inkTertiary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }

            PlumeCard {
                VStack(alignment: .leading, spacing: 10) {
                    toggleRow("定稿后分离说话人", isOn: binding(\.diarizationEnabled))
                    Text("用 pyannote-3.0 分段 + 3dspeaker 声纹聚类，把每句标成 S1 / S2。纯端侧，不上传音频。")
                        .font(PlumeTheme.micro)
                        .foregroundColor(PlumeTheme.inkTertiary)
                        .fixedSize(horizontal: false, vertical: true)

                    if controller.settings.diarizationEnabled {
                        Divider().background(PlumeTheme.hairline)

                        HStack {
                            Text("固定人数")
                                .font(PlumeTheme.body)
                                .foregroundColor(PlumeTheme.ink)
                            Spacer()
                            Text(controller.settings.diarizationNumClusters == 0
                                 ? "自动"
                                 : "\(controller.settings.diarizationNumClusters) 人")
                                .font(PlumeTheme.caption)
                                .foregroundColor(PlumeTheme.inkSecondary)
                            Stepper(
                                "",
                                value: binding(\.diarizationNumClusters),
                                in: 0...12
                            )
                            .labelsHidden()
                        }

                        VStack(alignment: .leading, spacing: 4) {
                            HStack {
                                Text("聚类阈值")
                                    .font(PlumeTheme.body)
                                    .foregroundColor(PlumeTheme.ink)
                                Spacer()
                                Text(String(format: "%.2f", Double(controller.settings.diarizationThreshold)))
                                    .font(PlumeTheme.caption)
                                    .foregroundColor(PlumeTheme.inkSecondary)
                            }
                            Slider(value: thresholdBinding, in: 0.1...0.9)
                        }

                        Button(action: { controller.runDiarization() }) {
                            HStack(spacing: 6) {
                                if controller.diarizationRunning {
                                    ProgressView()
                                        .controlSize(.small)
                                }
                                Text(controller.diarizationRunning ? "正在分离…" : "对现有定稿重新分离")
                                    .font(PlumeTheme.caption)
                                    .foregroundColor(PlumeTheme.surface)
                            }
                            .padding(.horizontal, 12)
                            .padding(.vertical, 7)
                            .background(Capsule(style: .continuous).fill(PlumeTheme.ink))
                        }
                        .buttonStyle(.plain)
                        .disabled(controller.diarizationRunning || controller.lines.isEmpty)
                    }
                }
            }
        }
    }

    private var threadOptions: [Int] { [1, 2, 4, 6, 8] }

    private var thresholdBinding: Binding<Double> {
        Binding(
            get: { Double(controller.settings.diarizationThreshold) },
            set: { newValue in
                apply { $0.diarizationThreshold = Float(newValue) }
            }
        )
    }

    // MARK: 通用控件

    private func toggleRow(_ title: String, isOn: Binding<Bool>) -> some View {
        HStack {
            Text(title)
                .font(PlumeTheme.body)
                .foregroundColor(PlumeTheme.ink)
            Spacer()
            Toggle("", isOn: isOn)
                .labelsHidden()
        }
    }

    private func languageRow(
        _ title: String,
        selection: Binding<String>,
        options: [String]
    ) -> some View {
        HStack {
            Text(title)
                .font(PlumeTheme.body)
                .foregroundColor(PlumeTheme.ink)
            Spacer()
            if options.isEmpty {
                Text("自动")
                    .font(PlumeTheme.caption)
                    .foregroundColor(PlumeTheme.inkTertiary)
            } else {
                Menu {
                    ForEach(options, id: \.self) { code in
                        Button("\(PlumeTheme.langShort(code))  \(code)") {
                            selection.wrappedValue = code
                        }
                    }
                } label: {
                    HStack(spacing: 4) {
                        Text("\(PlumeTheme.langShort(selection.wrappedValue))  \(selection.wrappedValue)")
                            .font(PlumeTheme.caption)
                        Image(systemName: "chevron.up.chevron.down")
                            .font(.system(size: 8, weight: .semibold))
                    }
                    .foregroundColor(PlumeTheme.ink)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(Capsule(style: .continuous).fill(PlumeTheme.accentSoft))
                }
            }
        }
    }

    private func valueMenu(
        title: String,
        options: [PlumeOption],
        current: Int,
        onSelect: @escaping (Int) -> Void
    ) -> some View {
        Menu {
            ForEach(options) { option in
                Button(option.label) { onSelect(option.value) }
            }
        } label: {
            HStack(spacing: 4) {
                Text(title)
                    .font(PlumeTheme.caption)
                Image(systemName: "chevron.up.chevron.down")
                    .font(.system(size: 8, weight: .semibold))
            }
            .foregroundColor(PlumeTheme.ink)
            .padding(.horizontal, 10)
            .padding(.vertical, 5)
            .background(Capsule(style: .continuous).fill(PlumeTheme.accentSoft))
        }
        .id(current)
    }

    // MARK: 设置读写

    private func apply(_ mutate: (inout AsrSettings) -> Void) {
        var settings = controller.settings
        mutate(&settings)
        controller.updateSettings(settings.sanitized())
    }

    private func binding<T>(_ keyPath: WritableKeyPath<AsrSettings, T>) -> Binding<T> {
        Binding(
            get: { controller.settings[keyPath: keyPath] },
            set: { newValue in
                apply { $0[keyPath: keyPath] = newValue }
            }
        )
    }
}

/// 下拉选项（`ForEach` 需要 Identifiable，元组不支持 key path）。
private struct PlumeOption: Identifiable {
    let label: String
    let value: Int
    var id: Int { value }
}

// MARK: - 首启引导

public struct OnboardingSheetView: View {

    @ObservedObject private var controller: SessionController
    @Environment(\.dismiss) private var dismiss

    @State private var step: OnboardingStep = .downloadModel

    private let onFinish: () -> Void

    public init(controller: SessionController, onFinish: @escaping () -> Void = {}) {
        self.controller = controller
        self.onFinish = onFinish
    }

    public var body: some View {
        VStack(spacing: 0) {
            HStack {
                Text("\(step.number) / \(OnboardingStep.totalSteps)")
                    .font(PlumeTheme.micro)
                    .foregroundColor(PlumeTheme.inkTertiary)
                Spacer()
                Button("跳过") { finish() }
                    .buttonStyle(.plain)
                    .font(PlumeTheme.caption)
                    .foregroundColor(PlumeTheme.inkSecondary)
            }
            .padding(PlumeTheme.gutter)

            Spacer(minLength: 0)

            VStack(spacing: 16) {
                Image(systemName: step.systemImage)
                    .font(.system(size: 42, weight: .light))
                    .foregroundColor(PlumeTheme.ink)

                Text(step.title)
                    .font(PlumeTheme.font(22, weight: .semibold))
                    .foregroundColor(PlumeTheme.ink)

                Text(step.detail)
                    .font(PlumeTheme.body)
                    .foregroundColor(PlumeTheme.inkSecondary)
                    .multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true)

                stepBody

                HStack(spacing: 6) {
                    ForEach(0..<OnboardingStep.totalSteps, id: \.self) { index in
                        Capsule(style: .continuous)
                            .fill(index <= step.rawValue ? PlumeTheme.ink : PlumeTheme.hairline)
                            .frame(width: index == step.rawValue ? 18 : 7, height: 7)
                    }
                }
                .padding(.top, 4)
            }
            .padding(28)
            .frame(maxWidth: 520)

            Spacer(minLength: 0)

            HStack(spacing: 10) {
                Button("上一步") { goBack() }
                    .buttonStyle(.plain)
                    .font(PlumeTheme.body)
                    .foregroundColor(PlumeTheme.inkSecondary)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(Capsule(style: .continuous).fill(PlumeTheme.surface))
                    .overlay(Capsule(style: .continuous).stroke(PlumeTheme.hairline, lineWidth: 1))
                    .disabled(isFirstStep)
                    .opacity(isFirstStep ? 0.4 : 1)

                Spacer()

                Button(action: { advance() }) {
                    Text(primaryTitle)
                        .font(PlumeTheme.bodyStrong)
                        .foregroundColor(PlumeTheme.surface)
                        .padding(.horizontal, 18)
                        .padding(.vertical, 9)
                        .background(Capsule(style: .continuous).fill(PlumeTheme.ink))
                }
                .buttonStyle(.plain)
            }
            .padding(PlumeTheme.gutter)
        }
        .background(PlumeTheme.canvas.ignoresSafeArea())
        .onAppear {
            step = OnboardingFlow.initialStep(hasInstalledModel: controller.isModelLoaded)
        }
    }

    // MARK: 每步内容

    @ViewBuilder
    private var stepBody: some View {
        switch step {
        case .downloadModel:
            VStack(spacing: 8) {
                presetButton(
                    "先下最省的 Canary（147 MB）",
                    detail: "法语 / 英西德可锁，内存约 480 MB"
                ) {
                    applyModel(id: ModelSpecs.canary.id)
                    controller.appendDemoUtterance(
                        text: "Bonjour, je voudrais réserver une table pour deux personnes.",
                        lang: "fr"
                    )
                    advance()
                }
                presetButton(
                    "中法双语（Qwen3-ASR，838 MB）",
                    detail: "自动分辨中 / 法 / 英，支持术语热词"
                ) {
                    applyModel(id: ModelSpecs.qwen.id)
                    apply { settings in
                        settings.bilingualMode = true
                        settings.bilingualLangA = "zh"
                        settings.bilingualLangB = "fr"
                    }
                    advance()
                }
            }
        case .trySample:
            Button(action: {
                controller.appendDemoUtterance(
                    text: "Bonjour, je voudrais réserver une table pour deux personnes.",
                    lang: "fr"
                )
                advance()
            }) {
                Text("跑一遍内置示例")
                    .font(PlumeTheme.bodyStrong)
                    .foregroundColor(PlumeTheme.surface)
                    .padding(.horizontal, 18)
                    .padding(.vertical, 9)
                    .background(Capsule(style: .continuous).fill(PlumeTheme.ink))
            }
            .buttonStyle(.plain)
        case .readyToSpeak:
            VStack(spacing: 6) {
                Text(controller.isModelLoaded ? "模型已就绪" : "还没加载模型，可以先跳过")
                    .font(PlumeTheme.caption)
                    .foregroundColor(PlumeTheme.inkSecondary)
                Text("所有音频与文字都留在这台设备上。")
                    .font(PlumeTheme.micro)
                    .foregroundColor(PlumeTheme.inkTertiary)
            }
        }
    }

    private func presetButton(
        _ title: String,
        detail: String,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 3) {
                Text(title)
                    .font(PlumeTheme.bodyStrong)
                    .foregroundColor(PlumeTheme.ink)
                Text(detail)
                    .font(PlumeTheme.micro)
                    .foregroundColor(PlumeTheme.inkSecondary)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .fill(PlumeTheme.surface)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .stroke(PlumeTheme.hairline, lineWidth: 1)
            )
        }
        .buttonStyle(.plain)
    }

    // MARK: 流程推进

    private var isFirstStep: Bool {
        step.rawValue == 0
    }

    private var primaryTitle: String {
        switch step {
        case .downloadModel: return "已经装好了"
        case .trySample: return "下一步"
        case .readyToSpeak: return "开始使用"
        }
    }

    private func advance() {
        if let next = OnboardingFlow.nextStep(from: step) {
            step = next
        } else {
            finish()
        }
    }

    private func goBack() {
        if let previous = OnboardingFlow.previousStep(from: step) {
            step = previous
        }
    }

    private func finish() {
        onFinish()
        dismiss()
    }

    private func applyModel(id: String) {
        apply { settings in
            settings.modelId = id
            let spec = ModelSpecs.byId(id)
            if spec.lockedLanguages {
                settings.languageLock = true
            }
        }
    }

    private func apply(_ mutate: (inout AsrSettings) -> Void) {
        var settings = controller.settings
        mutate(&settings)
        controller.updateSettings(settings.sanitized())
    }
}
