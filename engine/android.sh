#!/usr/bin/env bash
set -euo pipefail
ndk="$1"
out="$2"
case "$(uname -s)" in
    Linux) host=linux-x86_64 ;;
    Darwin) host=darwin-x86_64 ;;
    *) echo 'Use the Linux or macOS NDK' >&2; exit 1 ;;
esac
tags=$(cat tags)
if [[ -z ${tags//[[:space:]]/} ]]; then
    echo 'Missing Tailscale build exclusions in engine/tags' >&2
    exit 1
fi
export CGO_ENABLED=1 GOOS=android
for arch in arm64 amd64; do
    case "$arch" in
        arm64) target=aarch64; abi=arm64-v8a ;;
        amd64) target=x86_64; abi=x86_64 ;;
    esac
    export CC="$ndk/toolchains/llvm/prebuilt/$host/bin/$target-linux-android29-clang"
    mkdir -p "$out/$abi"
    GOARCH="$arch" go build -buildvcs=false -mod=readonly -tags "$tags" -buildmode=c-shared -trimpath \
        -ldflags="-s -w -extldflags=-Wl,-z,max-page-size=16384" -o "$out/$abi/liblunanet.so" .
done
