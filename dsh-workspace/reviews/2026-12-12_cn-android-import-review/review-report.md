# 评审报告：`.yubipack` 直开导入 / 设备体检 / 国内发行链路

- **任务**：`2026-12-12_cn-android-import-review`（只读评审，未修改任何源码）
- **评审对象**：`DeviceProfiler.kt`(332L)、`YubiPack.kt`(722L)、`ModelImporter.kt`(206L)、`ModelDownloadSource.kt`(148L)、`ModelImportController.kt`(365L)、`AndroidManifest.xml`(90L)
- **对齐基准**：`scripts/build_cn_release_pack.py`(1479L，`formatVersion=1`，ZIP_STORED，`yubipack.json` 根节点)
- **结论**：协议**主干互通**（字段名、`checksums` 路径、`PK`/`BZh` 魔数、`tier` 三档包名全部一致），但有 **3 个 P0** 会在真实国内场景（大包、改名包、坏包重装）直接毁掉体验或数据。

| 维度 | 结论 |
|---|---|
| `.yubipack` v1 字段/路径对齐 | 通过（`entries[].rootDir` 客户端未采信，见 P0-2） |
| ZipSlip 防护 | 通过（双保险：字符串归一化 + `canonicalPath` 前缀校验） |
| 空间检查 / 防爆盘 | **不通过**（P0-1：峰值需求被低估约 2 倍） |
| 坏包回滚 | **有缺口**（P0-3：跨条目无回滚 + 先删后拷分支） |
| 微信重命名 `.yubipack.1` | 通过（魔数探测，不依赖扩展名） |
| 国产 ROM 打开/分享 | 基本通过（VIEW 过滤器偏宽，P1-6） |
| `AGENTS.md` 硬规则 | UI 全走 token、无 NLLB 打包，合规 |

---

## P0（必须修，真机必现或造成数据丢失）

### P0-1 空间预算按「一份包」算，实际峰值是 2–3 份 → 解压中途 ENOSPC
- **证据**：`ModelImporter.kt:23` 把 `import_cache` 放在 `getExternalFilesDir(null)` 下，与 `modelsRoot`（`.../models`）**同一卷**；`prepareFromUri` 先把整包复制进 cache（`:110`），`YubiPack.extract` 再解到 `.yubipack_staging_*`（`YubiPack.kt:394`），最后才 commit。
- **预算**：`ModelImporter.kt:100` 只查 `knownSize + 200MB`；`DeviceProfiler.kt:95` 只查 `requiredStorageMb * 1.25 + 300MB`。C 档 ~1.6 GB 包的真实峰值 ≈ 1.6（副本）+ 1.6（staging）+ 已存在模型 ≈ **3.5–5 GB**，而预检只要求 ~2.3 GB。
- **后果**：预检显示「本机适配良好 / 仅提醒」，解压到 60% 抛 `No space left on device` → 返回「导入未完成」，`finally` 已删 staging 与副本，用户必须重下 1.6 GB（微信/百度网盘限速下是几十分钟）。
- **建议**：`need = knownSize + requiredStorageMb*1.25 + 300`；probe 在复制**之后**再读一次 `freeStorageMb` 做二次闸门（复制完剩余空间才是真实可用）；解压前用 `StatFs` 复检一次，不足时直接 BLOCK 而不是让 OS 抛错。

### P0-2 `yubipack.json` 的 `entries[]` 在客户端几乎不被采信，协议是单向的
- **证据**：`YubiPack.kt:625-657` `commitStaging` 完全不读 `manifest.entries` 的 `id` / `rootDir` / `fileCount` / `kind`，而是遍历 `ModelSpecs.all`，用**硬编码** `dirNames` 去 `spec.resolve()`（`ModelSpecs.kt:51`）；`rootDir` 只在弹窗里当文案用。
- **风险点**：打包端 `_entry_root_dir()` 是唯一权威。一旦两侧目录名漂移（Qwen 已有 `1.7B` / `0.6B-2026-03-25` 两个 `dirNames`，脚本按实际权重择一），用户会看到「包含模型（共 2 项）」→ 花 1.6 GB 解压 → 得到「解压完成，但未发现完整的受支持模型文件」（`:430`）。`fileCount` 声明值从未对账，缺 `tokens.txt` 之类只靠 `isValidMtStageDir` 猜 4 个文件名，漏检后会一直到运行时才在 sherpa 侧崩（AGENTS.md 硬规则 1 的现场）。
- **建议**：以 `entries` 为准——先按 `entry.rootDir` 找目录，找不到再回退 `ModelSpecs.byIdOrNull(entry.id).dirNames`；commit 后校验 `fileCount` 与实际文件数（允许 -5% 容差，兼容 `.part`/junk 过滤差异），不一致则视为坏包并走回滚。

