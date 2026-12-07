# Plume-语笔 Tokenizer 二进制格式规范（v1）

本文档定义离线机器翻译分词器（NLLB-200 BPE 与 Marian/OPUS-MT SentencePiece Unigram）在 Android 端的紧凑二进制存储格式，供导出脚本（[`scripts/export_tokenizer_bin.py`](../scripts/export_tokenizer_bin.py)）与 Kotlin 端解码器（`NllbBpe.kt` / `SpmUnigram.kt`）严格按字节对齐实现。

---

## 0. 全局约定

| 项目 | 规范 |
| :--- | :--- |
| 字节序（Endianness） | 全部多字节整数与浮点数均为 **Little-Endian**（Python `struct` `<`，Java/Kotlin `ByteOrder.LITTLE_ENDIAN`） |
| 整数类型 | `u32`：无符号 32 位整型（4B）；`i32`：有符号 32 位补码整型（4B） |
| 浮点类型 | `f32`：IEEE 754 单精度 32 位浮点（4B） |
| 字符串编码 | UTF-8 原始字节流，**无 BOM**、**无 `\0` 结尾符**；长度由 `offsets[i + 1] - offsets[i]` 唯一确定 |
| 对齐 | 紧打包（packed），段与段之间无额外填充字节 |

> [!IMPORTANT]
> **解码器安全校验要求**：
> 1. 读入文件总长度 `fileLen` 必须 `>= 36`，校验 `magic` 与 `version == 1`。
> 2. 计算期望总字节数 `expectedLen`，必须满足 `fileLen == expectedLen`（防止半截文件或尾随脏数据）。
> 3. `offsets` 数组必须满足 `offsets[0] == 0`、`offsets[count] == utf8BytesLen`，且对所有 `i` 满足 `0 <= offsets[i] <= offsets[i + 1] <= utf8BytesLen`。
> 4. `u32` 在 JVM/Kotlin 中通过 `int and 0xFFFFFFFFL` 读出并校验 `<= Int.MAX_VALUE` 后再索引数组（实际模型均在 10 MB 以内）。

---

## 1. `nllb_tok.bin`（NLLB-200 BPE 格式）

替代原 `nllb_vocab.txt` + `nllb_merges.txt` + `nllb_meta.txt` 三份纯文本（约 16.5 MB JSON / 9.8 MB txt），消除逐行 `BufferedReader`、`String.split` 与 `HashMap<Long, Int>` 装箱开销。

### 1.1 整体布局

```text
+-----------------------------------+  0x00
| Header (36 bytes)                 |
+-----------------------------------+  0x24
| Piece Offsets ((vocabSize+1) * 4B)|
+-----------------------------------+  0x24 + (vocabSize+1)*4
| UTF-8 Flat Pool (utf8BytesLen B)  |
+-----------------------------------+  0x24 + (vocabSize+1)*4 + utf8BytesLen
| Merges Flat Array (mergeCount*8B) |
+-----------------------------------+  EOF
```

期望总字节数：

$$\text{expectedLen} = 36 + (\text{vocabSize} + 1) \times 4 + \text{utf8BytesLen} + \text{mergeCount} \times 8$$

### 1.2 Header（36 bytes）

| 字节偏移 | 长度 | 类型 | 字段名 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `0x00` | 4B | `char[4]` | `magic` | 固定 ASCII `"NLLB"`（`4E 4C 4C 42`） |
| `0x04` | 4B | `u32` | `version` | 格式版本号，当前固定为 `1` |
| `0x08` | 4B | `u32` | `vocabSize` | 词表槽位总数（`id = 0 .. vocabSize - 1`，即 `maxVocabId + 1`） |
| `0x0C` | 4B | `u32` | `mergeCount` | 有效 BPE 合并规则条目数 |
| `0x10` | 4B | `i32` | `unkId` | `<unk>` token ID（NLLB 默认 `3`） |
| `0x14` | 4B | `i32` | `bosId` | `<s>` token ID（NLLB 默认 `0`） |
| `0x18` | 4B | `i32` | `eosId` | `</s>` token ID（NLLB 默认 `2`） |
| `0x1C` | 4B | `i32` | `padId` | `<pad>` token ID（NLLB 默认 `1`） |
| `0x20` | 4B | `u32` | `utf8BytesLen` | UTF-8 扁平字节池字节长度 |

