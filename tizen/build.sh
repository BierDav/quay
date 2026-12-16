#!/usr/bin/env bash
# Builds the Quay app for Samsung TVs (Tizen): tizen/build/Quay.wgt. See docs/samsung-tv.md.
#
# Settings (environment):
#   QUAY_TV_URL               the Quay web app the TV opens (default https://quay.quickme.at/)
#   QUAY_TV_ALLOW_NAVIGATION  hosts the app may navigate to, space-separated (default: the URL's host and every
#                             host of its parent domain, where the sign-in pages live, e.g. "quay.quickme.at
#                             *.quickme.at"); add your identity provider's social sign-in hosts if it uses any
#   QUAY_TV_PACKAGE           Tizen package ID, 10 letters or digits (default QuayMedia1); the app ID is <ID>.Quay
#   QUAY_TV_VERSION           package version, x.y.z (default 1.0.0); raise it to install over an older build
#   TIZEN_SECURITY_PROFILE    a Tizen CLI security profile (Samsung certificate) to sign with; without it the
#                             package is left unsigned, which a TV refuses to install
#   TIZEN                     the Tizen CLI (default: tizen on PATH, then ~/tizen-studio/tools/ide/bin/tizen)
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
out="$here/build"
stage="$out/wgt"

url="${QUAY_TV_URL:-https://quay.quickme.at/}"
[[ "$url" == */ ]] || url="$url/"
if [[ ! "$url" =~ ^https?://([A-Za-z0-9.-]+)(:[0-9]+)?/$ ]]; then
    echo "QUAY_TV_URL must be the web app's root, like https://quay.example.org/ (got $url)" >&2
    exit 2
fi
host="${BASH_REMATCH[1]}"
parent="${host#*.}"
default_allow="$host"
[[ "$parent" == *.* ]] && default_allow="$host *.$parent"
allow="${QUAY_TV_ALLOW_NAVIGATION:-$default_allow}"
package="${QUAY_TV_PACKAGE:-QuayMedia1}"
version="${QUAY_TV_VERSION:-1.0.0}"
if [[ ! "$package" =~ ^[A-Za-z0-9]{10}$ ]]; then
    echo "QUAY_TV_PACKAGE must be exactly 10 letters or digits (got $package)" >&2
    exit 2
fi
if [[ ! "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "QUAY_TV_VERSION must look like 1.2.3 (got $version)" >&2
    exit 2
fi
for value in "$url" "$allow"; do
    if [[ "$value" == *[\<\>\&\"\']* ]]; then
        echo "Settings must not contain <, >, &, or quotes: $value" >&2
        exit 2
    fi
done

rm -rf "$out"
mkdir -p "$stage"
cp "$here"/launcher/* "$stage/"
sed -e "s|@QUAY_URL@|$url|g" \
    -e "s|@WIDGET_ID@|${url}tv|g" \
    -e "s|@VERSION@|$version|g" \
    -e "s|@PACKAGE@|$package|g" \
    -e "s|@ALLOW_NAVIGATION@|$allow|g" \
    "$here/config.xml.in" > "$stage/config.xml"
printf 'window.QUAY_TV = { url: "%s" };\n' "$url" > "$stage/config.js"

# A malformed config.xml only shows up as a failed install on the TV; catch it here.
python3 -c 'import sys, xml.dom.minidom; xml.dom.minidom.parse(sys.argv[1])' "$stage/config.xml"
if grep -q '@[A-Z_]*@' "$stage/config.xml"; then
    echo "config.xml still has unset @…@ settings" >&2
    exit 1
fi

if [[ -n "${TIZEN_SECURITY_PROFILE:-}" ]]; then
    tizen="${TIZEN:-$(command -v tizen || echo "$HOME/tizen-studio/tools/ide/bin/tizen")}"
    "$tizen" package -t wgt -s "$TIZEN_SECURITY_PROFILE" -o "$out" -- "$stage"
    echo "Signed with $TIZEN_SECURITY_PROFILE: $out/Quay.wgt"
else
    rm -f "$out/Quay.wgt"
    (cd "$stage" && zip -q -X -r "$out/Quay.wgt" .)
    echo "Unsigned (set TIZEN_SECURITY_PROFILE to sign): $out/Quay.wgt"
fi
echo "Opens $url; navigation allowed to: $allow"
