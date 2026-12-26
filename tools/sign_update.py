#!/usr/bin/env python3
"""Offline signing helper for update/update.json.

The signature is ECDSA P-256 / SHA-256 (DER) over the exact UTF-8 bytes of the
manifest file, written as base64 to a detached .sig file. The private key must
never be placed in the repository. Android verifies it with SHA256withECDSA.
"""
from __future__ import annotations

import argparse
import base64
import os
import sys
from pathlib import Path

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec


def keygen(path: Path) -> int:
    if path.exists():
        print(f"refusing to overwrite existing key: {path}", file=sys.stderr)
        return 2
    path.parent.mkdir(parents=True, exist_ok=True)
    key = ec.generate_private_key(ec.SECP256R1())
    pem = key.private_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PrivateFormat.PKCS8,
        encryption_algorithm=serialization.NoEncryption(),
    )
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_BINARY", 0)
    fd = os.open(path, flags, 0o600)
    try:
        os.write(fd, pem)
    finally:
        os.close(fd)
    pub = key.public_key().public_bytes(
        encoding=serialization.Encoding.DER,
        format=serialization.PublicFormat.SubjectPublicKeyInfo,
    )
    print("PUBLIC_KEY_BASE64=" + base64.b64encode(pub).decode("ascii"))
    print(f"private key written to restricted path: {path}")
    return 0


def sign(key_path: Path, manifest: Path, out: Path) -> int:
    key = serialization.load_pem_private_key(key_path.read_bytes(), password=None)
    if not isinstance(key, ec.EllipticCurvePrivateKey):
        print("key is not an EC private key", file=sys.stderr)
        return 2
    data = manifest.read_bytes()
    if not data:
        print("manifest is empty", file=sys.stderr)
        return 2
    signature = key.sign(data, ec.ECDSA(hashes.SHA256()))
    try:
        key.public_key().verify(signature, data, ec.ECDSA(hashes.SHA256()))
    except InvalidSignature:
        print("self-verification failed", file=sys.stderr)
        return 1
    out.write_text(base64.b64encode(signature).decode("ascii") + "\n", encoding="ascii")
    print(f"signed {len(data)} bytes -> {out}")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="command", required=True)
    kg = sub.add_parser("keygen")
    kg.add_argument("--key", required=True, type=Path)
    sg = sub.add_parser("sign")
    sg.add_argument("--key", required=True, type=Path)
    sg.add_argument("--manifest", required=True, type=Path)
    sg.add_argument("--out", required=True, type=Path)
    args = parser.parse_args()
    if args.command == "keygen":
        return keygen(args.key)
    return sign(args.key, args.manifest, args.out)


if __name__ == "__main__":
    raise SystemExit(main())
