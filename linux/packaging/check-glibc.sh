#!/usr/bin/env bash
# Stops the build when a library in the packaged app needs a newer glibc than the version given.
# Usage: check-glibc.sh 2.28. Needs: binutils, unzip.
set -euo pipefail

limit=$1
root=$(cd "$(dirname "$0")/.." && pwd)
app="$root/app/build/compose/binaries/main/app/indexium"
jars=$(mktemp -d)
trap 'rm -rf "$jars"' EXIT

# Libraries inside jars, for this processor only.
case "$(uname -m)" in x86_64) kinds=('*linux-x86-64/*.so' 'libstylus.so') ;; *) kinds=('*linux-aarch64/*.so') ;; esac
for jar in "$app"/lib/app/*.jar; do
	unzip -qo "$jar" "${kinds[@]}" -d "$jars/$(basename "$jar")" 2>/dev/null || true
done

bad=0
while read -r f; do
	needs=$(objdump -T "$f" 2>/dev/null | grep -oE 'GLIBC_[0-9.]+' | cut -d_ -f2 | sort -Vu | tail -1 || true)
	[ -n "$needs" ] || continue
	if [ "$(printf '%s\n' "$needs" "$limit" | sort -V | tail -1)" != "$limit" ]; then
		echo "$(basename "$f") needs glibc $needs" >&2
		bad=1
	fi
done < <(find "$app" "$jars" -type f \( -name '*.so*' -o -path '*/bin/indexium' \))
[ "$bad" = 0 ] && echo "Everything runs with glibc $limit"
