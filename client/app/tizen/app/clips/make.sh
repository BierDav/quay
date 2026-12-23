#!/usr/bin/env bash
# make.sh <new folder> <checkout of Quay's main>: the clips of make.py as the server packages them. On a Mac: it lets the clips speak with "say".
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd); mkdir -p "$1"; to=$(cd "$1" && pwd); server=$(cd "$2/server" && pwd)
nix shell --impure --expr '(builtins.getFlake "nixpkgs").legacyPackages.${builtins.currentSystem}.python3.withPackages (p: [ p.numpy p.pillow ])' -c python3 -B "$here/make.py" "$to/sources"
rm -rf "$to/clips"; mkdir "$to/clips"
echo "{\"Replace\": {\"$server/internal/media/clips_test.go\": \"$here/package.go.in\"}}" > "$to/overlay.json"
(cd "$server" && CLIPS_FROM="$to/sources" CLIPS_TO="$to/clips" go test -overlay "$to/overlay.json" -count=1 -timeout 20m -run '^TestPackageClips$' -v ./internal/media)
# The small rendition says that it is the small one.
cp "$to"/clips/mixed-small/*fallback* "$to/clips/mixed/"
rm -rf "$to/clips/mixed-small" "$to/clips"/*/thumbnails*
for clip in "$to"/clips/*ac3; do rm "$clip"/*fallback* "$clip"/*audio*; done
du -sh "$to"/clips/*
