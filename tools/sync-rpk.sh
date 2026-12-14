#!/usr/bin/env bash
# Copy the built watch .rpk into the phone app assets so MotoNav can install it over RFCOMM.
# Usage: tools/sync-rpk.sh [path/to/app.rpk]
# Default: newest watch-app/dist/*.release.*.rpk (build it with `cd watch-app && npm run release`).
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
dest="$root/phone-app/app/src/main/assets/motonav-watch.rpk"

if [[ $# -ge 1 ]]; then
  src="$1"
else
  src="$(ls -t "$root"/watch-app/dist/*.release.*.rpk 2>/dev/null | head -n 1 || true)"
fi

if [[ -z "${src:-}" || ! -f "$src" ]]; then
  echo "No release .rpk found. Run 'cd watch-app && npm run release' or pass a path." >&2
  exit 1
fi

if ! unzip -p "$src" manifest.json >/dev/null 2>&1; then
  echo "$src is not an rpk (no manifest.json)." >&2
  exit 1
fi

mkdir -p "$(dirname "$dest")"
cp "$src" "$dest"
version="$(unzip -p "$dest" manifest.json | grep -E '"(versionName|versionCode)"' | tr -d ' ,\n')"
echo "Bundled $(basename "$src") -> ${dest#$root/} ($version)"
