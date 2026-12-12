# 交付报告：国内离线发行打包脚本 / 安装说明书 / 上架工具包

- **任务编号**：`2026-12-12_cn-pack-builder-and-guide`
- **执行方**：DSH（DeepSeek Harness）
- **报告日期**：2026-12-12
- **结论**：白名单内 6 个文件全部交付，`unittest` 24/24 全绿，`--demo-fixtures` 全链路打包 + 自校验通过。

---

## 1. 交付文件清单

| # | 文件 | 字节 | 状态 |
|---|---|---|---|
| 1 | `scripts/build_cn_release_pack.py` | 57,371 | 已完成（验收期间并发加固） |
| 2 | `scripts/test_build_cn_release_pack.py` | 26,821 | 已完成（验收期间并发加固） |
| 3 | `docs/cn-release/INSTALL_GUIDE_CN.md` | 15,492 | 已完成（本轮校对修正） |
| 4 | `docs/cn-release/install_guide_mobile.html` | 28,602 | 已完成（本轮修正渲染缺陷） |
| 5 | `docs/cn-release/SELLER_KIT_CN.md` | 14,877 | 已完成（本轮收紧敏感词 + 补 4GB 档） |
| 6 | `dsh-workspace/tasks/2026-12-12_cn-pack-builder-and-guide/delivery-report.md` | 本文件 | 本轮产出 |

> 说明：打包脚本与用例在本次验收窗口内被并发更新（新增 `demo_fixtures` 覆盖保护：目标目录缺少演示标记时抛 `ValueError`，拒绝覆盖真实权重，并配套 `test_demo_fixtures_refuses_to_overwrite_real_models`）。本报告所有测试与打包结果均基于**这一最终状态**重新跑通，非历史结果。

未改动 `android-app/` 任何文件；`git status` 中 `android-app/**` 下的 DeviceProfiler 相关文件为主控（Antigravity）新增，非本次改动。

---

## 2. 本轮实际修复（不是"重新生成"，是逐项验收后修缺陷）

### 2.1 HTML 横向溢出（真 bug）

在 390px（iPhone/主流安卓视口）实测：`document.scrollWidth = 406 > 390`，页面可左右晃动，右侧内容被切。

- 根因：`nav.quick` 是 `<body>` 直接子元素，却沿用了 `.wrap` 内才成立的 `margin:0 -16px 22px` 负边距，左右各溢出 16px。
- 修复：改为 `margin:0 0 22px`（导航本身已是通栏，无需负边距抵消）。
- 复验：`VF=390 SCROLL=390`，横向溢出归零。

### 2.2 表格横向滚动无提示

说明书 4 张表在手机上宽度 560px，需横滑才能看全，但没有任何提示。

- 修复：新增仅 `max-width:600px` 生效的 CSS 伪元素提示「← 左右滑动表格可看完整内容 →」（`position:sticky; left:0`，随表横滑常驻），并微调表内字号至 13.5px。零 JS、零外链。

### 2.3 选包档位表与 App 真实逻辑不一致（事实性错误）

对照 `android-app/.../core/DeviceProfiler.kt` 的 `recommendedPack` 实现：

| 体检档 | App 实际推荐 | 修正前文档 | 修正后 |
|---|---|---|---|
| S 旗舰档 | C 档·旗舰精听包 | C 档 ✅ | C 档 |
| A 主力档 | B 档·均衡主力包 | B 档 ✅ | B 档 |
| B 轻量档 | A 档·轻量省电包 | **B 档**（错） | A 档 |
| C 极简档 | 单包·Canary 轻量法欧语 | **A 档**（错） | 单包 Canary（中英流式选 Zipformer） |

修正前，App 首屏告诉 6～8GB 用户"装 A 档"，说明书表格却让他们装 B 档，必然产生"按教程装完很卡"的售后。已在 Markdown 与 HTML 两处同步改正，并与 `SELLER_KIT_CN.md`「6GB 选 A / 8GB 选 B / 12GB 以上选 C」口径对齐。

### 2.4 上架话术自带风控词

`SELLER_KIT_CN.md` 的「拍前必看」第 6 条原本是"不提供任何网络工具、账号共享、境外服务或非授权内容"——语义是否定，但**词面本身**含敏感名词，直接粘贴到闲鱼/淘宝详情页仍可能触发关键词审核。

