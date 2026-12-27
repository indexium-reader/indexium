#!/usr/bin/env bash
# Builds MuPDF's Java library for desktop Linux. The Android app uses 1.28.5; this is the same
# API with later fixes for damaged and hostile files.
# Output: native/out/libmupdf.jar and native/out/libmupdf_java64.so
# Needs: git, gcc, g++, make, a JDK (17 or later).
#
# FreeType, zlib and the other libraries are compiled in, not taken from the system,
# so the result needs only glibc and runs on any distro at least as new as the build machine.
set -euo pipefail

VERSION=1.28.7
COMMIT=7f219ad862f17bb33eb1f4f716a8c03c1b588d9e

here=$(cd "$(dirname "$0")" && pwd)
src="$here/mupdf"
out="$here/out"
stamp="$out/BUILD"
want="$COMMIT $(cat "$here/build-mupdf.sh" "$here/undo.patch" | sha256sum | cut -d' ' -f1)"

if [ -f "$stamp" ] && [ "$(cat "$stamp")" = "$want" ] && [ -f "$out/libmupdf.jar" ] && [ -f "$out/libmupdf_java64.so" ]; then
	echo "MuPDF $VERSION is already built"
	exit 0
fi

JAVA_HOME=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}

if [ ! -d "$src/.git" ]; then
	git clone --quiet --depth 1 --branch "$VERSION" https://github.com/ArtifexSoftware/mupdf.git "$src"
fi
if [ "$(git -C "$src" rev-parse HEAD)" != "$COMMIT" ]; then
	echo "MuPDF source is not the expected commit $COMMIT" >&2
	exit 1
fi
git -C "$src" checkout --quiet -- source
git -C "$src" apply "$here/undo.patch"
# Only the libraries that end up in the build (no OCR, barcodes, OpenGL viewer or curl).
git -C "$src" submodule update --quiet --init --depth 1 --jobs 4 -- \
	thirdparty/brotli thirdparty/cmark-gfm thirdparty/extract thirdparty/freetype thirdparty/gumbo-parser \
	thirdparty/harfbuzz thirdparty/jbig2dec thirdparty/lcms2 thirdparty/libjpeg thirdparty/mujs \
	thirdparty/openjpeg thirdparty/zlib

make -C "$src" -j"$(nproc)" build=release OUT=build/linux XCFLAGS="-fPIC -fvisibility=hidden" USE_SYSTEM_LIBS=no libs

work="$src/build/linux-java"
rm -rf "$work" "$out"
mkdir -p "$work/classes" "$work/headers" "$out"

# MuPDF's own Java makefile targets Java 7, which current JDKs refuse.
"$JAVA_HOME/bin/javac" --release 17 -nowarn -h "$work/headers" -d "$work/classes" \
	"$src"/platform/java/src/com/artifex/mupdf/fitz/*.java
"$JAVA_HOME/bin/jar" cf "$out/libmupdf.jar" -C "$work/classes" com

cat "$work"/headers/*.h > "$src/platform/java/mupdf_native.h"
gcc -O2 -DNDEBUG -fPIC -fvisibility=hidden -c "$src/platform/java/mupdf_native.c" -o "$work/mupdf_native.o" \
	-I "$src/include" -I "$src/thirdparty/freetype/include" -I "$JAVA_HOME/include" -I "$JAVA_HOME/include/linux"

# Keep the bundled libraries private, so they can't clash with the copies inside Java and Skia.
g++ -shared -o "$out/libmupdf_java64.so" "$work/mupdf_native.o" \
	"$src/build/linux/libmupdf.a" "$src/build/linux/libmupdf-third.a" \
	-static-libstdc++ -static-libgcc -Wl,--exclude-libs,ALL -Wl,-Bsymbolic -Wl,-z,noexecstack -Wl,--no-undefined -lm -lpthread
strip --strip-unneeded "$out/libmupdf_java64.so"
cp "$src/COPYING" "$out/MUPDF-COPYING"
echo "$want" > "$stamp"
ls -l "$out"
