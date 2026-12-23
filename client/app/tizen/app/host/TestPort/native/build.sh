#!/bin/sh
# build.sh <folder>: libtestport.so for the TV, on any computer with clang and lld (nix shell nixpkgs#llvmPackages.clang-unwrapped nixpkgs#lld)
set -e
mkdir -p "$1"
clang --target=armv7-linux-gnueabi -mfloat-abi=softfp -marm -O1 -fPIC -ffreestanding -fno-builtin -fvisibility=hidden -Wall -Werror \
  -shared -nostdlib -fuse-ld=lld -Wl,-soname,libtestport.so -Wl,--hash-style=both -o "$1/libtestport.so" "$(dirname "$0")/crash.c"