### P0-3 坏包回滚只做到「单个目录」，且存在先删后拷的数据丢失分支
- **证据 a**：`YubiPack.kt:421` commit 是**逐条目**进行，无事务。tier-b 包（qwen + opus）若 qwen 已替换成功、`replaceDirectory(frEn, …)` 抛错，则 qwen 已是新版、opus 半装，`extract` 只回 `ImportResult(false)`，**不会**把 qwen 退回旧版——「坏包绝不破坏已有模型」（`:19` 注释）名不副实。
- **证据 b**：`YubiPack.kt:698-702`，当 `dst.renameTo(backup)` 失败时直接 `dst.deleteRecursively()` 再 `src.renameTo/copyRecursively`；此时若复制抛错（ENOSPC、emulated storage 上 rename 跨目录失败很常见），**旧模型已被删除且无备份**，用户从「有模型但导入失败」变成「模型全没了」。
- **证据 c**：取消在 commit 阶段完全无效（`:421-433` 无 `isCancelled()` 检查），用户点「取消」只见按钮无反应，随后得到部分替换。
- **建议**：commit 前先把所有待替换目录 `renameTo(*.bak_ts)` 列成清单，全部替换成功后再统一删 bak；任一失败按清单**逆序**整批还原。去掉「先删后拷」分支，改为「拷到 `dst.new` → 校验 → rename 覆盖」，并在每个条目边界插 `isCancelled()`。

---

## P1（应修，安全或高概率兼容问题）

1. **下载链路零完整性校验**（`ModelDownloadSource.kt:43` `EXPECTED_SHA256 = emptyMap()`）。`verifySha256` 在 `expectedHex` 为空时直接 `return true to ""`（`:120`），而候选源默认前两位是 ModelScope 与 `gh-proxy.com` 第三方代理（`:75-76`）。1.6 GB 模型经第三方代理落盘后无任何哈希约束，镜像投毒/中间人无法发现。建议至少对官方 `.tar.bz2` 登记哈希，或下载完成后交给 `YubiPack` 的 `checksums` 二次把关。
2. **自定义镜像的 http 明文被系统默认阻断**：`candidatesFor` 接受任意 base（含 `http://192.168.x.x:8000/`，这是国内用户自建 NAS/路由镜像的典型形态），但 `targetSdk 35` 下 cleartext 默认禁止，且 Manifest 无 `networkSecurityConfig`。表现是所有镜像「都连不上」，用户只会看到「全部下载源不可用」。建议加 `network_security_config.xml` 放行私有网段，或在设置页明确标注「仅支持 https」。
3. **解压无总量上限 / 无压缩比检查**（`YubiPack.kt:519-536`）：`RAW_ZIP` 分支接受任意用户文件，`declared size` 可伪造，未设 `maxTotalBytes` 与「单条目解压比 > 200 判炸弹」的护栏，一个 10 MB 的 zip 炸弹可写爆 `/data`。
4. **同一个「空间不足」判定两套阈值**：`ModelImporter.kt:100`（`+200MB`）与 `DeviceProfiler.kt:95`（`*1.25+300MB`）口径不同，前者先抛、提示文案里的数字与后者弹窗不一致，用户会看到两个互相矛盾的数字。
5. **`import_cache` 的 10 分钟 GC 会误删进行中的导入**（`ModelImporter.kt:66-74`）：按 `lastModified` 无条件清理。微信/百度网盘源流式读取 1.6 GB 常超 10 分钟（`copyUriToFile` 边读边写，mtime 会更新，但 Activity 重建后 `init`/`cleanupStaleCache` 可能在复制间隙命中），一旦命中就是「读取到一半文件消失」。建议用 `import_<uuid>.part` 命名 + 进程内活跃集合 + 只清理 `*.part` 且超 24 h 的残留。
6. **VIEW 过滤器把 scheme 与 mimeType 交叉合并**（`AndroidManifest.xml:36-47`）：同一 `<intent-filter>` 内多个 `<data>` 会组合成笛卡尔积，等价于「任意 `content://` + 这 5 种 MIME 都能用语笔打开」，包括普通 zip 压缩包、`application/octet-stream` 的一切文件（很多 ROM 给 APK/bin 也报这个）。国产 ROM 的「打开方式」列表会被这条规则灌满。建议拆成两个 filter：一个只按 MIME（`.yubipack` 用 `application/octet-stream` 兜底），一个只按后缀 `pathPattern`，不要混写。
7. **`ModelImportController` 生命周期泄漏**（`ModelImportController.kt:115-133, 246-258`）：`dismiss()` 只置标志，仍在跑的 prepare 线程随后 `activity.runOnUiThread { onToast(...) }`，Activity 已 destroy 时依旧执行，会碰已销毁视图。建议 `dismiss()` 后所有回调先判 `activity.isDestroyed`，或在 controller 内维护 `released` 标志。

---

## P2（建议，体验/可维护性）

