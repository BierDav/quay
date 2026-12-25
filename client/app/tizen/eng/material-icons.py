#!/usr/bin/env python3
"""Puts the Material icons Quay uses into artifacts/material-icons, as the ImageVector sources Google generated.

material-icons-extended has over 11,000 icons; the TV build compiles only those the shared code imports. They come unchanged,
with their licence headers, from the source JARs on Maven Central of the version in gradle/libs.versions.toml. Fails when an
icon isn't there, or is imported in a way this script can't see.

The icons are Copyright The Android Open Source Project, under the Apache License 2.0. A package with them has to include
that licence.
"""
import hashlib
import re
import shutil
import sys
import time
import urllib.request
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
CLIENT = HERE.parent.parent
TARGET = HERE / "artifacts/material-icons"
JARS = HERE / "artifacts/maven-sources/jars"  # Shared with MavenSources.targets, and cached by CI.
# Google's mirror has the same files, for when Maven Central limits CI's shared addresses. The checksum decides.
MAVEN = ["https://repo1.maven.org/maven2", "https://maven-central.storage-download.googleapis.com/maven2"]
VERSION = "1.7.3"
SHA256 = {
    "material-icons-core": "B3F1BE7FDA4D13A6D938BB918275DDC143E9D6A2007727F284778480526F5F16",
    "material-icons-extended": "4E23237644F7DA35C391CC4C0263B95248605F499AB46F6D2C92D4FE48793D5A",
}
MODULES = ["core/player", "core/ui", "ui/shared", "ui/player"]
PACKAGE = "androidx.compose.material.icons"
ROOT = "commonMain/androidx/compose/material/icons/"


def download(file):
    """The file from the first repository that answers, or None."""
    for repository in MAVEN:
        try:
            return urllib.request.urlopen(f"{repository}/{file}", timeout=60).read()
        except OSError as error:
            print(f"{repository}/{file}: {error}", file=sys.stderr)
    return None


def jar(name):
    path = JARS / f"{SHA256[name]}.zip"
    if not path.exists():
        file = f"org/jetbrains/compose/material/{name}/{VERSION}/{name}-{VERSION}-sources.jar"
        for wait in (10, 30, 90, None):
            data = download(file)
            if data is not None:
                break
            if wait is None:
                sys.exit(f"{file} could not be downloaded")
            time.sleep(wait)
        if hashlib.sha256(data).hexdigest().upper() != SHA256[name]:
            sys.exit(f"{file} is not the file this script was written for")
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
    return zipfile.ZipFile(path)


def used():
    """Each imported icon ("rounded.Tv") and a file that imports it."""
    icons, problems = {}, []
    files = [f for m in MODULES for f in sorted((CLIENT / m / "src/commonMain/kotlin").rglob("*.kt"))]
    files += sorted((CLIENT / "ui/tv/src/main/kotlin").rglob("*.kt"))
    for file in files + sorted((HERE / "clrMain").rglob("*.kt")):
        for number, line in enumerate(file.read_text().splitlines(), 1):
            if PACKAGE not in line:
                continue
            match = re.fullmatch(rf"import {re.escape(PACKAGE)}\.(\w+(?:\.\w+)*)(?: as \w+)?", line.strip())
            if match is None:
                problems.append(f"{file.relative_to(CLIENT)}:{number}: import each icon by its name: {line.strip()}")
            elif match.group(1) != "Icons":
                icons.setdefault(match.group(1), file.relative_to(CLIENT))
    return icons, problems


pinned = re.search(r'^compose-material-icons = "(.+)"$', (CLIENT / "gradle/libs.versions.toml").read_text(), re.M).group(1)
if pinned != VERSION:
    sys.exit(f"Quay uses Material icons {pinned}. Update VERSION and SHA256 here, which are for {VERSION}")
icons, problems = used()
shutil.rmtree(TARGET, ignore_errors=True)
with jar("material-icons-core") as core, jar("material-icons-extended") as extended:
    sources = {name: archive for archive in (extended, core) for name in archive.namelist()}
    for icon, file in sorted({"Icons": None, **icons}.items()):
        name = f"{ROOT}{icon.replace('.', '/')}.kt"
        if name not in sources:
            problems.append(f"{file}: Material icons {VERSION} has no {icon}")
            continue
        source = sources[name].read(name).decode()
        if "Licensed under the Apache License" not in source:
            problems.append(f"{icon} has no licence header")
        target = TARGET / "src" / name.removeprefix(ROOT)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(source)
if problems:
    sys.exit("\n".join(problems))
# For tests/Icons: every icon by name.
imports = {icon: f"icon{i}" for i, icon in enumerate(sorted(icons))}
(TARGET / "all").mkdir()
(TARGET / "all/AllIcons.kt").write_text(
    "// Written by eng/material-icons.py.\n" + f"import {PACKAGE}.Icons\n"
    + "".join(f"import {PACKAGE}.{icon} as {alias}\n" for icon, alias in imports.items())
    + "\ninternal val allIcons = listOf(\n"
    + "".join('    "{}" to Icons.{}.{},\n'.format(
        icon, ".".join({"automirrored": "AutoMirrored", "twotone": "TwoTone"}.get(p, p.capitalize()) for p in icon.split(".")[:-1]), alias)
        for icon, alias in imports.items())
    + ")\n")
print(f"{len(icons)} Material icons {VERSION}")
