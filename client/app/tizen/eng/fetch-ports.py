#!/usr/bin/env python3
"""Fills artifacts/feed with DotKt and the CLR ports from the ci-* releases of the BierDav forks (needs gh), and writes
artifacts/missing-packages.props with the packages Quay needs that nobody has published yet. Also fetches the
TV host's sources, which have the tool that lists what NativeAOT must keep, and SQLite with PowerSync's extension for native
programs. --sdk: only DotKt. --tizen-host: DotKt, those sources and SQLite. --app: these and what else the app in app/ needs.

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
# Repositories whose packages come from these releases only, and of them from the build that a name ends in. The rolling release of
# dotktx.compose is published even when its tests fail, and keeps only the newest build.
PINNED = {"dotktx.compose": {"ci-clr-compose-ui-94": "", "ci-clr-room": "-bierdav.2"}}
# BierDav/dotktx.compose.tizen, branch t3/own-gc-signal on clr/scene-v3: the TV host in C#, the library's C functions and the scene that draws Compose.
TIZEN_HOST = "0e3d221d45603e499d7e90a12b49f860e1438c4c"
# The same, branch clr/aotroots-constructors: the tool that lists what NativeAOT must keep. Used until the branch above has it.
AOT_ROOTS = "9c15b8bb5004f76f75e7184e3796375952db73f0"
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
# PowerSync's core extension as static libraries (Apache 2.0), in the version that its Kotlin SDK pins (eng/PowerSyncCore.targets).
POWERSYNC = ("https://github.com/powersync-ja/powersync-sqlite-core/releases/download/v0.5.5/static_libs.zip",
             "f28c7dc641ac13a6085918a885e545b84dd1ecd013fa8d45ae41026070fe0c0f")
POWERSYNC_NAMES = {"linux-x64": "x64.linux", "linux-arm64": "aarch64.linux", "osx-arm64": "aarch64.macos", "osx-x64": "x64.macos"}
# The same sources, built for the TV: PowerSync's own library for ARMv7 has the hard-float calling convention.
POWERSYNC_ARMEL = ("https://github.com/BierDav/powersync-sqlite-core/releases/download/ci-armel-0.5.5-1/libpowersync_armv7-softfloat.linux.a",
                   "068894c8c56a725922047a4cad9eb93e1b21da17ed1ae7f1e262e91d531e9fd2")
# Which whoever passes the app on has to pass on as well.
POWERSYNC_LICENSE = [("https://github.com/BierDav/powersync-sqlite-core/releases/download/ci-armel-0.5.5-1/NOTICE",
                      "028e51bfcfd35acea0dac4598d9d83af3234d9a0e29d0c057c979e7e3e2c284c"),
                     ("https://github.com/BierDav/powersync-sqlite-core/releases/download/ci-armel-0.5.5-1/LICENSE",
                      "809fa1ed21450f59827d1e9aec720bbc4b687434fa22283c6cb5dd82a47ab9c0")]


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
    """(download address, asset name, upload time) of every package in the repository's ci-* releases, or its pinned ones."""
    found = []
    for release in json.loads(gh("api", f"repos/BierDav/{repo}/releases?per_page=100")):
        build = PINNED[repo].get(release["tag_name"]) if repo in PINNED else ""
        if build is not None and release["tag_name"].startswith("ci-"):
            found += [(a["browser_download_url"], a["name"], a["updated_at"]) for a in release["assets"]
                      if a["name"].endswith(f"{build}.nupkg")]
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


def fetch_sdk():
    """DotKt with its fixes, and tmyt's libraries built with it. All packages of one build end in its number."""
    build = SDK[SDK.index("-"):]
    for url, name, _ in assets("dotkt"):
        if name.endswith(f"{build}.nupkg"):
            target = DOWNLOADS / "dotkt" / name
            if not target.exists():
                download(url, target)
            (FEED / name).write_bytes(target.read_bytes())


def fetch(repo):
    rows, seen, shown = [], set(), set()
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
        # Else on to an older build: the ports are also published for the next SDK, before this build moves to it.
        if package_id in seen or package_id not in shown:
            rows.append((repo, name, sdk or "none", "yes" if sdk in (None, SDK) else "no"))
        shown.add(package_id)
    return rows


def checked(url, sha256):
    with tempfile.TemporaryDirectory() as folder:
        file = Path(folder) / "file"
        download(url, file)
        data = file.read_bytes()
    if hashlib.sha256(data).hexdigest() != sha256:
        sys.exit(f"{url} has changed")
    return data


