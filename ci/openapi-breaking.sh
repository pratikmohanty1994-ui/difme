#!/usr/bin/env bash
# Breaking changes in the API contracts, all of them, against an earlier commit: ci/openapi-breaking.sh <commit>.
# A break is let through only with a new major version (info.version; before 1.0, a new minor one), so that a client can
# tell. Needs oasdiff ($OASDIFF).
set -euo pipefail
cd "$(dirname "$0")/.."
base=$1; diff=${OASDIFF:-oasdiff}; bad=0
old=$(mktemp); trap 'rm -f "$old"' EXIT
major() { sed -n '/^info:/,/^[a-z]/s/^ *version: *["'\'']\{0,1\}\([0-9]*\.[0-9]*\).*/\1/p' "$1" | head -1 | sed 's/^\([1-9][0-9]*\)\..*/\1/'; }
git cat-file -e "$base^{commit}"
while read -r f; do
  if [ ! -f "$f" ]; then echo "✗ $f was removed"; bad=1; continue; fi
  git show "$base:$f" > "$old"
  if out=$($diff breaking "$old" "$f" --fail-on ERR 2>&1); then echo "✓ $f"; continue; fi
  if [ -n "$(major "$f")" ] && [ "$(major "$f")" != "$(major "$old")" ]; then echo "✓ $f: breaks, as its new version says"; continue; fi
  echo "✗ $f"; echo "$out"; bad=1
done < <(git ls-tree --name-only "$base" api/openapi/ | grep 'openapi\.yaml$')
exit $bad
