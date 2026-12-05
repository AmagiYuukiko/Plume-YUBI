# FrenchAsrWorkbench（com.yg.frenchasr）界面重设计

版本：v1.3.0-ui（versionCode 3）
日期：2026-12-05
范围：只改界面层（视觉 / 布局 / 信息层级 / 交互反馈）。ASR 模型选择、线程数、语言锁定、自动翻译、翻译引擎切换（`local-nllb` / `local-opus`）、结果与译文展示等既有功能全部保留，业务逻辑未重写，未引入任何 UI 框架。

---

## 1. 现状审计（改造前）

证据：`logs/adbtmp/before_1.png` … `before_4.png`（真机 OnePlus PKX110，暗色）。

| # | 问题 | 具体表现 |
|---|---|---|
| 1 | 同质卡片墙 | 7 张卡同一底色、同一内距、同一圆角，通栏一条无限滚动，没有任何视觉锚点 |
| 2 | 层级倒置 | 产品最有价值的产出（转写结果）排在第 4 屏，前面是 VAD 滑杆与 API Key |
| 3 | 字阶几乎平的 | 19 / 14 / 14 / 13 / 12 / 11 / 10 sp，粗体只用在 19 与 14；`text_dim` 与 `text_soft` 差 1 档，看不出主次 |
| 4 | 标签与数值熔成一句 | `草稿间隔 1000 ms`、`VAD 阈值 0.50`、`附加上下文句数 4` 同一字号同一颜色，拖动时整行抖动，没法纵向比较 |
| 5 | 控件没有状态语义 | chip 选中态仅换字色 + 1dp 蓝边；语言快捷 chip 看起来像 disabled；Spinner 是裸文本，`本地 NLLB-600M (离..` 被截断，`日语 ja (ja)` 重复 |
| 6 | 瞬时提示冒充系统状态 | `tvGeminiState` 整段刷绿、`tvLangNote` 整段刷琥珀，和顶栏状态胶囊抢注意力，语义色被当装饰 |
| 7 | 只读伪装输入 | 草稿用 `EditText(focusable=false)` 呈现，与真实输入框同款，用户分不清能不能打字 |
| 8 | 原文与译文难区分 | 译文只是 accent 蓝色 13sp，长句里两种语言靠颜色区分，扫读成本高 |
| 9 | 对比度与可见性 | 滑杆轨道 `#1B2632` 落在 `#141A22` 卡面上几乎不可见；10sp 提示字过细 |
| 10 | 触控尺寸 | chip 30dp、按钮 38dp，低于 48dp 建议值；chip 间距 6dp 易误触 |
| 11 | 无视窗内边距 | targetSdk 35 强制 edge-to-edge，滚动时标题被状态栏时间压住 |
| 12 | 缺少输入分组 | 音频输入、模型、语言、翻译、切句参数混排，没有分区标题，找一项要滚很久 |

---

## 2. 设计系统（token）

所有数值集中在 `res/values/`（暗色由 `values-night/` 覆盖），Kotlin 侧只经 `core/Ui.kt` 取值，页面里不再出现硬编码颜色与 dp。

### 2.1 颜色

| 语义 | 亮色 | 暗色 | 用途 |
|---|---|---|---|
| `bg` | #F4F6FA | #0A0E14 | 页面底色 |
| `surface` | #FFFFFF | #121924 | 卡片 |
| `surface_alt` | #EDF1F7 | #18212E | 次级块（译文块、按钮） |
| `line` | #E0E6EF | #212C3A | 分隔线 / 描边 |
| `text` | #0F1720 | #EDF3FA | 正文与数值 |
| `text_soft` | #43536A | #B3C0CF | 标签 |
| `text_dim` | #76849A | #7B8798 | 说明、元信息 |
| `accent` | #2F62F0 | #6E9DFF | 主操作 / 选中态 |
| `accent_soft` | #E7EDFE | #16253D | 选中 chip 底 |
| `ok` / `warn` / `err` | #0E9A5C / #A96D12 / #CC3D3D | #3FD39B / #E9B45C / #FF7C7C | 语义色，只用于状态词 |
| `hero_bg` | #FFFFFF | #0F1826 | 英雄区 |

