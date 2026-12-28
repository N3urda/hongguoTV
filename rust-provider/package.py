#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Build and sign the same Wasm provider package for Android and desktop."""

import argparse
import os
from pathlib import Path
import struct
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parent
MAX_SIZE = 2 * 1024 * 1024


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--revision", type=int, required=True)
    parser.add_argument("--signing-key", type=Path, required=True, help="Ed25519 PEM file")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if not 1 <= args.revision <= 2**63 - 1:
        parser.error("revision must be a positive signed 64-bit integer")
    if args.output.suffix != ".hgp":
        parser.error("output file must end in .hgp")
    signing_key = args.signing_key.resolve(strict=True)
    output = args.output.resolve()
    if output.exists():
        parser.error("refusing to replace an existing package")
    target = ROOT / "target"
    subprocess.run(
        [
            "cargo", "build", "--manifest-path", str(ROOT / "Cargo.toml"), "--locked",
            "--target-dir", str(target), "--release", "--target", "wasm32-unknown-unknown",
            "--features", "guest",
        ],
        check=True,
    )
    wasm = (target / "wasm32-unknown-unknown/release/hongguo_provider.wasm").read_bytes()
    payload = struct.pack("<8sIQ", b"HGPWASM1", 2, args.revision) + wasm
    if not wasm.startswith(b"\x00asm") or len(payload) + 64 > MAX_SIZE:
        parser.error("invalid Wasm artifact or package exceeds maximum size")
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as directory:
        signed = Path(directory) / "payload"
        signed.write_bytes(payload)
        signature = subprocess.check_output(
            ["openssl", "pkeyutl", "-sign", "-rawin", "-inkey", str(signing_key), "-in", str(signed)]
        )
        if len(signature) != 64:
            parser.error("expected a 64-byte Ed25519 signature")
        signed.write_bytes(payload + signature)
        os.link(signed, output)
    print(output)


if __name__ == "__main__":
    main()
