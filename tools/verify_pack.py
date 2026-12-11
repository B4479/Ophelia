#!/usr/bin/env python3
"""校验声音包是否完整、可被 App 加载，并检查 meta 与 ref 特征尺寸是否自洽。

用法:
  python verify_pack.py models/voices/roxy
  python verify_pack.py 洛琪希.zip          # 直接校验待导入的压缩包
  python verify_pack.py models/voices/roxy --no-onnx   # 跳过 ONNX 实际加载

检查项:
  1. meta.properties 存在且可解析
  2. 4 个核心 onnx 存在且非空（v2pp 允许额外 prompt_encoder）
  3. ref/ 特征文件齐全，且字节数与 meta 记录的维度一致
  4. （可选）用 onnxruntime 逐个加载，确认可推理
  5. zip 模式：包内任意层级含 meta.properties 即可，其余按相对路径检查

退出码: 0 全部通过；1 有错误（每条都会打印）
"""
from __future__ import annotations

import argparse
import os
import sys
import zipfile
import tempfile
import shutil
import stat
from pathlib import Path

REQUIRED_ONNX = [
    "t2s_encoder_fp32.onnx",
    "t2s_first_stage_decoder_fp32.onnx",
    "t2s_stage_decoder_fp32.onnx",
    "vits_fp32.onnx",
]
REQUIRED_REF = ["ref/ref_seq.i64", "ref/ref_bert.f32", "ref/ssl.f32"]


def read_meta(path: str) -> dict:
    meta = {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            meta[k.strip()] = v.strip()
    return meta


def check_dir(root: str, check_onnx: bool) -> list[str]:
    errs: list[str] = []
    meta_path = os.path.join(root, "meta.properties")
    if not os.path.isfile(meta_path):
        return [f"缺少 meta.properties: {root}"]
    try:
        meta = read_meta(meta_path)
    except (OSError, UnicodeError) as exc:
        return [f"meta.properties 无法读取: {exc}"]

    for f in REQUIRED_ONNX:
        p = os.path.join(root, f)
        if not os.path.isfile(p) or os.path.getsize(p) == 0:
            errs.append(f"缺少或为空: {f}")

    vtype = meta.get("type", "v2")
    if vtype == "v2pp":
        for f in ("ref/ge.f32", "ref/ge_adv.f32"):
            p = os.path.join(root, f)
            if not os.path.isfile(p) or os.path.getsize(p) == 0:
                errs.append(f"v2pp 包缺少: {f}")
    else:
        p = os.path.join(root, "ref/ref_audio.f32")
        if not os.path.isfile(p) or os.path.getsize(p) == 0:
            errs.append("v2 包缺少: ref/ref_audio.f32")

    for f in REQUIRED_REF:
        p = os.path.join(root, f)
        if not os.path.isfile(p) or os.path.getsize(p) == 0:
            errs.append(f"缺少或为空: {f}")

    # 尺寸自洽
    try:
        seq_len = int(meta["ref_seq_len"])
        bert_dim = int(meta["ref_bert_dim"])
        ssl_len = int(meta["ssl_len"])
        if min(seq_len, bert_dim, ssl_len) <= 0:
            errs.append("特征维度必须为正整数")
        if vtype != "v2pp":
            audio_len = int(meta["ref_audio_len"])
            audio_path = os.path.join(root, "ref/ref_audio.f32")
            if audio_len <= 0 or (os.path.isfile(audio_path) and os.path.getsize(audio_path) != audio_len * 4):
                errs.append("ref_audio.f32 与 ref_audio_len 不一致")
        p = os.path.join(root, "ref/ref_seq.i64")
        if os.path.isfile(p) and os.path.getsize(p) != seq_len * 8:
            errs.append(f"ref_seq.i64 大小 {os.path.getsize(p)} != ref_seq_len({seq_len})*8")
        p = os.path.join(root, "ref/ref_bert.f32")
        if os.path.isfile(p) and os.path.getsize(p) != seq_len * bert_dim * 4:
            errs.append(f"ref_bert.f32 大小 {os.path.getsize(p)} != {seq_len}*{bert_dim}*4")
        p = os.path.join(root, "ref/ssl.f32")
        if os.path.isfile(p) and os.path.getsize(p) != 768 * ssl_len * 4:
            errs.append(f"ssl.f32 大小 {os.path.getsize(p)} != 768*{ssl_len}*4")
    except KeyError as e:
        errs.append(f"meta.properties 缺少字段: {e}")
    except ValueError as e:
        errs.append(f"meta.properties 字段不是数字: {e}")

    if check_onnx:
        try:
            import onnxruntime as ort
        except ImportError:
            errs.append("未安装 onnxruntime，无法完成 ONNX 检查；仅检查结构请显式使用 --no-onnx")
            ort = None
        if ort is not None:
            for f in REQUIRED_ONNX:
                p = os.path.join(root, f)
                if not os.path.isfile(p):
                    continue
                try:
                    sess = ort.InferenceSession(p, providers=["CPUExecutionProvider"])
                    _ = sess.get_inputs()
                except Exception as e:  # noqa: BLE001
                    errs.append(f"ONNX 加载失败 {f}: {e}")

    return errs


def check_zip(path: str, check_onnx: bool) -> list[str]:
    # ZIP 与目录使用同一套验收逻辑；解压前限制大小并拒绝危险路径。
    try:
        with zipfile.ZipFile(path) as archive, tempfile.TemporaryDirectory(prefix="voice-check-") as tmp:
            entries = archive.infolist()
            if len(entries) > 10000 or sum(e.file_size for e in entries) > 8 * 1024**3:
                return ["压缩包超过文件数或 8 GiB 解压限制"]
            root = Path(tmp).resolve()
            seen = set()
            metas = []
            for entry in entries:
                name = entry.filename.replace("\\", "/")
                dest = (root / name).resolve()
                if dest == root or root not in dest.parents or name.startswith("/") or ":" in name:
                    return [f"不安全的压缩包路径: {name}"]
                if stat.S_ISLNK(entry.external_attr >> 16):
                    return [f"不支持符号链接: {name}"]
                if str(dest).casefold() in seen:
                    return [f"重复的压缩包路径: {name}"]
                seen.add(str(dest).casefold())
                if entry.is_dir():
                    dest.mkdir(parents=True, exist_ok=True)
                    continue
                dest.parent.mkdir(parents=True, exist_ok=True)
                with archive.open(entry) as source, dest.open("wb") as target:
                    shutil.copyfileobj(source, target, 1024 * 1024)
                if dest.name == "meta.properties":
                    metas.append(dest.parent)
            if len(metas) != 1:
                return ["压缩包必须包含且只包含一个 meta.properties"]
            return check_dir(str(metas[0]), check_onnx)
    except (OSError, ValueError, zipfile.BadZipFile, RuntimeError) as exc:
        return [f"压缩包校验失败: {exc}"]


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="校验声音包（目录或 zip）")
    ap.add_argument("path", help="声音包目录或 zip 文件")
    ap.add_argument("--no-onnx", action="store_true", help="跳过 onnxruntime 加载检查")
    args = ap.parse_args(argv)

    check_onnx = not args.no_onnx
    if os.path.isdir(args.path):
        errs = check_dir(args.path, check_onnx)
    elif os.path.isfile(args.path):
        errs = check_zip(args.path, check_onnx)
    else:
        print(f"路径不存在: {args.path}")
        return 1

    if errs:
        print(f"FAIL {len(errs)} 项问题：")
        for e in errs:
            print("  -", e)
        return 1

    print(f"OK {args.path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
