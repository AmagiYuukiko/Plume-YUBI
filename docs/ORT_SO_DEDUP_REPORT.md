# P2-4 · 统一单份 `libonnxruntime.so` 符号审计与瘦身方案

本文档基于纯 Python ELF64 解析脚本 [`scripts/audit_ort_so.py`](../scripts/audit_ort_so.py) 对仓库实际 native 二进制的审计结果，说明当前 APK 体积构成、双份 ORT 无法直接 drop-in 合并的根本原因，以及后续把 APK 从 **70.6 MB 压至 ~31–36 MB** 的可复现工程路径。

---

## 1. 实测体积与二进制分布（`arm64-v8a`）

当前正式签名包 `dist/Yubi-arm64-v1.6.1.apk` 总大小 **70.60 MB**（74,030,848 B），其中 native 库合计 **66.18 MB**（93.7%）：

| 来源 | 文件 | 体积 | ORT 版本 | `DT_SONAME` | 关键 `DT_NEEDED` |
| :--- | :--- | ---: | :--- | :--- | :--- |
| `sherpa-onnx-2.0.3.aar` | `libonnxruntime.so` | **21.22 MB** | `VERS_1.28.2` | `libonnxruntime.so` | `libdl`, `liblog`, `libm`, `libc` |
| `sherpa-onnx-2.0.3.aar` | `libsherpa-onnx-jni.so` | 5.14 MB | — | `libsherpa-onnx-jni.so` | `libonnxruntime.so`, `libandroid` |
| `sherpa-onnx-2.0.3.aar` | `libsherpa-onnx-c-api.so` | 4.82 MB | — | `libsherpa-onnx-c-api.so` | `libonnxruntime.so`, `libandroid` |
| `sherpa-onnx-2.0.3.aar` | `libsherpa-onnx-cxx-api.so` | 0.26 MB | — | `libsherpa-onnx-cxx-api.so` | `libsherpa-onnx-c-api.so`, `libonnxruntime.so` |
| `jniLibs/arm64-v8a/` | `libonnxrt_arm2.so` | **34.63 MB** | `VERS_1.32.0` | `libonnxrt_arm2.so` | `libdl`, `liblog`, `libandroid`, `libm`, `libc` |
| `jniLibs/arm64-v8a/` | `libonnxruntime4j_jni.so` | 0.12 MB | — | *(无)* | `libonnxrt_arm2.so`, `libm`, `libdl`, `libc` |

**重复 ORT 开销**：`21.22 MB + 34.63 MB = 55.84 MB`。
此外，`libsherpa-onnx-c-api.so`（4.82 MB）与 `libsherpa-onnx-cxx-api.so`（0.26 MB）未被 `libsherpa-onnx-jni.so` 依赖（`DT_NEEDED` 中无引用），属于 AAR 附带的额外原生库。

---

## 2. 为什么不能直接删掉一份 `.so`（根本原因）

通过 `python3 scripts/audit_ort_so.py` 逐符号比对 `.dynsym` / `.gnu.version` 发现：

1. **按符号名看，两边导出齐全（缺失 0 个）**：
   - `AAR/libonnxruntime.so` 与 `jniLibs/libonnxrt_arm2.so` 均导出了 `OrtGetApiBase`、`OrtSessionOptionsAppendExecutionProvider_CPU`、`OrtSessionOptionsAppendExecutionProvider_Nnapi`。
2. **真正的阻断点是符号版本与 ORT C-API 版本错位**：
   - `AAR/libonnxruntime.so` 与 `libsherpa-onnx-jni.so` 绑定 **`VERS_1.28.2`**（ORT 1.28）；
   - `jniLibs/libonnxrt_arm2.so` 与 `libonnxruntime4j_jni.so` 绑定 **`VERS_1.32.0`**（ORT 1.32）。
   - 更硬的门槛在运行期：`libonnxruntime4j_jni.so`（1.32）初始化时会调用 `OrtGetApiBase()->GetApi(ORT_API_VERSION)` 请求 `API 32`，而 1.28.2 的 `libonnxruntime.so` 对高于自身版本的 API 请求直接返回 `nullptr`，导致 `OrtEnvironment.getEnvironment()` 崩溃。

> [!NOTE]
> 因此，保留当前 `scripts/patch_ort_so.py` 的双库方案（`libonnxrt_arm2.so` 改名避撞车）在版本未对齐前是唯一 ABI 安全的做法，绝不可在未对齐版本时简单 `pickFirsts` 或直接删库。

