#!/usr/bin/env python3
"""Repository publish & hygiene guard for VoxFigura-Android."""
from __future__ import annotations

import argparse
from pathlib import Path
import re
import subprocess
import sys

MAX_FILE_BYTES = 2 * 1024 * 1024  # 2 MiB
BLOCKED_EXTENSIONS = {
    ".onnx", ".onnx_data", ".pt", ".pth", ".ckpt", ".safetensors",
    ".so", ".dll", ".dylib", ".exe", ".vfpack", ".vfgz", ".apk", ".aab", ".apks",
    ".jks", ".keystore", ".p12", ".pfx", ".pem", ".crt", ".key", ".secret",
    ".pdf", ".mp4", ".mov", ".zip", ".7z", ".rar",
    ".wasm", ".bcmap", ".task", ".mp3", ".woff2",
    ".db", ".sqlite", ".sqlite3", ".xlsx",
}
BLOCKED_PREFIXES = (
    "app/src/main/assets/voxfigura/",
    "app/src/offlineFull/assets/voxfigura/",
    "core/design/src/main/res/font/",
    "fixtures/golden/binary/",
)
ALLOWED_FONT_FILES = {"core/design/src/main/res/font/ptb_ipa_plus.ttf"}
LOCAL_PATH_PATTERN = re.compile(r"(?:[A-Za-z]:[/\\]{1,2}Users[/\\]{1,2}|/Users/|/home/)[^\s\"'`]+")
LOCAL_PATH_ALLOW_FILES = {"AGENTS.md", "scripts/check_repo_guard.py"}
SECRET_PATTERNS = (
    re.compile(r"sk-[A-Za-z0-9]{20,}"),
    re.compile(r"ghp_[A-Za-z0-9]{30,}"),
    re.compile(r"AKIA[0-9A-Z]{16}"),
    re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----"),
)
FORBIDDEN_TERMS = (
    "窄式", "细式", "粗式",
    "声道镜", "声道透视", "侧脸剖面", "录音反演",
    "普通嗓音", "漏气声", "紧嗓", "松嗓", "挤嗓",
    "气泡音", "气耳语", "悄悄话", "粗糙声", "提喉嗓", "压喉嗓",
    "无声除阻",
)
FORBIDDEN_TERM_PATTERNS = (
    (re.compile(r"无除阻(?!脉冲)"), "无除阻（应改为「无闻除阻」，仅「无除阻脉冲」除外）"),
)
TERM_CHECK_EXTS = {".kt", ".xml", ".md", ".js", ".css", ".html"}
TERM_ALLOW_FILES = {"docs/TERMINOLOGY.md", "scripts/check_repo_guard.py"}
TEXT_EXTS = {".kt", ".kts", ".java", ".cpp", ".c", ".h", ".hpp", ".py", ".mjs", ".js", ".ts", ".css", ".html", ".md", ".json", ".yml", ".yaml", ".xml", ".toml", ".properties", ".txt"}


def list_files(repo: Path, check_all: bool) -> list[str]:
    if check_all:
        tracked = subprocess.check_output(
            ["git", "-C", str(repo), "ls-files"], text=True, encoding="utf-8"
        ).splitlines()
        untracked = subprocess.check_output(
            ["git", "-C", str(repo), "ls-files", "--others", "--exclude-standard"],
            text=True,
            encoding="utf-8",
        ).splitlines()
        return sorted(set(f for f in tracked + untracked if f))
    staged = subprocess.check_output(
        ["git", "-C", str(repo), "diff", "--cached", "--name-only", "--diff-filter=ACMR"],
        text=True,
        encoding="utf-8",
    ).splitlines()
    return sorted(set(f for f in staged if f))


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--all", action="store_true", help="Check all tracked and non-ignored files")
    args = parser.parse_args()

    repo = Path(__file__).resolve().parent.parent
    files = list_files(repo, args.all)
    violations: list[str] = []

    for rel in files:
        norm = rel.replace("\\", "/")
        path = repo / rel
        if not path.is_file():
            continue

        if norm not in ALLOWED_FONT_FILES and any(norm.startswith(prefix) for prefix in BLOCKED_PREFIXES):
            violations.append(f"[SYNCED_ASSET] {norm} must not be committed to git")

        ext = path.suffix.lower()
        if ext in BLOCKED_EXTENSIONS:
            violations.append(f"[BLOCKED_EXT] {norm} ({ext})")

        size = path.stat().st_size
        if size > MAX_FILE_BYTES:
            violations.append(f"[TOO_LARGE] {norm} is {size} bytes (> {MAX_FILE_BYTES})")

        if ext in TEXT_EXTS and norm != "scripts/check_repo_guard.py":
            try:
                text = path.read_text(encoding="utf-8")
            except UnicodeDecodeError:
                continue
            for pat in SECRET_PATTERNS:
                if pat.search(text):
                    violations.append(f"[SECRET_MATCH] {norm} matched {pat.pattern}")
            if norm not in LOCAL_PATH_ALLOW_FILES:
                m = LOCAL_PATH_PATTERN.search(text)
                if m:
                    violations.append(f"[LOCAL_PATH] {norm} contains local machine path '{m.group(0)}'")
            if ext in TERM_CHECK_EXTS and norm not in TERM_ALLOW_FILES:
                for term in FORBIDDEN_TERMS:
                    if term in text:
                        violations.append(f"[FORBIDDEN_TERM] {norm} contains non-standard term '{term}' (see docs/TERMINOLOGY.md)")
                for pat, label in FORBIDDEN_TERM_PATTERNS:
                    if pat.search(text):
                        violations.append(f"[FORBIDDEN_TERM] {norm} contains non-standard term '{label}' (see docs/TERMINOLOGY.md)")

    if violations:
        print("check_repo_guard FAILED:", file=sys.stderr)
        for v in violations:
            print(f"  - {v}", file=sys.stderr)
        return 1

    print(f"check_repo_guard OK ({len(files)} files checked)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
