#!/usr/bin/env python3
"""将 NLLB 与 Marian/OPUS-MT 分词器导出为紧凑的小端序二进制格式（v1）。

格式规范见 docs/TOKENIZER_BIN_FORMAT.md：
  - nllb_tok.bin (Magic "NLLB", version 1)
  - *.bin / spm_tok.bin (Magic "SPMU", version 1)

用法：
  python3 scripts/export_tokenizer_bin.py --nllb-dir <dir> [--out <path>] [--verify]
  python3 scripts/export_tokenizer_bin.py --spm-json <file> [--out <path>] [--verify]
  python3 scripts/export_tokenizer_bin.py --self-test
"""
from __future__ import annotations

import argparse
import json
import math
import os
import struct
import sys
import tempfile
from typing import Dict, List, Optional, Tuple

HEADER_STRUCT = struct.Struct("<4sIIIiiiiI")
HEADER_SIZE = HEADER_STRUCT.size  # 36 bytes
FORMAT_VERSION = 1
MAGIC_NLLB = b"NLLB"
MAGIC_SPMU = b"SPMU"


def pack_string_pool(pieces: List[str]) -> Tuple[List[int], bytes]:
    offsets: List[int] = [0]
    chunks: List[bytes] = []
    cur = 0
    for piece in pieces:
        encoded = piece.encode("utf-8")
        chunks.append(encoded)
        cur += len(encoded)
        offsets.append(cur)
    return offsets, b"".join(chunks)


def unpack_string_pool(data: bytes, offset_pos: int, count: int, utf8_len: int) -> Tuple[List[str], int]:
    offsets_bytes = (count + 1) * 4
    offsets_end = offset_pos + offsets_bytes
    pool_end = offsets_end + utf8_len
    if len(data) < pool_end:
        raise ValueError(
            f"truncated binary: need at least {pool_end} bytes for offsets+pool, got {len(data)}"
        )
    fmt_off = f"<{count + 1}I"
    offsets = struct.unpack_from(fmt_off, data, offset_pos)
    if offsets[0] != 0:
        raise ValueError(f"invalid offsets[0]: expected 0, got {offsets[0]}")
    if offsets[count] != utf8_len:
        raise ValueError(f"invalid offsets[{count}]: expected {utf8_len}, got {offsets[count]}")
    prev = 0
    for idx, off in enumerate(offsets):
        if off < prev or off > utf8_len:
            raise ValueError(f"non-monotonic offset at {idx}: prev={prev}, cur={off}, len={utf8_len}")
        prev = off
    pool = data[offsets_end:pool_end]
    pieces = [pool[offsets[i]:offsets[i + 1]].decode("utf-8") for i in range(count)]
    return pieces, pool_end


# ---------------------------------------------------------------------- NLLB


