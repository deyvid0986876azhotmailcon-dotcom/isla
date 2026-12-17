#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Isla: each native method of the app has its implementation in app/jni, under this package's
# name. A method added upstream keeps iDroid's name there, and the app then ends as it starts.
import pathlib, re, sys

root = pathlib.Path(__file__).resolve().parents[2]
code = "\n".join(p.read_text() for p in sorted((root / "app/jni").glob("*.c")))
have = set(re.findall(r"\bJava_([A-Za-z0-9_]+)\s*\(", code))
want = {}
for p in sorted((root / "app/src").rglob("*.java")):
    text = re.sub(r"/\*.*?\*/|//[^\n]*", "", p.read_text(), flags=re.S)
    package = re.search(r"^package ([\w.]+);", text, re.M).group(1)
    for name in re.findall(r"\bnative\s+[\w.\[\]<>]+\s+(\w+)\s*\(", text):
        want[f"{package}.{p.stem}.{name}".replace("_", "_1").replace(".", "_")] = f"{p.name}: {name}"
missing = [v for k, v in sorted(want.items()) if k not in have]
stale = sorted(have - set(want))
for m in missing: print("sin implementación:", m)
for s in stale: print("sin método en Java:", s)
print(len(want), "métodos nativos,", len(missing), "sin implementación,", len(stale), "sobrantes")
sys.exit(bool(missing or stale))