- 改为："本商品只包含转写软件、离线模型包和使用教程，不含其他任何服务；与商品无关的需求请勿下单。"
- 条款仍为 8 条，边界表意不变，敏感名词清零。

### 2.5 `packId` 与 Android 推荐常量不一致（本轮补修）

对照 `DeviceProfiler.kt` 实际常量，发现脚本内两个 `packId` 与 App 推荐结果对不上：

| 包 | `DeviceProfiler.kt` | 修正前脚本 | 修正后 |
|---|---|---|---|
| A 档 | `cn-tier-a-light` | `cn-tier-a-lite` | `cn-tier-a-light` |
| 单包 Canary | `cn-single-canary` | `cn-single-canary-180m` | `cn-single-canary` |
| B 档 | `cn-tier-b-balanced` | 一致 | `cn-tier-b-balanced` |
| C 档 | `cn-tier-c-flagship` | 一致 | `cn-tier-c-flagship` |

同时把其余单包统一为 `cn-single-zipformer / qwen3 / whisper / cohere / opus / nllb`，并新增契约测试
`test_pack_ids_and_filenames_match_device_profiler`：直接读取 `DeviceProfiler.kt` 的 `packId` 与
`PACK_TIER_* / PACK_SINGLE_*` 常量，断言脚本产物的 `packId`、文件名与 App 推荐完全一致。App 以后改常量，
这条测试会先红，避免「App 推荐 A 包、网盘里却是另一个 ID」的静默错配。

### 2.6 轻量单包内存门槛与 C 极简档对齐

`DeviceProfiler` 对 C 极简档（4GB / 存储极紧）直接推荐 `单包_Canary轻量法欧语`。脚本原先给该单包写
`minRamGb=6`，会导致 4GB 用户导入「官方推荐包」时反而收到「建议 6GB 以上」的警告。

- Canary、Zipformer 两个轻量单包改为 `minRamGb=4`、`recommendedRamGb=4`（模型常驻仅 480MB / 350MB）。
- 单测新增断言：Canary 单包 manifest 的 `minRamGb` 必须为 4，防止以后被随手改回 6。
- A/B/C 三档维持 6 / 8 / 12GB 门槛不变。

### 2.7 与 Android `YubiPack.kt` 解析器逐字段对照

读完主控新增的 `core/YubiPack.kt` 后确认：

| 解析器读取 | 脚本生成 | 结论 |
|---|---|---|
| `formatVersion` 必须为 1 | 固定 1 | ✅ |
| `packId / packName / tier / createdAt / description` | 均生成非空字符串 | ✅ |
| `minRamGb / recommendedRamGb` | 正整数 | ✅ |
| `commercialSafe` | 布尔 | ✅ |
| `entries[].kind/id/label/rootDir/unpackedMb/ramMb/license/fileCount` | 8 个字段全生成 | ✅ |
| `checksums` 64 位小写十六进制、相对路径 | 全量生成 | ✅ |
| `rootDir` 安全校验（拒绝 `..`、绝对路径、盘符） | 生成时先做 `safe_arcname` | ✅ |
| `inspect` 按 ZIP entry `size` 汇总解压空间 | `unpackedMb` 为 `ModelSpecs` 声明值，实际条目 size 可兜底 | ✅ |

`YubiPackTest.kt` 的示例 manifest 也使用 `packId="cn-tier-a-light"`，与 2.5 的修正互相印证。
解析器不依赖 schema 之外的字段，本脚本也没有额外塞字段。

---

## 3. 验收命令与真实输出

### 3.1 单元测试

