# CHANGELOG

> 版本号跟着 APK 走（`app/build.gradle.kts` 的 `versionCode` / `versionName`）。

## 2.0.0 — 2026-12-14（versionCode 10）

- 极简消费级双语气泡 UI 重构：暖白纸感主界面 + 左滑工作台抽屉 + 历史会话抽屉
- 新增悬浮窗实时字幕、双语双向对话、说话人分离与模型下载、Cloud ASR 与档位滑块
- 国内售卖版增强：手机性能体检、.yubipack 一键直开导入、国内镜像优先下载
- 底层瘦身与加固：ORT 1.28 去重使 APK 体积减半、ProGuard 规则与多项稳定性修复

## 1.6.1 — 2026-12-05（versionCode 9）

**改名**
- 应用名 `羽笔` → **`语笔`**：语＝语言 / 语声，笔＝落下来的成品文字。原 `Plume` 前缀一并去掉（plume 意为羽毛，与新名语义冲突），`app_name` 只保留两个字，桌面图标与顶栏副标题（`语笔 · <厂商> <机型>`）同步。
- 包名 `com.yg.frenchasr` 与资源名 `ic_stat_plume` 不变（改包名会让已装用户变成两个 App，改资源名没有收益）。

## 1.6.0 — 2026-12-05（versionCode 8）

**模型集调整**
- 移除 NeMo Parakeet TDT 0.6B v3（位置与 Cohere 重叠：既不比 Cohere 准，也不能锁语言）。
- 新增 **NVIDIA Canary 180M Flash INT8**：147 MB 压缩 / 198 MB 落地 / 真机 591 MB 内存、RTF 0.081–0.101，原生支持 fr/en/es/de 且**必须**指定语言。语言是构建期参数，切语言会重建 recognizer；选到四语之外回落到 `fr` 并给出提示。
- `ModelKind` 变为 `{COHERE, WHISPER, CANARY, QWEN}`；`LangPolicy` 新增 `CANARY_LANGS`、`langsFor()`、`quickFor()`。

**模型卡片重做**
- `ModelSpec.badge` → `tags: List<String>`（`最准/最省/术语/最稳` + `锁语言` + 体积档），新增 `summaryText()` 一行摘要。
- 默认态只显示：模型名 + 状态胶囊 + 标签 + 一行表现；点 `详情 ▾` 才展开 tagline / 体积 / 能力 / 附注 / 大内存警告。
- 对话框内**当前模型置顶**，其次已安装，其余按注册顺序。
- 状态胶囊简化为 `已就绪 / 不完整 / 未安装`（体积移到摘要行）。

**工具**
- `scripts/push_models_to_phone.ps1` 的模型表加入 canary、移除 parakeet。
- 新增 `scripts/patch_tests_canary.py`（一次性迁移测试断言）。

**文档**
- 新增 `android-app/AGENTS.md` 与 `android-app/docs/`（架构、文件地图、配方、坑、测试、数据布局、机器可读快照）。
- `README_ANDROID.md` 第 21 节、`docs/ui-redesign.md` 第 9 节。

## 1.5.1 — 2026-12-05（versionCode 7）

- 应用名去空格（当时写作 `Plume语笔`，1.6.1 起统一为 `语笔`）。

## 1.5.0 — 2026-12-05（versionCode 6）

- 应用更名：法语转写工作台 → **`语笔`**（改名时曾用 `Plume语笔` 的写法；落在「交付的文字」而不是「机器听写」）。
- 新自适应图标：深蓝渐变 + 白色羽毛笔 + 中性色主题图标；通知栏换纯白剪影 `ic_stat_plume`。
- 顶栏副标题改为「应用名 · 机型」，品牌在四页都可见。

## 1.4.1 — 2026-12-05（versionCode 5）

- 「输入」块从转写页移到「模型与输入」页；「语言与术语」块从翻译页移到同一页（按用户要求）。
- 导航文案：模型 / 翻译 / 参数；标题：转写 / 模型与输入 / 翻译 / 切句与参数。
- 修：切页停在中段（根容器 `focusable` + `scrollTo(0,0)`）、提示词框抢焦点。

## 1.4.0 — 2026-12-05（versionCode 4）

- 单页长滚动拆成**四页**：转写 / 模型 / 语言翻译 / 参数，单 Activity + 页面 `visibility` 切换 + 底部导航。
- 跨页共享同一份 `AsrSettings` 与同一套引擎/管道，切页不打断识别、不重建模型。

## 1.3.0 — 2026-12-05（versionCode 3）

- 整套 UI 重做：设计 token（`colors/dimens/themes` + `core/Ui.kt`）、亮/暗双主题、英雄区（大号草稿 + 指标 + 定稿卡）、分段控件替代裸 `Button` 组、状态胶囊语义化。
- 定稿卡改版：时间与 `模型 · 语言` 同行、译文独立成块（`bg_card_soft` + 「译文」标签），失败有重试。

## 1.2.0 — 2026-12-04（versionCode 2）

- 端侧翻译落地：OPUS-MT fr→en→zh 两段级联、NLLB-200-distilled-600M 单跳（ONNX int8，ORT 运行时）。
- 解决 `libonnxruntime.so` 冲突：本地 `classes.jar` + 改名 native（`libonnxrt_arm2.so`）。
- 修 Marian 的 sp 下标 / vocab id 错位（整段乱码）；NLLB 提前 EOS 改按逗号分句。
- 翻译引擎选择器扩到 5 个（Gemini / Google 免费 / MyMemory / 本地 OPUS / 本地 NLLB）。

## 1.1.0 — 2026-12-04（versionCode 2）

- 体验版：APK 只含 App（36.38 MB），四个模型在 App 内下载（GitHub 直链 + Range 续传 + 取消/重试）。
- 模型卡片加一句中文特点、徽章、内存提示、大内存警告。

## 1.0.0 — 2026-12-04（versionCode 1）

- 首个可装机版本：四模型热切换（Parakeet / Cohere / Whisper / Qwen3）、VAD 双轨（草稿 + 定稿）、三种输入源（麦克风 / 音频文件 / 系统内录）、语言锁、对话提示词、Gemini 翻译、TXT/SRT 双语导出、模型管理。