### 1.3 Piece Offsets（`(vocabSize + 1) * u32`）

- 共 `vocabSize + 1` 个小端 `u32`。
- 对任意 token ID `i`（`0 <= i < vocabSize`）：
  - 起始偏移：`start = offsets[i]`
  - 字节长度：`len = offsets[i + 1] - offsets[i]`
  - `piece[i] = String(utf8Pool, start, len, Charsets.UTF_8)`（若 `len == 0` 则为空串 `""`）。
- **空槽语义**：若词表存在空洞或空串槽（`len == 0`），解码端 `pieces[i] = ""`，且**不写入** `idOf[piece]` 反向表（与现行 `NllbBpe.kt` 一致）。

### 1.4 UTF-8 扁平字节池（`utf8BytesLen` bytes）

- 按 `i = 0 .. vocabSize - 1` 顺序拼接每个 piece 的 UTF-8 字节序列。

### 1.5 Merges 扁平数组（`mergeCount * 2 * i32`）

- 按合并优先级 `rank = 0 .. mergeCount - 1`（即 `nllb_merges.txt` 中有效行先后顺序）依次存放每条规则：
  - `leftId: i32`（4B）
  - `rightId: i32`（4B）
- **约束**：导出时已将文本 pair 解析为词表 ID 并过滤缺失词条；`0 <= leftId < vocabSize` 且 `0 <= rightId < vocabSize`。
- **Kotlin 解码零装箱建议**：
  - 由于 `leftId >= 0`、`rightId >= 0`，打包键 `key = (leftId.toLong() shl 32) or (rightId.toLong() and 0xFFFFFFFFL)` 恒为非负 `Long`（`key >= 0L`）。
  - Kotlin 侧可直接一次性分配原始数组开放寻址哈希表：`LongArray(cap) { -1L }`（`-1L` 作为空槽哨兵）+ `IntArray(cap)` 存 `rank`（线性探测或斐波那契哈希），彻底消除 51 万+ 次 `Long`/`Int` 装箱与 `String.split`。

### 1.6 预处理/后处理固定行为（v1 默认值）

- NLLB v1 恒定采用与 `NllbBpe.kt` 完全一致的规范：输入做 NFKC 归一化、空白折叠、加前缀 `▁`（`add_prefix_space = true`）、空格转 `▁`。

---

## 2. `spm_tok.bin`（Marian / OPUS-MT SentencePiece Unigram 格式）

替代原 `spm_source.json` / `spm_target.json`（每份约 1.5 MB JSON），消除 `MiniJson` 递归解析与数十万个临时 `Map` 对象。

### 2.1 整体布局

```text
+-----------------------------------+  0x00
| Header (36 bytes)                 |
+-----------------------------------+  0x24
| Piece Offsets ((pieceCount+1)*4B) |
+-----------------------------------+  0x24 + (pieceCount+1)*4
| UTF-8 Flat Pool (utf8BytesLen B)  |
+-----------------------------------+  0x24 + (pieceCount+1)*4 + utf8BytesLen
| Scores (pieceCount * 4B f32)      |
+-----------------------------------+  + pieceCount * 4
| Vocab IDs v (pieceCount * 4B i32) |
+-----------------------------------+  EOF
```

期望总字节数：

$$\text{expectedLen} = 36 + (\text{pieceCount} + 1) \times 4 + \text{utf8BytesLen} + \text{pieceCount} \times 8$$

### 2.2 Header（36 bytes）

