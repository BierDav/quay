#!/usr/bin/env python3
"""Summarises the compile errors in a `dotnet build` log of Quay.Tizen.ktproj as Markdown: which libraries the unresolved
imports belong to, how many errors each module has, and the errors in files whose imports all resolve, which are not
caused by a missing library directly."""
import os
import re
import sys
from collections import Counter

# Longest prefix first where one contains another.
LIBRARIES = [
    ("io.ktor", "ktor"), ("kotlinx.io", "kotlinx-io"), ("kotlinx.datetime", "kotlinx-datetime"),
    ("kotlinx.serialization", "kotlinx.serialization"), ("kotlinx.coroutines", "kotlinx.coroutines"),
    ("app.cash.sqldelight", "SQLDelight"), ("com.powersync", "PowerSync façade"), ("org.koin", "koin"),
    ("coil3", "coil"), ("dev.chrisbanes.haze", "haze"), ("dev.nucleusframework", "Nucleus media player"),
    ("com.materialkolor", "MaterialKolor"), ("androidx.lifecycle", "androidx.lifecycle"),
    ("androidx.navigation3", "androidx.navigation3"), ("androidx.navigationevent", "androidx.navigationevent"),
    ("androidx.savedstate", "androidx.savedstate"), ("androidx.compose.runtime", "Compose runtime"),
    ("androidx.compose.material3", "Compose Material 3"), ("androidx.compose.material.icons", "Compose Material icons"),
    ("androidx.compose.foundation", "Compose Foundation"), ("androidx.compose.animation", "Compose animation"),
    ("androidx.compose", "Compose UI"), ("org.jetbrains.compose.resources", "Compose resources"),
    ("kotlin.", "DotKt standard library"),
]
ERROR = re.compile(r"^(?P<file>\S.*?\.kt)\((?P<line>\d+),\d+\): error (?P<code>\w+): (?P<text>.*?)(?: \[[^\]]*\])?$")


def module(path):
    match = re.search(r"client/((?:core|ui)/\w+)/(src|build)/", path) or re.search(r"(clrMain|clrLib/\w+)/", path)
    if not match:
        return path
    return match.group(1) + (" (generated)" if match.lastindex > 1 and match.group(2) == "build" else "")


log = open(sys.argv[1], encoding="utf-8", errors="replace").read()
errors = sorted({(m["file"], int(m["line"]), m["code"], m["text"]) for m in map(ERROR.match, log.splitlines()) if m})
if not errors:
    # DotKt's own steps print what is wrong without "error", and MSBuild adds only that they failed.
    step = re.compile(r"\s*(bir2cir|ilemit): (?!ref-reader|lowered|skipping)")
    other = sorted({line.strip() for line in log.splitlines() if ": error" in line})
    if other:
        other = [line.strip() for line in log.splitlines() if step.match(line)] + other
    if other:
        print("\nThe build stopped for another reason than Kotlin errors:\n\n```\n" + "\n".join(other[:20]) + "\n```")
    else:
        print("\nNo errors.")
    sys.exit()

missing, broken = {}, set()
for path, line, code, text in errors:
    if code != "UNRESOLVED_IMPORT":
        continue
    if not os.path.exists(path):
        continue
    source = open(path, encoding="utf-8").read().splitlines()[line - 1]
    name = source.removeprefix("import ").split(" as ")[0].strip()
    library = next((label for prefix, label in LIBRARIES if name.startswith(prefix)), "other")
    missing.setdefault(library, Counter())[name] += 1
    broken.add(path)

print(f"\n{len(errors)} errors.\n\n### Imports that don't resolve, by library\n\n| Library | Imports | Files |\n|---|---|---|")
for library, names in sorted(missing.items(), key=lambda kv: -sum(kv[1].values())):
    print(f"| {library} | {len(names)} | {sum(names.values())} |")
print("\n### Errors by module\n\n| Module | Errors |\n|---|---|")
for name, count in Counter(module(e[0]) for e in errors).most_common():
    print(f"| {name} | {count} |")
rest = [e for e in errors if e[0] not in broken]
print(f"\n### {len(rest)} errors in files whose imports all resolve\n\n```")
for path, line, code, text in rest[:60]:
    print(f"{path.split('/client/')[-1]}:{line} {code}: {text[:200]}")
print("```")
