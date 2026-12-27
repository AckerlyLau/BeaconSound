#!/usr/bin/env bash
# Check ZIP alignment and 64-bit ELF PT_LOAD 16 KiB alignment for Release APK.
set -euo pipefail
apk=$1
sdk="${ANDROID_SDK_ROOT:-$ANDROID_HOME}"
"$sdk/build-tools/37.0.0/zipalign" -c -P 16 4 "$apk"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

found=0
for abi in arm64-v8a x86_64; do
    if unzip -q -l "$apk" "lib/${abi}/*.so" >/dev/null 2>&1; then
        unzip -q "$apk" "lib/${abi}/*.so" -d "$tmp"
        for lib in "$tmp/lib/${abi}"/*.so; do
            [[ -f "$lib" ]] || continue
            found=$((found + 1))
            LC_ALL=C readelf -lW "$lib" | awk -v name="${abi}/${lib##*/}" '
                $1 == "LOAD" { n++; if ($NF != "0x4000") bad = 1 }
                END {
                    printf "%s: %d PT_LOAD, 16 KiB %s\n", name, n, n && !bad ? "OK" : "FAILED"
                    exit (!n || bad)
                }'
        done
    fi
done
echo "Verified ${found} 64-bit native library(ies) + 16 KiB zipalign OK."
