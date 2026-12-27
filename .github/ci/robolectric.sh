#!/usr/bin/env bash
# Keep the four large test-only downloads out of Gradle's concurrent fetches.
# The two Maven Central endpoints must supply byte-identical files.
set -euo pipefail
repo="$HOME/.m2/repository"
fetch() {
  local module=$1 version=$2 ext=$3 sha=$4
  local path="org/robolectric/$module/$version/$module-$version.$ext"
  local dest="$repo/$path" origin
  mkdir -p "$(dirname "$dest")"
  if [[ -f "$dest" ]] && echo "$sha  $dest" | sha256sum --check --status; then return; fi
  for origin in https://maven-central.storage-download.googleapis.com/maven2 https://repo.maven.apache.org/maven2; do
    if curl --silent --show-error --fail --location --retry 2 --max-time 180 --output "$dest.part" "$origin/$path" &&
       echo "$sha  $dest.part" | sha256sum --check --status; then
      mv "$dest.part" "$dest"
      echo "Verified $path"
      return
    fi
  done
  echo "No verified download for $path" >&2
  exit 1
}

fetch nativeruntime-dist-compat 1.0.16 pom 053dc5be36c03495d157186588b73952f4098cb9890f75cbd6ee26e36fd83d04
fetch nativeruntime-dist-compat 1.0.16 jar 2f4e879b00eed634d0e43353ecff80db4d5ce24b3b213d1e6053cb21b0ced10f
fetch android-all-instrumented 10-robolectric-5803371-i7 pom abb6265d3e023afb1b250df002cc2a6c965b07db52c553d287d83b73e3702fb8
fetch android-all-instrumented 10-robolectric-5803371-i7 jar 700fb3bb88ff346969b955241b86d2f55d395488bf5df1e8eddfbd003980c78a
fetch android-all-instrumented 14-robolectric-10818077-i7 pom 66fd972dda30382c94afc84414cdb62bfdd7a43ddd558ccda0f04a92ab9aea1a
fetch android-all-instrumented 14-robolectric-10818077-i7 jar 3fdac2d463f431c6b8d83b9d0ca739e795de75fffedee648c6761bd4bd864701
fetch android-all-instrumented 15-robolectric-12650502-i7 pom 240192e23c3804d261947eca9cc7de028fcd6955d7f97ab1a7cd3d1315019e71
fetch android-all-instrumented 15-robolectric-12650502-i7 jar 33c2d7cc4186d4605269d5d411fa1818972c5b30a9f70bfbbd3d430b076af52f
