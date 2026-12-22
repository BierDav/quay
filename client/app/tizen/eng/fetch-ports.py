#!/usr/bin/env python3
"""Fills artifacts/feed with the CLR ports from the ci-* releases of the BierDav forks (needs gh), and writes
artifacts/missing-packages.props with the packages Quay needs that nobody has published yet. Also fetches AotRoots, the
tool that lists what NativeAOT must keep; with --aot-roots only that.

DotKt has no stable binary interface, so only packages built with the DotKt version in global.json count, and of those
the newest of each. Prints a Markdown table of what it found.
"""
import json
import re
import subprocess
import sys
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
# In dotktx.compose.tizen, pull request 9 against branch clr/aot.
AOT_ROOTS = "de8a8f3f639a9a6c04cd8502b59fadbe74ff9cdd"
SDK = json.loads((HERE / "global.json").read_text())["msbuild-sdks"]["DotKt.Sdk"]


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


def fetch_aot_roots():
    target = HERE / "artifacts" / "AotRoots"
    target.mkdir(parents=True, exist_ok=True)
    for name in ("AotRoots.csproj", "Program.cs"):
        url = f"https://raw.githubusercontent.com/BierDav/dotktx.compose.tizen/{AOT_ROOTS}/samples/kotlin-hello/AotRoots/{name}"
        download(url, target / name)


fetch_aot_roots()
if sys.argv[1:] == ["--aot-roots"]:
    sys.exit()
FEED.mkdir(parents=True, exist_ok=True)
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
