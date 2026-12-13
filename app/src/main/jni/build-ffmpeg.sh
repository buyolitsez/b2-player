#!/bin/sh
# Builds FFmpeg's APE decoder alone, as static libraries for arm64 Android: build-ffmpeg.sh NDK_DIR OUT_DIR.
# The FFmpeg extension's library (Jellyfin's) has no APE decoder.
set -eu
NDK=$1 OUT=$2
VERSION=7.1.1
SHA256=733984395e0dbbe5c046abda2dc49a5544e7e0e1e2366bba849222ae9e3a03b1
API=29
case "$(uname -s)" in Darwin) HOST=darwin-x86_64 ;; *) HOST=linux-x86_64 ;; esac
TC=$NDK/toolchains/llvm/prebuilt/$HOST/bin
WORK=$OUT.work
rm -rf "$WORK" "$OUT"
mkdir -p "$WORK"
curl -sSfL -o "$WORK/ffmpeg.tar.xz" "https://ffmpeg.org/releases/ffmpeg-$VERSION.tar.xz"
echo "$SHA256  $WORK/ffmpeg.tar.xz" | shasum -a 256 -c -
tar -xJf "$WORK/ffmpeg.tar.xz" -C "$WORK"
cd "$WORK/ffmpeg-$VERSION"
./configure --prefix="$OUT" --target-os=android --arch=aarch64 --enable-cross-compile \
    --cc="$TC/aarch64-linux-android$API-clang" --nm="$TC/llvm-nm" --ar="$TC/llvm-ar" --ranlib="$TC/llvm-ranlib" \
    --strip="$TC/llvm-strip" --extra-cflags=-w --enable-pic --enable-static --disable-shared --disable-autodetect --disable-everything \
    --disable-programs --disable-doc --disable-avdevice --disable-avformat --disable-avfilter --disable-swscale \
    --disable-swresample --disable-network --enable-decoder=ape > /dev/null
make -j"$(getconf _NPROCESSORS_ONLN)" install > /dev/null
rm -rf "$WORK"
