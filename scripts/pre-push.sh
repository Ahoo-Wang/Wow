#!/bin/sh
# Says in seconds what CI would refuse only ten-odd minutes later: the checks of
# its docs-layout job, and the formatting of what the branch changed. This copies
# it into the hooks that every worktree of the clone shares; run it again after
# this file changes:
#
#   cp scripts/pre-push.sh "$(git rev-parse --git-path hooks)/pre-push"
#
# Do not point core.hooksPath at a tracked folder instead: checking out a branch
# would then run whatever hooks that branch brings.
# By hand: sh scripts/pre-push.sh. To skip it: git push --no-verify.
# Its tests: node --test scripts/pre-push.test.mjs

cd "$(git rev-parse --show-toplevel)" || exit 0
if ! command -v node >/dev/null; then
  echo 'pre-push: node is not on the PATH, so nothing was checked' >&2
  exit 0
fi
# git gives the hook two arguments and a line for each ref it pushes. Only the
# commit checked out can be looked at, not another one and not a deletion.
if [ $# -gt 0 ] && ! grep -q " $(git rev-parse HEAD) "; then
  exit 0
fi

found=
for check in docs-layout docs-samples docs-consistency docs-reference repo-hygiene; do
  # An older branch may not have it.
  [ -f ".github/scripts/$check.mjs" ] || continue
  node ".github/scripts/$check.mjs" >/dev/null || found=1
done
# Another version of Prettier than CI's may format otherwise.
wanted=$(sed -n 's/^  prettier: //p' pnpm-workspace.yaml 2>/dev/null)
if [ "$(node -p 'require("prettier/package.json").version' 2>/dev/null)" = "${wanted:-none}" ] &&
  git rev-parse --verify --quiet origin/main >/dev/null; then
  BASE_SHA=origin/main node .github/scripts/format-changed.mjs >/dev/null || found=1
else
  echo "pre-push: no Prettier $wanted (pnpm install) or no origin/main here, so the formatting was not checked" >&2
fi

[ -n "$found" ] || exit 0
# The checks read the working tree, which may hold more than the push.
if [ -n "$(git status --porcelain)" ]; then
  echo 'pre-push: not stopped, since uncommitted files may be the cause of the above' >&2
  exit 0
fi
echo 'pre-push: correct the above, or skip this with git push --no-verify' >&2
exit 1
