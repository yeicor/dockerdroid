#!/usr/bin/env bash
# Converts a curated subset of UI smoke screenshots into compact WebP images
# under docs/screenshots/ for the README gallery. CI runs this after every
# main-branch UI smoke test and commits any changed images.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SHOTS_DIR="${SHOTS_DIR:-$ROOT/build/ui-smoke}"
OUT_DIR="${OUT_DIR:-$ROOT/docs/screenshots}"
WIDTH="${SCREENSHOT_WIDTH:-540}"
QUALITY="${SCREENSHOT_QUALITY:-82}"
CROP_TOP="${SCREENSHOT_CROP_TOP:-64}"

if command -v magick >/dev/null 2>&1; then
  CONVERT_BIN=(magick)
elif command -v convert >/dev/null 2>&1; then
  CONVERT_BIN=(convert)
else
  echo "error: ImageMagick (magick or convert) is required" >&2
  exit 1
fi

if [[ ! -d "$SHOTS_DIR" ]]; then
  echo "error: screenshot directory not found: $SHOTS_DIR" >&2
  exit 1
fi

mkdir -p "$OUT_DIR"

convert_shot() {
  local src_name="$1" dst_name="$2"
  local src="$SHOTS_DIR/$src_name"
  local dst="$OUT_DIR/$dst_name"
  local tmp="$OUT_DIR/.${dst_name%.webp}.tmp.webp"
  if [[ ! -f "$src" ]]; then
    echo "error: required screenshot not found: $src" >&2
    return 1
  fi
  "${CONVERT_BIN[@]}" "$src" \
    -gravity North -chop "0x${CROP_TOP}" +repage \
    -resize "${WIDTH}x" -strip -quality "$QUALITY" "$tmp"
  mv "$tmp" "$dst"
  echo "updated docs/screenshots/$dst_name from $src_name"
}

convert_shot 10_rooted_engine_running.png engine.webp
convert_shot 03_resources_images.png images.webp
convert_shot 11b_rooted_containers_running.png containers.webp
convert_shot 03_resources_compose.png compose.webp
convert_shot 11d_rooted_container_detail.png container-detail.webp
convert_shot 11a_rooted_compose_detail.png compose-detail.webp
convert_shot 16_rooted_shell_input.png shell.webp
convert_shot 06_assistant.png assistant.webp
convert_shot 07_settings.png settings.webp
