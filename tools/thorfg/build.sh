#!/bin/bash
# Builds Thor frame generation into the module: system/lib64/liblsfg-vk.so (lsfg-vk, MIT, + ZeroFG engine, Apache-2.0), system/lib64/libVkLayer_lsfg.so
# (Android entry shim), zygisk/arm64-v8a.so (per-game loader). Needs tools/android-ndk-r27c and `pip install cmake ninja`.
set -e
H=$(cd "$(dirname "$0")" && pwd); R=$H/../..; SRC=$R/third_party/gn-lsfg; NDK=$R/tools/android-ndk-r27c; MOD=$R/magisk_modules/thor_tuner
REV=437208aad4296629bc5ebd98570f932c612a69fa   # GameNative/lsfg-vk-android, tested 2026-12-12
export PATH="$APPDATA/Python/Python315/Scripts:$PATH"
if [ ! -d "$SRC/.git" ]; then git clone -q https://github.com/GameNative/lsfg-vk-android "$SRC"; fi
git -C "$SRC" fetch -q --depth 1 origin $REV 2>/dev/null || true; git -C "$SRC" checkout -q -f $REV; git -C "$SRC" submodule update -q --init --depth 1
# Thor changes (lsfg-thor.patch): no exit() on a bad DLL/TMPDIR (frame generation turns off instead), ZeroFG engine hooks
git -C "$SRC" apply "$H/lsfg-thor.patch"
ZSRC=$R/third_party/zerofg; ZREV=1e4b887c535d68d94051a9603026d04f60994e0b   # ZeroFG v1.3.0 (Apache-2.0)
if [ ! -d "$ZSRC/.git" ]; then git clone -q https://github.com/hy300leosquizz-ctrl/ZeroFG "$ZSRC"; fi
git -C "$ZSRC" fetch -q --depth 1 origin $ZREV 2>/dev/null || true; git -C "$ZSRC" checkout -q -f $ZREV
cmake -S "$H" -B "$H/build" -G Ninja -Wno-dev -DLSFG_DIR="$SRC" -DZEROFG_DIR="$ZSRC" -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-31 -DCMAKE_BUILD_TYPE=Release >/dev/null
cmake --build "$H/build" -j 16
ST="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-strip"
mkdir -p "$MOD/system/lib64" "$MOD/zygisk"
"$ST" -s "$H/build/lsfg/liblsfg-vk.so" -o "$MOD/system/lib64/liblsfg-vk.so"
"$ST" -s "$H/build/libVkLayer_lsfg.so" -o "$MOD/system/lib64/libVkLayer_lsfg.so"
"$ST" -s "$H/build/libthorfg.so" -o "$MOD/zygisk/arm64-v8a.so"
ls -la "$MOD/system/lib64" "$MOD/zygisk"
