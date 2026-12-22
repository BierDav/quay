#!/usr/bin/env python3
"""Fills artifacts/feed with the CLR ports from the ci-* releases of the BierDav forks (needs gh), and writes
artifacts/missing-packages.props with the packages Quay needs that nobody has published yet. Also fetches the
TV host's sources, which have the tool that lists what NativeAOT must keep; with --tizen-host only those, with --app those and
what else the app in app/ needs.

DotKt has no stable binary interface, so only packages built with the DotKt version in global.json count, and of those
the newest of each. Prints a Markdown table of what it found.
"""
import hashlib
import io
import json
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.request
import zipfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
FEED = HERE / "artifacts" / "feed"
DOWNLOADS = HERE / "artifacts" / "feed-downloads"
REPOS = ["dotktx.compose", "dotktx.compose.tizen", "skiko", "ktor", "koin", "coil", "MaterialKolor", "haze"]
# Repositories whose packages come from one release that stays. The rolling release of dotktx.compose is published even when its
# tests fail, and keeps only the newest build.
PINNED = {"dotktx.compose": "ci-clr-compose-ui-88"}
# BierDav/dotktx.compose.tizen, branch clr/perf-scene: the TV host in C#, the library's C functions, the scene that draws Compose, and
# the tool that lists what NativeAOT must keep (AotRoots).
TIZEN_HOST = "e856f6b030090a898971dbae3199be477813e333"
# Mozilla's certificates, for a TV whose own the app can't read.
CERTIFICATES = ("https://curl.se/ca/cacert-2026-12-03.pem",
                "e356a5219f234da64b8589947e3a6f1ed9fc0906358c8d354d804bf3c0ff2f12")
# libskiko.so for x64 and for the TV, kept because skiko's own releases are rolling.
SKIKO_RELEASE = "https://github.com/BierDav/dotktx.compose.tizen/releases/download/ci-clr-skia-deps/"
SKIKO = {"linux-x64": "8fd4393ca34b13eaae5b66fa4db267b66125ad5cccfbfbaacb4773ad1e71b6ef",
         "linux-armel": "f1b20fd0207875c3a84bfdb1db68a70666a9e7a37c09be39a376de40d32ab3d5"}
# Tizen 9.0's own OpenSSL 3, for a TV without.
OPENSSL = ("https://download.tizen.org/releases/milestone/TIZEN/Tizen-9.0/Tizen-9.0-Base/latest/repos/standard/packages/armv7l/"
           "libopenssl3-3.0.13-1.6.armv7l.rpm", "0dccfcacfcf86821f1d34bd59f5f80107ff6c124bd12a08b28a063ba6d91c90e")
SDK = json.loads((HERE / "global.json").read_text())["msbuild-sdks"]["DotKt.Sdk"]

# The version in SQLitePCLRaw's package (QuaySqliteVersion), whose library for the TV's processor calls the kernel's ARMv5 helpers.
SQLITE = ("https://sqlite.org/2026/sqlite-amalgamation-3540000.zip", "68e913b0fe8ec6b4e5f391c594a28872884e80d6cd042a1e50c957be46b5aa4d")


def gh(*args):
    for wait in (5, 20, None):
        result = subprocess.run(["gh", *args], capture_output=True, text=True)
        if result.returncode == 0:
            return result.stdout
        print(f"gh {' '.join(args)}: {result.stderr.strip()}", file=sys.stderr)
        if wait:
            time.sleep(wait)
    sys.exit("GitHub did not deliver the ports")


def assets(repo):
    """(download address, asset name, upload time) of every package in the repository's ci-* releases, or its pinned one."""
    found = []
    for release in json.loads(gh("api", f"repos/BierDav/{repo}/releases?per_page=100")):
        if release["tag_name"] == PINNED.get(repo, release["tag_name"]) and release["tag_name"].startswith("ci-"):
            found += [(a["browser_download_url"], a["name"], a["updated_at"]) for a in release["assets"]
                      if a["name"].endswith(".nupkg")]
    return sorted(found, key=lambda a: a[2], reverse=True)


def download(url, target):
    """Not through gh: a hundred packages in every CI job used up the hourly limit of GitHub's API."""
    target.parent.mkdir(parents=True, exist_ok=True)
    part = target.with_name(target.name + ".part")
    for wait in (5, 20, None):
        try:
            with urllib.request.urlopen(url, timeout=60) as response:
                part.write_bytes(response.read())
            part.replace(target)
            return
        except OSError as e:
            print(f"{url}: {e}", file=sys.stderr)
            if wait:
                time.sleep(wait)
    sys.exit("GitHub did not deliver the ports")


def built_with(package):
    """The DotKt version [package] was built with, None for one without Kotlin code, such as a compiler plugin."""
    with zipfile.ZipFile(package) as z:
        nuspec = next(n for n in z.namelist() if n.endswith(".nuspec"))
        match = re.search(r'id="DotKt\.Stdlib" version="\[?([^"\],]+)', z.read(nuspec).decode())
    return match and match.group(1)


