# DSH 任务委托书：国内离线发行打包脚本、安装说明书与上架工具包

- **任务编号**：`2026-12-12_cn-pack-builder-and-guide`
- **任务分类**：`tasks`（独立脚本与文档开发）
- **发起方**：Antigravity（主控）
- **协作方**：DSH（DeepSeek Harness）
- **日期**：2026-12-12

---

## 1. 任务背景

我们正在将 **Plume-语笔**（Android 端侧离线语音转写 + 翻译工作台）改造为面向国内淘宝 / 闲鱼用户的「零折腾国内发行版」。
Antigravity 主控正在同步实现 Android App 侧的：
- **本机性能自动体检与推荐引擎**（`DeviceProfiler`：识别手机真实 RAM / 剩余存储 / 芯片性能，给出 S/A/B/C 分级并推荐对应网盘模型包）；
- **`.yubipack` 离线模型包点开直导能力**（支持手机点开 `.yubipack` / `.tar.bz2` / `.zip` 用语笔直接导入，以及 App 内一键选择导入）；
- **国内镜像优先**（ModelScope 魔搭优先）。

请你作为协作工程师，**独立开发**配套的「国内发行打包脚本 + 自动化单测 + 国内小白图文安装说明书（Markdown + 手机本地单文件 HTML）+ 淘宝/闲鱼上架交付工具包」。

---

## 2. 必读参考文件（只读）

请先阅读以下文件以完全对齐目录名、模型文件清单、许可规范与 `.yubipack` 格式：
1. `docs/CN_DISTRIBUTION_PLAN.md`（总方案与 `.yubipack` v1 JSON schema，**必须严格一致**）
2. `docs/MODEL_LICENSES.md`（第三方与模型商用许可，**严禁将 NLLB-200 打入商用包**）
3. `android-app/app/src/main/java/com/yg/frenchasr/core/ModelSpecs.kt`（ASR 模型 ID、目录名、必需文件名、内存与体积标注）
4. `android-app/app/src/main/java/com/yg/frenchasr/cloud/OrtMt.kt`（离线翻译模型目录结构 `onnx/opus-fr-en`、`onnx/opus-en-zh`、`onnx/nllb-600m` 与必需文件）
5. `README.md`（应用核心功能边界）

---

## 3. 允许写入的文件白名单（严禁改动白名单之外的任何文件！）

你**只能**创建或修改以下路径（严禁修改 `android-app/` 下的任何源码、构建脚本或已有主控文件）：

1. `scripts/build_cn_release_pack.py`
2. `scripts/test_build_cn_release_pack.py`
3. `docs/cn-release/INSTALL_GUIDE_CN.md`
4. `docs/cn-release/install_guide_mobile.html`
5. `docs/cn-release/SELLER_KIT_CN.md`
6. `dsh-workspace/tasks/2026-12-12_cn-pack-builder-and-guide/delivery-report.md`

---

## 4. 交付物详细规格与验收标准

### 交付物 A：`scripts/build_cn_release_pack.py`（纯 Python 3 标准库，跨 macOS/Windows/Linux）
功能要求：
1. **严格对齐 `.yubipack` v1 格式**（见 `docs/CN_DISTRIBUTION_PLAN.md`）：
   - 使用标准 ZIP 的 **`ZIP_STORED`（不压缩存储）** 打包模型文件，让手机端解压速度最快、内存占用最低；
   - 根目录自动生成 `yubipack.json`（含 `formatVersion: 1`, `packId`, `packName`, `tier`, `minRamGb`, `recommendedRamGb`, `commercialSafe: true`, `createdAt`, `description`, `entries`, `checksums`）；
   - 所有 ZIP 路径使用 `/` 分隔，严禁出现 `..` 或绝对路径；
   - 计算并写入所有关键模型文件（`.onnx`, `.data`, `.txt`, `.bin`, `.json`, `.spm`, `.model`）的 SHA-256 到 `checksums`。
2. **预设三档国内套餐 + 单模型包**：
   - `tier-a` → `A档_轻量省电包_6G以上手机适用.yubipack`（`canary-180m` + `zipformer-stream` + `local-opus`）
   - `tier-b` → `B档_均衡主力包_8G以上手机推荐.yubipack`（`qwen3-asr` + `local-opus`）
   - `tier-c` → `C档_旗舰精听包_12G以上旗舰专享.yubipack`（`cohere-2b` + `whisper-turbo`）
   - 单模型包：`单包_Canary轻量法欧语.yubipack`、`单包_Zipformer中英流式.yubipack`、`单包_Qwen3多语热词.yubipack`、`单包_Whisper99语精修.yubipack`、`单包_Cohere2B旗舰高精.yubipack`、`单包_OPUS法中离线翻译.yubipack`
   - 若输入模型源目录（`--models-dir`）中只存在部分模型，支持跳过缺失模型并明确汇报哪些包已打、哪些包缺少什么文件（也可 `--strict` 强制报错）。
3. **商用合规硬护栏**：
   - **默认绝对拒绝打包 `local-nllb` / `nllb-600m`**（`CC BY-NC 4.0` 不可商用）——即使 `--models-dir` 里存在 `onnx/nllb-600m`，脚本也必须拦截并提示原因；只有显式传 `--allow-non-commercial-nllb`（仅供个人测试）才允许。
   - 自动在输出目录生成 `THIRD_PARTY_LICENSES.txt`，列出 sherpa-onnx (Apache-2.0)、ONNX Runtime (MIT)、Silero VAD (MIT)、NVIDIA Canary (CC BY 4.0 署名)、Helsinki-NLP OPUS-MT (CC BY 4.0 署名)、Whisper (MIT/Apache-2.0)、Qwen3-ASR (Apache-2.0)、Cohere (Apache-2.0)。
