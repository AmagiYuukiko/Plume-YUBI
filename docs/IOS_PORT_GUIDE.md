# Plume-语笔 iOS 移植架构与构建指南

> 对应路线图：**Wave 4 · P3-2**（`sherpa-onnx` XCFramework 桥接 + SwiftPM 模块化核心 + SwiftUI 暖纸白界面）

---

## 1. 模块架构（Swift Package Manager）

iOS 端工程位于 [`ios-app/`](../ios-app/)，采用三层清晰解耦设计，且 `Package.swift` 同时支持 `.iOS(.v16)` 与 `.macOS(.v13)`，确保无需真机或模拟器即可在 macOS 命令行直接运行 `swift test` 回归全部核心算法与引擎测试：

```text
ios-app/
├── Package.swift
├── Frameworks/                           # 由 scripts/setup_ios_sherpa.py 自动拉取（不进 Git）
│   └── sherpa-onnx.xcframework/
├── Sources/
│   ├── PlumeCore/                        # 纯 Swift 零 UI 依赖，100% 与 Android core/ 逻辑对齐
│   │   ├── PlumeModels.swift             # ModelSpecs, LangPolicy, AsrSettings, BilingualRouter, SpeakerAssigner, OnboardingFlow
│   │   ├── TextAndExport.swift           # TextNormalize, SrtExport (含 [S1] 说话人前缀与双语字幕)
│   │   └── TokenizerBin.swift            # NLLB/SPM v1 二进制分词器（严格遵循 docs/TOKENIZER_BIN_FORMAT.md）
│   ├── PlumeEngine/                      # 音频管线、Sherpa C API 桥接与会话控制器
│   │   ├── StreamingResampler.swift      # 跨块连续相位线性重采样（48k/44.1k -> 16k）+ 立体声下混 + RMS
│   │   ├── SherpaBridge.swift            # 协议抽象 + #if canImport(sherpa_onnx) C API 桥接 + 离线无框桩引擎
│   │   ├── AudioCaptureManager.swift     # AVAudioEngine 实时采集 + AVAudioFile 离线流式解码
│   │   └── SessionController.swift       # @MainActor ObservableObject 会话状态机
│   └── PlumeUI/                          # SwiftUI 消费级暖纸白界面（#F7F7F5 + #18181B）
│       ├── PlumeThemeAndBubbles.swift    # PlumeTheme, ChatBubbleView, DraftBubbleView, RecordDockView
│       └── PlumeMainViews.swift          # ContentView, WorkbenchSheetView, OnboardingSheetView
└── Tests/
    ├── PlumeCoreTests/PlumeCoreTests.swift
    └── PlumeEngineTests/EngineTests.swift
```

---

## 2. 本地验证与开发命令

在 macOS（Xcode 16+ / Swift 5.9+）下可直接构建并执行全量单元测试：

```bash
cd ios-app
swift test
```

若要针对 iOS 真机或模拟器接入原生推理引擎，先运行脚本拉取 `sherpa-onnx.xcframework`（支持 GitHub 直连 + `gh-proxy` 国内镜像回退）：

```bash
# 查看下载计划（不发起网络请求）
python3 scripts/setup_ios_sherpa.py --dry-run

# 正式下载并解压到 ios-app/Frameworks/sherpa-onnx.xcframework
python3 scripts/setup_ios_sherpa.py

# 无网自检脚本逻辑
python3 scripts/setup_ios_sherpa.py --self-test
```

---

## 3. 在 Xcode 中打开与真机打包步骤

1. 运行 `python3 scripts/setup_ios_sherpa.py` 拉取 `sherpa-onnx.xcframework`。
2. 在 Xcode 中新建 iOS App Target（Minimum Deployment: **iOS 16.0**），通过 **File → Add Package Dependencies → Add Local…** 引入 `ios-app/`。
3. 将 `ios-app/Frameworks/sherpa-onnx.xcframework` 拖入 App Target 的 **Frameworks, Libraries, and Embedded Content**（设为 *Embed & Sign*）。
4. 在 `Info.plist` 中添加麦克风权限说明：`NSMicrophoneUsageDescription`（例如「用于本地离线语音转写」）。
5. App 入口直接挂载 `PlumeUI.ContentView()` 即可启用完整的暖纸白主界面、工作台抽屉与首次三步引导。

---

## 4. Android ↔ iOS 核心能力对齐矩阵

| 能力模块 | Android（Kotlin） | iOS（Swift） | 状态 |
| :--- | :--- | :--- | :---: |
| 模型清单与多规格支持（含 Zipformer 流式） | `core/ModelSpecs.kt` | `PlumeCore/PlumeModels.swift` | 已对齐 |
| 双语双向对话路由（自动检测 + A/B 切换） | `core/BilingualRouter.kt` | `PlumeCore/PlumeModels.swift` | 已对齐 |
| 标点与数字规范化后处理 | `core/TextNormalize.kt` | `PlumeCore/TextAndExport.swift` | 已对齐 |
| 二进制分词器 v1（`nllb_tok.bin` / `spm_tok.bin`） | `cloud/NllbBpe.kt`, `SpmUnigram.kt` | `PlumeCore/TokenizerBin.swift` | 已对齐 |
| 跨块连续相位重采样（48k/44.1k → 16k） | `core/Dsp.kt` | `PlumeEngine/StreamingResampler.swift` | 已对齐 |
| 离线说话人分离与 `S1`/`S2` 标注 | `core/SpeakerDiarization.kt`, `asr/DiarizerEngine.kt` | `PlumeCore/PlumeModels.swift`, `PlumeEngine/SherpaBridge.swift` | 已对齐 |
| 暖纸白极简气泡界面 & 首次三步引导 | `ui/ChatAdapter.kt`, `OnboardingDialogController.kt` | `PlumeUI/PlumeThemeAndBubbles.swift`, `PlumeMainViews.swift` | 已对齐 |
| 音频采集与文件解码 | `MicCapture.kt`, `FileStreamer.kt` | `PlumeEngine/AudioCaptureManager.swift` | 已对齐 |
| 本地 ONNX MT 推理引擎 | `cloud/OrtMt.kt` | 待后续接入 `onnxruntime-objc` XCFramework | 规划中 |
