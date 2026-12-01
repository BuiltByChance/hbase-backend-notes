#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."
: "${HBASE_HOME:?Set HBASE_HOME to the standalone HBase 2.5.16 installation}"
log=$(mktemp)
trap 'rm -f -- "$log"' EXIT

run_check() {
  local marker=$1
  shift
  "$@" </dev/null | tee "$log"
  if ! grep -Fxq "$marker" "$log"; then
    echo "Missing expected result: $marker" >&2
    return 1
  fi
}

for chapter in 01-model 02-rowkey-scan java-client 04-storage 05-operations 06-pagination-index; do
  echo "== $chapter =="
  if [[ $chapter == java-client ]]; then
    run_check "PASS $chapter" mvn -B -f client/pom.xml compile exec:exec
  else
    run_check "PASS $chapter" "$HBASE_HOME/bin/hbase" shell -n "examples/shell/$chapter.hbase"
  fi
done
echo 'PASS all labs'
