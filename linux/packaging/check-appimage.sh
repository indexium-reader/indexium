#!/usr/bin/env bash
# Checks build/Indexium-x86_64.AppImage: it opens and draws a PDF, refuses a file that isn't one,
# and its window stays open. Needs: xvfb.
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
app="$root/build/Indexium-x86_64.AppImage"
export APPIMAGE_EXTRACT_AND_RUN=1

"$app" --check "$root/testdata/canary-links.pdf"
if "$app" --check "$root/testdata/canary-cbz-renamed.pdf"; then
	echo "It should have refused a file that is not a PDF" >&2
	exit 1
fi

# Still running after 15 seconds means the window opened; timeout then ends it with code 124.
code=0
timeout 15 xvfb-run -a "$app" "$root/testdata/canary-links.pdf" || code=$?
if [ "$code" != 124 ]; then
	echo "The window closed by itself (code $code)" >&2
	exit 1
fi
echo "The window opened and stayed open"