规则：语义色只染「状态词」，说明文字一律 `text_dim`；`ok` 不给整段文案铺绿。

### 2.2 字号与字重

| token | 值 | 字重 | 用途 |
|---|---|---|---|
| `fs_display` | 26sp | medium, letterSpacing -0.01 | 页面标题 |
| `fs_hero` | 22sp | light | 实时草稿（唯一「大字号」文本） |
| `fs_title` | 17sp | medium | 卡片标题 |
| `fs_body` | 15sp | regular | 正文、定稿文本、按钮主文案 |
| `fs_body_s` | 13sp | regular | 说明、菜单项 |
| `fs_label` | 12sp | medium, letterSpacing 0.06 | 分区标题、chip、标签 |
| `fs_caption` | 11sp | regular | 元信息 |
| `fs_micro` | 10sp | medium | 徽章 |

### 2.3 间距 / 圆角 / 描边

- 间距栅格：`space_1..8` = 4 / 8 / 12 / 16 / 20 / 24 / 32；页面 16 水平、8 顶部、28 底部；卡片 16 内距、12 卡间距、22 分区间距、8 chip 间距。
- 圆角：hero 20 / card 16 / field 12 / button 12 / chip 20 / dot 4。
- 描边：1dp `line`；聚焦 2dp `accent`（`bg_input` selector）。
- 不许用阴影做层级：靠底色差与 1dp 描边，暗色下阴影会糊成一团。
- 触控：按钮 46dp、小按钮 40dp、chip 32dp（含 8dp 外边距后达到 40dp 命中区）、开关整行可点。

### 2.4 亮暗两套

`AppTheme` 继承 `Theme.AppCompat.DayNight.NoActionBar`，`values-night/` 覆盖同名 token 与 `AppTheme`（`windowLightStatusBar=false`）。系统切换深浅色无需重启页面。

---

## 3. 每屏布局与信息层级

信息层级统一为：**页面标题 → 分区标题 → 卡片 → 行标签 → 数值/控件**；同一分区内最多 2 级。

### 3.1 主界面（Top → Bottom）

1. **应用条**：`法语转写` 26sp + 右侧状态胶囊（未安装/加载中/已就绪/失败，四色）。
2. **英雄区**（唯一视觉亮点，`bg_hero` + 顶部微光渐变）：
   - 眉标「实时转写」+ 右侧 VAD 点（静音灰 / 说话绿）+ 6dp 电平条；
   - 草稿 22sp light，2 行起高，空态给引导句；
   - 指标行 `推理 / RTF / RSS` 等宽排布；
   - 主操作 `定稿当前句`（实心）+ `复制全部`（描边），次级 `清空 / 导出 TXT / 导出 SRT` 一行三格；
   - `定稿记录`；产出卡带 3dp 左侧色条，时间 + `模型 · 语言` 在上，正文 15sp 居中区域，元信息在下，译文单独成块并带「译文」标签。
3. **输入**：分段控件 `麦克风 / 音频文件 / 系统内录`（选中实心），`内置法语示例 / 选择文件`，`同步播放 + 速度`。
4. **识别模型**：模型名 15sp medium + `已就绪 · 体积 · 语言 · 线程` 一行摘要 + `模型管理` / `重新加载` + `推理线程数` 数字 chip（1/2/4/6/8，横滑兜底）。
5. **语言与术语**：`锁定模型推理输出语言` 开关 → 快捷 chip（法语/英语/中文）→ 语言下拉（14 语种）→ 提示语（`statusWithNote` 双色）→ 对话提示词输入框 + 提示词支持说明。
6. **翻译**：`定稿自动翻译` 开关 → 引擎 / 目标语言 / Gemini 模型三个下拉（本地引擎时 Gemini 行自动降透明度）→ 附加上下文句数滑杆 → API Key / 代理 → `测试连接` → 状态行（状态词着色 + 说明灰）。
7. **切句与草稿参数**：`边说边刷草稿`、草稿间隔、VAD 阈值、静音停顿、最大句长（标签 + 加粗数值 + 滑杆，分隔线分组）。
8. **页脚通知**：`tvNotice` 弱化展示。

