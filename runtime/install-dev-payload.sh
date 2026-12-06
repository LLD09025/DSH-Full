#!/usr/bin/env bash
# Install the unsigned development runtime payload into an Android app runtime tree.
# NEVER use for production. This script intentionally requires an explicit unsafe flag.
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ARCHIVE="$SCRIPT_DIR/out/dev/dsh-runtime-dev-unsigned.tar.gz"
SHA_FILE="$ARCHIVE.sha256"
VERSION="0.2.2-rc.1-dev.1"
ROOT=""
ALLOW=0
PACKAGE=""
ADB_MODE=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    --root) ROOT="${2:?}"; shift 2 ;;
    --archive) ARCHIVE="${2:?}"; SHA_FILE="$ARCHIVE.sha256"; shift 2 ;;
    --version) VERSION="${2:?}"; shift 2 ;;
    --allow-unsigned-dev) ALLOW=1; shift ;;
    --adb-package) PACKAGE="${2:?}"; ADB_MODE=1; shift 2 ;;
    -h|--help) sed -n '1,65p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done
[ "$ALLOW" -eq 1 ] || { echo "refusing unsigned payload; pass --allow-unsigned-dev for local development only" >&2; exit 2; }
[[ "$VERSION" =~ ^[0-9A-Za-z.+-]+$ ]] || { echo "unsafe version" >&2; exit 2; }
[ -f "$ARCHIVE" ] && [ -f "$SHA_FILE" ] || { echo "missing archive or sha256 file" >&2; exit 1; }
( cd "$(dirname "$ARCHIVE")" && sha256sum -c "$(basename "$SHA_FILE")" )
# Archive preflight: no absolute/dot-dot/backslash/control paths and no links/special entries.
python3 - "$ARCHIVE" <<'PY'
import sys,tarfile,os
p=sys.argv[1]
with tarfile.open(p,'r:gz') as t:
 rows=t.getmembers()
 if len(rows)>30000: raise SystemExit('archive has too many entries')
 total=0
 for m in rows:
  n=m.name
  parts=n.split('/')
  if not n or n.startswith(('/', '\\')) or '\\' in n or '//' in n or any(x in ('','.','..') for x in parts) or any(ord(c)<32 or ord(c)==127 for c in n): raise SystemExit('unsafe archive path: '+repr(n))
  if m.islnk(): raise SystemExit('hard links forbidden: '+n)
  if m.issym():
   if m.linkname.startswith(('/', '\\')) or '\\' in m.linkname: raise SystemExit('absolute/backslash symlink forbidden: '+n)
   resolved=os.path.normpath(os.path.join(os.path.dirname(n),m.linkname))
   if resolved=='..' or resolved.startswith('../'): raise SystemExit('escaping symlink forbidden: '+n)
   continue
  if not (m.isfile() or m.isdir()): raise SystemExit('special entry forbidden: '+n)
  if m.mode & ~0o1777: raise SystemExit('unsafe mode: '+n)
  if m.isfile():
   if m.size>536870912: raise SystemExit('oversize file: '+n)
   total+=m.size
 if total>1610612736: raise SystemExit('archive uncompressed total too large')
print(f'archive preflight ok: {len(rows)} entries, {total} file bytes')
PY
if [ "$ADB_MODE" -eq 1 ]; then
  command -v adb >/dev/null || { echo "adb is not installed" >&2; exit 1; }
  remote="files/runtime/import-dev.tar.gz"
  adb push "$ARCHIVE" "/data/local/tmp/dsh-runtime-dev.tar.gz"
  adb shell run-as "$PACKAGE" sh -c 'mkdir -p files/runtime && cp /data/local/tmp/dsh-runtime-dev.tar.gz files/runtime/import-dev.tar.gz'
  adb shell rm -f /data/local/tmp/dsh-runtime-dev.tar.gz
  echo "copied into $PACKAGE private files. Complete extraction inside the app process; run-as shell may lack tar/gzip."
  echo "For a debuggable package with tar available, rerun this script on-device with --root files/runtime."
  exit 0
fi
[ -n "$ROOT" ] || { echo "use --root <app-files/runtime> or --adb-package <debuggable.package>" >&2; exit 2; }
mkdir -p "$ROOT/versions"
STAGING="$ROOT/.staging-$VERSION-$$"
TARGET="$ROOT/versions/$VERSION"
CURRENT="$ROOT/current"
PREVIOUS="$ROOT/previous"
cleanup(){ rm -rf "$STAGING"; }
trap cleanup EXIT
rm -rf "$STAGING"; mkdir -p "$STAGING"
tar -xzf "$ARCHIVE" -C "$STAGING" --no-same-owner --no-same-permissions
[ -x "$STAGING/rootfs/opt/node/bin/node" ] || { echo "missing node binary" >&2; exit 1; }
[ -f "$STAGING/rootfs/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js" ] || { echo "missing dsh entrypoint" >&2; exit 1; }
[ -f "$STAGING/rootfs/root/.dsh/profiles/dsh-full/package.json" ] || { echo "missing dsh-full profile" >&2; exit 1; }
rm -rf "$TARGET.new"; mv "$STAGING/rootfs" "$TARGET.new"
old=""; [ -f "$CURRENT" ] && old="$(cat "$CURRENT")"
rm -rf "$TARGET"; mv "$TARGET.new" "$TARGET"
[ -n "$old" ] && printf '%s\n' "$old" > "$PREVIOUS.tmp" && mv "$PREVIOUS.tmp" "$PREVIOUS"
printf '%s\n' "$VERSION" > "$CURRENT.tmp"; mv "$CURRENT.tmp" "$CURRENT"
trap - EXIT; rm -rf "$STAGING"
echo "installed unsigned dev runtime: $TARGET"
echo "current: $VERSION"
echo "IMPORTANT: Ubuntu glibc rootfs is installed; host must supply proot+loader+libtalloc+libandroid-shmem and bind /dev,/proc,/sys before launch."