def fetch(repo):
    rows, seen = [], set()
    for url, name, _ in assets(repo):
        package_id = re.match(r"(.+?)\.\d+\.\d+\.\d+", name).group(1)
        if package_id in seen:
            continue
        target = DOWNLOADS / repo / name
        if not target.exists():
            download(url, target)
        sdk = built_with(target)
        if sdk in (None, SDK):
            seen.add(package_id)
            (FEED / name).write_bytes(target.read_bytes())
        rows.append((repo, name, sdk or "none", "yes" if sdk in (None, SDK) else "no"))
        if sdk not in (None, SDK):
            # Older builds of the same package were made with an older SDK still.
            seen.add(package_id)
    return rows


def on_dotkt_feed(package_id):
    url = f"https://dotkt.utatane.dev/nuget/flat/{package_id.lower()}/index.json"
    try:
        # The feed refuses unknown user agents.
        urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "NuGet Client V3/6.12.0"}), timeout=30)
        return True
    except OSError:
        return False


def checked(url, sha256):
    with tempfile.TemporaryDirectory() as folder:
        file = Path(folder) / "file"
        download(url, file)
        data = file.read_bytes()
    if hashlib.sha256(data).hexdigest() != sha256:
        sys.exit(f"{url} has changed")
    return data


def fetch_tizen_host():
    """The sources at TIZEN_HOST, in artifacts/tizen-host. The commit's hash is what the archive is checked by, in its folder's name."""
    target = HERE / "artifacts" / "tizen-host"
    done = target / "commit.txt"
    if done.exists() and done.read_text() == TIZEN_HOST:
        return
    shutil.rmtree(target, ignore_errors=True)
    with tempfile.TemporaryDirectory(dir=target.parent) as folder:
        archive = Path(folder) / "host.tar.gz"
        download(f"https://github.com/BierDav/dotktx.compose.tizen/archive/{TIZEN_HOST}.tar.gz", archive)
        with tarfile.open(archive) as tar:
            tar.extractall(folder, filter="data")
        (Path(folder) / f"dotktx.compose.tizen-{TIZEN_HOST}").rename(target)
    done.write_text(TIZEN_HOST)


def unpacked(package, name):
    return subprocess.run(["bsdtar", "-xOf", "-", name], input=package, stdout=subprocess.PIPE, check=True).stdout


def fetch_app():
    """What only the app needs (app/): libskiko.so, SQLite's source, OpenSSL for the TV and the certificates. Needs bsdtar (libarchive)."""
    tls = HERE / "artifacts" / "tls"
    tls.mkdir(parents=True, exist_ok=True)
    (tls / "cacert.pem").write_bytes(checked(*CERTIFICATES))
    for rid, sha256 in SKIKO.items():
        folder = HERE / "artifacts" / "skiko" / rid
        folder.mkdir(parents=True, exist_ok=True)
        (folder / "libskiko.so").write_bytes(checked(f"{SKIKO_RELEASE}libskiko-{rid}.so", sha256))
    with zipfile.ZipFile(io.BytesIO(checked(*SQLITE))) as z:
        (HERE / "artifacts" / "sqlite3.c").write_bytes(z.read(next(n for n in z.namelist() if n.endswith("/sqlite3.c"))))
    package = checked(*OPENSSL)
    for name in ("crypto", "ssl"):
        # bsdtar reads RPM packages. The names are for library/SceneFactory.cs, which prefers the TV's own.
        (tls / f"libquay-{name}.so").write_bytes(unpacked(package, f"*/lib{name}.so.3*"))
    (tls / "openssl-license.txt").write_bytes(unpacked(package, "*/LICENSE.txt"))


# NuGet.config names it.
FEED.mkdir(parents=True, exist_ok=True)
fetch_tizen_host()
if sys.argv[1:] == ["--tizen-host"]:
    sys.exit()
if sys.argv[1:] == ["--app"]:
    fetch_app()
    sys.exit()
for old in FEED.glob("*.nupkg"):
    old.unlink()
with ThreadPoolExecutor(8) as pool:
    print(f"| Repository | Package | Built with DotKt | Used (needs {SDK}) |\n|---|---|---|---|")
    for rows in pool.map(fetch, REPOS):
        for row in rows:
            print("| " + " | ".join(row) + " |")
    wanted = re.findall(r'<QuayClrPackage Include="([^"]+)"', (HERE / "Directory.Build.props").read_text())
    have = {re.match(r"(.+?)\.\d+\.\d+\.\d+", p.name).group(1).lower() for p in FEED.glob("*.nupkg")}
    rest = [p for p in wanted if p.lower() not in have]
    missing = [p for p, there in zip(rest, pool.map(on_dotkt_feed, rest)) if not there]
(HERE / "artifacts" / "missing-packages.props").write_text(
    "<Project>\n  <ItemGroup>\n" + "".join(f'    <QuayClrPackage Remove="{p}" />\n' for p in missing)
    + "  </ItemGroup>\n</Project>\n")
print(f"\n{len(missing)} of {len(wanted)} packages missing: {', '.join(missing) or 'none'}")
