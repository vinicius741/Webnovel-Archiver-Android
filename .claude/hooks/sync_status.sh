#!/usr/bin/env bash
# SessionStart hook: the owner works on two computers, so this checkout is often behind origin.
# Prints a note for the agent only when main is behind origin/main; silent otherwise.
cd "${CLAUDE_PROJECT_DIR:-.}" 2>/dev/null || exit 0
git remote get-url origin >/dev/null 2>&1 || exit 0
timeout 20 git fetch -q origin 2>/dev/null || exit 0
branch=$(git rev-parse --abbrev-ref HEAD 2>/dev/null)
upstream=origin/main
[ "$branch" = "main" ] || exit 0
behind=$(git rev-list --count "HEAD..$upstream" 2>/dev/null || echo 0)
ahead=$(git rev-list --count "$upstream..HEAD" 2>/dev/null || echo 0)
[ "$behind" -gt 0 ] || exit 0
if [ -z "$(git status --porcelain)" ] && [ "$ahead" -eq 0 ]; then
  echo "This checkout is $behind commit(s) behind origin/main with a clean tree: run \`git pull --ff-only\` before building, installing or starting work."
else
  echo "This checkout is $behind commit(s) behind origin/main and has local changes or commits ($ahead ahead). Do not merge, rebase or stash; tell the user before building on it."
fi
