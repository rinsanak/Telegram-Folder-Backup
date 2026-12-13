#!/usr/bin/env bash
set -euo pipefail
destination=$1
tag=tdlib-1.8.70-c8828d5
name=tdlib-android-$tag.zip
digest=2afded561d458183fe71de7a5cca37efda4e8f3e1b246ac6b62020729d20da8b
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
curl --fail --show-error --silent --location --retry 3 --max-time 240 \
  "https://github.com/codaki-apps/tdlib-android/releases/download/$tag/$name" -o "$work/$name"
echo "$digest  $work/$name" | sha256sum --check
unzip -q "$work/$name" -d "$work/tdlib"
mkdir -p "$(dirname "$destination")"
rm -rf "$destination"
mv "$work/tdlib" "$destination"