def load_nllb_dir(
    nllb_dir: str,
) -> Tuple[List[str], List[Tuple[int, int]], int, int, int, int]:
    vocab_path = os.path.join(nllb_dir, "nllb_vocab.txt")
    merges_path = os.path.join(nllb_dir, "nllb_merges.txt")
    meta_path = os.path.join(nllb_dir, "nllb_meta.txt")

    if not os.path.isfile(vocab_path):
        raise FileNotFoundError(f"missing nllb_vocab.txt in {nllb_dir}")
    if not os.path.isfile(merges_path):
        raise FileNotFoundError(f"missing nllb_merges.txt in {nllb_dir}")

    entries: List[Tuple[int, str]] = []
    max_id = -1
    with open(vocab_path, "r", encoding="utf-8") as f:
        for raw in f:
            line = raw.rstrip("\r\n")
            if not line:
                continue
            tab = line.find("\t")
            if tab <= 0:
                continue
            idx = int(line[:tab])
            if idx < 0:
                raise ValueError(f"negative vocab id in {vocab_path}: {idx}")
            piece = line[tab + 1:]
            entries.append((idx, piece))
            if idx > max_id:
                max_id = idx

    vocab_size = max_id + 1
    pieces = [""] * vocab_size
    id_of: Dict[str, int] = {}
    for idx, piece in entries:
        pieces[idx] = piece
        if piece:
            id_of[piece] = idx

    merges: List[Tuple[int, int]] = []
    with open(merges_path, "r", encoding="utf-8") as f:
        for raw in f:
            line = raw.rstrip("\r\n")
            if not line:
                continue
            sp = line.find(" ")
            if sp <= 0:
                continue
            left = line[:sp]
            right = line[sp + 1:]
            a = id_of.get(left)
            b = id_of.get(right)
            if a is None or b is None:
                continue
            merges.append((a, b))

    meta: Dict[str, str] = {}
    if os.path.isfile(meta_path):
        with open(meta_path, "r", encoding="utf-8") as f:
            for raw in f:
                line = raw.strip()
                if not line or "=" not in line:
                    continue
                k, v = line.split("=", 1)
                meta[k.strip()] = v.strip()

    def meta_int(key: str, default_val: int) -> int:
        raw_val = meta.get(key)
        if raw_val is None:
            return default_val
        try:
            return int(raw_val)
        except ValueError:
            return default_val

    unk_id = meta_int("unk", id_of.get("<unk>", 3))
    bos_id = meta_int("bos", id_of.get("<s>", 0))
    eos_id = meta_int("eos", id_of.get("</s>", 2))
    pad_id = meta_int("pad", id_of.get("<pad>", 1))
    return pieces, merges, unk_id, bos_id, eos_id, pad_id


def encode_nllb_bin(
    pieces: List[str],
    merges: List[Tuple[int, int]],
    unk_id: int,
    bos_id: int,
    eos_id: int,
    pad_id: int,
) -> bytes:
    vocab_size = len(pieces)
    merge_count = len(merges)
    offsets, pool = pack_string_pool(pieces)
    utf8_len = len(pool)

    header = HEADER_STRUCT.pack(
        MAGIC_NLLB,
        FORMAT_VERSION,
        vocab_size,
        merge_count,
        unk_id,
        bos_id,
        eos_id,
        pad_id,
        utf8_len,
    )
    fmt_off = f"<{vocab_size + 1}I"
    off_bytes = struct.pack(fmt_off, *offsets)

    flat_merges: List[int] = []
    for left_id, right_id in merges:
        if left_id < 0 or left_id >= vocab_size or right_id < 0 or right_id >= vocab_size:
            raise ValueError(f"merge id out of range [0, {vocab_size}): ({left_id}, {right_id})")
        flat_merges.append(left_id)
        flat_merges.append(right_id)
    fmt_merges = f"<{merge_count * 2}i"
    merge_bytes = struct.pack(fmt_merges, *flat_merges) if merge_count > 0 else b""
    return header + off_bytes + pool + merge_bytes


def decode_nllb_bin(
    data: bytes,
) -> Tuple[List[str], List[Tuple[int, int]], int, int, int, int]:
    if len(data) < HEADER_SIZE:
        raise ValueError(f"nllb bin too small: {len(data)} < {HEADER_SIZE}")
    magic, version, vocab_size, merge_count, unk_id, bos_id, eos_id, pad_id, utf8_len = (
        HEADER_STRUCT.unpack_from(data, 0)
    )
    if magic != MAGIC_NLLB:
        raise ValueError(f"invalid NLLB magic: {magic!r}")
    if version != FORMAT_VERSION:
        raise ValueError(f"unsupported NLLB version: {version}")

    expected_len = HEADER_SIZE + (vocab_size + 1) * 4 + utf8_len + merge_count * 8
    if len(data) != expected_len:
        raise ValueError(f"NLLB file size mismatch: expected {expected_len}, got {len(data)}")

    pieces, merges_pos = unpack_string_pool(data, HEADER_SIZE, vocab_size, utf8_len)
    merges: List[Tuple[int, int]] = []
    if merge_count > 0:
        fmt_merges = f"<{merge_count * 2}i"
        raw_merges = struct.unpack_from(fmt_merges, data, merges_pos)
        for idx in range(0, len(raw_merges), 2):
            left_id = raw_merges[idx]
            right_id = raw_merges[idx + 1]
            if left_id < 0 or left_id >= vocab_size or right_id < 0 or right_id >= vocab_size:
                raise ValueError(
                    f"decoded merge id out of range [0, {vocab_size}): ({left_id}, {right_id})"
                )
            merges.append((left_id, right_id))
    return pieces, merges, unk_id, bos_id, eos_id, pad_id