---

## 3. 统一单份 ORT 的两条可行路径

### 路径 A（推荐，工作量最小）：把 Java ORT 桥降齐到与 `sherpa-onnx` 一致的 ORT 1.28.x
- **原理**：既然 `sherpa-onnx-2.0.3.aar` 已经自带 `libonnxruntime.so`（`VERS_1.28.2`）且导出了 `OrtGetApiBase` 与 CPU/NNAPI EP，只需将 `onnxruntime-android` 的 Java 封装 + `libonnxruntime4j_jni.so` 换为与 `VERS_1.28.2` 同代的官方 `onnxruntime-android` AAR，删除 `jniLibs/arm64-v8a/libonnxrt_arm2.so` 与 `patch_ort_so.py` 改名步骤，让 `libonnxruntime4j_jni.so` 直接动态链接 AAR 里的 `libonnxruntime.so`。
- **预期 APK 体积**：
  - 仅去重 `libonnxrt_arm2.so`：**70.60 MB → ~35.98 MB**（减半）；
  - 同时在 `packaging.jniLibs.excludes` 排除未使用的 `libsherpa-onnx-c-api.so` / `libsherpa-onnx-cxx-api.so`：**70.60 MB → ~30.89 MB**。
- **验证门禁**：必须先在真机跑 `python3 scripts/phone_autotest.py --engine local-opus` 与 `--engine local-nllb`，确认 ASR + 本地翻译同时加载无符号/API 版本崩溃。

### 路径 B（彻底可控）：基于统一 ORT 1.32 从源码重编 `sherpa-onnx`
若后续必须依赖 ORT 1.32+ 的新算子（如 `MatMulNBits` 4-bit 量化）：
1. 准备 Android NDK r26+ 与 `onnxruntime-android-1.32.x.aar`（提取头文件与 `arm64-v8a/libonnxruntime.so`）；
2. 编译 `sherpa-onnx` 时传入预装 ORT：
   ```bash
   cmake -DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK/build/cmake/android.toolchain.cmake \
     -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 \
     -DBUILD_SHARED_LIBS=ON \
     -DSHERPA_ONNX_ENABLE_JNI=ON \
     -DSHERPA_ONNX_ENABLE_C_API=OFF \
     -DSHERPA_ONNX_USE_PRE_INSTALLED_ONNXRUNTIME=ON \
     -DONNXRUNTIME_INCLUDE_DIR=/path/to/ort-1.32/headers \
     -DONNXRUNTIME_LIB_DIR=/path/to/ort-1.32/arm64-v8a
   ```
3. 打包单份 `libonnxruntime.so` + 新编 `libsherpa-onnx-jni.so` + 原版 `libonnxruntime4j_jni.so`，预期 APK 体积约 **~40 MB**。

---

## 4. 已落地状态（2026-12-13 实测完成）

路径 A 已完整落地并通过 ELF64 符号与版本审计：
1. 从 Maven 官方 `com.microsoft.onnxruntime:onnxruntime-android:1.28.0` 提取 `onnxruntime-java-1.28.0.jar` 与 `libonnxruntime4j_jni.so`（同属 ORT 1.28 / `ORT_API_VERSION = 28`）；
2. 通过 [`scripts/align_ort_128.py`](../scripts/align_ort_128.py) 精确解析 ELF64 `SHT_GNU_verneed`，将唯一一处 `VERS_1.28.0` 及其 SysV `elf_hash` 对齐为 `VERS_1.28.2`；
3. 删除 34.63 MB 重复的 `libonnxrt_arm2.so`，并在 `build.gradle.kts` 排除未引用的 `libsherpa-onnx-c-api.so` / `libsherpa-onnx-cxx-api.so`（5.08 MB）；
4. `python3 scripts/audit_ort_so.py` 实测结果：**缺失符号 0 个、版本不匹配 0 个**，全应用统一复用 AAR 内置单份 `libonnxruntime.so`（21.22 MB）。

> **上线前真机门禁**：改完后仍需在真机执行 `python3 scripts/phone_autotest.py --engine local-opus` 验证 ASR + 本地翻译同进程并发推理。

## 5. 随时复查命令

```bash
python3 scripts/align_ort_128.py --self-test
python3 scripts/audit_ort_so.py --self-test
python3 scripts/audit_ort_so.py
```
