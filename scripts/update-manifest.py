#!/usr/bin/env python3
"""Writes update.json for a release: the build's version and each APK's name, size and SHA-256.

The app's update check (app/src/main/java/dev/megaclient/update) reads it to decide whether a
release is newer than the installed build (by version code) and to verify the APK it downloads.
"""
import argparse
import hashlib
import json
import pathlib
import re

parser = argparse.ArgumentParser()
parser.add_argument("dist", type=pathlib.Path)
parser.add_argument("--version-code", type=int, required=True)
parser.add_argument("--version-name", required=True)
parser.add_argument("--channel", choices=["stable", "preview"], required=True)
parser.add_argument("--commit", required=True)
parser.add_argument("--notes", default="")
args = parser.parse_args()

apks = {}
for apk in sorted(args.dist.glob("*.apk")):
    # mega-client-<version>-<abi>.apk, where <abi> is an Android ABI or "universal".
    match = re.search(r"-(armeabi-v7a|arm64-v8a|x86_64|x86|universal)\.apk$", apk.name)
    if not match:
        raise SystemExit(f"Can't tell the ABI of {apk.name}")
    data = apk.read_bytes()
    apks[match.group(1)] = {
        "file": apk.name,
        "size": len(data),
        "sha256": hashlib.sha256(data).hexdigest(),
    }
if not apks:
    raise SystemExit(f"No APKs in {args.dist}")

print(json.dumps({
    "versionCode": args.version_code,
    "versionName": args.version_name,
    "channel": args.channel,
    "commit": args.commit,
    "notes": args.notes,
    "apks": apks,
}, indent=2))