1. **`commercialSafe` 解析后从未执行**（`YubiPack.kt:167`）：`commercialSafe:false` 的 NLLB 个人包在客户端与商用包行为完全一致，许可红线只存在于 build 端。至少应在确认弹窗打红字「仅限个人测试，禁止商用」。
2. **tar.bz2 预检靠文件名猜**（`YubiPack.kt:285-318`）：`ok` 恒 `true`，`requiredStorageMb` 退化为 `file.length()*2`；国产 ROM 下载器把名字改成 `下载(3).bz2` 时完全不匹配，全靠「解压后自动识别」兜底。
3. **tar 分支静默跳过非法条目**（`YubiPack.kt:581`）：`if (raw.isNotEmpty() && isSafeRelativePath(raw))` 里的 `trimStart('/')` 先执行，绝对路径的「安全性」实际由 `canonicalPath` 兜底；被截断的 tar 会「导入成功但缺文件」，应记 warning 而非静默。
4. **空间检查 fail-open**：`freeStorageMb == 0`（probe 失败/未知）时 `DeviceProfiler.kt:96`、`:274` 与 `ModelImporter.kt:101` 全部放行。
5. **`nominalRamGb` 对「内存扩展」敏感**：国产 ROM 常把 swap 计入 `MemTotal`，8 GB 机可被归到 12 GB 档 → 推荐 C 档 Cohere → OOM 闪退。建议叠加 `ActivityManager.isLowRamDevice` 或 `memoryClass` 交叉校验，只在两者都达标时才给 S 档。
6. **微信改名后的展示名不干净**：`queryMeta` 直接取 `DISPLAY_NAME`（`ModelImporter.kt:201`），`xxx.yubipack.1` 会原样出现在弹窗标题与推荐文案里，建议展示前剥掉尾部 `.\d+` / `(1)`。
7. **`checksums` 只覆盖 `.onnx/.data/.txt/.bin/.json/.spm/.model`**（脚本 `CHECKSUM_SUFFIXES`）：`.fst`、`.md`、`.arpa` 等未纳入，模型目录里若有此类必需文件则不在完整性保护范围内。

---

## 逐项对齐核验（通过项，仅记录结论）

| 检查点 | 结果 |
|---|---|
| `formatVersion == 1` 硬校验 | 通过（`YubiPack.kt:120` 与脚本 `FORMAT_VERSION` 一致） |
| `packId/packName/tier/minRamGb/recommendedRamGb/commercialSafe/createdAt/description` | 字段名、类型、语义一致（`createdAt` 客户端仅透传，不解析日期） |
| 三档包文件名 | **完全一致**：`A档_轻量省电包_6G以上手机适用` / `B档_均衡主力包_8G以上手机推荐` / `C档_旗舰精听包_12G以上旗舰专享` + `单包_Canary轻量法欧语` / `单包_Zipformer中英流式`，与 `DeviceProfiler.kt:129-133` 常量逐字相同 |
| `checksums` 键 = ZIP 内相对路径 | 一致；客户端用**原始** `rel` 查表、解压后再归一化到 `onnx/`，不会错配；「清单声明的文件必须全部出现」的强校验（`YubiPack.kt:551`）优于脚本侧 |
| 裸 `opus-fr-en/` 无 `onnx/` 前缀 | 客户端自动补前缀（`YubiPack.kt:500-504`），脚本恒带 `onnx/`，双向兼容 |
| ZipSlip | 通过：`..`/绝对路径/盘符/反斜杠全部拒绝（`:77-83`），且有 `canonicalPath` 第二道闸 |
| 微信 `.yubipack.1` | 通过：`PK\x03\x04` / `BZh` 魔数判定，与扩展名无关（`:86-106`） |
| 单遍流式解压 + 同步 SHA-256 | 通过：无需二遍读盘，1.6 GB 大包内存占用恒定 256 KB 缓冲 |
| 取消 → staging 清理 | 通过（`YubiPack.kt:462-464` 的 `finally`） |
| 前缀隔离（导入 opus 不误删 `onnx/nllb-600m`） | 通过（逐子目录替换，非整树覆盖） |
| UI token 规范 | 通过：`ModelImportController` 全程 `R.color.*` / `R.dimen.*` / `Ui.*`，无裸色值 |
| NLLB 商用隔离 | 通过（仅 `single-nllb-personal` 一包，`commercialSafe=false`；另有脚本侧二次校验） |

## 建议修复顺序

1. P0-1（空间预算）→ 一次改两处常量 + 复制后复检即可，改动最小、收益最大。
2. P0-3（commit 事务化 + 去掉先删后拷）→ 纯 `YubiPack` 内部重构，可单测覆盖（构造「第二个目录替换失败」用例）。
3. P0-2（以 `entries` 为准 + `fileCount` 对账）→ 需要与打包端同步一次协议版本说明，建议随 1.7.0 一起发。
4. P1-1/P1-2（下载完整性 + 明文镜像）→ 与国内发行说明页文案同批处理。