def verify_nllb_bin(
    bin_path: str,
    pieces: List[str],
    merges: List[Tuple[int, int]],
    unk_id: int,
    bos_id: int,
    eos_id: int,
    pad_id: int,
) -> None:
    with open(bin_path, "rb") as f:
        data = f.read()
    r_pieces, r_merges, r_unk, r_bos, r_eos, r_pad = decode_nllb_bin(data)
    if (r_unk, r_bos, r_eos, r_pad) != (unk_id, bos_id, eos_id, pad_id):
        raise AssertionError(
            f"NLLB special ids mismatch: got {(r_unk, r_bos, r_eos, r_pad)}, "
            f"expected {(unk_id, bos_id, eos_id, pad_id)}"
        )
    if len(r_pieces) != len(pieces):
        raise AssertionError(f"NLLB vocab size mismatch: {len(r_pieces)} != {len(pieces)}")
    for idx, (got, want) in enumerate(zip(r_pieces, pieces)):
        if got != want:
            raise AssertionError(f"NLLB piece[{idx}] mismatch: {got!r} != {want!r}")
    if len(r_merges) != len(merges):
        raise AssertionError(f"NLLB merge count mismatch: {len(r_merges)} != {len(merges)}")
    for rank, (got_pair, want_pair) in enumerate(zip(r_merges, merges)):
        if got_pair != want_pair:
            raise AssertionError(f"NLLB merge[{rank}] mismatch: {got_pair} != {want_pair}")


# ---------------------------------------------------------------------- SPM


def load_spm_json(
    json_path: str,
) -> Tuple[List[str], List[float], List[int], int, int, int, int, int]:
    with open(json_path, "r", encoding="utf-8") as f:
        blob = json.load(f)

    raw_pieces = blob["pieces"]
    pieces: List[str] = []
    scores: List[float] = []
    v_ids: List[int] = []
    max_vid = -1
    for item in raw_pieces:
        piece = str(item.get("p", ""))
        score_f32 = struct.unpack("<f", struct.pack("<f", float(item.get("s", 0.0))))[0]
        vid = int(item.get("v", -1))
        pieces.append(piece)
        scores.append(score_f32)
        v_ids.append(vid)
        if vid > max_vid:
            max_vid = vid

    raw_n_vocab = int(blob.get("n_vocab", max_vid + 1))
    n_vocab = max(raw_n_vocab, max_vid + 1, 0)
    unk_id = int(blob.get("unk", 0))
    bos_id = int(blob.get("bos", -1))
    eos_id = int(blob.get("eos", 0))
    pad_id = int(blob.get("pad", -1))
    return pieces, scores, v_ids, n_vocab, unk_id, bos_id, eos_id, pad_id


def encode_spm_bin(
    pieces: List[str],
    scores: List[float],
    v_ids: List[int],
    n_vocab: int,
    unk_id: int,
    bos_id: int,
    eos_id: int,
    pad_id: int,
) -> bytes:
    piece_count = len(pieces)
    if len(scores) != piece_count or len(v_ids) != piece_count:
        raise ValueError("pieces, scores, and v_ids must have the same length")

    offsets, pool = pack_string_pool(pieces)
    utf8_len = len(pool)

    header = HEADER_STRUCT.pack(
        MAGIC_SPMU,
        FORMAT_VERSION,
        piece_count,
        n_vocab,
        unk_id,
        bos_id,
        eos_id,
        pad_id,
        utf8_len,
    )
    fmt_off = f"<{piece_count + 1}I"
    off_bytes = struct.pack(fmt_off, *offsets)
    fmt_scores = f"<{piece_count}f"
    score_bytes = struct.pack(fmt_scores, *scores) if piece_count > 0 else b""
    fmt_vids = f"<{piece_count}i"
    vid_bytes = struct.pack(fmt_vids, *v_ids) if piece_count > 0 else b""
    return header + off_bytes + pool + score_bytes + vid_bytes


