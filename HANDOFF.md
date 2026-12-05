# HANDOFF — 给接手的人 / agent

这个仓库里有两样东西：

| | 是什么 | 入口 |
|---|---|---|
| **Android App（主交付）** | `语笔`，纯端侧法语转写 + 可选翻译，APK 在 `dist/` | **`android-app/AGENTS.md`** ← 从这里开始 |
| 桌面工作台（实验场） | 同一套模型的 FastAPI + Web 界面，负责模型下载、ONNX 导出、分词器导出、对照跑分 | `README.md`、`app/main.py`、`scripts/` |

## 只想改 App？三步

1. 读 `android-app/AGENTS.md`（一页，讲清硬规则与"改什么动哪里"）。
2. 读 `android-app/docs/PITFALLS.md`（18 条真实踩坑，能省几小时）。
3. 按 `android-app/docs/COOKBOOK.md` 里的配方改，改完照 `android-app/docs/TESTING.md` 验。

## 文档地图（`android-app/docs/`）

| 文件 | 内容 |
|---|---|
| `ARCHITECTURE.md` | 三层数据流、线程表、状态归属、切模型/切语言时序、端侧翻译与下载流程 |
| `FILE_MAP.md` | 逐文件行数与职责，标明改动风险 |
| `COOKBOOK.md` | 加 ASR 模型 / 加翻译引擎 / 加页面 / 改卡片 / 改 VAD 参数 / 换主题 / 加单测 / 换下载源 |
| `PITFALLS.md` | 症状 → 根因 → 修法 |
| `TESTING.md` | 测试矩阵、fixture 重生成、真机冒烟、autotest 无人值守跑分、基准数字 |
| `DATA_LAYOUT.md` | 手机目录结构、每个模型目录的必需文件、ONNX 翻译文件、SharedPreferences schema |
| `AGENT_STATE.json` | 机器可读快照（版本、模型 id、语言模式、命令、关键路径、不变量） |

## 现在这个版本（1.6.1）值得知道的几件事

- 四个模型：`cohere-2b`（最准，3.5 GB）、`canary-180m`（最省，480 MB，只 fr/en/es/de）、`whisper-turbo`（最稳，约 1× 实时）、`qwen3-asr`（唯一支持术语热词）。
- 语言锁的行为按模型不同：Cohere/Whisper 走 per-stream 瞬时生效，**Canary 必须重建**，Qwen 不支持。
- 端侧翻译两套：OPUS 两段级联（282 MB，快但专名易崩）、NLLB 单跳（1.1 GB，术语更稳）。两者都必须按逗号分句解码。
- 界面是单 Activity + 四页（转写 / 模型与输入 / 翻译 / 切句与参数），没有 Fragment。

## 不会自动有的东西

- 没有 release keystore（现在是 debug 签名），没有 CI，没有 Play 商店配置。
- 模型不进 APK：装机后要在 App 内下载，或用 `scripts/push_models_to_phone.ps1` 从电脑推。
- 用的是 debug 签名，覆盖安装不会清数据，但换签名必须卸载重装。
