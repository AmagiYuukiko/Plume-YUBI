# RELEASE.md — 发版手册（改版本号 → 出包 → 打 tag）

> 版本号散落在 7 个文件里，手改必漏。用脚本改，别手改。
> 脚本：`scripts/release.ps1`（仓库根，必须保持 UTF-8 **with BOM**，否则中文注释会被 PS 5.1 按 GBK 读成乱码并报语法错）

---

## 1. 先判断这次该升哪个号

| 类型 | 例子 | 版本号 | versionCode |
|---|---|---|---|
| 修 bug、调文案、改样式 | 修好某个模型切语言闪退 | `1.6.1 → 1.6.2` | +1 |
| 加功能、加模型、加翻译引擎 | 新增一个 ASR 模型 | `1.6.2 → 1.7.0` | +1 |
| 破坏性变更 | 改包名、改数据布局导致老数据不可用 | `1.7.0 → 2.0.0` | +1 |

**铁律：`versionCode` 每次发版必须 +1。** 它才是 Android 判断「新旧」的依据；`versionName` 只是给人看的字符串。
`versionCode` 不增或倒退，`adb install -r` 会报 `INSTALL_FAILED_VERSION_DOWNGRADE`，用户必须卸载重装（prefs 和已下载的模型全丢）。

---

## 2. 一条命令出包

```powershell
# 在仓库根执行
.\scripts\release.ps1 -Version 1.6.2 -Notes "修好 X 模型切语言后不重建的问题","导出 SRT 的时间轴加了毫秒"
```

脚本会依次：

1. 读当前版本，校验新版本号比旧的大、`versionCode` 递增（`-Code` 可显式指定）；
2. 改掉下面这 9 处版本引用（分布在 7 个文件）；
3. 把新版本节插到 `android-app/CHANGELOG.md` 顶部（`## <版本> — <日期>（versionCode <n>）` + 你给的 `-Notes` 列表）；
4. 跑 `:app:testDebugUnitTest` + `:app:assembleDebug`（`-SkipTests` 可只构建）；
5. 把 `app/build/outputs/apk/debug/app-debug.apk` 复制成 `dist/Yubi-arm64-v<版本>.apk`；
6. 若 `README.md` 里有 `APK-xx.x MB` 徽章，用实际体积更新它（没有就跳过）；
7. 打印后续的 git 命令（**脚本不替你 commit**）。

| # | 文件 | 改什么 |
|---|---|---|
| 1 | `android-app/app/build.gradle.kts` | `versionCode` |
| 2 | `android-app/app/build.gradle.kts` | `versionName` |
| 3 | `android-app/AGENTS.md` | 第 0 节「当前版本 `x.y.z`（versionCode n）」 |
| 4 | `android-app/docs/AGENT_STATE.json` | `versionName` |
| 5 | `android-app/docs/AGENT_STATE.json` | `versionCode` |
| 6 | `scripts/make_handoff_zip.ps1` | 默认 `$Version` |
| 7 | `android-app/CHANGELOG.md` | 插入新版本节 |

常用参数：

```powershell
.\scripts\release.ps1 -Version 1.6.2 -DryRun          # 只打印计划，不动文件
.\scripts\release.ps1 -Version 1.6.2 -SkipTests       # 跳过单测（只出包，救急用）
.\scripts\release.ps1 -Version 1.6.2 -SkipBuild       # 只改版本号与文档，不出包
.\scripts\release.ps1 -Version 1.6.2 -Code 12         # 手动指定 versionCode（默认旧值+1）
```

---

## 3. 出包之后

```powershell
adb install -r dist\Yubi-arm64-v1.6.2.apk     # 先真机装一遍，跑一次内置示例
git add -A
git commit -m "release: v1.6.2"
git tag -a v1.6.2 -m "v1.6.2"
git push origin main --tags
```

然后到 GitHub 建 Release：tag 选 `v1.6.2`，把 `dist\Yubi-arm64-v1.6.2.apk` 作为附件上传，说明直接从 `CHANGELOG.md` 顶部那一节复制。

**APK 不进 git**（`dist/` 已在 `.gitignore` 里），只走 Release 附件——否则每次发版都会往历史里塞 70 MB 二进制。

如果这次也要给老师/别人一份「可自己构建」的完整包：

```powershell
.\scripts\make_handoff_zip.ps1 -Version 1.6.2
# 产出 dist\Yubi-v1.6.2-handoff.zip（约 99 MB，含 android-app 全量源码 + AAR/jar，不含模型权重）
```

> 注意：顶层目录名必须是**纯 ASCII**（`Yubi-v1.6.2`）。AGP 拒绝非 ASCII 工程路径，会直接报
> `Your project path contains non-ASCII characters`。

---

## 4. 三类容易翻车的内容层变更（脚本管不到）

### 4.1 新增设置项 → 老用户升级必须不崩

`core/AsrSettings.fromJson()` 用的是「缺字段就用默认值」的读法，所以**新增字段安全**。但要注意两点：

- 新增字段必须在 `fromJson` 的 `opt*` 调用里给出与 `DEFAULTS` 一致的默认值，别用 `0` 顶替「未设置」；
- 字段含义变了（比如 `vadSilenceMs` 从「毫秒」改成「秒」）不是新增而是迁移：要在 `fromJson` 里按版本号做一次转换，否则老用户升级后行为突变。

### 4.2 模型目录改名 = 老用户白下 1.6 GB

`ModelSpecs` 里的 `dir` 是手机上的真实目录名。改了它，老用户已下载的模型会被判定为「未安装」，得重下。
真要改就写一次迁移：启动时把旧目录 `renameTo` 新目录（同分区是原子的、瞬间完成），再更新 `settings.modelId`。

### 4.3 签名：debug 签名的包换一台电脑就装不上

现在发出去的 APK 是 debug 签名（`~/.android/debug.keystore`），**换机器/换系统重装后签名会变**，老用户升级会报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`。
正式对外分发前应该生成一个固定的 release keystore 并接进 `signingConfigs`（keystore 与密码不进仓库，用 `local.properties` 或环境变量注入）。这件事记在路线图里，还没做。

---

## 5. 回滚

`release.ps1` 直接改文件、没有自动备份。发版前先提交一次干净的工作区（`git status` 应为空），
出问题就 `git checkout -- .` 回到上一个提交；只回滚版本号也可以 `git checkout -- android-app/app/build.gradle.kts`。

---

## 6. 两个已踩过的坑（改脚本时注意）

1. **同一文件多次替换会互相覆盖**：`Replace-Pattern` 原本把结果攒在 `$changes` 里最后统一写盘，于是 `build.gradle.kts` 的 `versionCode` 改动被后来的 `versionName` 改动覆盖，实测出过「versionName 变 1.6.2、versionCode 还是 9」的半成品包。现在每次替换都基于**同一文件上一次的结果**继续改。
2. **不要用 `&` 直接调用 `gradle.bat` 并让输出走 PowerShell 管道**：Gradle daemon 场景下管道会挂着不关，脚本干完活却不退出（实测卡过十几分钟）。现在改成 `cmd.exe /c "gradle.bat ... > logs\release-build.log 2>&1"`，退出码稳定、日志可回看。
