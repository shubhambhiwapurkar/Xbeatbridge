#!/usr/bin/env bash
# Cross-compiles bb-loopback.exe (Windows x64) on Linux with mingw-w64.
# Usage: desktop/native/build.sh   (from anywhere)
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
out_dir="$here/../src/main/resources/native/windows-x64"
cc=x86_64-w64-mingw32-gcc

if ! command -v "$cc" >/dev/null 2>&1; then
    echo "installing mingw-w64..." >&2
    sudo_cmd=""
    [ "$(id -u)" -ne 0 ] && sudo_cmd="sudo"
    $sudo_cmd apt-get install -y mingw-w64 || { $sudo_cmd apt-get update && $sudo_cmd apt-get install -y mingw-w64; }
fi

mkdir -p "$out_dir"
# ole32: COM; winmm: timeBeginPeriod. GUIDs are defined in loopback.c, so no uuid/ksuser.
"$cc" -std=c11 -O2 -s -static -Wall -Wextra -o "$out_dir/bb-loopback.exe" "$here/loopback.c" \
    -lole32 -lwinmm
echo "built $(cd "$out_dir" && pwd)/bb-loopback.exe" >&2
