#!/usr/bin/env bash
# libXray commit 5a0f7d8d1c28b34afb5727b04b26a10f6dbac7e3 (v26.11.9), with Kit (core/kit) bound beside it.
# Bind the checksummed Go module. A checkout makes gomobile generate an absolute
# "replace" which survives even -trimpath in the native build information.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
build=$(mktemp -d "${TMPDIR:-/tmp}/ipsurf-core.XXXXXXXX")
trap 'rm -rf "$build"' EXIT
cd "$build"
export GOPATH="$build/go" PATH="$build/go/bin:$PATH" GOTOOLCHAIN=go1.27.4 GOWORK=off
mobile=v0.0.0-20261011034528-197770444867
module=github.com/xtls/libxray
version=v1.261109.0
version_libxray=$version
go install golang.org/x/mobile/cmd/gomobile@$mobile golang.org/x/mobile/cmd/gobind@$mobile
gomobile init
go mod init ipsurf.invalid/binding
go mod edit -require="$module@$version" -require=golang.org/x/mobile@$mobile
go mod download all
echo 'de914ad93a979289e03609cff3c1a55845927187417cb295f732d4ea4519ec5d  go.sum' | shasum -a 256 -c -
# Kit (ip-browser Kit/, core/kit/SOURCE names its commit) is the part IPSurf for iPhone, Mac and Android share:
# a subscription or pasted text as servers, SSH keys. It is served to the Go command as the module
# ipsurf.invalid/ipsurfkit from a local file proxy, so the binary records it as a versioned dependency with its
# hash (a local replace would leave the build path in it). It needs no module beyond the checked sums.
source "$root/core/kit/SOURCE"
kit=$version
cp go.sum checked.sum
yaml=$(go list -m -f '{{.Version}}' go.yaml.in/yaml/v3)
proxy="$build/kitproxy/ipsurf.invalid/ipsurfkit/@v"
tree="$build/kitzip/ipsurf.invalid/ipsurfkit@$kit"
mkdir -p "$proxy" "$tree"
printf 'module ipsurf.invalid/ipsurfkit\n\ngo 1.24\n\nrequire (\n\tgithub.com/xtls/libxray %s\n\tgo.yaml.in/yaml/v3 %s\n)\n' "$version_libxray" "$yaml" > "$proxy/$kit.mod"
cp "$proxy/$kit.mod" "$tree/go.mod"
for f in "$root"/core/kit/*.go; do case "$f" in *_test.go) ;; *) cp "$f" "$tree/" ;; esac; done
(cd "$build/kitzip" && TZ=UTC zip -X -q -r "$proxy/$kit.zip" "ipsurf.invalid/ipsurfkit@$kit")
printf '{"Version":"%s","Time":"%s"}\n' "$kit" "$time" > "$proxy/$kit.info"
echo "$kit" > "$proxy/list"
export GOPROXY="file://$build/kitproxy,https://proxy.golang.org" GONOSUMDB=ipsurf.invalid
go get "ipsurf.invalid/ipsurfkit@$kit"
GOFLAGS=-mod=mod gomobile bind -target=android/arm64,android/amd64 -androidapi 29 -trimpath \
    -ldflags='-checklinkname=0 -s -w -buildid= -extldflags=-Wl,-z,max-page-size=16384,--pack-dyn-relocs=relr,--use-android-relr-tags' \
    -o libXray.aar "$module" ipsurf.invalid/ipsurfkit
# -mod=mod records go.mod hashes of the whole graph; the code of every module but Kit was already checked.
added=$(comm -13 <(grep -v -e '/go.mod ' -e '^ipsurf.invalid/' checked.sum | sort) <(grep -v -e '/go.mod ' -e '^ipsurf.invalid/' go.sum | sort))
if [ -n "$added" ]; then echo "$added"; exit 1; fi
for abi in arm64-v8a x86_64; do
    unzip -p libXray.aar "jni/$abi/libgojni.so" > "$abi.so"
    go version -m "$abi.so" > metadata
    grep -F "$module" metadata | grep -F "$version_libxray" | grep -F 'h1:jH0SQYf3gjK3IPu1P8HyuHo9TJtkWnOH86bPMspAbsE='
    grep -F "ipsurf.invalid/ipsurfkit	$kit	h1:" metadata
    if grep -E "=>[[:space:]]+/|/Users/|/home/|/tmp/" metadata; then exit 1; fi
    shasum -a 256 "$abi.so"
done
shasum -a 256 libXray.aar
mkdir -p "$root/app/libs"
cp libXray.aar "$root/app/libs/"
