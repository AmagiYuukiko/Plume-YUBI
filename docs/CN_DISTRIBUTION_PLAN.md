# Plume-语笔 国内发行方案（安装包 + 离线模型直导 + 手机性能体检）

> 编制日期：2026-12-12  
> 主控：Antigravity ｜ 协作：DSH (DeepSeek Harness)

## 1. 核心目标

针对国内淘宝 / 闲鱼普通安卓用户（不懂 GitHub、不懂 ADB、不擅长折腾复杂路径）的三大痛点，一次性打通从「下载网盘」到「出字可用」的零门槛闭环：

1. **不知选哪个包** → App 启动即自动做**本机性能体检**（真实物理 RAM、可用存储、arm64 架构、CPU 核心/主频/SoC），直接给出设备档位（S 旗舰 / A 主力 / B 轻量 / C 极简）、逐模型适配标签与推荐下载的网盘包名称。
2. **离线模型包不会导入** → 定义 **`.yubipack`** 标准离线模型包格式（ZIP 存储模式，解压比 `.tar.bz2` 快 5–10 倍、支持多模型套餐与 SHA-256 校验，同时向下兼容原版 `.tar.bz2` / `.zip`），支持：
   - **点开直达导入**：在夸克网盘 / 百度网盘 / 微信 / QQ / 文件管理点击模型包 → 选择「用语笔打开」或「分享给语笔」，直接弹出预检确认框一键导入；
   - **App 内一键多选导入**：首启引导与模型管理页内置 SAF 文件选择器入口（免敏感全盘权限，不触发安全管家报毒），附带国内网盘目录找文件指引。
3. **国内网络下载慢 / 合规踩坑** →
   - 内置在线下载源切换为**国内环境优先 ModelScope 魔搭社区**，避免每次干等 GitHub 超时；
   - 商用发行包**严格剔除 `NLLB-200`（CC BY-NC 4.0 非商用）**，仅打包合规模型并保留 CC BY 4.0 / Apache-2.0 署名。

---

## 2. `.yubipack` 离线模型包规范（v1）

`.yubipack` 本质为标准 ZIP 归档（推荐 `ZIP_STORED` 无压缩存储模式，因为 INT8 ONNX 模型已是高熵二进制，存储模式可使手机端解压速度提升 5–10 倍且内存占用极低）。

### 2.1 包内目录约定

```text
B档_均衡主力包_8G手机推荐.yubipack
├── yubipack.json                                    # 必填清单（UTF-8 JSON）
├── sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25/      # ASR 模型目录（直接释放到 models/ 下）
│   ├── conv_frontend.onnx
│   ├── encoder.int8.onnx
│   ├── decoder.int8.onnx
│   └── tokenizer/...
└── onnx/                                            # 离线翻译模型目录（直接释放到 models/onnx/ 下）
    ├── opus-fr-en/...
    └── opus-en-zh/...
```

### 2.2 `yubipack.json` Schema（v1）

```json
{
  "formatVersion": 1,
  "packId": "cn-tier-b-balanced",
  "packName": "B档·均衡主力包（8G以上手机推荐）",
  "tier": "A",
  "minRamGb": 8,
  "recommendedRamGb": 8,
  "commercialSafe": true,
  "createdAt": "2026-12-12",
  "description": "含 Qwen3-ASR 多语热词转写 + OPUS-MT 法中离线翻译",
  "entries": [
    {
      "kind": "asr",
      "id": "qwen3-asr",
      "label": "Qwen3-ASR 0.6B INT8",
      "rootDir": "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25",
      "unpackedMb": 900,
      "ramMb": 1700,
      "license": "Apache-2.0",
      "fileCount": 5
    },
    {
      "kind": "mt",
      "id": "local-opus",
      "label": "OPUS-MT 法→中离线翻译",
      "rootDir": "onnx",
      "unpackedMb": 282,
      "ramMb": 600,
      "license": "CC BY 4.0 (Helsinki-NLP)",
      "fileCount": 10
    }
  ],
  "checksums": {
    "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25/encoder.int8.onnx": "<64位小写sha256>"
  }
}
```

### 2.3 国内网盘三档推荐套餐（全合规商用）

| 套餐档位 | 文件名建议 | 适用手机 | 包含模型 | 许可状态 |
|---|---|---|---|---|
| **A 档·轻量省电包** | `A档_轻量省电包_6G以上手机适用.yubipack` | 6GB 内存 / 中低端机型 | Canary-180M（法/英/西/德）+ Zipformer 中英流式 + OPUS 法中翻译 | ✅ 全可商用（含署名） |
| **B 档·均衡主力包** | `B档_均衡主力包_8G以上手机推荐.yubipack` | 8GB 内存 / 主流安卓机 | Qwen3-ASR（多语+热词）+ OPUS 法中翻译 | ✅ 全可商用（含署名） |
| **C 档·旗舰精听包** | `C档_旗舰精听包_12G以上旗舰专享.yubipack` | 12GB+ 旗舰机 | Cohere-2B（法语/14语最高精）+ Whisper-Turbo（99语） | ✅ 全可商用（含声明） |
| **单模型补充包** | `单包_<模型名>.yubipack` | 按需增补 | 单独的 Canary / Zipformer / Qwen / Whisper / Cohere / OPUS | ✅ 严格禁止打包 NLLB |

---

## 3. 手机性能识别与推荐算法（`DeviceProfiler`）

1. **物理 RAM 归一**：Android 上报物理内存通常低于标称值（如 12GB 实报 ~11.2GB），按阈值归档：
   - `>= 10.5 GB` → 标称 12GB+
   - `>= 6.8 GB` → 标称 8GB
   - `>= 4.8 GB` → 标称 6GB
   - `< 4.8 GB` → ≤4GB
2. **存储预留检查**：按「导入包体积 × 1.3 + 解压占用」判断剩余存储是否充足，空间不足直接预警。
3. **芯片与核心数辅助评分**：结合 `Build.SOC_MODEL` / `Build.HARDWARE` / 核心数 / CPU 最高主频识别旗舰/中端/入门芯片，综合 RAM + 存储 + SoC 给出 **S / A / B / C 四档设备评级**与**推荐推理线程数**。
4. **逐模型适配评级**：
   - `RECOMMENDED`（推荐）
   - `COMPATIBLE`（流畅可用）
   - `TIGHT`（内存/性能偏紧，慎用）
   - `NOT_RECOMMENDED`（不建议 / 易闪退或空间不足）

---

## 4. Antigravity × DSH 分工清单

| 负责方 | 模块 | 产物范围 |
|---|---|---|
| **Antigravity（主控）** | Android 端核心引擎与 UI 集成 | `DeviceProfiler.kt`、`DeviceProbe.kt`、`YubiPack.kt`、`ModelImporter.kt`、`ModelDownloadSource.kt`、`AndroidManifest.xml`、`MainActivity.kt`、`OnboardingDialogController.kt`、`InlineModelListController.kt`、`ModelDialogView.kt` 及对应 Kotlin 单元测试 |
| **DSH（协作）** | 国内发行打包脚本、自动化测试、小白图文教程与上架工具包 | `scripts/build_cn_release_pack.py`、`scripts/test_build_cn_release_pack.py`、`docs/cn-release/INSTALL_GUIDE_CN.md`、`docs/cn-release/install_guide_mobile.html`、`docs/cn-release/SELLER_KIT_CN.md`、`dsh-workspace/tasks/2026-12-12_cn-pack-builder-and-guide/delivery-report.md` |