### 3.2 模型管理对话框

标题 → 引导段（三行说明 + 存放目录）→ 每模型一张卡：**名称（整行）→ 徽章行（推荐·首选 / 术语识别 / 法语最准 + 当前）→ 一句特点 → 体积/内存 → 能力 → 状态胶囊 →（大内存机型）警示块 → 操作按钮**。

---

## 4. 代码改动清单

### 4.1 资源

- 新增 `res/values/colors.xml`（亮色为基准）、`res/values-night/colors.xml`、`res/values/dimens.xml`、`res/values-night/themes.xml`。
- 重写 `res/values/themes.xml`：`AppTheme`（DayNight）、`AppDialogTheme`、`Card`、`HeroPanel`、`PageTitle`、`PageSub`、`CardTitle`、`SectionLabel`、`RowLabel`、`RowValue`、`Hint`、`HintWarn`、`HeroKicker`、`HeroDraft`、`HeroMeta`、`Btn`、`BtnPrimary`、`BtnGhost`、`BtnSeg`、`BtnSegPrimary`、`Chip`、`Pill`、`Input`、`FieldWrap`、`Spinner`、`FieldCaret`、`Seek`、`SettingRow`、`Divider`。
- 新增 drawable：`bg_hero`、`bg_card_soft`、`bg_field`、`bg_btn_ghost`、`bg_chip_group`、`bg_meter`、`bg_final`、`bg_pill_accent`、`bg_pill_err`；重写 `bg_card`、`bg_input`、`bg_chip`、`bg_btn`、`bg_btn_primary`、`bg_pill*`、`bg_dot*`。
- 重写 `res/layout/activity_main.xml`：按 §3.1 重新组织，**所有既有 view id 保留**（`tvState`/`tvModel`/`rowThreads`/`swLangLock`/`spEngine`/`listFinals`/`etDraft` …），仅新增根容器 `rootContent` 与分区标题、分隔线。

### 4.2 Kotlin

- 新增 `core/Ui.kt`：`dp/dim/textSize/color` 取值、`Tone` 枚举、`pill()`、`chipText()`、`pad()`、`labelValue()`（标签弱化 + 数值加粗）、`statusWithNote()`（状态词着色 + 说明灰）。
- `MainActivity.kt`：
  - 新增 `applyWindowInsets()`：`ViewCompat.setOnApplyWindowInsetsListener(rootContent)` 叠加系统栏内边距（修 edge-to-edge 下内容钻状态栏）；
  - 新增 `setState(text, tone)` 统一顶栏胶囊；
  - `chip()` 走 token：`fs_label`、`chip_h`、`chip_gap`、单行、`Ui.chipText`；
  - 线程 chip 改数字 `1/2/4/6/8`（`contentDescription` 保留「N 线程」），外层 `HorizontalScrollView` 兜底窄屏与大字号；
  - `renderFinal()` 重写：左侧色条卡、head 行（时间 + `模型 · 语言`）、正文 15sp、meta 行、译文独立块（`bg_card_soft` + 「译文」标签）、重试按钮改 ghost；新增 `showTx()` 统一译文块显隐与加载/失败态；
  - `modelRow()` 重写：名称整行 + 徽章独立行 + 特点 + 体积/内存 + 能力 + 状态胶囊 + 警示块 + 按钮；
  - `bindDownload()` 状态文案改 `Ui.pill(...)`（取消 WARN / 进度 ACCENT / 完成 OK|ERR）；
  - `engineShortLabel()`：下拉用短名（`本地 NLLB-600M` / `本地 OPUS-MT` / `Gemini 云端` …），修掉 `(离..` 截断；
  - 滑杆与上下文行改用 `Ui.labelValue()`；
  - 引擎提示改 `Ui.statusWithNote()`，不再整段绿字。
  - 业务逻辑（`Pipeline`、`SherpaEngine`、`OrtMt`、`GeminiClient`、`ModelManager`、`Prefs`）零改动。

---

