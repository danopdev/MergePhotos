#!/usr/bin/env bash

set -euo pipefail

script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
cd "$script_dir"

if [[ -z "${ANDROID_HOME:-}" && -z "${ANDROID_SDK_ROOT:-}" && ! -f "$script_dir/local.properties" && -n "${HOME:-}" ]]; then
    for sdk_dir in "$HOME/Android/Sdk" "$HOME/Library/Android/sdk"; do
        if [[ -d "$sdk_dir" ]]; then
            export ANDROID_HOME="$sdk_dir"
            break
        fi
    done
fi

./gradlew :app:assembleRelease "$@"

project_name="$(sed -nE 's/^[[:space:]]*rootProject\.name[[:space:]]*=[[:space:]]*["\x27]([^"\x27]+)["\x27].*/\1/p' settings.gradle | tr -d '[:space:]')"
if [[ -z "$project_name" || "$project_name" == *'/'* ]]; then
    printf 'Could not determine a valid project name from settings.gradle\n' >&2
    exit 1
fi

metadata="$script_dir/app/build/outputs/apk/release/output-metadata.json"
if [[ ! -f "$metadata" ]]; then
    printf 'Release APK metadata not found: %s\n' "$metadata" >&2
    exit 1
fi

version="$(sed -nE 's/^[[:space:]]*"versionName":[[:space:]]*"([^"]+)".*/\1/p' "$metadata")"
apk_name="$(sed -nE 's/^[[:space:]]*"outputFile":[[:space:]]*"([^"]+)".*/\1/p' "$metadata")"
if [[ -z "$version" || "$version" == *$'\n'* || "$version" == *'/'* || -z "$apk_name" || "$apk_name" == *$'\n'* || "$apk_name" == *'/'* ]]; then
    printf 'Expected one release APK with a valid version in %s\n' "$metadata" >&2
    exit 1
fi

apk_path="$script_dir/app/build/outputs/apk/release/$apk_name"
if [[ ! -f "$apk_path" ]]; then
    printf 'Release APK not found: %s\n' "$apk_path" >&2
    exit 1
fi

destination="$script_dir/${project_name}_${version}.apk"
cp -- "$apk_path" "$destination"

apksigner="$(command -v apksigner || true)"
if [[ -z "$apksigner" ]]; then
    sdk_dirs=()
    if [[ -f "$script_dir/local.properties" ]]; then
        sdk_dir="$(sed -nE 's/^[[:space:]]*sdk\.dir[[:space:]]*=[[:space:]]*(.*)$/\1/p' "$script_dir/local.properties" | tail -n 1)"
        sdk_dir="${sdk_dir//\\ / }"
        sdk_dir="${sdk_dir//\\:/:}"
        sdk_dir="${sdk_dir//\\\\/\\}"
        [[ -z "$sdk_dir" ]] || sdk_dirs+=("$sdk_dir")
    fi
    [[ -z "${ANDROID_HOME:-}" ]] || sdk_dirs+=("$ANDROID_HOME")
    [[ -z "${ANDROID_SDK_ROOT:-}" ]] || sdk_dirs+=("$ANDROID_SDK_ROOT")
    for sdk_dir in "${sdk_dirs[@]}"; do
        for candidate in "$sdk_dir"/build-tools/*/apksigner; do
            if [[ -x "$candidate" ]]; then
                apksigner="$candidate"
            fi
        done
        [[ -z "$apksigner" ]] || break
    done
fi

if [[ -z "$apksigner" ]]; then
    printf 'Could not find apksigner in PATH or the Android SDK build-tools\n' >&2
    exit 1
fi

printf '\nRelease APK: %s\n' "$destination"
if "$apksigner" verify "$destination"; then
    printf 'APK signing: signed and verified\n'
else
    printf 'APK signing: not signed or signature verification failed\n'
fi
