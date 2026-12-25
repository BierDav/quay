#!/bin/sh
# build.sh <folder> [<file.c> <name.so>]: libtestport.so, or another one like it, for the TV, on any computer with clang and lld (nix shell nixpkgs#llvmPackages.clang-unwrapped nixpkgs#lld)
set -e
mkdir -p "$1"; here=$(dirname "$0")
[ $# = 1 ] && set -- "$1" "$here/crash.c" libtestport.so "$here/profile.c"
out=$1/$3 first=$2 name=$3; shift 3
clang --target=armv7-linux-gnueabi -mfloat-abi=softfp -marm -O1 -fPIC -ffreestanding -fno-builtin -fvisibility=hidden -Wall -Werror \
  -shared -nostdlib -fuse-ld=lld -Wl,-soname,"$name" -Wl,--hash-style=both -o "$out" "$first" "$@"
