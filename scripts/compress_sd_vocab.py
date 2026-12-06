#!/usr/bin/env python3
"""Compress CLIP and Qwen2 BPE merge tables from stable-diffusion.cpp at build time."""

import re
import sys
import zlib
from pathlib import Path


def extract_bytes(header_path: Path) -> bytes:
    text = header_path.read_text(encoding="utf-8")
    body = text.split("{", 1)[1].rsplit("}", 1)[0]
    nums = [int(tok, 0) for tok in re.findall(r"0x[0-9a-fA-F]+|\b\d+\b", body)]
    return bytes(nums)


def format_array(name: str, raw: bytes) -> str:
    comp = zlib.compress(raw, 9)
    lines = [
        f"static constexpr size_t {name}_raw_size = {len(raw)};",
        f"static constexpr size_t {name}_z_size = {len(comp)};",
        f"static const unsigned char {name}_z[{len(comp)}] = {{",
    ]
    for i in range(0, len(comp), 20):
        chunk = ",".join(str(b) for b in comp[i : i + 20])
        lines.append(f"  {chunk},")
    lines.append("};")
    return "\n".join(lines)


def main() -> int:
    if len(sys.argv) != 3:
        print("Usage: compress_sd_vocab.py <vocab_dir> <out_header>", file=sys.stderr)
        return 2
    vocab_dir = Path(sys.argv[1])
    out_header = Path(sys.argv[2])
    clip_raw = extract_bytes(vocab_dir / "clip_merges.hpp")
    qwen_raw = extract_bytes(vocab_dir / "qwen_merges.hpp")
    content = "\n\n".join([
        "#pragma once",
        "#include <cstddef>",
        format_array("clip_merges", clip_raw),
        format_array("qwen2_merges", qwen_raw),
        "",
    ])
    out_header.parent.mkdir(parents=True, exist_ok=True)
    if out_header.exists() and out_header.read_text(encoding="utf-8") == content:
        return 0
    out_header.write_text(content, encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