| 字节偏移 | 长度 | 类型 | 字段名 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `0x00` | 4B | `char[4]` | `magic` | 固定 ASCII `"SPMU"`（`53 50 4D 55`） |
| `0x04` | 4B | `u32` | `version` | 格式版本号，当前固定为 `1` |
| `0x08` | 4B | `u32` | `pieceCount` | SentencePiece 词片总数（`0 .. pieceCount - 1`） |
| `0x0C` | 4B | `u32` | `nVocab` | 模型 `vocab.json` ID 空间上界（至少覆盖 `max(vIds) + 1`） |
| `0x10` | 4B | `i32` | `unkId` | `<unk>` 在模型 `vocab.json` 空间的 ID |
| `0x14` | 4B | `i32` | `bosId` | `<s>` 在模型 `vocab.json` 空间的 ID（不存在时可为 `-1`） |
| `0x18` | 4B | `i32` | `eosId` | `</s>` 在模型 `vocab.json` 空间的 ID |
| `0x1C` | 4B | `i32` | `padId` | `<pad>` / `decoder_start_token_id` 在模型空间的 ID（允许 `-1`） |
| `0x20` | 4B | `u32` | `utf8BytesLen` | UTF-8 扁平字节池字节长度 |

### 2.3 Piece Offsets（`(pieceCount + 1) * u32`）

- 与 `nllb_tok.bin` 完全相同：`pieceCount + 1` 个小端 `u32`，`offsets[0] == 0`，`offsets[pieceCount] == utf8BytesLen`。

### 2.4 UTF-8 扁平字节池（`utf8BytesLen` bytes）

- 按 `i = 0 .. pieceCount - 1` 顺序拼接所有 SentencePiece piece 的 UTF-8 字节序列。

### 2.5 Scores（`pieceCount * f32`）

- 按 `i = 0 .. pieceCount - 1` 顺序存放每个 piece 的 Unigram 对数概率得分，小端 IEEE 754 `f32`。

### 2.6 Vocab IDs `v`（`pieceCount * i32`）

- 按 `i = 0 .. pieceCount - 1` 顺序存放每个 piece 对应的模型 embedding 空间 ID（来自 `vocab.json`）。

> [!CAUTION]
> **必须严格遵守「两套 ID 空间」约束（见 `android-app/docs/PITFALLS.md` #4 与 #8）**：
> - `i`（`0 .. pieceCount - 1`）仅用于索引 `pieces[i]`、`scores[i]` 与 `vIds[i]`。
> - `encode()` 必须输出 `v = vIds[i]`（当 `v < 0` 时输出 `unkId`）；**绝对禁止**用 `i` 兜底！
> - `decode()` 必须使用反查表 `idToPiece`（长度 `maxOf(nVocab, maxVid + 1)`），仅对 `v >= 0` 的条目建立 `idToPiece[v] = pieces[i]`；对 `v == -1` 不写反查表，遇到未知 ID 时跳过。
> - `unkId` / `bosId` / `eosId` / `padId` 均已处于模型 vocab ID 空间（例如 Marian `padId` 常来自 `config.json` 的 `decoder_start_token_id`，如 `59513` / `65000`）。

### 2.7 预处理/后处理固定行为（v1 默认值）

- Marian/OPUS-MT SPM v1 恒定启用 `add_dummy_prefix = true`、`remove_extra_whitespaces = true`、`escape_whitespace = true`（NFKC 归一化 + 空格转 `▁`）。

---

## 3. 导出与校验工具

使用 [`scripts/export_tokenizer_bin.py`](../scripts/export_tokenizer_bin.py)：

```bash
# 1. 导出 NLLB 目录（读取 nllb_vocab.txt + nllb_merges.txt + 可选 nllb_meta.txt）
python3 scripts/export_tokenizer_bin.py --nllb-dir models/onnx/nllb-600m --verify

# 2. 导出 SPM JSON（默认生成同名 .bin，可用 --out 指定路径）
python3 scripts/export_tokenizer_bin.py --spm-json models/onnx/opus-fr-en/spm_source.json --verify

# 3. 无模型文件时运行内置合成样本自测（导出 + 全字段回读校验 + 篡改检测）
python3 scripts/export_tokenizer_bin.py --self-test
```
