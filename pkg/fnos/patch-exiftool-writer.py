#!/usr/bin/env python3
"""Patch exiftool Writer.pl: skip chmod so fnOS trimacl parent ACL inheritance is preserved."""
import sys
from pathlib import Path

OLD = (
    "    if (defined $mode and not defined $self->GetNewValue('FilePermissions')) {\n"
    "        eval { chmod($mode & 07777, $dst) };\n"
    "    }"
)
NEW = (
    "    # Patched for fnOS trimacl: skip chmod to preserve parent Windows ACL inheritance\n"
    "    if (0 && defined $mode and not defined $self->GetNewValue('FilePermissions')) {\n"
    "        eval { chmod($mode & 07777, $dst) };\n"
    "    }"
)


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: patch-exiftool-writer.py <path-to-Writer.pl>", file=sys.stderr)
        return 2
    path = Path(sys.argv[1])
    if not path.is_file():
        print(f"error: file not found: {path}", file=sys.stderr)
        return 1
    src = path.read_text(encoding="utf-8")
    count = src.count(OLD)
    if count != 1:
        print(
            f"error: expected exactly 1 occurrence of the chmod block in {path}, found {count}",
            file=sys.stderr,
        )
        return 1
    updated = src.replace(OLD, NEW)
    if NEW not in updated:
        print(f"error: replacement not applied in {path}", file=sys.stderr)
        return 1
    path.write_text(updated, encoding="utf-8")
    print(f"patched: {path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