```console
$ python3 -m unittest discover -s scripts -p "test_build_cn_release_pack.py" -v
test_docs_exist (test_build_cn_release_pack.DocsComplianceTests) ... ok
test_install_guide_covers_required_sections (test_build_cn_release_pack.DocsComplianceTests) ... ok
test_no_risky_words (test_build_cn_release_pack.DocsComplianceTests) ... ok
test_seller_kit_covers_required_sections (test_build_cn_release_pack.DocsComplianceTests) ... ok
test_apk_copy_sha256_and_debug_warning (test_build_cn_release_pack.FullBuildTests) ... ok
test_demo_fixtures_full_flow_and_layout (test_build_cn_release_pack.FullBuildTests) ... ok
test_output_readme_and_licenses_no_risky_words (test_build_cn_release_pack.FullBuildTests) ... ok
test_single_packs_match_required_filenames (test_build_cn_release_pack.FullBuildTests) ... ok
test_partial_file_is_reported (test_build_cn_release_pack.MissingModelTests) ... ok
test_skip_missing_model_gracefully (test_build_cn_release_pack.MissingModelTests) ... ok
test_strict_fails_and_writes_nothing (test_build_cn_release_pack.MissingModelTests) ... ok
test_nllb_never_in_default_commercial_packs (test_build_cn_release_pack.NllbGuardTests) ... ok
test_nllb_only_in_explicit_personal_pack (test_build_cn_release_pack.NllbGuardTests) ... ok
test_checksums_cover_critical_model_files (test_build_cn_release_pack.SchemaTests) ... ok
test_demo_fixtures_refuses_to_overwrite_real_models (test_build_cn_release_pack.SchemaTests) ... ok
test_manifest_schema_matches_distribution_plan (test_build_cn_release_pack.SchemaTests) ... ok
test_pack_ids_and_filenames_match_device_profiler (test_build_cn_release_pack.SchemaTests) ... ok
test_validate_manifest_rejects_broken_payloads (test_build_cn_release_pack.SchemaTests) ... ok
test_zip_stored_and_path_safety (test_build_cn_release_pack.SchemaTests) ... ok
test_verify_detects_corrupt_zip (test_build_cn_release_pack.VerifyTests) ... ok
test_verify_detects_tampered_bytes (test_build_cn_release_pack.VerifyTests) ... ok
test_verify_missing_file (test_build_cn_release_pack.VerifyTests) ... ok
test_verify_passes_on_good_pack (test_build_cn_release_pack.VerifyTests) ... ok
test_verify_rejects_zip_slip (test_build_cn_release_pack.VerifyTests) ... ok

----------------------------------------------------------------------
Ran 24 tests in 2.303s

OK
```

覆盖：schema 与 `CN_DISTRIBUTION_PLAN.md` 对齐、`ZIP_STORED`、路径穿越（ZipSlip）、SHA-256 篡改检测、NLLB 商用拦截、缺失模型优雅跳过 vs `--strict`、文档合规与章节完备性。

### 3.2 演示打包

```console
$ python3 scripts/build_cn_release_pack.py --demo-fixtures --out-dir /tmp/yubi-cn-demo-test
[演示] 已在临时目录生成占位模型：.../yubi-demo-models-34vyp3vg/models
[输出] /private/tmp/yubi-cn-demo-test
[版本] v1.6.1 ｜ 构建日期 2026-12-12

  → 已生成 A档_轻量省电包_6G以上手机适用.yubipack（16.4 KB，19 个文件）
  → 已生成 B档_均衡主力包_8G以上手机推荐.yubipack（13.3 KB，16 个文件）
  → 已生成 C档_旗舰精听包_12G以上旗舰专享.yubipack（7.1 KB，8 个文件）
  → 已生成 单包_Canary轻量法欧语.yubipack（3.3 KB，3 个文件）
  → 已生成 单包_Zipformer中英流式.yubipack（4.4 KB，4 个文件）
  → 已生成 单包_Qwen3多语热词.yubipack（4.0 KB，4 个文件）
  → 已生成 单包_Whisper99语精修.yubipack（3.4 KB，4 个文件）
  → 已生成 单包_Cohere2B旗舰高精.yubipack（4.2 KB，4 个文件）
  → 已生成 单包_OPUS法中离线翻译.yubipack（9.7 KB，12 个文件）

  （未提供 --apk，1_安装包 目录留空；发布前请放入正式签名的 APK）
  → 说明书已复制：【先看我】手机安装与使用图文说明书.html
  → 已生成 THIRD_PARTY_LICENSES.txt / 网盘目录说明.txt / SHA256SUMS.txt

自检（--verify 逻辑）：
  ✅ A档_轻量省电包_6G以上手机适用.yubipack  SHA-256 19/19 全部匹配
  ✅ B档_均衡主力包_8G以上手机推荐.yubipack  SHA-256 16/16 全部匹配
  ✅ C档_旗舰精听包_12G以上旗舰专享.yubipack  SHA-256 8/8 全部匹配
  ✅ 单包_Canary轻量法欧语.yubipack  SHA-256 3/3 全部匹配
  ✅ 单包_Zipformer中英流式.yubipack  SHA-256 4/4 全部匹配
  ✅ 单包_Qwen3多语热词.yubipack  SHA-256 4/4 全部匹配
  ✅ 单包_Whisper99语精修.yubipack  SHA-256 4/4 全部匹配
  ✅ 单包_Cohere2B旗舰高精.yubipack  SHA-256 4/4 全部匹配
  ✅ 单包_OPUS法中离线翻译.yubipack  SHA-256 12/12 全部匹配

完成。整套网盘交付目录已就绪：/private/tmp/yubi-cn-demo-test
```