## 5. 验收

- `gradlew :app:assembleDebug` → BUILD SUCCESSFUL；APK 105.5 MB；`adb install -r` Success（OnePlus PKX110 真机）。
- 截图对照：改造前 `logs/adbtmp/before_1..4.png`；改造后 `ui_dark_top.png`、`ui_dark_model.png`、`ui_dark_tr.png`、`ui_final_dark.png`、`ui_dialog1/2.png`（暗色）、`ui_light_top.png`、`ui_light_mid.png`（亮色）。
- 功能点检：模型管理对话框、模型切换按钮态、线程 chip、语言锁定与快捷 chip、自动翻译开关、翻译引擎下拉、内置示例端到端（cohere 4 线程，RTF 0.321，译文「音质仍然很清晰,自然.」）、定稿卡渲染与译文块、清空/复制/导出入口、系统深浅色切换。全程无崩溃（logcat 无 FATAL）。

## 6. 已知取舍

- 线程 chip 用数字而非「N 线程」：标签行已说明「推理线程数」，数字可在 411dp 宽度内一屏放下 5 个，且外有横滑兜底。
- 未引入 RecyclerView 等新依赖，定稿列表仍为 `LinearLayout` 动态加视图（保持原有实现）。
- 深色下不用阴影，靠 1dp 描边与底色差；亮色下卡片与页面底差 4% 亮度，属克制处理。

---

## 7. 多页信息架构（v1.4.0）

v1.3.0 虽然把层级和 token 理顺了，但仍是「一条无限滚动的单页」：模型、语言、翻译、参数、结果全都排在一条竖线上，用户找一项要滚 3–4 屏。v1.4.0 按「每屏只做一件事」拆成四页 + 底部导航。

### 7.1 分区方案

> v1.4.1 按用户要求调整了归属：「输入」与「语言与术语」两块都并入「模型」页（见 7.6）。

| 页 | 负责什么 | 内容（全部沿用既有控件与 id） |
|---|---|---|
| **转写**（默认页） | 只看产出 | 实时转写英雄区（草稿 / 电平 / 推理·RTF·RSS）、定稿记录（含译文块）、`定稿当前句`·`复制全部`·`清空`·`导出 TXT`·`导出 SRT`，页脚一句「设置都在模型 / 翻译页」的指引 |
| **模型与输入** | 选模型、选音频从哪来、约束输出语言 | 当前模型卡（名称 / 已就绪·体积·语言·线程 / `模型管理` / `重新加载`）、`推理线程数` chips + 说明；`输入` 卡（麦克风 / 音频文件 / 系统内录、状态行、`内置法语示例`·`选择文件`·`同步播放`·速度）；`语言与术语` 卡（`锁定模型推理输出语言` 开关 + 快捷 chip + 14 语种下拉 + 锁定说明、对话提示词、提示词支持说明） |
| **翻译** | 译文从哪来 | `定稿自动翻译` 开关、翻译引擎 / 目标语言 / Gemini 模型、上下文句数、API Key、代理、`测试连接`、状态行 |
| **参数** | 切句与草稿节奏 | `边说边刷草稿`、草稿间隔、VAD 阈值、静音停顿、最大句长 |

分页依据是「用户的一次意图」：看结果 / 换引擎和输入 / 改译文来源 / 调手感。模型状态胶囊（未安装·加载中·已就绪·失败）留在全局应用条，四页都能看到，换模型时的等待不会让人以为卡死。

### 7.2 导航选型与理由

- 用**底部导航（4 项，图标 + 10sp 文字）**，不用顶部 Tab：机身 6.7 寸单手操作，拇指自然落点在屏幕下 1/4；顶部已被标题与状态胶囊占用。
- 用**单 Activity + 四个 `<include>` 页面 + 切 `visibility`**，不用 ViewPager2 / Fragment / 多 Activity：
  1. 引擎（`SherpaEngine` / `OrtMt`）与识别会话是 Activity 级单例，Fragment 重建或 Activity 切换会打断识别、丢模型内存；
  2. 本项目 appcompat 1.2.0 自带的 fragment 1.1.0 曾引发 `IllegalArgumentException: Can only use lower 16 bits for requestCode`，历史坑已验证过；
  3. 切 `visibility` 零迁移成本：所有控件仍指向同一份 `settings` 与同一个 `listFinals`，跨页状态天然一致，也不需要新增任何依赖。
