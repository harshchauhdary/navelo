#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/env.sh
umask 077

mode=without-tmdb
omit=true
if [[ $# == 1 && $1 == --with-tmdb ]]; then
    mode=private
    omit=false
    echo "Private build: the phone APK can expose your configured TMDB token." >&2
elif [[ $# != 0 ]]; then
    echo "Usage: bash scripts/build-apks.sh [--with-tmdb]" >&2
    exit 2
fi

tools="${ANDROID_HOME:?Set ANDROID_HOME}/build-tools/36.0.0"
./gradlew --console=plain --no-parallel --max-workers=2 \
    -PnaveloLocalApks=true -PnaveloOmitTmdb="$omit" \
    :server-app:assembleRelease :tv-app:assembleRelease

for app in server tv; do
    name=$app
    if [[ $app == server ]]; then name=phone; fi
    for abi in arm64-v8a universal; do
        apk="$app-app/build/outputs/apk/release/$app-app-$abi-release.apk"
        "$tools/apksigner" verify "$apk"
        "$tools/zipalign" -c -P 16 4 "$apk"
        info=$("$tools/aapt" dump badging "$apk")
        version=$(sed -n "s/^package: .*versionName='\([^']*\)'.*/\1/p" <<< "$info")
        expected="'arm64-v8a'"
        if [[ $abi == universal ]]; then expected+=" 'armeabi-v7a' 'x86' 'x86_64'"; fi
        if [[ -z $version || $info != *"package: name='app.navelo.$app'"* ||
              $info == *application-debuggable* ||
              $(grep '^native-code:' <<< "$info") != "native-code: $expected" ]]; then
            echo "Unexpected package, debuggability or architectures: $apk" >&2
            exit 1
        fi
        dest=".tools/release/v$version/$mode"
        mkdir -p "$dest"
        file="$dest/navelo-$name-$version-$abi.apk"
        install -m 600 "$apk" "$file"
        openssl dgst -sha256 "$file"
    done
done