产出目录结构：

```text
/tmp/yubi-cn-demo-test/
├── 1_安装包/                                  （未传 --apk，留空占位）
├── 2_离线模型包/
│   ├── A档_轻量省电包_6G以上手机适用.yubipack
│   ├── B档_均衡主力包_8G以上手机推荐.yubipack
│   ├── C档_旗舰精听包_12G以上旗舰专享.yubipack
│   ├── 单包_Canary轻量法欧语.yubipack
│   ├── 单包_Zipformer中英流式.yubipack
│   ├── 单包_Qwen3多语热词.yubipack
│   ├── 单包_Whisper99语精修.yubipack
│   ├── 单包_Cohere2B旗舰高精.yubipack
│   └── 单包_OPUS法中离线翻译.yubipack
├── 【先看我】手机安装与使用图文说明书.html     （与源文件字节一致，cmp 已验）
├── SHA256SUMS.txt
├── THIRD_PARTY_LICENSES.txt
└── 网盘目录说明.txt
```

实测摘要（占位权重只有 512 B，包体大小不代表真实权重）：

| 包 | ZIP 文件数（含 manifest） | 模型数 | 声明峰值内存 | 实测包体 |
|---|---|---|---|---|
| A 档 | 20 | 3 | ≈1.4 GB | 16.4 KB |
| B 档 | 17 | 2 | ≈2.3 GB | 13.3 KB |
| C 档 | 9 | 2 | ≈5.2 GB | 7.1 KB |
| Canary 单包 | 4 | 1 | ≈0.5 GB | 3.3 KB |
| Zipformer 单包 | 5 | 1 | ≈0.3 GB | 4.4 KB |
| Qwen3 单包 | 5 | 1 | ≈1.7 GB | 4.0 KB |
| Whisper 单包 | 5 | 1 | ≈1.7 GB | 3.4 KB |
| Cohere 单包 | 5 | 1 | ≈3.5 GB | 4.2 KB |
| OPUS 单包 | 13 | 1 | ≈0.6 GB | 9.7 KB |

真实权重下预计 A≈0.7 GB、B≈1.2 GB、C≈3.6 GB（按 `ModelSpecs` 压缩体积估算）。

### 3.3 单包校验

```console
$ python3 scripts/build_cn_release_pack.py --verify "/tmp/yubi-cn-demo-test/2_离线模型包/A档_轻量省电包_6G以上手机适用.yubipack"
校验：/private/tmp/yubi-cn-demo-test/2_离线模型包/A档_轻量省电包_6G以上手机适用.yubipack
  包名：A档·轻量省电包（6G以上手机适用）
  packId：cn-tier-a-light ｜ tier：A
  商用安全：是
  文件：20 个 ｜ 模型条目：3 个
  SHA-256：19/19 匹配
✅ 通过：结构、路径、文件与 SHA-256 全部正常。
```

### 3.4 真实 APK 组装实测

用仓库现有 `dist/Yubi-arm64-v1.6.1.apk`（70.7 MB）验证 APK 复制、`.sha256` 生成、交付目录组装：

