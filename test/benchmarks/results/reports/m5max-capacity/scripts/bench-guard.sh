#!/usr/bin/env bash
#
# bench.sh behind the batch's build check (#8744): before every command but down, lock and unlock, the installs must
# be the tree's build as bench.sh itself judges it (stamp.sh: the same stamp on a clean tree, or same_build), so that
# bench.sh would rebuild nothing. When they are not, it refuses with a line saying why instead of letting bench.sh
# rebuild inside the batch (a rebuild started a Gradle daemon that voided the runs after it), writes that line to
# GUARD_STOP when it is set (a file outside the checkout), and refuses every later call while that file holds it, so
# the item ends. run.mjs passes this script to runSuite as the harness.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
REPO="$(git -C "$here" rev-parse --show-toplevel)"
B="$REPO/test/benchmarks/harness/bench.sh"
case "${1:-}" in down | lock | unlock) exec "$B" "$@" ;; esac

stop="${GUARD_STOP:-}"
refuse() {
  echo "[bench-guard] $*: the item stops, no rebuild inside a batch" >&2
  if [ -n "$stop" ]; then echo "$*" >"$stop"; fi
  exit 2
}
if [ -n "$stop" ] && [ -s "$stop" ]; then refuse "stopped earlier ($(cat "$stop"))"; fi

# shellcheck source=../../../harness/stamp.sh
. "$REPO/test/benchmarks/harness/stamp.sh"
tree=$(tree_stamp)
[ "${tree##*dirty=}" = no ] || refuse "the tree has changes ($(stamp_text "$tree"))"
for dir in "$SERVER_INSTALL" "$LOAD_INSTALL"; do
  stamp=$(install_stamp "$dir")
  [ "$stamp" = "$tree" ] && continue
  if [ "$stamp" != unstamped ] && same_build "$stamp" "$tree"; then continue; fi
  refuse "${dir##*/} is $(stamp_text "$stamp"), the tree $(stamp_text "$tree")"
done
exec "$B" "$@"
