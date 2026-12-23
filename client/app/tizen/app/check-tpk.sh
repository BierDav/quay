#!/usr/bin/env bash
# check-tpk.sh <TPK> [address]: it has all its parts, and no server's address and nothing else of whoever built it. With the
# address that its build was given, it must have that one, and may have paths of the computer that built it.
set -euo pipefail
tpk=$1; expected=${2:-}
files=$(unzip -l "$tpk"); echo "$files"
for f in bin/Quay.dll bin/DotKtX.Compose.Tizen.Scene.dll bin/DotKtX.Compose.Tizen.Player.dll bin/DotKtX.Compose.Tizen.Player.Core.dll \
    lib/libtvscene.so lib/libskiko.so lib/libquay-ssl.so lib/libquay-crypto.so res/openssl-license.txt res/powersync-license.txt shared/res/Quay.png tizen-manifest.xml; do
  grep -q " $f$" <<< "$files" || { echo "$f is missing"; exit 1; }
done
[ "$(grep -c '\.dll$' <<< "$files")" = 4 ] || { echo "other assemblies than expected"; exit 1; }
# A test build lets whoever reaches its port see the screen and press keys: never to be published.
! grep -Eq 'lib(testport|faults|count)\.so|test-video|res/clips/' <<< "$files" || { echo "this is a test build: it has files of the test port"; exit 1; }
folder=$(mktemp -d); trap 'rm -r "$folder"' EXIT
unzip -q "$tpk" -d "$folder"
python3 -I - "$folder/bin/Quay.dll" <<'P'
import sys
dll = open(sys.argv[1], "rb").read()
found = [t for t in ("TestPort", "TestServer", "X-Quay-Test", "test-port") if t.encode() in dll or t.encode("utf-16-le") in dll]
sys.exit(f"this is a test build: Quay.dll has {', '.join(found)}" if found else 0)
P
python3 -I - "$folder" "$expected" <<'P'
import re, sys
from pathlib import Path
folder, expected = Path(sys.argv[1]), re.sub(r":\d+$", "", sys.argv[2])
# .NET keeps strings as UTF-16, native code and metadata as UTF-8. NativeAOT may cut one into parts.
found = {}
for file in (p for p in folder.rglob("*") if p.is_file()):
    data = file.read_bytes()
    for text in (data.decode("latin-1"), data.decode("utf-16-le", "ignore"), data[1:].decode("utf-16-le", "ignore")):
        for address in re.findall(r"https?://[A-Za-z0-9.-]+|(?<![\w.-])/(?:home|Users)/[A-Za-z0-9._-]+", text):
            found.setdefault(address, set()).add(file.name)
known = Path("app/known-addresses.txt").read_text().split()
unknown = {a: sorted(f) for a, f in found.items() if a not in known and not (expected and (a[0] == "/" or expected.startswith(a)))}
for address, files in sorted(unknown.items()):
    print(f"unexpected: {address} in {', '.join(files)}")
if expected and expected not in found:
    sys.exit(f"{expected} is not built in")
sys.exit(1 if unknown else 0)
P
echo "Nothing ${expected:+else }private in it. sha256 $(sha256sum "$tpk" | cut -d' ' -f1)"
