#!/usr/bin/env bash
# Packs the app built by "./gradlew :app:createDistributable" into build/Indexium-<arch>.AppImage,
# for the kind of processor it runs on: x86_64 or aarch64.
# Needs: curl, file, desktop-file-utils.
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
app="$root/app/build/compose/binaries/main/app/indexium"
work="$root/build/appimage"
arch=$(uname -m)
out="$root/build/Indexium-$arch.AppImage"

case "$arch" in
	x86_64)
		tool=ed4ce84f0d9caff66f50bcca6ff6f35aae54ce8135408b3fa33abfc3cb384eb0
		runtime=2fca8b443c92510f1483a883f60061ad09b46b978b2631c807cd873a47ec260d ;;
	aarch64)
		tool=f0837e7448a0c1e4e650a93bb3e85802546e60654ef287576f46c71c126a9158
		runtime=00cbdfcf917cc6c0ff6d3347d59e0ca1f7f45a6df1a428a0d6d8a78664d87444 ;;
	*) echo "No AppImage tools for $arch" >&2; exit 1 ;;
esac

[ -x "$app/bin/indexium" ] || { echo "Run ./gradlew :app:createDistributable first" >&2; exit 1; }

# Distro JDKs use the distro's own font libraries, so a package made with one breaks elsewhere.
if [ ! -f "$app/lib/runtime/lib/libfreetype.so" ]; then
	echo "Build with a self-contained JDK such as Eclipse Temurin, not the distro's own" >&2
	exit 1
fi

# fetch URL SHA256 FILE: pinned, so a changed download stops the build.
fetch() {
	[ -f "$3" ] || curl -fsSL --retry 3 -o "$3" "$1"
	echo "$2  $3" | sha256sum --check --quiet
}

rm -rf "$work/AppDir"
mkdir -p "$work/AppDir/usr"
fetch "https://github.com/AppImage/appimagetool/releases/download/1.9.1/appimagetool-$arch.AppImage" \
	$tool "$work/appimagetool"
fetch "https://github.com/AppImage/type2-runtime/releases/download/20251108/runtime-$arch" \
	$runtime "$work/runtime"
chmod +x "$work/appimagetool"

cp -a "$app/." "$work/AppDir/usr/"
cp "$root/packaging/indexium.desktop" "$root/packaging/indexium.svg" "$work/AppDir/"
ln -s usr/bin/indexium "$work/AppDir/AppRun"

# Build machines often have no FUSE, so the tool unpacks itself instead of mounting.
APPIMAGE_EXTRACT_AND_RUN=1 ARCH=$arch "$work/appimagetool" --no-appstream \
	--runtime-file "$work/runtime" "$work/AppDir" "$out"
(cd "$root/build" && sha256sum "$(basename "$out")" > "$(basename "$out").sha256")
ls -lh "$out"