def fetch_tizen_host():
    """The sources at TIZEN_HOST and AOT_ROOTS, in artifacts/. The commit's hash is what an archive is checked by, in its folder's name."""
    for name, commit in (("tizen-host", TIZEN_HOST), ("aot-roots", AOT_ROOTS)):
        target = HERE / "artifacts" / name
        done = target / "commit.txt"
        if done.exists() and done.read_text() == commit:
            continue
        shutil.rmtree(target, ignore_errors=True)
        with tempfile.TemporaryDirectory(dir=target.parent) as folder:
            archive = Path(folder) / "host.tar.gz"
            download(f"https://github.com/BierDav/dotktx.compose.tizen/archive/{commit}.tar.gz", archive)
            with tarfile.open(archive) as tar:
                tar.extractall(folder, filter="data")
            (Path(folder) / f"dotktx.compose.tizen-{commit}").rename(target)
        done.write_text(commit)


def fetch_sqlite():
    """What eng/Sqlite.targets compiles and links, in artifacts/sqlite."""
    target = HERE / "artifacts" / "sqlite"
    done = target / "sources.txt"
    sources = "\n".join(sha256 for _, sha256 in (SQLITE, POWERSYNC, POWERSYNC_ARMEL))
    if done.exists() and done.read_text() == sources:
        return
    target.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(io.BytesIO(checked(*SQLITE))) as z:
        (target / "sqlite3.c").write_bytes(z.read(next(n for n in z.namelist() if n.endswith("/sqlite3.c"))))
    with zipfile.ZipFile(io.BytesIO(checked(*POWERSYNC))) as z:
        for rid, name in POWERSYNC_NAMES.items():
            (target / f"powersync-{rid}.a").write_bytes(z.read(next(n for n in z.namelist() if n.endswith(f"libpowersync_{name}.a"))))
    (target / "powersync-linux-armel.a").write_bytes(checked(*POWERSYNC_ARMEL))
    done.write_text(sources)


def unpacked(package, name):
    return subprocess.run(["bsdtar", "-xOf", "-", name], input=package, stdout=subprocess.PIPE, check=True).stdout


def fetch_app():
    """What only the app needs (app/): libskiko.so, OpenSSL for the TV, the certificates and licences. Needs bsdtar (libarchive)."""
    tls = HERE / "artifacts" / "tls"
    tls.mkdir(parents=True, exist_ok=True)
    (tls / "cacert.pem").write_bytes(checked(*CERTIFICATES))
    for rid, sha256 in SKIKO.items():
        folder = HERE / "artifacts" / "skiko" / rid
        folder.mkdir(parents=True, exist_ok=True)
        (folder / "libskiko.so").write_bytes(checked(f"{SKIKO_RELEASE}libskiko-{rid}.so", sha256))
    package = checked(*OPENSSL)
    for name in ("crypto", "ssl"):
        # bsdtar reads RPM packages. The names are for library/SceneFactory.cs, which prefers the TV's own.
        (tls / f"libquay-{name}.so").write_bytes(unpacked(package, f"*/lib{name}.so.3*"))
    (tls / "openssl-license.txt").write_bytes(unpacked(package, "*/LICENSE.txt"))
    licenses = HERE / "artifacts" / "licenses"
    licenses.mkdir(parents=True, exist_ok=True)
    (licenses / "powersync-license.txt").write_bytes(b"\n".join(checked(*file) for file in POWERSYNC_LICENSE))


# NuGet.config names it.
FEED.mkdir(parents=True, exist_ok=True)
if not sys.argv[1:]:
    for old in FEED.glob("*.nupkg"):
        old.unlink()
fetch_sdk()
if sys.argv[1:] == ["--sdk"]:
    sys.exit()
fetch_tizen_host()
fetch_sqlite()
if sys.argv[1:] == ["--tizen-host"]:
    sys.exit()
if sys.argv[1:] == ["--app"]:
    fetch_app()
    sys.exit()
with ThreadPoolExecutor(8) as pool:
    print(f"| Repository | Package | Built with DotKt | Used (needs {SDK}) |\n|---|---|---|---|")
    for rows in pool.map(fetch, REPOS):
        for row in rows:
            print("| " + " | ".join(row) + " |")
    wanted = re.findall(r'<QuayClrPackage Include="([^"]+)"', (HERE / "Directory.Build.props").read_text())
    have = {re.match(r"(.+?)\.\d+\.\d+\.\d+", p.name).group(1).lower() for p in FEED.glob("*.nupkg")}
    missing = [p for p in wanted if p.lower() not in have]
(HERE / "artifacts" / "missing-packages.props").write_text(
    "<Project>\n  <ItemGroup>\n" + "".join(f'    <QuayClrPackage Remove="{p}" />\n' for p in missing)
    + "  </ItemGroup>\n</Project>\n")
print(f"\n{len(missing)} of {len(wanted)} packages missing: {', '.join(missing) or 'none'}")
