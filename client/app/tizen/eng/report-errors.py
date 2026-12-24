#!/usr/bin/env python3
"""Summarises a `dotnet build` log of Quay.Tizen.ktproj as Markdown: first whether it compiled, and if not, why and with how
many errors; then which libraries the unresolved imports belong to, how many errors each module has, and the errors in files
whose imports all resolve, which are not caused by a missing library directly.

report-errors.py <build.log> <modules>; in GitHub Actions a failed build also becomes a warning on the run's page."""
import os
import re
import sys
from collections import Counter

# Longest prefix first where one contains another.
LIBRARIES = [
    ("io.ktor", "ktor"), ("kotlinx.io", "kotlinx-io"), ("kotlinx.datetime", "kotlinx-datetime"),
    ("kotlinx.serialization", "kotlinx.serialization"), ("kotlinx.coroutines", "kotlinx.coroutines"),
    ("androidx.room3", "Room"), ("androidx.paging", "Paging"), ("com.powersync", "PowerSync"), ("org.koin", "koin"),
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


# What stops the build although Quay's code is fine, by the message DotKt's tools give.
KNOWN = [
    ("cannot bind exact foreign star member", "a known DotKt bug: it mixes up the local variables of different files "
     "(docs/clr-notes.md), so any source change can cause this or make it go away"),
]


def failed(why):
    """The first thing in the summary, and an annotation: the job itself stays green for the modules that may fail."""
    print(f"\n> [!CAUTION]\n> **BUILD FAILED: Quay ({modules}) did not compile, and there is no assembly.** {why}")
    if os.environ.get("GITHUB_ACTIONS"):
        print(f"::warning title=Quay ({modules}) did not compile::{why.replace('`', '')}", file=sys.stderr)


log = open(sys.argv[1], encoding="utf-8", errors="replace").read()
modules = sys.argv[2]
errors = sorted({(m["file"], int(m["line"]), m["code"], m["text"]) for m in map(ERROR.match, log.splitlines()) if m})
if not errors:
    if "Build succeeded." in log:
        print(f"\n**Quay ({modules}) compiled**, without errors.")
        sys.exit()
    # DotKt's own steps print what is wrong without "error", and MSBuild adds only that they failed.
    step = re.compile(r"\s*(bir2cir|ilemit): (?!ref-reader|lowered|skipping)")
    steps = [line.strip() for line in log.splitlines() if step.match(line)]
    other = sorted({line.strip() for line in log.splitlines() if ": error" in line})
    cause = next((why for text, why in KNOWN if text in log), None)
    if steps:
        tool = steps[0].split(":")[0]
        why = f"1 error, in DotKt's `{tool}`, which stops at the first; none in the Kotlin code. "
        why += f"It is {cause}." if cause else "The error: " + steps[0].split(": ", 1)[1][:300]
    elif other:
        why = f"{len(other)} error{'s' * (len(other) != 1)}, none of them in the Kotlin code. The first: {other[0][:300]}"
    else:
        why = "The build was cut off before it gave an error."
    failed(why)
    if steps or other:
        print("\n```\n" + "\n".join((steps + other)[:20]) + "\n```")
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

files = len({e[0] for e in errors})
unresolved = sum(sum(names.values()) for names in missing.values())
failed(f"{len(errors)} error{'s' * (len(errors) != 1)} in the Kotlin code, in {files} file{'s' * (files != 1)}, "
       f"{unresolved} of them imports that don't resolve.")
if missing:
    print("\n### Imports that don't resolve, by library\n\n| Library | Imports | Files |\n|---|---|---|")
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