- 页面标题随页切换（`转写 / 识别模型 / 语言与翻译 / 切句与参数`），与底部导航标签一致，避免「我在哪一页」的迷失。

### 7.3 跨页一致性（实测）

- 识别进行中从「转写」切到「模型」再切回：定稿与译文都在，进度条与指标继续刷新（截图 `logs/adbtmp/p1_result.png`）。
- 线程 chips（2 → 4）、语言 chip（英 → 法）、`模型管理` 对话框在切页后状态保持，切回「转写」立即用新设置。
- 引擎不重建：切页过程中 `已就绪` 胶囊不闪、RSS 不回落，说明 recognizer 没被释放重载。

### 7.4 代码改动（v1.4.0）

- 新增 `res/layout/page_transcribe.xml`、`page_models.xml`、`page_lang.xml`、`page_params.xml`（由原 `activity_main.xml` 按上表拆出，控件 id 不变）。
- `activity_main.xml` 变为壳：`appRoot`(vertical) = `appBar`（`tvTitle`/`tvSub`/`tvState`）+ `pageHost`(FrameLayout，四个 `<include>`，非首屏 `visibility=gone`) + `navBar`（四项，各含 `navXxxIcon`/`navXxxLabel`）。
- 新增 `dimens.navbar_h` / `nav_icon`、`colors.nav_bg`（values 与 values-night）、`strings.tab_*`、样式 `NavItem`/`NavIcon`/`NavLabel`、drawable `ic_nav_transcribe|models|lang|params`、`bg_nav`（1dp 顶部分隔线）。
- `MainActivity`：新增 `pages/navItems/navIcons/navLabels` 与 `initPages()`、`setPage(index)`（切可见性 + 导航着色 + 标题）；`applyWindowInsets()` 改为 `appBar` 顶 inset、`navBar` 底 inset。
- 业务代码零改动（`Pipeline`/`SherpaEngine`/`OrtMt`/`GeminiClient`/`ModelManager`/`Prefs` 未触碰）。

### 7.5 多页版验收

- `gradlew :app:assembleDebug` BUILD SUCCESSFUL，APK 71 MB，`adb install -r` Success（`com.yg.frenchasr` 1.4.0 / versionCode 4）。
- 每屏截图：`logs/adbtmp/p1_transcribe.png`、`p2_models.png`、`p3_lang.png`、`p4_params.png`、`p1_result.png`、`p2_dialog.png`。
- 功能点检（真机逐项点过）：内置示例端到端（cohere，RTF 0.329，`La qualité du son reste claire et naturelle.` → `音质仍然很清晰,自然.`）、线程 2↔4 切换触发重载、`模型管理` 对话框与「使用中」按钮态、语言 chip 切换（弹 toast「语言：法语 fr」）、自动翻译与引擎下拉、四个滑杆、清空/复制/导出入口存在且可点。
- logcat 全程无 `FATAL EXCEPTION`。

### 7.6 v1.4.1 调整：输入与语言并入「模型」页

用户实机试用后的两条要求：把「输入」块从转写页搬走，把「语言与术语」块从翻译页搬走，两块都放到模型页。落地方式：