4. **整套网盘交付目录组装（`--out-dir`，默认 `dist/cn-release-v<version>/`）**：
   - 复制 APK（若提供 `--apk`）并生成 `.sha256`，自动检测 APK 签名/文件名是否为 debug（若是 debug 打印醒目警告）；
   - 复制 `docs/cn-release/install_guide_mobile.html` 为 `【先看我】手机安装与使用图文说明书.html`；
   - 输出 `2_离线模型包/` 及汇总校验清单 `SHA256SUMS.txt`；
   - 生成 `网盘目录说明.txt`（买家打开网盘就能一眼看懂每个文件干嘛的）。
5. **内建 `--demo-fixtures` 演示/联调模式**：
   - 在没有几 GB 真实权重的机器上，支持 `--demo-fixtures` 自动在临时目录生成结构完整、文件名完全对齐 `ModelSpecs.kt` 与 `OrtMt.kt` 的微型占位模型并完成全套打包，方便 CI 与 Android 端 `YubiPackTest` 联调验证！
6. **子命令或校验参数 `--verify <pack.yubipack>`**：
   - 校验 `.yubipack` 的 `yubipack.json` 结构、所有文件存在性、无 ZipSlip、且 SHA-256 全量匹配。

### 交付物 B：`scripts/test_build_cn_release_pack.py`
使用 Python 标准库 `unittest` 编写完整单测，至少覆盖：
- `--demo-fixtures` 全流程打包 + 输出目录结构校验
- `yubipack.json` 字段与 schema 完整校验（确保与 `docs/CN_DISTRIBUTION_PLAN.md` 100% 一致）
- `--verify` 对正常包通过、对篡改字节后的包检测 SHA-256 失败
- **NLLB 商用拦截测试**：放入 `onnx/nllb-600m` 假文件时，默认模式下绝不会被打进任何商用 `.yubipack`
- 缺失模型优雅跳过 vs `--strict` 失败
- `ZIP_STORED` 压缩方式验证与路径安全校验

### 交付物 C：面向国内小白用户的安装与使用说明书
1. `docs/cn-release/INSTALL_GUIDE_CN.md`（Markdown 源文件）
2. `docs/cn-release/install_guide_mobile.html`（**单文件离线 HTML，零外链 CDN/字体/图片**，手机微信/夸克/浏览器本地打开即美观清晰渲染！）
必须包含以下内容，语言通俗接地气、严禁出现“GitHub/翻墙/科学上网/Google/Gemini/VPN”等触发国内平台风控的词：
- **一、30 秒看懂怎么选包（配合 App 内「本机性能体检」）**：安装 APK → 打开即见体检结果（S/A/B/C 档）→ 回网盘只下推荐的那 1 个 `.yubipack` 包。
- **二、三步零门槛安装导入**：
  - 第 1 步：装 APK（含国产手机「允许安装未知来源应用 / 关闭纯净模式增强防护」的常见提示处理）
  - 第 2 步：从网盘下载对应 `.yubipack`（**千万不要自己手动解压！**）
  - 第 3 步：直接点开 `.yubipack` → 选择「用其他应用打开 → 语笔」（备选：打开语笔 → 点「导入离线模型包」→ 在文件管理器选包）
- **三、国内常见 App 下载文件在哪找（防迷路速查表）**：
  - 夸克网盘（`Download/QuarkDownloads`）、百度网盘（`BaiduNetdisk`）、微信（`Download/WeiXin`）、QQ（`Android/data/...` 或 `Download/QQ`）
- **四、国产手机防杀后台设置（长会议录音不断线）**：
  - 华为鸿蒙 HarmonyOS / 小米澎湃 HyperOS / OPPO ColorOS / vivo OriginOS / 荣耀 MagicOS 分品牌 3 步速查
- **五、核心功能快速上手**：麦克风录音、手机系统内录（抓网课/会议声）、导入音频文件、热词设置（Qwen3）、导出 TXT/SRT 字幕
- **六、高频问题 FAQ**：不支持 iPhone / 不支持 32 位旧机 / 8G 手机跑 C 档闪退怎么办 / 提示存储空间不足怎么办 / 为什么提示“无网络也能用”
- **七、开源与第三方许可署名声明**（完整保留 CC BY 4.0 / Apache-2.0 / MIT 署名）

### 交付物 D：`docs/cn-release/SELLER_KIT_CN.md`（卖家闲鱼/淘宝上架工具包）
- 严禁触碰淘宝/闲鱼违禁词（不提翻墙/海外接口/Google/GitHub/破解等）
- 包含：
  - 闲鱼 / 淘宝高点击率标题各 5 个
  - 三档阶梯 SKU 配置建议表（基础引流 / 省心全套 / 远程协助）
  - 详情页结构模板 + **置顶“拍前必看劝退条款”**（仅安卓 64 位、不含苹果、内存分级说明，减少差评退款）
  - 自动发货模板文案 + 8 个最高频买家售后/咨询标准话术回复

### 交付物 E：`dsh-workspace/tasks/2026-12-12_cn-pack-builder-and-guide/delivery-report.md`
列出所有新建文件、执行的测试命令与真实输出、`--demo-fixtures` 实测摘要、以及发现的任何可优化建议。

---

## 5. 验收检查
完成后请你自己运行：
```bash
python3 -m unittest discover -s scripts -p "test_build_cn_release_pack.py" -v
python3 scripts/build_cn_release_pack.py --demo-fixtures --out-dir /tmp/yubi-cn-demo-test
```
确保测试 100% 通过且无遗留垃圾文件到项目目录中，然后汇报结果。
