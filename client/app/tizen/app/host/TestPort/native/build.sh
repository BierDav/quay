#!/bin/sh
# build.sh <folder> [<file.c> <name.so>]: libtestport.so, or another one like it, for the TV, on any computer with clang and lld (nix shell nixpkgs#llvmPackages.clang-unwrapped nixpkgs#lld)
set -e
mkdir -p "$1"
clang --target=armv7-linux-gnueabi -mfloat-abi=softfp -marm -O1 -fPIC -ffreestanding -fno-builtin -fvisibility=hidden -Wall -Werror \
  -shared -nostdlib -fuse-ld=lld -Wl,-soname,"${3:-libtestport.so}" -Wl,--hash-style=both -o "$1/${3:-libtestport.so}" "${2:-$(dirname "$0")/crash.c}"
