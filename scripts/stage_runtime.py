#!/usr/bin/env python3
"""Stage the embedded CPython runtime into the Android app module.

Downloads the official python.org Android release for each requested ABI, verifies its SHA-256
against a pinned value, and lays the pieces out the way PocketHost expects:

  * Interpreter shared objects  -> app/src/main/jniLibs/<abi>/           (extracted to
    nativeLibraryDir at install time; the launcher execs from there and dlopens libpython there)
  * Trimmed standard library    -> app/src/main/assets/python/python-<abi>.phz  (a zip, extracted
    to app-private storage on first run; includes lib-dynload extension modules and pip)
  * A manifest                  -> app/src/main/assets/python/runtime.json

This keeps large binary artifacts out of source control (see .gitignore). Staging is deterministic:
entry order and timestamps come from the pinned archive, so re-running the script with the same
Python version (and therefore the same zlib) produces byte-identical output.

Usage:
  python scripts/stage_runtime.py --abis x86_64,arm64-v8a
"""
from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import sys
import tarfile
import time
import urllib.request
import zipfile

PYTHON_VERSION = "3.14.10"

# ABI (Android) -> (python build triple, pinned sha256 of the tar.gz)
ABI_INFO = {
    "x86_64": (
        "x86_64-linux-android",
        "6ebda1fc3f28efc5861cad397254e8ce5d81ba4f83a3cb6a0c124c3826a0e14c",
    ),
    "arm64-v8a": (
        "aarch64-linux-android",
        "423c80b957330cf0ebb92b9b20f2294c292144a441bdb0ceb8c69d14928e569b",
    ),
}

# Interpreter shared objects that must be executable from nativeLibraryDir.
JNILIBS = {
    "libpython3.14.so",
    "libpython3.so",
    "libcrypto_python.so",
    "libssl_python.so",
    "libsqlite3_python.so",
}

# Top-level standard-library directories we omit to keep the APK smaller. None of these are needed
# to run servers, bots, or workers; the test suite alone is ~33 MB.
STDLIB_EXCLUDE_TOP = {
    "test",
    "idlelib",
    "tkinter",
    "turtledemo",
}


def log(msg: str) -> None:
    print(f"[stage_runtime] {msg}", flush=True)


def download(url: str, dest: str) -> None:
    log(f"downloading {url}")
    req = urllib.request.Request(url, headers={"User-Agent": "pockethost-stage/1.0"})
    with urllib.request.urlopen(req, timeout=300) as resp, open(dest, "wb") as out:
        while True:
            chunk = resp.read(1 << 20)
            if not chunk:
                break
            out.write(chunk)


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def member_rel(name: str) -> str | None:
    """Normalise a tar member path to its path under the package prefix, or None."""
    n = name.lstrip("./")
    if n.startswith("prefix/"):
        return n[len("prefix/"):]
    return None


def is_excluded_stdlib(rel_under_py: str) -> bool:
    # rel_under_py is like "test/foo.py" or "os.py" or "lib-dynload/_ssl...so"
    parts = rel_under_py.split("/")
    if "__pycache__" in parts:
        return True
    top = parts[0]
    if top in STDLIB_EXCLUDE_TOP:
        return True
    joined2 = "/".join(parts[:2])
    if joined2 in STDLIB_EXCLUDE_TOP:
        return True
    return False


