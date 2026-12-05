#!/bin/bash
# android/deps/fetch_drivers.sh: fetch pinned open-source Mesa Turnip driver packages
# into android/deps/out/drivers/ for bundling into the APK (assets/drivers/).
# Targets Adreno 740 (AYN Thor Base/Pro/Max & Galaxy S23 Ultra) and Adreno 6xx/7xx.
set -euo pipefail
cd "$(dirname "$0")"
D=$PWD
OUT=$D/out/drivers
mkdir -p "$OUT"

fetch_driver() {
    local url=$1 sha=$2 file=$3
    local dst="$OUT/$file"
    if [ -f "$dst" ]; then
        if echo "$sha  $dst" | sha256sum -c --quiet 2>/dev/null; then
            echo "driver cached: $file"
            return 0
        fi
        rm -f "$dst"
    fi
    curl -fsSL -o "$dst.part" "$url"
    mv "$dst.part" "$dst"
    echo "$sha  $dst" | sha256sum -c --quiet
    echo "driver fetched: $file"
}

fetch_driver \
    "https://github.com/StevenMXZ/Adreno-Tools-Drivers/releases/download/v40/Turnip_v27.0.0-R3.zip" \
    "3a3da776b614550fe8822363bfe7bacca8bc22a5e743d221c196333a54a07add" \
    "Turnip_v27.0.0-R3.zip"

fetch_driver \
    "https://github.com/StevenMXZ/Adreno-Tools-Drivers/releases/download/v37/Turnip_v26.3.0-R6-Oneui.zip" \
    "cee99a8d5293bdd511997404665e9c213e8b607e55daa8de56cff52292c7b9dd" \
    "Turnip_v26.3.0-R6-Oneui.zip"
