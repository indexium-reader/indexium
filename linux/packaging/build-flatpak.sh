#!/usr/bin/env bash
# Packs the app from build/Indexium-<arch>.AppImage into build/Indexium-<arch>.flatpak, one file to install.
# Needs: flatpak, flatpak-builder, appstream-compose, librsvg2-common (to read the icon), and the Flathub remote.
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
arch=$(uname -m)
id=io.github.indexium_reader.Indexium
image="$root/build/Indexium-$arch.AppImage"
work="$root/build/flatpak"

[ -f "$image" ] || { echo "Make the AppImage first" >&2; exit 1; }
rm -rf "$work"
mkdir -p "$work"
chmod +x "$image"
# Only unpacks the files; the app does not start.
(cd "$work" && "$image" --appimage-extract > /dev/null && mv squashfs-root/usr app && rm -rf squashfs-root)

flatpak-builder --force-clean --disable-rofiles-fuse --install-deps-from=flathub \
	--state-dir="$work/state" --repo="$work/repo" "$work/build" "$root/packaging/flatpak/$id.yml"
flatpak build-bundle --runtime-repo=https://dl.flathub.org/repo/flathub.flatpakrepo \
	"$work/repo" "$root/build/Indexium-$arch.flatpak" "$id"
(cd "$root/build" && sha256sum "Indexium-$arch.flatpak" > "Indexium-$arch.flatpak.sha256")
ls -lh "$root/build/Indexium-$arch.flatpak"
