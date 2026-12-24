#!/usr/bin/env python3
"""Overlay an audited Kconfig fragment onto a generated full .config file."""

from __future__ import annotations

import argparse
import pathlib
import re


ASSIGNMENT = re.compile(r"^(CONFIG_[A-Za-z0-9_]+)=.*$")
DISABLED = re.compile(r"^# (CONFIG_[A-Za-z0-9_]+) is not set$")


def symbol(line: str) -> str | None:
    match = ASSIGNMENT.match(line) or DISABLED.match(line)
    return match.group(1) if match else None


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("base", type=pathlib.Path)
    parser.add_argument("fragment", type=pathlib.Path)
    args = parser.parse_args()

    base_lines = args.base.read_text(encoding="utf-8").splitlines()
    fragment_lines = args.fragment.read_text(encoding="utf-8").splitlines()

    overrides: dict[str, str] = {}
    for line in fragment_lines:
        current = symbol(line)
        if current is None:
            continue
        if current in overrides:
            raise SystemExit(f"duplicate fragment symbol: {current}")
        overrides[current] = line

    seen: set[str] = set()
    merged: list[str] = []
    for line in base_lines:
        current = symbol(line)
        if current in overrides:
            merged.append(overrides[current])
            seen.add(current)
        else:
            merged.append(line)

    missing = sorted(overrides.keys() - seen)
    if missing:
        raise SystemExit("fragment symbols missing from base config: " + ", ".join(missing))

    args.base.write_text("\n".join(merged) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
