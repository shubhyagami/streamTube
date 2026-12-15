#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "$0")" && pwd)"
out="$root/gui/out"

javac_bin="$(command -v javac || true)"
[ -n "$javac_bin" ] || javac_bin="${JAVA_HOME:?set JAVA_HOME or install a JDK}/bin/javac"
jar_bin="$(command -v jar || true)"
[ -n "$jar_bin" ] || jar_bin="$(dirname "$javac_bin")/jar"

rm -rf "$out"
mkdir -p "$out"

sources=()
while IFS= read -r -d '' file; do sources+=("$file"); done < <(find "$root/gui/src" -name '*.java' -print0)
"$javac_bin" --release 17 -encoding UTF-8 -d "$out" "${sources[@]}"

jar="$root/streamtube-gui.jar"
rm -f "$jar"
"$jar_bin" --create --file "$jar" --main-class com.ytstream.launcher.LauncherApp -C "$out" .

echo "Built $jar"
echo "Run: java -jar streamtube-gui.jar"
