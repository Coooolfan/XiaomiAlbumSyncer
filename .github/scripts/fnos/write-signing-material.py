#!/usr/bin/env python3
"""从环境变量 FN_KEY / FN_CERT 写入 fnOS 签名材料，支持原样 PEM 或 base64 编码。"""
import base64
import os
import sys
from pathlib import Path

BEGIN_MARKER = "-----BEGIN "


def decode_material(name: str) -> bytes:
    value = os.environ.get(name, "")
    if not value.strip():
        print(f"::error::{name} 环境变量为空", file=sys.stderr)
        sys.exit(1)
    if BEGIN_MARKER not in value:
        try:
            decoded = base64.b64decode("".join(value.split()), validate=True).decode("utf-8")
        except Exception:
            print(f"::error::{name} 既不是 PEM 也不是合法的 base64", file=sys.stderr)
            sys.exit(1)
        value = decoded
    if BEGIN_MARKER not in value:
        print(f"::error::{name} 解码后仍不包含 PEM 头 {BEGIN_MARKER!r}", file=sys.stderr)
        sys.exit(1)
    return value.encode("utf-8")


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: write-signing-material.py <output-dir>", file=sys.stderr)
        return 2
    out_dir = Path(sys.argv[1])
    out_dir.mkdir(parents=True, exist_ok=True)
    for env_name, file_name in (("FN_KEY", "developer.key"), ("FN_CERT", "developer.crt")):
        material = decode_material(env_name)
        target = out_dir / file_name
        target.write_bytes(material)
        target.chmod(0o600)
    print(f"signing material written to {out_dir}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
