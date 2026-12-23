#!/usr/bin/env bash
# build.sh [https://quay.example.com] [TPK to write, Quay.tpk]
# The TV app with a server's address built in, on x64 Linux with Nix and gh. The address stays on this computer: don't build this in
# CI, whose logs and files are public. Takes the TV host from the published TPK, which has no address, and compiles
# the rest. BIR2CIR=<bir2cir.dll> compiles with a patched DotKt.
set -euo pipefail
self=$(realpath "$0") tpk=$(realpath -m "${2:-Quay.tpk}"); quayServerUrl=${1:-}; export quayServerUrl
cd "$(dirname "$self")/.."
if [ -z "${QUAY_IN_NIX:-}" ]; then
  export QUAY_IN_NIX=1
  # clang without Nix's wrapper, which adds this computer's own libraries.
  exec nix shell nixpkgs#dotnet-sdk_11 nixpkgs#jdk25_headless nixpkgs#llvmPackages.clang-unwrapped nixpkgs#lld nixpkgs#llvm \
    nixpkgs#binutils-unwrapped nixpkgs#libarchive nixpkgs#zip nixpkgs#unzip nixpkgs#gh nixpkgs#python3 -c "$self" "$quayServerUrl" "$tpk"
fi
export DOTNET_ROLL_FORWARD=LatestMajor DOTNET_NOLOGO=1 DOTNET_CLI_TELEMETRY_OPTOUT=1
aot=11.0.1 host=BierDav/dotktx.compose.tizen armel=artifacts/armel
eng/fetch-ports.py > /dev/null; eng/fetch-ports.py --app
eng/generate-sources.sh all > /dev/null
mkdir -p $armel/pack
[ -e $armel/pack/libRuntime.WorkstationGC.a ] || gh release download ci-nativeaot-armel -R $host -p "nativeaot-linux-armel-$aot.tar.gz" -O - | tar -xz -C $armel/pack
[ -d $armel/root ] || { python3 artifacts/tizen-host/eng/tizen-rootfs.py 9.0 $armel/new gcc gcc-devel-static glibc glibc-devel libicu-devel libatomic \
  linux-glibc-devel libgcc libstdc++-devel libunwind-devel lttng-ust-devel userspace-rcu-devel zlib-devel libopenssl11 libopenssl1.1-devel \
  krb5-devel libcom_err-devel keyutils-devel tizen-release > /dev/null; mv $armel/new $armel/root; }
rm -rf artifacts/app-private; mkdir artifacts/app-private
echo "Compiling, which takes some minutes …"
nice dotnet publish app/library -c Release -r linux-arm -o artifacts/app-private/lib -p:Armel=true -p:ArmelPackDir="$PWD/$armel/pack" \
  -p:SysRoot="$PWD/$armel/root" -p:SkikoDir="$PWD/artifacts/skiko/linux-armel" -p:QuayOnlyAvailablePackages=true \
  ${BIR2CIR:+-p:DotKtBir2Cir=$BIR2CIR} > build.log 2>&1 || { grep -E 'error|undefined' build.log | sort -u | head -20; eng/report-errors.py build.log all; exit 1; }
gh release download ci-clr-quay-0.3.0 -R $host -p Quay.tpk -O "$tpk" --clobber
(cd artifacts/app-private && zip -q "$tpk" lib/libtvscene.so lib/libskiko.so)
app/check-tpk.sh "$tpk" "$quayServerUrl"
echo "$tpk"