def decode_spm_bin(
    data: bytes,
) -> Tuple[List[str], List[float], List[int], int, int, int, int, int]:
    if len(data) < HEADER_SIZE:
        raise ValueError(f"spm bin too small: {len(data)} < {HEADER_SIZE}")
    magic, version, piece_count, n_vocab, unk_id, bos_id, eos_id, pad_id, utf8_len = (
        HEADER_STRUCT.unpack_from(data, 0)
    )
    if magic != MAGIC_SPMU:
        raise ValueError(f"invalid SPM magic: {magic!r}")
    if version != FORMAT_VERSION:
        raise ValueError(f"unsupported SPM version: {version}")

    expected_len = HEADER_SIZE + (piece_count + 1) * 4 + utf8_len + piece_count * 8
    if len(data) != expected_len:
        raise ValueError(f"SPM file size mismatch: expected {expected_len}, got {len(data)}")

    pieces, scores_pos = unpack_string_pool(data, HEADER_SIZE, piece_count, utf8_len)
    if piece_count > 0:
        fmt_scores = f"<{piece_count}f"
        scores = list(struct.unpack_from(fmt_scores, data, scores_pos))
        vids_pos = scores_pos + piece_count * 4
        fmt_vids = f"<{piece_count}i"
        v_ids = list(struct.unpack_from(fmt_vids, data, vids_pos))
    else:
        scores = []
        v_ids = []
    return pieces, scores, v_ids, n_vocab, unk_id, bos_id, eos_id, pad_id


def verify_spm_bin(
    bin_path: str,
    pieces: List[str],
    scores: List[float],
    v_ids: List[int],
    n_vocab: int,
    unk_id: int,
    bos_id: int,
    eos_id: int,
    pad_id: int,
) -> None:
    with open(bin_path, "rb") as f:
        data = f.read()
    r_pieces, r_scores, r_vids, r_n_vocab, r_unk, r_bos, r_eos, r_pad = decode_spm_bin(data)
    if (r_n_vocab, r_unk, r_bos, r_eos, r_pad) != (n_vocab, unk_id, bos_id, eos_id, pad_id):
        raise AssertionError(
            f"SPM header mismatch: got {(r_n_vocab, r_unk, r_bos, r_eos, r_pad)}, "
            f"expected {(n_vocab, unk_id, bos_id, eos_id, pad_id)}"
        )
    if len(r_pieces) != len(pieces):
        raise AssertionError(f"SPM pieceCount mismatch: {len(r_pieces)} != {len(pieces)}")
    for idx, (gp, wp, gs, ws, gv, wv) in enumerate(
        zip(r_pieces, pieces, r_scores, scores, r_vids, v_ids)
    ):
        if gp != wp:
            raise AssertionError(f"SPM piece[{idx}] mismatch: {gp!r} != {wp!r}")
        if math.isnan(gs) or gs != ws:
            raise AssertionError(f"SPM score[{idx}] mismatch: {gs} != {ws}")
        if gv != wv:
            raise AssertionError(f"SPM vId[{idx}] mismatch: {gv} != {wv}")


# ---------------------------------------------------------------------- CLI & Self-Test


def default_spm_out_path(json_path: str) -> str:
    stem, ext = os.path.splitext(json_path)
    if ext.lower() == ".json":
        return f"{stem}.bin"
    return f"{json_path}.bin"


