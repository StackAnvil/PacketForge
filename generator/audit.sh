#!/usr/bin/env bash
# Run from any directory. Pass the revision before a version update to measure its size.
set -euo pipefail
cd "$(dirname "$0")/.."
java generator/src/tools/java/SourceAudit.java
if [[ $# -gt 0 ]]; then
    base=$(git rev-parse --verify --end-of-options "$1^{commit}")
    git diff --stat "$base" -- generator/src/main
fi

shopt -s nullglob
for sources in build/minecraft/*/sources; do
    version=$(basename "$(dirname "$sources")")
    echo "Rule counts for $version"
    ./gradlew -q :generator:run --args="--version $version --sources $sources --rule-counts --output build/audit/$version"
done