def stage_abi(abi: str, cache_dir: str, app_dir: str) -> dict:
    triple, pinned_sha = ABI_INFO[abi]
    tar_name = f"python-{PYTHON_VERSION}-{triple}.tar.gz"
    tar_path = os.path.join(cache_dir, tar_name)
    url = f"https://www.python.org/ftp/python/{PYTHON_VERSION}/{tar_name}"

    if not os.path.exists(tar_path):
        download(url, tar_path)
    actual = sha256_file(tar_path)
    if actual != pinned_sha:
        raise SystemExit(
            f"SHA-256 mismatch for {tar_name}\n  expected {pinned_sha}\n  actual   {actual}"
        )
    log(f"{abi}: verified {tar_name}")

    jnilibs_dir = os.path.join(app_dir, "src", "main", "jniLibs", abi)
    assets_dir = os.path.join(app_dir, "src", "main", "assets", "python")
    os.makedirs(jnilibs_dir, exist_ok=True)
    os.makedirs(assets_dir, exist_ok=True)

    asset_name = f"python-{abi}.phz"
    asset_path = os.path.join(assets_dir, asset_name)

    py_prefix = f"lib/python{PYTHON_VERSION.rsplit('.', 1)[0]}/"
    staged_libs: list[str] = []
    stdlib_count = 0

    with tarfile.open(tar_path, "r:gz") as tar, zipfile.ZipFile(
        asset_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6
    ) as zf:
        for member in tar:
            if member.issym() or member.islnk():
                continue
            rel = member_rel(member.name)
            if rel is None or not member.isfile():
                continue

            # Interpreter shared objects -> jniLibs.
            if rel.startswith("lib/") and "/" not in rel[len("lib/"):] and rel.rsplit("/", 1)[-1] in JNILIBS:
                name = rel.rsplit("/", 1)[-1]
                data = tar.extractfile(member).read()
                with open(os.path.join(jnilibs_dir, name), "wb") as f:
                    f.write(data)
                staged_libs.append(name)
                continue

            # Standard library (incl. lib-dynload, ensurepip) -> assets zip.
            if rel.startswith(py_prefix):
                under = rel[len(py_prefix):]
                if is_excluded_stdlib(under):
                    continue
                data = tar.extractfile(member).read()
                # Fixed metadata (the archive's own mtime, fixed permissions) for reproducibility.
                info = zipfile.ZipInfo(rel, date_time=max(time.gmtime(member.mtime)[:6], (1980, 1, 1, 0, 0, 0)))
                info.compress_type = zipfile.ZIP_DEFLATED
                info.external_attr = 0o644 << 16
                zf.writestr(info, data, compresslevel=6)
                stdlib_count += 1

    asset_sha = sha256_file(asset_path)
    log(f"{abi}: staged {len(staged_libs)} libs, {stdlib_count} stdlib files -> {asset_name} ({os.path.getsize(asset_path) // 1024} KiB)")
    return {
        "abi": abi,
        "triple": triple,
        "asset": asset_name,
        "assetSha256": asset_sha,
        "libs": sorted(staged_libs),
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Stage CPython for PocketHost")
    parser.add_argument("--abis", default="x86_64,arm64-v8a", help="comma-separated Android ABIs")
    parser.add_argument(
        "--cache",
        default=os.path.join(os.path.expanduser("~"), ".pockethost-build-cache"),
        help="download cache directory",
    )
    parser.add_argument(
        "--app-dir",
        default=os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "app"),
    )
    args = parser.parse_args()

    os.makedirs(args.cache, exist_ok=True)
    abis = [a.strip() for a in args.abis.split(",") if a.strip()]
    for abi in abis:
        if abi not in ABI_INFO:
            raise SystemExit(f"unknown abi '{abi}', known: {', '.join(ABI_INFO)}")

    entries = [stage_abi(abi, args.cache, args.app_dir) for abi in abis]

    manifest = {
        "pythonVersion": PYTHON_VERSION,
        "pythonMinor": PYTHON_VERSION.rsplit(".", 1)[0],
        "home": f"python-{PYTHON_VERSION}",
        "abis": entries,
    }
    assets_dir = os.path.join(args.app_dir, "src", "main", "assets", "python")
    with open(os.path.join(assets_dir, "runtime.json"), "w", encoding="utf-8") as f:
        json.dump(manifest, f, indent=2)
    log("wrote runtime.json")
    log("done")
    return 0


if __name__ == "__main__":
    sys.exit(main())
