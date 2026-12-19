#!/usr/bin/env bash
set -euo pipefail
apk=${1:?Supply the signed APK path}
tag=${2:?Supply the release tag}
version=$(cat version.txt)
[[ "$tag" == "v$version" ]]
IFS=. read -r major minor patch <<< "$version"
code=$((10#$major * 10000 + 10#$minor * 100 + 10#$patch))
build_tools="${ANDROID_HOME:?}/build-tools/36.0.0"
identity=$("$build_tools/aapt" dump badging "$apk" | sed -n '1p')
[[ "$identity" == "package: name='com.puzzlequest.app' versionCode='$code' versionName='$version' "* ]]
signature=$("$build_tools/apksigner" verify --print-certs "$apk")
grep -Fxq "Signer #1 certificate SHA-256 digest: e7ebb04ce26615c029ba28e39eef8e9828043bc285e7f3d92dfd857bb8aa02e5" <<< "$signature"