def export_nllb(nllb_dir: str, out_path: Optional[str], verify: bool) -> str:
    target = out_path or os.path.join(nllb_dir, "nllb_tok.bin")
    pieces, merges, unk_id, bos_id, eos_id, pad_id = load_nllb_dir(nllb_dir)
    payload = encode_nllb_bin(pieces, merges, unk_id, bos_id, eos_id, pad_id)
    os.makedirs(os.path.dirname(os.path.abspath(target)), exist_ok=True)
    with open(target, "wb") as f:
        f.write(payload)
    if verify:
        verify_nllb_bin(target, pieces, merges, unk_id, bos_id, eos_id, pad_id)
    mb = len(payload) / 1048576.0
    print(
        f"[NLLB] {target}  vocab={len(pieces)} merges={len(merges)} "
        f"specials=({unk_id},{bos_id},{eos_id},{pad_id}) size={len(payload)} B ({mb:.2f} MB)"
    )
    return target


def export_spm(spm_json: str, out_path: Optional[str], verify: bool) -> str:
    target = out_path or default_spm_out_path(spm_json)
    pieces, scores, v_ids, n_vocab, unk_id, bos_id, eos_id, pad_id = load_spm_json(spm_json)
    payload = encode_spm_bin(pieces, scores, v_ids, n_vocab, unk_id, bos_id, eos_id, pad_id)
    os.makedirs(os.path.dirname(os.path.abspath(target)), exist_ok=True)
    with open(target, "wb") as f:
        f.write(payload)
    if verify:
        verify_spm_bin(target, pieces, scores, v_ids, n_vocab, unk_id, bos_id, eos_id, pad_id)
    mb = len(payload) / 1048576.0
    neg_v = sum(1 for v in v_ids if v < 0)
    print(
        f"[SPM]  {target}  pieces={len(pieces)} n_vocab={n_vocab} unmapped(-1)={neg_v} "
        f"specials=({unk_id},{bos_id},{eos_id},{pad_id}) size={len(payload)} B ({mb:.2f} MB)"
    )
    return target


