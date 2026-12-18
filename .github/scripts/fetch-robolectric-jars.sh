#!/usr/bin/env bash
# Puts the Android jars of Robolectric 4.10 in ~/.m2, where Robolectric looks before it downloads.
# Its own downloader tries once, so a single failed request to Maven Central fails the unit tests.
# When Robolectric or the tested SDK changes, update VERSIONS from ~/.m2 after a local test run.
set -euo pipefail

VERSIONS=(9-robolectric-4913185-2-i4 13-robolectric-9030017-i4)
REPO=https://repo1.maven.org/maven2
GROUP=org/robolectric/android-all-instrumented

for version in "${VERSIONS[@]}"; do
  dir="$HOME/.m2/repository/$GROUP/$version"
  mkdir -p "$dir"
  for ext in pom jar; do
    file="android-all-instrumented-$version.$ext"
    for name in "$file.sha512" "$file"; do
      [[ -s "$dir/$name" ]] && continue
      curl -fsSL --retry 6 --retry-all-errors --connect-timeout 20 \
        -o "$dir/$name.part" "$REPO/$GROUP/$version/$name"
      mv "$dir/$name.part" "$dir/$name"
    done
    echo "$(cut -c1-128 "$dir/$file.sha512")  $dir/$file" | sha512sum --check --quiet
  done
  echo "ok: $version"
done