```console
$ python3 scripts/build_cn_release_pack.py \
    --demo-fixtures --packs single-canary \
    --apk dist/Yubi-arm64-v1.6.1.apk \
    --out-dir /tmp/yubi-apk-test
  → 已生成 单包_Canary轻量法欧语.yubipack（3.3 KB，3 个文件）
  → APK 已复制：1_安装包/Yubi-arm64-v1.6.1.apk（70.7 MB）
     SHA-256 b4f03d35fc62e8485000f849ac809aa4c926b6393ac48fb904b50308869faf5c
  → 说明书已复制：【先看我】手机安装与使用图文说明书.html
  → 已生成 THIRD_PARTY_LICENSES.txt / 网盘目录说明.txt / SHA256SUMS.txt
  ✅ 单包_Canary轻量法欧语.yubipack  SHA-256 3/3 全部匹配
```

`1_安装包/<apk>.sha256` 与 `SHA256SUMS.txt` 均与真实 APK 哈希一致；`shasum -a 256 -c SHA256SUMS.txt` 全部 OK。
该 APK 文件名与签名均未命中 debug 标记，所以没有触发告警；单测里另用带 `CN=Android Debug` 的假 APK 验证了告警路径。

---

## 4. 合规与视觉验收

| 检查项 | 方法 | 结果 |
|---|---|---|
| 平台敏感词 | 对 3 份文档正则扫描 `github\|翻墙\|科学上网\|google\|gemini\|vpn\|破解\|huggingface\|机场\|加速器\|play商店` | 0 命中 |
| 扩展风控词 | 追加 `境外\|网络工具\|telegram\|chatgpt\|openai` 等 | 仅许可附录保留 Whisper 的 `版权 OpenAI` 署名（MIT 归属必需，且不进入上架文案） |
| 单文件离线 | 扫描 `http(s)://`、`url(`、`@import`、`<img>`、`<link>`、`@font-face`、`<script src>` | 全部为 0，纯内联 CSS，字体走系统 CJK 栈 |
| 手机视口 | Chromium 390×2600 实测 `scrollWidth` | 390 = 390，无横向溢出 |
| 真机尺寸渲染 | 390px 视口逐屏截图（首屏 / 表格 / 第 3–7 章 / 页脚） | 版式、卡片、折叠 FAQ、许可表、返回顶部均正常 |

HTML 结构：7 个 `<section>`（select / install / where / keepalive / usage / faq / license）与 Markdown 七章一一对应；含鸿蒙、HyperOS、ColorOS、OriginOS、MagicOS 分品牌三步设置，及 NLLB-200 非商用特别说明与免责声明。

---

## 5. 遗留风险与建议

1. **正式 APK 仍需发布侧提供**：本轮已用 `dist/Yubi-arm64-v1.6.1.apk` 实测复制、`.sha256` 与目录组装；但自动化的 `--demo-fixtures` 默认不传 APK，正式发版仍须显式 `--apk` 指向签名后的 release 包。
2. **档位口径已加契约测试**：文档已对齐 `DeviceProfiler.kt`，并新增 `test_pack_ids_and_filenames_match_device_profiler` 直接读取 Kotlin 常量做断言；`packId` 与文件名任一改动都会在 Python 单测先红。仍建议脚本未来从常量生成文档表格，进一步消除人工同步。
3. **C 极简档文案**：App 对 C 档推荐单包 Canary，但 C 档同时涵盖「非 64 位」设备（`!isArm64`）。说明书已避免向 32 位用户承诺可安装，建议 App 侧对 32 位单独给出"不支持"硬拦截，而非落到 C 档推荐。
4. **占位包不可识别**：demo 包内是几百字节占位权重，仅用于导入链路联调，`--demo-fixtures` 已在输出中明确提示，勿误发给买家。
5. **测试与产物隔离**：全部用例在 `tempfile` 临时目录内构建，项目目录无残留（`git status` 已确认）。
6. **方案文档的 tier 示例有笔误**：`docs/CN_DISTRIBUTION_PLAN.md` §2.2 的 B 档示例把 `tier` 写成 `"A"`。脚本按语义输出 `tier="B"`，建议主控修正文档示例，避免 Android 端解析歧义。
7. **NLLB 证据链**：默认模式单测逐条断言 A/B/C 与六个单包的 ZIP 条目、manifest `entries`、`checksums` 均无 `nllb`；`--allow-non-commercial-nllb` 只在单独的 `commercialSafe=false` 个人测试包中出现。建议发版 CI 再加一次对全部产物的 `grep -i nllb` 兜底（许可说明文本除外）。
