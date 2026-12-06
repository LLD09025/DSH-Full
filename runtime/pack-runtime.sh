#!/usr/bin/env bash
# DSH runtime payload pack prototype. Dry-run is the default; --execute is explicit.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
NODE_ROOT=/opt/node
DSH_ROOT=/opt/dsh
OUT="$ROOT/out"
PART_BYTES=$((32 * 1024 * 1024))
COMPRESSION=zstd
EXECUTE=0
SOURCE_ROOT=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --node) NODE_ROOT="${2:?}"; shift 2 ;;
    --dsh) DSH_ROOT="${2:?}"; shift 2 ;;
    --out) OUT="${2:?}"; shift 2 ;;
    --part-bytes) PART_BYTES="${2:?}"; shift 2 ;;
    --compression) COMPRESSION="${2:?}"; shift 2 ;;
    --source-root) SOURCE_ROOT="${2:?}"; shift 2 ;;
    --execute) EXECUTE=1; shift ;;
    -h|--help)
      sed -n '1,35p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done
case "$COMPRESSION" in zstd|gzip) ;; *) echo "--compression must be zstd or gzip" >&2; exit 2;; esac
[[ "$PART_BYTES" =~ ^[0-9]+$ ]] && [ "$PART_BYTES" -gt 0 ] || { echo "--part-bytes must be positive" >&2; exit 2; }
if [ -z "$SOURCE_ROOT" ]; then
  [ -d "$NODE_ROOT" ] || { echo "missing node root: $NODE_ROOT" >&2; exit 1; }
  [ -d "$DSH_ROOT" ] || { echo "missing dsh root: $DSH_ROOT" >&2; exit 1; }
fi
cat <<PLAN
DSH runtime pack plan
  node:        $NODE_ROOT
  dsh:         $DSH_ROOT
  source-root: ${SOURCE_ROOT:-<generated staging tree>}
  output:      $OUT
  compression: $COMPRESSION
  part bytes:  $PART_BYTES
  execute:     $EXECUTE
PLAN
if [ "$EXECUTE" -ne 1 ]; then
  echo "dry-run only; add --execute to scan and pack. No payload was read or compressed."
  exit 0
fi
mkdir -p "$OUT"
STAGE="$(mktemp -d "$OUT/.pack-staging.XXXXXX")"
cleanup() { rm -rf "$STAGE"; }
trap cleanup EXIT
if [ -n "$SOURCE_ROOT" ]; then
  [ -d "$SOURCE_ROOT/node" ] && [ -d "$SOURCE_ROOT/dsh" ] || { echo "--source-root requires node/ and dsh/" >&2; exit 1; }
  # Dereference only after scan policy has confirmed links stay inside their root.
  cp -aL "$SOURCE_ROOT/node" "$SOURCE_ROOT/dsh" "$STAGE/"
else
  cp -aL "$NODE_ROOT" "$STAGE/node"
  cp -aL "$DSH_ROOT" "$STAGE/dsh"
fi
MANIFEST_DIR="$OUT/manifest"
node "$ROOT/scan-runtime.mjs" --node "$STAGE/node" --dsh "$STAGE/dsh" --output "$MANIFEST_DIR"
cp -a "$MANIFEST_DIR/runtime-manifest.json" "$MANIFEST_DIR/checksums" "$STAGE/"
ARCHIVE="$OUT/runtime-payload.tar"
# Deterministic tar metadata. Links are already rejected by scan-runtime.mjs.
tar --sort=name --format=ustar --mtime='UTC 1970-01-01' --owner=0 --group=0 --numeric-owner -C "$STAGE" -cf "$ARCHIVE" node dsh runtime-manifest.json checksums
if [ "$COMPRESSION" = zstd ]; then
  zstd -q -T0 -19 --rm "$ARCHIVE" -o "$ARCHIVE.zst"
  ARCHIVE="$ARCHIVE.zst"
else
  gzip -n -9 "$ARCHIVE"
  ARCHIVE="$ARCHIVE.gz"
fi
rm -f "$OUT"/part-*
split -b "$PART_BYTES" -d -a 5 "$ARCHIVE" "$OUT/part-"
PARTS="$OUT/parts.sha256"
: > "$PARTS"
offset=0
for part in "$OUT"/part-*; do
  size=$(stat -c %s "$part")
  hash=$(sha256sum "$part" | awk '{print $1}')
  printf '%s  %s  offset=%s  size=%s\n' "$hash" "$(basename "$part")" "$offset" "$size" >> "$PARTS"
  offset=$((offset + size))
done
sha256sum "$ARCHIVE" > "$OUT/archive.sha256"
echo "packed: $ARCHIVE"
echo "parts: $(wc -l < "$PARTS"), compressed bytes: $offset"
