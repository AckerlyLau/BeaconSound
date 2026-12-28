#!/usr/bin/env bash
# Cross-build the Windows x64 sender on Linux. No system-wide install is performed.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p build ../dist
export CC=${CC:-x86_64-w64-mingw32-gcc-posix}
export CXX=${CXX:-x86_64-w64-mingw32-g++-posix}
opus=${OPUS_DIR:-"$PWD/build/opus-1.6.1"}
if [[ ! -f "$opus/.libs/libopus.a" ]]; then
    (
        cd build
        curl -fL --retry 3 https://downloads.xiph.org/releases/opus/opus-1.6.1.tar.gz -o opus.tar.gz
        echo '6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1  opus.tar.gz' | sha256sum -c
        tar -xzf opus.tar.gz
        cd opus-1.6.1
        ./configure --host=x86_64-w64-mingw32 --disable-shared --disable-doc \
            --disable-extra-programs --disable-dred --disable-osce
        make -j"${JOBS:-4}"
    )
fi
cmp "$opus/COPYING" Opus-LICENSE.txt
x86_64-w64-mingw32-windres --preprocessor="$CC" --preprocessor-arg=-E \
    --preprocessor-arg=-xc --preprocessor-arg=-DRC_INVOKED -O coff PadEar.rc build/PadEar.res
VERSION_NAME=${VERSION_NAME:-1.4.0}
options=(-std=c++17 -O2 -static -s -Wall -Wextra -DUNICODE -D_UNICODE -D_WIN32_WINNT=0x0a00
    "-DPADEAR_VERSION=L\"$VERSION_NAME\"" -I. -I"$opus/include")
deps=("$opus/.libs/libopus.a" -lws2_32 -lbcrypt -lcrypt32 -lwinmm -lole32 -luuid -lgdi32 -lbthprops -lcomctl32 -ladvapi32)
"$CXX" "${options[@]}" -municode -mwindows main.cpp build/PadEar.res "${deps[@]}" -lshell32 -o ../dist/PadEar.exe
"$CXX" "${options[@]}" tests/probe.cpp "${deps[@]}" -o build/probe.exe
cp Opus-LICENSE.txt ../dist/