def run_self_test() -> None:
    newline = "\n"
    with tempfile.TemporaryDirectory(prefix="tok_bin_selftest_") as tmp:
        # 1. Synthetic NLLB sample (non-ASCII UTF-8, id gap, skipped missing merge, meta)
        nllb_dir = os.path.join(tmp, "nllb")
        os.makedirs(nllb_dir, exist_ok=True)
        vocab_lines = [
            "0\t<s>",
            "1\t<pad>",
            "2\t</s>",
            "3\t<unk>",
            "4\t▁",
            "5\tB",
            "6\ton",
            "7\tBon",
            "8\tjour",
            "9\t▁Bonjour",
            "10\téàç",
            "12\t你好",  # 故意保留 id=11 空洞，测空槽处理
            "13\tfra_Latn",
            "14\tzho_Hans",
            "15\t😀",
        ]
        merges_lines = [
            "B on",
            "▁ Bon",
            "unknown_left on",  # 词表外符号应被跳过
            "éàç 你好",
        ]
        meta_lines = [
            "unk=3",
            "bos=0",
            "eos=2",
            "pad=1",
        ]
        with open(os.path.join(nllb_dir, "nllb_vocab.txt"), "w", encoding="utf-8", newline="\n") as f:
            f.write(newline.join(vocab_lines) + newline)
        with open(os.path.join(nllb_dir, "nllb_merges.txt"), "w", encoding="utf-8", newline="\n") as f:
            f.write(newline.join(merges_lines) + newline)
        with open(os.path.join(nllb_dir, "nllb_meta.txt"), "w", encoding="utf-8", newline="\n") as f:
            f.write(newline.join(meta_lines) + newline)

        nllb_bin = export_nllb(nllb_dir, None, verify=True)
        with open(nllb_bin, "rb") as f:
            nllb_raw = f.read()
        r_pieces, r_merges, r_unk, r_bos, r_eos, r_pad = decode_nllb_bin(nllb_raw)
        assert len(r_pieces) == 16
        assert r_pieces[11] == ""
        assert r_pieces[12] == "你好"
        assert r_pieces[15] == "😀"
        assert r_merges == [(5, 6), (4, 7), (10, 12)]
        assert (r_unk, r_bos, r_eos, r_pad) == (3, 0, 2, 1)

        # 2. Synthetic SPM sample (两套 ID 空间 + -1 语义 + 负 bos/pad + 多字节 UTF-8)
        spm_json_path = os.path.join(tmp, "sample.spm.json")
        spm_blob = {
            "size": 6,
            "n_vocab": 59514,
            "unk": 1,
            "bos": -1,
            "eos": 0,
            "pad": 59513,
            "add_dummy_prefix": True,
            "remove_extra_whitespaces": True,
            "escape_whitespace": True,
            "pieces": [
                {"p": "<unk>", "s": 0.0, "v": 1},
                {"p": "<s>", "s": 0.0, "v": -1},  # -1 必须严格保留，绝不回落为下标 1
                {"p": "</s>", "s": 0.0, "v": 0},
                {"p": "▁Bonjour", "s": -7.2345, "v": 8703},
                {"p": "▁médecin", "s": -9.8765, "v": 15738},
                {"p": "|", "s": -12.5, "v": -1},
            ],
        }
        with open(spm_json_path, "w", encoding="utf-8") as f:
            json.dump(spm_blob, f, ensure_ascii=False)

        spm_bin = export_spm(spm_json_path, None, verify=True)
        assert spm_bin == os.path.join(tmp, "sample.spm.bin")
        with open(spm_bin, "rb") as f:
            spm_raw = f.read()
        s_pieces, s_scores, s_vids, s_nv, s_unk, s_bos, s_eos, s_pad = decode_spm_bin(spm_raw)
        assert s_pieces == ["<unk>", "<s>", "</s>", "▁Bonjour", "▁médecin", "|"]
        assert s_vids == [1, -1, 0, 8703, 15738, -1]
        assert (s_nv, s_unk, s_bos, s_eos, s_pad) == (59514, 1, -1, 0, 59513)
        assert abs(s_scores[3] - (-7.2345)) < 1e-6

        # 3. Corruption / validation checks
        bad_magic = b"XXXX" + nllb_raw[4:]
        for label, fn, arg in (
            ("bad_magic", decode_nllb_bin, bad_magic),
            ("truncated", decode_spm_bin, spm_raw[:-1]),
            ("trailing_garbage", decode_spm_bin, spm_raw + b"\x00"),
        ):
            failed = False
            try:
                fn(arg)
            except ValueError:
                failed = True
            if not failed:
                raise AssertionError(f"expected ValueError for {label}")

    print("[SELF-TEST] All NLLB & SPM export + roundtrip verification checks passed!")


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Export NLLB / Marian SPM tokenizers to compact Little-Endian binary format."
    )
    parser.add_argument("--nllb-dir", help="Directory containing nllb_vocab.txt, nllb_merges.txt, [nllb_meta.txt]")
    parser.add_argument("--spm-json", help="Path to *.spm.json or spm_*.json")
    parser.add_argument("--out", help="Explicit output .bin path (only with a single input)")
    parser.add_argument("--verify", action="store_true", help="Read back and verify every entry after export")
    parser.add_argument("--self-test", action="store_true", help="Run built-in synthetic export & verify self-test")

    args = parser.parse_args(argv)
    if args.self_test:
        run_self_test()
        if not args.nllb_dir and not args.spm_json:
            return 0

    if not args.nllb_dir and not args.spm_json:
        parser.error("must specify --nllb-dir, --spm-json, or --self-test")
    if args.out and args.nllb_dir and args.spm_json:
        parser.error("--out cannot be used when both --nllb-dir and --spm-json are provided")

    if args.nllb_dir:
        export_nllb(args.nllb_dir, args.out, args.verify)
    if args.spm_json:
        export_spm(args.spm_json, args.out, args.verify)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
