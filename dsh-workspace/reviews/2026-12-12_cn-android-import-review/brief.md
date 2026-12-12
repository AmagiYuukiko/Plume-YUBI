# DSH 独立评审委托书：Android 端性能体检与 `.yubipack` 直开导入代码审查

- **任务编号**：`2026-12-12_cn-android-import-review`
- **任务分类**：`reviews`（只读评审 + 补齐上一轮任务交付报告）
- **发起方**：Antigravity（主控）
- **协作方**：DSH（DeepSeek Harness）
- **日期**：2026-12-12

## 1. 评审范围（只读，严禁修改任何源码）
请只读审阅 Antigravity 刚完成的 Android 端改动，并与你编写的 `scripts/build_cn_release_pack.py` 做协议对齐检查：
1. `android-app/app/src/main/java/com/yg/frenchasr/core/DeviceProfiler.kt` & `DeviceProbe.kt`
2. `android-app/app/src/main/java/com/yg/frenchasr/core/YubiPack.kt`
3. `android-app/app/src/main/java/com/yg/frenchasr/cloud/ModelImporter.kt`
4. `android-app/app/src/main/java/com/yg/frenchasr/core/ModelDownloadSource.kt`
5. `android-app/app/src/main/java/com/yg/frenchasr/ui/ModelImportController.kt`
6. `android-app/app/src/main/AndroidManifest.xml`

## 2. 重点检查维度
- `.yubipack` v1 协议对齐：`build_cn_release_pack.py` 生成的 `yubipack.json` 与 `YubiPack.kt` 解析、`checksums` 路径、目录替换逻辑是否 100% 互通？
- 国内真机兼容性：微信重命名 `.yubipack.1`、国产 ROM 打开方式/分享方式、低存储空间防爆盘、ZipSlip 安全、内存归档阈值。
- 商用合规与硬规则：是否遵守 `AGENTS.md` 五条硬规则（尤其是 UI token、不打包 NLLB）。

## 3. 允许写入的白名单（仅以下 2 个文档）
1. `dsh-workspace/tasks/2026-12-12_cn-pack-builder-and-guide/delivery-report.md`（补齐上一轮交付总结）
2. `dsh-workspace/reviews/2026-12-12_cn-android-import-review/review-report.md`（本次评审结论，按 P0/P1/P2 列出发现与建议）
