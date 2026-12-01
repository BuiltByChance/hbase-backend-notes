#!/usr/bin/env bash
set -euo pipefail

version=2.5.16
name="hbase-${version}-hadoop3-bin.tar.gz"
digest=d7ffcbcd8c8905f0f72af0d8c5e63ccc5221fd4cda3183a79ffe19fe89245d8d8a2d3c7074ab58877a9c13dd4a9fbc3dc2ec56c7ea305082eabb02b3a7d1932f
base="$HOME/.cache/hbase-backend-notes"
dest="$base/hbase-$version"
mkdir -p "$base"
if [[ -x "$dest/bin/hbase" ]]; then
  echo "HBase is already installed in $dest"
  exit 0
fi

work=$(mktemp -d "$base/.install.XXXXXX")
trap 'rm -rf -- "$work"' EXIT
archive=${HBASE_ARCHIVE:-"$work/$name"}
if [[ -z ${HBASE_ARCHIVE:-} ]]; then
  download=(curl --fail --location --connect-timeout 10 --speed-limit 1024 --speed-time 45)
  if ! "${download[@]}" -o "$archive" "https://dlcdn.apache.org/hbase/$version/$name"; then
    "${download[@]}" --retry 2 -o "$archive" "https://archive.apache.org/dist/hbase/$version/$name"
  fi
fi
printf '%s  %s\n' "$digest" "$archive" | sha512sum --check -
mkdir "$work/dist"
tar -xzf "$archive" --strip-components=1 -C "$work/dist"
test -x "$work/dist/bin/start-hbase.sh"
mv -T "$work/dist" "$dest"
echo "Installed HBase in $dest"
