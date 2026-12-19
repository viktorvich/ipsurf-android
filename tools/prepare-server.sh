#!/usr/bin/env bash
# Stage the server installer pinned for this Android release. The corresponding
# Mac source archive contains a byte-identical copy, including in a shallow clone.
set -euo pipefail
cd "$(dirname "$0")/.."
source tools/installer.lock
repo=${1:-"$HOME/projects/ip-browser"}
mkdir -p build/server
stage=$(mktemp build/server.XXXXXXXX)
trap 'rm -f "$stage"' EXIT
if [ -f "$repo/Server/install.sh" ] && [ "$(shasum -a 256 "$repo/Server/install.sh" | cut -d' ' -f1)" = "$sha256" ]; then
    cp "$repo/Server/install.sh" "$stage"
else
    git -C "$repo" show "$revision:Server/install.sh" > "$stage"
fi
echo "$sha256  $stage" | shasum -a 256 -c -
mv "$stage" build/server/install.sh
