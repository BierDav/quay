#!/bin/sh
# Whether Schmäh can know this build's texts. The TV asks for translations of exactly its own catalogue, named by the digest of
# core/ui's strings.xml, and only the builds of main upload theirs. So the file must be one that main has or had; with any other,
# every text of the app would be English. Needs main's history (fetch-depth: 0).
set -eu
cd "$(dirname "$0")/../../../.."
file=client/core/ui/src/commonMain/composeResources/values/strings.xml main=${1:-origin/main}
mine=$(git hash-object "$file")
for commit in $(git log --first-parent --format=%h "$main" -- "$file"); do
  if [ "$(git rev-parse "$commit:$file")" = "$mine" ]; then
    echo "The texts are those of $main since $commit."
    exit 0
  fi
done
echo "::error::$file is not one that $main has or had, so Schmäh has no translations for this build. New texts go to main first."
exit 1