- 只搬 XML 区块，`btnMic`/`btnFile`/`btnSystem`/`btnSample`/`btnPickFile`/`chkPlaySound`/`spSpeed`/`swLangLock`/`rowLangQuick`/`spLang`/`etPrompt` 等 id 全部保持，`MainActivity` 只改了页面标题数组与两处文案，绑定逻辑零改动。
- 页面标题与导航标签同步为 `转写 / 模型与输入 / 翻译 / 切句与参数`（`strings.tab_lang` 由「语言翻译」改为「翻译」，避免标题比内容长）。
- 转写页底部补一句指引（`输入源、识别模型、语言与翻译设置都在「模型」和「翻译」页。`），因为输入入口不再在首屏。
- 顺手修掉三个搬移暴露的问题：
  1. 搬移时按 `LastIndexOf` 找内容根收尾误判到卡片闭合 → 生成不平衡 XML（`aapt2` 报 `Failed to parse XML`），改用 `XmlDocument.Load` 逐个校验后补齐 / 删除闭合标签；
  2. 模型卡闭合被补到文件末尾 → 输入卡被嵌进模型卡（`音频文件` 挤成 `音频...`），闭合改到 `<!-- ③ 输入 -->` 之前；输入卡闭合同理补到 `<!-- ⑤ 语言与术语 -->` 之前；
  3. 切页后页面停在中段（隐藏的 `etPrompt` 抢焦点触发滚动）→ 四个页面根加 `focusable`/`focusableInTouchMode`，`setPage()` 里对新页的 `ScrollView` 调 `scrollTo(0, 0)`。

真机验收：`assembleDebug` 成功、`adb install -r` Success（1.4.1 / versionCode 5）；截图 `logs/adbtmp/r2_models_top.png`（模型 + 输入）、`r2_models_lang.png`（语言与术语独立成卡）、`r3_translate.png`（只剩翻译）、`v141_p1.png`（转写页指引）、`v141_run.png`（在模型页点「内置法语示例」→ 切回转写页，定稿与译文照常产出，RTF 0.288）；logcat 无 FATAL。

## 8. 品牌：名字与图标（v1.5.0 起，v1.6.1 定为「语笔」）

「法语转写工作台」是功能描述，不是品牌名。现行名字是 **语笔**：语＝语言 / 语声，笔＝落下来的成品文字，落在「交付的文字」而不是「机器听写」；两字、可画、可念。中途用过 `Plume羽笔`（`plume`＝法语「羽毛」），v1.6.1 去掉英文前缀，因为「羽毛」的语义跟「语」不搭。

图标语言与 App 内视觉同一套：深蓝底（`#16243C → #2A4A82`，与 `bg_hero` 同色系）+ 白色羽毛笔 + 中轴切缝与三道羽枝。刻意不用麦克风波形——那是录音机的通用符号，撞脸且不表达「成品文字」。

工程约束（踩过的坑）：
- 自适应图标的前景只有中间 66dp 是安全区，超出部分会被圆形 / 圆角遮罩裁掉；早期把一条声波弧线画在 y=84，在圆形遮罩下直接被切没，最终改成全部图形收在 30..78。
- 主题图标（Android 13 `monochrome`）只取剪影，细缝会糊掉，所以单独出了一份轮廓。
- 通知栏小图标必须是纯白透明剪影，否则系统把它渲染成一个白方块。
- 图标缓存：重装后 `设置 → 应用详情`、桌面临时可能仍显示旧图标，`am force-stop com.android.settings` / 重启桌面后即刷新。

## 9. 模型卡片的信息密度（v1.6.0）

问题：四张模型卡把「介绍 + 体积 + 内存 + 能力 + 警告」全铺开，一屏塞不下两个模型，用户每次都要读完才知道该下哪个。

做法分三层，把「扫一眼」和「要决策」分开：

1. **扫一眼**（默认态）：模型名 + 状态 + 标签（`最准` / `最省` / `术语` / `最稳` + `锁语言` + 体积档）+ 一行表现 `1.6 GB · 3.5 GB 内存 · 可锁语言`。
2. **要决策**（展开态）：点 `详情 ▾` 才出现 tagline、压缩/解压/内存明细、能力说明、附注、大内存警告。
3. **动作**：按钮行保持最下，不随展开位移；当前模型显示 `使用中` 禁用态。

配套两条规则：
- **当前模型置顶**：排序键 `(是否当前, 是否已安装)`，打开即见。
- **状态胶囊只放状态**：`已就绪` / `不完整` / `未安装`，体积挪到表现行，避免出现 `2756 MB` 这种要二次解读的标签。

标签体系沿用 `bg_pill_accent`（中性蓝）与 `bg_pill_ok`（当前/就绪），不新增颜色。
